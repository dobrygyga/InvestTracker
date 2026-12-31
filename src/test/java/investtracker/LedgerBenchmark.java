package investtracker;

import java.io.PrintWriter;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/**
 * Opt-in BH36 probe. Run with -ea -Xms256m -Xmx768m and a new output directory.
 * The optional second argument is the read-only T00 data directory.
 * Never open a baseline database with a writable connection.
 */
public final class LedgerBenchmark {
    private static final long T=1_800_000_000_000L;
    private static final int N=100;
    private static final String A="test:a",B="test:b",FILE="investtracker.db";
    private static final String CLAIM="[Bazaar] Claimed 1x Coal worth 4 coins bought for 4 each!";
    private final long[] start=new long[N],handler=new long[N],published=new long[N];
    private int sent,received,depth;
    private long heap;

    private static long now(){return System.nanoTime();}
    private static double ms(long ns){return ns/1e6;}
    private static String quantiles(long[] ns){
        long[] sorted=ns.clone();Arrays.sort(sorted);
        return ms(sorted[94])+","+ms(sorted[98])+","+ms(sorted[99]);
    }
    private static void removeTemp(Path temp)throws Exception{
        try(var files=Files.walk(temp)){
            for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
        }
    }
    private static java.sql.Connection connect(Path file)throws Exception{
        return new org.sqlite.JDBC().connect("jdbc:sqlite:"+file.toUri().toASCIIString(),new Properties());
    }
    private static OrderStore.Row parent(){
        // T00 generated orphan events when archived=0. Give them one non-trading
        // UNKNOWN parent, never a Coal match or an additional archived order.
        var o=new OrderTracker.Order();
        o.id="support";o.item="Wheat";o.quantity=1;o.state="UNKNOWN";o.updated=T-900000;
        return new OrderStore.Row(A,"orders",o.id,o.updated,OrderTracker.JSON.toJson(o));
    }
    private static Path seed(Path dir,Path baseline,int events,int archived)throws Exception{
        String key="e"+events+"-a"+archived;
        Path base=Files.createDirectory(dir.resolve(key)),file=base.resolve(FILE);
        if(baseline!=null){
            Files.copy(baseline.resolve(key).resolve(FILE),file);
            if(events>0&&archived==0)try(var c=connect(file);var q=c.createStatement()){
                c.setAutoCommit(false);
                var row=parent();
                try(var p=c.prepareStatement("INSERT INTO records VALUES('test:a','orders','support',?,?)")){
                    p.setLong(1,row.time());p.setString(2,row.json());p.executeUpdate();
                }
                int changed=q.executeUpdate("UPDATE records SET json=json_set(json,'$.order','support') WHERE type='events' AND profile='test:a'");
                assert changed==events;
                c.commit();
            }
        }else try(var db=new OrderStore(base)){
            var rows=new ArrayList<OrderStore.Row>();
            if(archived==0&&events>0)rows.add(parent());
            for(int i=0;i<archived;i++){
                var o=new OrderTracker.Order();
                o.id="arch"+i;o.item="Coal";o.product="COAL";o.buy=true;o.state="CLAIMED";
                o.quantity=o.filled=o.claimed=o.claimedMinimum=100;o.price=4;
                o.started=T-1000000+i;o.updated=o.completed=o.started+500;
                rows.add(new OrderStore.Row(A,"orders",o.id,o.updated,OrderTracker.JSON.toJson(o)));
            }
            for(int i=0;i<events;i++){
                long at=T-800000+i;
                var event=new OrderTracker.Event(at,"Получено ×100",null,null,null);
                var journal=new OrderTracker.Journal(archived==0?"support":"arch"+i%archived,event);
                rows.add(new OrderStore.Row(A,"events","event"+i,at,OrderTracker.JSON.toJson(journal)));
            }
            db.putAll(rows);
        }
        return file;
    }
    private void drain(OrderTracker t,boolean claims){
        long deadline=now()+TimeUnit.SECONDS.toNanos(45);
        while(t.queue.depth()>0){
            if(now()>deadline)throw new AssertionError("queue stalled: "+t.error);
            t.tick();
            if(claims){
                // FIFO: any auxiliary read precedes all claims in this batch.
                long seen=now();
                while(received<sent-t.queue.depth()){
                    published[received]=seen-start[received];received++;
                }
            }
            if(t.queue.depth()>0)LockSupport.parkNanos(200_000);
        }
        assert t.error.isEmpty()&&t.store!=null&&t.pendingCount()==0:t.error;
    }
    private void trial(Path seed,String tag,boolean confirmed,String mode,PrintWriter rows,PrintWriter samples)throws Exception{
        Path temp=Files.createTempDirectory("it-bh36-");
        var market=new Market();
        try{
            Path file=Files.copy(seed,temp.resolve(FILE));
            var session=new Session();
            long open,login,panel,swap,close,stream;
            long[] aux={0};
            int expected=confirmed?N:1;
            try(var t=new OrderTracker(new Settings(null),session,market)){
                open=now();t.start(temp);drain(t,false);open=now()-open;
                long a=now();t.connect("test");t.detect("a",true);drain(t,false);login=now()-a;
                assert t.ready()&&t.profile.equals(A):t.error;
                t.receive("[Bazaar] Buy Order Setup! 1,000x Coal for 4,000 coins.",T+1,.0125);
                drain(t,false);
                if(confirmed){
                    var row=OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("Order amount: 1,000x",
                            "Filled: 100/1,000","Price per unit: 4 coins","Claimed: 100x"),1,"Tester");
                    t.scan(List.of(row),T+2);drain(t,false);
                }
                a=now();
                var totals=t.queue.read(db->{
                    db.size();db.latestBackup();db.count(A,"orders");db.count(A,"transactions");return db.count(A,"sessions");
                });
                panel=now()-a;drain(t,false);totals.join();
                long begin=now();
                CompletableFuture<?> side=null;
                for(int i=0;i<N;i++){
                    if(i==20){
                        drain(t,true);
                        var ready=new CountDownLatch(1);
                        if(mode.equals("export"))side=t.queue.read(db->{
                            long b=now();ready.countDown();
                            Path out=db.export(A,false);aux[0]=now()-b;
                            assert Files.isRegularFile(out);return out;
                        });
                        if(mode.equals("lock"))side=CompletableFuture.runAsync(()->{
                            try(var c=connect(file);var q=c.createStatement()){
                                q.execute("BEGIN IMMEDIATE");long b=now();ready.countDown();
                                Thread.sleep(250);q.execute("ROLLBACK");aux[0]=now()-b;
                            }catch(Exception e){throw new CompletionException(e);}
                        });
                        if(side!=null&&!ready.await(10,TimeUnit.SECONDS))throw new TimeoutException(mode);
                    }
                    if(i==60)drain(t,true);
                    start[i]=now();t.receive(CLAIM,T+200L*(i+1),.0125);handler[i]=now()-start[i];sent++;
                    depth=Math.max(depth,t.queue.depth());
                    var vm=Runtime.getRuntime();heap=Math.max(heap,vm.totalMemory()-vm.freeMemory());
                }
                drain(t,true);stream=now()-begin;
                if(side!=null)side.join();
                assert received==N&&depth<=LedgerQueue.LIMIT&&t.slots()==1;
                assert session.unitCost("Coal",expected)==4&&session.unitCost("Coal",expected+1)<0:session.stock();
                a=now();t.detect("b",true);drain(t,false);assert t.orders().isEmpty()&&session.stock().isEmpty();
                t.detect("a",true);drain(t,false);swap=now()-a;
                assert session.unitCost("Coal",expected)==4;
                close=now();
            }
            close=now()-close;
            try(var db=new OrderStore(temp)){
                assert db.count(A,"transactions")==expected&&db.count(B,null)==0;
                var coal=db.loadProfile(A).orders.stream().filter(o->o.open()&&o.item.equals("Coal")).toList();
                assert coal.size()==1&&coal.getFirst().claimed==expected;
            }
            for(int i=0;i<N;i++)samples.println(tag+","+i+","+handler[i]+","+published[i]);
            rows.println(tag+","+Files.size(seed)+","+N+","+ms(stream)+","+N*1e9/stream+","+quantiles(handler)+","+
                    quantiles(published)+","+ms(login)+","+ms(panel)+","+ms(swap)+","+ms(aux[0])+","+ms(close)+","+
                    heap/1048576d+","+depth+","+expected+","+ms(open));
            samples.flush();rows.flush();
            if(rows.checkError()||samples.checkError())throw new java.io.IOException("benchmark output");
        }finally{market.close();removeTemp(temp);}
    }
    public static void main(String[] args)throws Exception{
        if(!LedgerBenchmark.class.desiredAssertionStatus()||args.length<1)throw new IllegalArgumentException("-ea output [T00/data]");
        Path output=Files.createDirectory(Path.of(args[0])),baseline=args.length>1?Path.of(args[1]):null;
        Path dir=Files.createTempDirectory("it-seeds-");
        System.out.println(Runtime.version()+" cores="+Runtime.getRuntime().availableProcessors()+" heap="+Runtime.getRuntime().maxMemory());
        try(var rows=new PrintWriter(output.resolve("timing.csv").toFile());var samples=new PrintWriter(output.resolve("samples.csv").toFile())){
            rows.println("events,archived,mode,run,confirmed,bytes,n,stream_ms,hz,p95_ms,p99_ms,max_ms,publish95_ms,publish99_ms,publish_max_ms,login_ms,panel_submit_ms,switch_ms,aux_ms,close_ms,heapMiB,depth,trades,open_ms");
            samples.println("events,archived,mode,run,confirmed,i,handler_ns,publication_ns");
            for(int events:new int[]{5000,0,50000})for(int archived:new int[]{1000,0}){
                Path seed=seed(dir,baseline,events,archived);
                for(boolean confirmed:new boolean[]{false,true}){
                    if(confirmed&&(events!=50000||archived!=1000))continue;
                    for(String mode:List.of("plain","export","lock")){
                        int first=confirmed||events==5000&&archived==1000?0:1;
                        for(int run=first;run<=3;run++){
                            String tag=events+","+archived+","+mode+","+run+","+confirmed;
                            new LedgerBenchmark().trial(seed,tag,confirmed,mode,rows,samples);
                        }
                    }
                    System.out.println(events+"/"+archived+" confirmed="+confirmed+" OK");
                }
            }
        }finally{removeTemp(dir);}
    }
}
