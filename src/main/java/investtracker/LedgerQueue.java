package investtracker;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import investtracker.OrderTracker.Context;

/** Single owner of the live SQLite connection and working ledger. The client only
 * consumes committed snapshots. Admission includes results not yet polled. */
final class LedgerQueue implements AutoCloseable {
    static final int LIMIT=64;
    private final OrderTracker client;
    private final Path config;
    private final ThreadPoolExecutor io=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(LIMIT+4),r->new Thread(r,"InvestTracker-SQLite"));
    private final Queue<Runnable> results=new ConcurrentLinkedQueue<>();
    private int outstanding;
    private boolean closed;
    boolean paused;
    // Worker only. Failed observations remain ordered ahead of dependent observations.
    private OrderStore db;
    private OrderTracker committed;
    private record Key(long connection,String profile,long database){
        Key(Context c){this(c.connection(),c.profile(),c.database());}
    }
    private final Map<Key,Deque<Consumer<OrderTracker>>> blocked=new HashMap<>();
    private boolean lost;
    private static final String FAILED="Запись остановлена • подтверди профиль для повторной сверки";

    LedgerQueue(OrderTracker client,Path dir,Path config){
        this.client=client;this.config=config;
        submit(()->{
            try{
                db=new OrderStore(dir);
                return ()->client.store=db;
            }catch(RuntimeException|LinkageError failure){
                return ()->client.error=failure instanceof OrderStore.InvalidData?failure.getMessage():"SQLite недоступна";
            }
        },true);
    }
    int depth(){return outstanding;}
    void poll(){
        for(Runnable next;(next=results.poll())!=null;){
            outstanding--;next.run();
        }
    }
    private boolean submit(Supplier<Runnable> task,boolean control){
        if(closed||outstanding>=LIMIT+(control?4:0))return false;
        outstanding++;
        io.execute(()->{
            try{results.add(task.get());}
            catch(RuntimeException|LinkageError e){
                System.err.println("InvestTracker SQLite: "+e);
                results.add(()->client.error=FAILED);
            }
        });
        return true;
    }
    private static Runnable nothing(){return ()->{};}
    private Runnable failure(Context c){
        return ()->{if(client.current(c))client.error=FAILED;};
    }
    void load(Context c,boolean retry){
        if(paused)return;
        if(!submit(()->{
            if(db==null||db.generation()!=c.database())return ()->client.loadFailed(c);
            Key key=new Key(c);
            try{
                // A retry in place must also retain session totals, recent observations
                // and the timer, which are not reconstructed by a stock-only reload.
                committed=retry&&committed!=null&&key.equals(new Key(committed.context()))&&blocked.containsKey(key)
                        ?committed.resume(c):client.worker(db,config,c);
            }catch(RuntimeException bad){
                committed=null;
                return ()->client.loadFailed(c);
            }
            var held=blocked.get(key);
            var emitted=new ArrayList<Alerts.Notice>();
            if(held!=null&&retry){
                while(!held.isEmpty()){
                    try{calculate(held.getFirst());}
                    catch(RuntimeException failed){break;}
                    emitted.addAll(committed.signals());
                    held.removeFirst();
                }
                if(held.isEmpty())blocked.remove(key);
            }
            boolean failed=blocked.containsKey(key);
            var result=committed.prepared();
            return ()->{
                if(!client.current(c))return;
                if(failed)client.error=FAILED;
                client.display(c,result,true,true);
                if(client.observing())for(var notice:emitted)client.alerts.committed(notice.copy());
            };
        },true))client.loadFailed(c);
    }
    private boolean calculate(Consumer<OrderTracker> command){
        var draft=committed.draft();
        command.accept(draft);
        boolean plans=draft.plansChanged();
        draft.commit();
        committed=draft;
        return plans;
    }
    boolean change(Consumer<OrderTracker> command){
        Context c=client.context();
        if(paused||!client.error.isEmpty())return false;
        boolean accepted=submit(()->{
            if(db==null||db.generation()!=c.database())return failure(c);
            Key key=new Key(c);
            if(committed!=null&&committed.current(c)&&!blocked.containsKey(key)){
                try{
                    boolean plans=calculate(command);
                    var result=committed.prepared();
                    return ()->client.display(c,result,false,plans);
                }catch(RuntimeException failed){
                    System.err.println("InvestTracker SQLite: "+failed);
                }
            }
            var held=blocked.computeIfAbsent(key,k->new ArrayDeque<>());
            if(held.size()<LIMIT)held.addLast(command);
            else lost=true;
            return failure(c);
        },false);
        if(!accepted)client.error="Очередь заполнена • подтверди профиль для сверки";
        return accepted;
    }
    boolean plan(AfkBook.Plan plan,long expected,boolean rebuild,boolean delete){
        if(!client.observing()||depth()!=0)return false;
        var snapshot=plan.copy();
        return change(w->w.applyPlan(snapshot.copy(),expected,rebuild,delete));
    }
    <T> CompletableFuture<T> read(Function<OrderStore,T> action){
        var future=new CompletableFuture<T>();
        if(paused||!submit(()->{
            try{future.complete(action.apply(db));}
            catch(RuntimeException failure){future.completeExceptionally(failure);}
            return nothing();
        },false))future.completeExceptionally(new RejectedExecutionException());
        return future;
    }
    enum Service { CLEAR, RESET, IMPORT, RESTORE }
    CompletableFuture<String> service(Service op,Path backup){
        var done=new CompletableFuture<String>();
        Context c=client.context();
        boolean restore=op==Service.RESTORE;
        if(paused||!client.ready()||client.uncertain()||!submit(()->{
            try{
                if(db==null||lost||committed==null||!committed.current(c)
                        ||(restore?!blocked.isEmpty():blocked.containsKey(new Key(c))))
                    throw new IllegalStateException(FAILED);
                if(restore)db.restore(backup);
                else if(op==Service.RESET)calculate(OrderTracker::resetSession);
                else if(op==Service.CLEAR){
                    var next=committed.draft();
                    if(!next.clearHistory())throw new IllegalStateException();
                    committed=next;
                }else{
                    var next=committed.draft();
                    if(!next.importLegacy())throw new IllegalStateException();
                    committed=next;
                }
                var result=restore?null:committed.prepared();
                return ()->{
                    paused=false;
                    if(restore||!client.current(c))client.afterPause(restore);
                    else{
                        client.display(c,result,false,true);
                        if(op==Service.CLEAR)client.alerts.clear();
                        client.afterPause(false);
                    }
                    done.complete(switch(op){
                        case RESTORE -> "База восстановлена • защитная копия в backups";
                        case CLEAR -> "История профиля очищена";
                        case RESET -> "Сессия сброшена";
                        case IMPORT -> "Портфели перенесены";
                    });
                };
            }catch(RuntimeException e){
                return ()->{
                    paused=false;client.afterPause(false);
                    done.completeExceptionally(e);
                };
            }
        },true))done.completeExceptionally(new IllegalStateException("Сначала сверь профиль"));
        else paused=true;
        return done;
    }
    @Override public void close(){
        if(closed)return;
        closed=true;io.shutdown();
        boolean interrupted=false;
        while(!io.isTerminated()){
            try{io.awaitTermination(1,TimeUnit.SECONDS);}
            catch(InterruptedException ignored){interrupted=true;}
        }
        if(interrupted)Thread.currentThread().interrupt();
        if(db!=null)db.close();
        if(!blocked.isEmpty()||lost||client.pendingCount()>0)
            System.err.println("InvestTracker: остались несохранённые операции. Требуется сверка.");
    }
}
