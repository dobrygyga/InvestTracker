package investtracker;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.*;
import static investtracker.OrderParser.Kind.*;
import static investtracker.Paint.*;

/** Client-thread ledger. Market snapshots affect advice only, never a personal fill. */
final class OrderTracker implements AutoCloseable {

    static final class Order implements Cloneable {
        Order copy(){
            try{
                Order copy=(Order)super.clone();
                copy.claims=claims.copy();
                copy.signals=new EnumMap<>(signals);
                return copy;
            }catch(CloneNotSupportedException impossible){throw new AssertionError(impossible);}
        }
        String id=UUID.randomUUID().toString(),item="",product="",portfolio="",planId="",source="",state="ACTIVE";
        boolean buy,exact,needsReview;
        // Scope is inherited from the order's SQLite profile. An absent market
        // key means the condition has ended. -1 means active but not sent yet.
        EnumMap<Alerts.Kind,Long> signals=new EnumMap<>(Alerts.Kind.class);
        long lastQuote;
        String historicalPlanId="",historicalPortfolio="";
        OrderParser.Numbers reading;
        transient boolean outbid,continuous;
        int quantity,filled=-1,claimed,claimedMinimum;
        ClaimLedger claims=new ClaimLedger();
        boolean setupObserved;
        double price=-1,cost=-1,peak;
        String flipFrom;
        boolean basisReset,estimate,unpriced;
        double netReceived,realized,consumedCost;
        boolean reserved(){return !buy&&flipFrom!=null;}
        long started,updated,completed;
        boolean active(){return state.equals("ACTIVE")||state.equals("FILLED");}
        boolean open(){return active()||state.equals("UNKNOWN");}
        // A reconnect invalidates slot occupancy, not a previously observed fill.
        boolean executed(){
            return quantity>0&&filled==quantity&&(state.equals("FILLED")||state.equals("CLAIMED")||
                    state.equals("FLIPPED")||state.equals("UNKNOWN")&&completed>0);
        }
        boolean timed(long now){return executed()&&exact&&started>0&&completed>started&&completed<=now;}
        int knownClaims(){return Math.max(claimedMinimum,claimed);}
        void observeClaims(int total,long now){
            claims.observe(knownClaims(),total,now);
            if(total>=0)claimed=Math.max(total,knownClaims());
        }
        void acknowledge(int delta){
            claimedMinimum=knownClaims()+delta;
            if(claimed>=0||claimedMinimum==quantity)claimed=claimedMinimum;
            filled=Math.max(filled,claimedMinimum);
            if(knownClaims()==quantity)state="CLAIMED";
        }
    }
    record Event(long time,String text,String source,OrderParser.Numbers numbers,
                 OrderParser.Precision moneyPrecision){}
    record Journal(String order,Event event){}
    record Unresolved(OrderParser.Event event,long time,boolean beforeOrder,String cancelTarget,Session.Trade transfer){}
    private final List<Unresolved> unresolved=new ArrayList<>();
    record Advice(double best,double suggested,double sell,double keep,double replace,double cancel,
                  int minutes,int faster,double opportunity,String recommendation){}
    static final Gson JSON=new Gson();
    private List<Order> rows=new ArrayList<>();
    private List<Journal> history=List.of();
    private View view;
    private Object revision=new Object();
    Object revision(){return revision;}
    record Slots(int occupied,int unknown){}
    // Created on the SQLite worker. Every later mutation operates on a separate draft.
    private record View(List<Order> open,List<Order> archive,Map<String,Order> byId,
                        Map<String,String> products,Slots slots){}
    private View indexOrders(){
        var open=new ArrayList<Order>();
        var closed=new ArrayList<Order>();
        var byId=new HashMap<String,Order>();
        var products=new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
        int occupied=0,unknown=0;
        for(var row:rows){
            (row.open()?open:closed).add(row);
            if(row.active())occupied++;
            else if(row.open())unknown++;
            byId.put(row.id,row);
            products.putIfAbsent(row.product==null||row.product.isBlank()?row.item:row.product,row.item);
        }
        return new View(List.copyOf(open),List.copyOf(closed),Collections.unmodifiableMap(byId),
                Collections.unmodifiableMap(products),new Slots(occupied,unknown));
    }
    OrderTracker prepared(){
        view=indexOrders();
        return this;
    }
    private final Settings settings;
    private final Session session;
    private final Market market;
    final Alerts alerts=new Alerts(this);
    OrderStore store;
    LedgerQueue queue;
    private List<OrderStore.Row> batch;
    private final List<Alerts.Notice> signals=new ArrayList<>();
    List<Alerts.Notice> signals(){return List.copyOf(signals);}
    String profile="local:offline",error="";
    private String runId=UUID.randomUUID().toString();
    private Map<String,String> names=Map.of();
    private Map<String,String> catalog;
    private int productsCount=-1;
    private final Map<String,Advice> advice=new HashMap<>();
    private boolean refresh;
    private long generation;

    OrderTracker(){this(new Settings(null),new Session(),new Market());}
    OrderTracker(Settings settings,Session session,Market market){
        this.settings=settings;this.session=session;this.market=market;
        settings.afk.tracker=this;
    }
    void start(Path dir){
        queue=new LedgerQueue(this,dir,settings.path);
        // A fresh client is already offline, so disconnect() won't trigger a load.
        // Queue it behind the database open with the usual profile/connection guard.
        reload();
    }
    void tick(){
        if(queue!=null){
            queue.poll();
            if(!pending.isEmpty()&&observing())replay();
        }
    }
    // Each worker calculation starts from the preceding commit. The mutable draft
    // is never shared with the client or retried after an aborted transaction.
    OrderTracker worker(OrderStore db,Path config,Context c){
        var w=new OrderTracker(new Settings(config),new Session(),market);
        w.store=db;w.connection=c.connection;w.generation=c.generation;w.profile=c.profile;
        w.account=c.profile.equals("local:offline")?"":c.profile.split(":",2)[0];
        w.loading=true;
        w.publish(c,db.loadProfile(c.profile));
        if(!w.ready())throw new IllegalStateException(w.error);
        return w;
    }
    OrderTracker draft(){
        var w=new OrderTracker(new Settings(null),new Session(),market);
        w.store=store;w.connection=connection;w.generation=generation;w.profile=profile;
        w.account=account;w.loaded=loaded;w.runId=runId;
        w.copyState(this,false);
        w.settings.afk.copyFrom(settings.afk,true);
        w.batch=new ArrayList<>();
        w.alerts.output=w.signals::add;
        w.listen(w.loaded);
        return w;
    }
    OrderTracker resume(Context c){
        var next=draft();
        next.generation=c.generation;next.loaded=c;next.listen(c);
        next.batch=null;
        return next;
    }
    private void copyState(OrderTracker from,boolean opening){
        if(queue!=null){
            rows=Collections.unmodifiableList(from.rows);
            view=from.view;
        }else{
            rows=new ArrayList<>(from.rows.size());
            for(Order o:from.rows)rows.add(o.copy());
        }
        history=from.history;
        revision=from.revision;
        unresolved.clear();unresolved.addAll(from.unresolved);
        names=from.names;catalog=from.catalog;productsCount=from.productsCount;
        advice.clear();advice.putAll(from.advice);
        lastPage=from.lastPage;refresh=from.refresh;
        session.copyFrom(from.session);alerts.copyFrom(from.alerts,opening);
    }
    void commit(){
        if(!error.isEmpty())throw new IllegalStateException(error);
        if(!batch.isEmpty())store.putAll(batch);
        batch=null;
    }
    void display(Context c,OrderTracker result,boolean opening,boolean plansChanged){
        if(!current(c))return;
        copyState(result,opening);
        if(opening||plansChanged)settings.afk.copyFrom(result.settings.afk,opening);
        planConflict|=result.planConflict;
        loaded=c;loading=false;
        if(!opening&&observing())for(var notice:result.signals)alerts.committed(notice.copy());
        if(opening)replay();
    }
    boolean planConflict;
    void applyPlan(AfkBook.Plan snapshot,long expected,boolean rebuild,boolean delete){
        planConflict=!settings.afk.apply(snapshot,expected,rebuild,delete);
    }
    Order linked(String id){
        for(Order o:rows)if(o.planId.equals(id))return o;
        return null;
    }
    private static void detach(Order o){
        o.historicalPlanId=o.planId;o.historicalPortfolio=o.portfolio;
        o.planId="";o.portfolio="";
    }
    boolean persistPlans(List<AfkBook.Plan> plans,String deleted){
        if(!ready()||uncertain())return false;
        var changes=new ArrayList<OrderStore.Row>();
        changes.add(row("portfolios","plans",System.currentTimeMillis(),plans));
        if(deleted!=null)for(Order o:rows)if(o.planId.equals(deleted)){
            var copy=o.copy();detach(copy);
            changes.add(row("orders",o.id,o.updated,copy));
        }
        write(changes);
        if(!error.isEmpty())return false;
        if(deleted!=null)for(Order o:rows)if(o.planId.equals(deleted))detach(o);
        return true;
    }
    private void savePlans(){
        if(batch!=null)put("portfolios","plans",System.currentTimeMillis(),settings.afk.saved);
        else if(!settings.afk.sync())error="Не удалось записать портфель";
    }
    boolean plansChanged(){return batch.stream().anyMatch(r->r.type().equals("portfolios"));}
    void updateAlerts(List<OrderStore.Row> changes){
        for(var row:changes){
            if(row.type().equals("alerts"))alerts.options=JSON.fromJson(row.json(),Alerts.Options.class);
            else if(row.type().equals("notifications"))
                alerts.notices.stream().filter(n->n.id.equals(row.id())).forEach(n->n.read=true);
            else throw new IllegalArgumentException(row.type());
        }
        write(changes);
    }
    void resetSession(){
        if(queue!=null){
            Context request=context();
            queue.service(LedgerQueue.Service.RESET,null).exceptionally(e->{
                if(current(request))error="Не удалось сбросить сессию • проверь профиль";
                return "";
            });
        }
        else session.reset();
    }
    boolean importLegacy(){return settings.afk.confirmImport(profile);}
    boolean async(){return queue!=null;}
    private boolean reviewAfterPause;
    void afterPause(boolean restored){
        if(restored){
            for(Pending p:pending)p.source=new Context(p.source.connection,p.source.profile,store.generation(),p.source.generation);
        }
        if(!pending.isEmpty())reviewAfterPause=true;
        if(restored||loading)reload();
    }
    private boolean canSubmit(){
        return queue!=null&&!queue.paused&&!reviewAfterPause&&!uncertain()&&!account.isEmpty()
                &&error.isEmpty()&&(loading||ready());
    }
    void initialize(Path dir){
        try{store=new OrderStore(dir);reload();}
        catch(RuntimeException|LinkageError e){
            settings.afk.bind(null,profile,false);
            error=e instanceof OrderStore.InvalidData?e.getMessage():"SQLite недоступна • изменения не сохраняются";
        }
    }
    long generation(){return generation;}
    List<Order> orders(){return rows;}
    List<Order> openOrders(){return view==null?rows.stream().filter(Order::open).toList():view.open();}
    List<Order> archive(){return view==null?rows.stream().filter(o->!o.open()).toList():view.archive();}
    Order order(String id){return view==null?rows.stream().filter(o->o.id.equals(id)).findFirst().orElse(null):view.byId.get(id);}
    Map<String,String> products(){return (view==null?indexOrders():view).products;}
    List<Event> events(String id){return history.stream().filter(j->j.order.equals(id)).map(Journal::event).toList();}
    boolean windowFull(){return history.size()==OrderStore.EVENT_WINDOW;}
    Slots slotCounts(){return (view==null?indexOrders():view).slots;}
    int slots(){return slotCounts().occupied();}
    boolean watching(){return observing()&&openOrders().stream().anyMatch(o->o.state.equals("ACTIVE"));}
    Advice advice(Order o,long now){
        if(!observing()||refresh||o.needsReview||!o.state.equals("ACTIVE")||lastPage==null||
                lastPage!=market.bz.page||!lastPage.current(now,market.options(settings)))return null;
        return advice.get(o.id);
    }
    enum Competition { OUTBID, COMPETITIVE, UNKNOWN }
    Competition competition(Order o,long now){
        if(advice(o,now)==null)return Competition.UNKNOWN;
        return o.outbid?Competition.OUTBID:Competition.COMPETITIVE;
    }
    // The account is part of the profile key. A new connection or restore invalidates
    // even callbacks whose displayed profile name happens to be the same.
    record Context(long connection,String profile,long database,long generation){}
    private String account="",candidate="";
    private long connection;
    private boolean manual,explicitProfile,disputed,loading;
    private Context loaded;
    private Object network;
    Runnable onProfileChange=()->{};
    private long database(){return store==null?(queue==null?-1:0):store.generation();}
    Context context(){return new Context(connection,profile,database(),generation);}
    boolean current(Context c){
        return c!=null&&c.generation==generation&&c.connection==connection&&c.profile.equals(profile)
                &&c.database==database();
    }
    boolean ready(){return current(loaded)&&!loading&&error.isEmpty();}
    boolean loading(){return loading;}
    boolean uncertain(){return disputed||profile.endsWith(":unknown");}
    boolean observing(){return ready()&&!uncertain()&&!account.isEmpty()&&!reviewAfterPause&&(queue==null||!queue.paused);}
    void connect(String uuid){connect(uuid,null);}
    void connect(String uuid,Object channel){
        if(account.equals(uuid)&&network==channel)return;
        network=channel;account=uuid;
        newConnection(uuid+":unknown");
    }
    void disconnect(){
        if(account.isEmpty())return;
        network=null;account="";newConnection("local:offline");
    }
    private void newConnection(String scope){
        connection++;pending.clear();overflow=false;reviewAfterPause=false;
        manual=explicitProfile=disputed=false;candidate="";
        profile=scope;reload();
    }
    void tabConflict(){
        if(!manual&&!account.isEmpty())dispute("");
    }
    private void dispute(String scope){
        if(!disputed){advice.clear();alerts.visible.clear();onProfileChange.run();}
        disputed=true;candidate=scope;
    }
    void detect(String name,boolean explicit){
        if(name==null||name.isBlank()||account.isEmpty()||manual&&!explicit)return;
        name=name.strip().toLowerCase(Locale.ROOT);
        if(name.equals("unknown"))return;
        String scope=account+":"+name;
        if(explicit){
            manual=false;explicitProfile=true;
        }else if(!profile.equals(scope)&&!profile.endsWith(":unknown")){
            if(profile.equals(account+":"+new StringBuilder(name).reverse()))return;
            // A stale Tab can stay visible for several polls after a server switch.
            // For Tab-only detection require two consecutive readings of a new name.
            if(explicitProfile||!scope.equals(candidate)){
                dispute(scope);
                return;
            }
        }
        if(explicit||!scope.equals(profile)||ready())confirm(scope);
    }
    boolean manualProfile(String name){
        name=name.strip().toLowerCase(Locale.ROOT);
        if(account.isEmpty()||name.equals("unknown")||!name.matches("[a-z0-9_]{1,24}( [a-z0-9_]{1,24})?"))return false;
        if(queue!=null&&queue.paused)return false;
        manual=true;explicitProfile=false;reviewAfterPause=false;confirm(account+":"+name);
        return true;
    }
    private void confirm(String scope){
        // Resolve only observations from this disagreement. A later visit to a
        // different profile must never claim a pending trade by coincidence.
        for(Pending p:pending){
            if(p.target!=null||!manual&&!p.source.profile.equals(profile))continue;
            if(p.source.profile.endsWith(":unknown")||p.source.profile.equals(scope)
                    ||scope.equals(p.alternative)&&(manual||!explicitProfile))p.target=scope;
        }
        if(disputed){refresh=true;onProfileChange.run();}
        disputed=false;candidate="";
        if(!profile.equals(scope)||!ready()&&!loading){
            profile=scope;reload();
        }else replay();
    }
    private void resetView(){
        loaded=null;
        session.onReset=null;session.onTrade=null;session.reset();
        runId=UUID.randomUUID().toString();
        rows=new ArrayList<>();view=null;revision=new Object();history=List.of();unresolved.clear();advice.clear();lastPage=null;alerts.reset();
        settings.afk.install(null,profile,false,null);
        onProfileChange.run();
    }
    Context beginLoad(){
        generation++;loading=true;resetView();
        Context request=context();
        pending.removeIf(p->p.source.database()!=request.database());
        if(store!=null)error="";
        return request;
    }
    void reload(){
        Context request=beginLoad();
        if(queue!=null&&!profile.endsWith(":unknown")){
            queue.load(request,manual);return;
        }
        if(store==null||profile.endsWith(":unknown")){
            loading=false;return;
        }
        try{publish(request,store.loadProfile(request.profile()));}
        catch(RuntimeException failure){loadFailed(request);}
    }
    void loadFailed(Context request){
        if(!current(request)||!loading)return;
        resetView();loading=false;
        // The preceding open may have reported a more specific SQLite failure.
        if(error.isEmpty())error="Данные профиля недоступны • выбери профиль ещё раз";
    }
    // Called on the client thread. No callbacks or visible rows until the entire
    // snapshot has been decoded and the original request is still current.
    void publish(Context request,OrderRecords.Profile data){
        if(!current(request)||!loading)return;
        Session inventory=new Session();
        inventory.restoreStock(data.stock);
        inventory.restoreTotals(data.snapshot);
        if(data.run!=null){
            runId=data.run;
            data.transactions.forEach((id,trade)->{
                if(id.startsWith(data.run+"/"))inventory.restoreEntry(trade);
            });
        }
        for(Order o:data.orders){
            if(o.active())o.state="UNKNOWN";
        }
        if(!current(request))return;
        settings.afk.install(store,profile,!account.isEmpty(),data.plans);
        if(settings.afk.readError){loadFailed(request);return;}
        for(Order o:data.orders){
            if(!o.planId.isEmpty()&&settings.afk.saved.stream().noneMatch(p->p.id.equals(o.planId))){
                detach(o);
            }
        }
        rows.addAll(data.orders);history=List.copyOf(data.history);
        unresolved.addAll(data.unresolved);
        session.install(inventory);alerts.install(data);
        loaded=request;loading=false;
        listen(request);
        replay();
    }
    private void listen(Context request){
        session.onTrade=t->{
            if(!current(request)||!ready())return;
            write(List.of(row("transactions",runId+"/"+UUID.randomUUID(),t.time(),t),
                    row("stock","fifo",t.time(),session.stock()),
                    row("sessions",runId,t.time(),session.snapshot(t.time()))));
        };
        session.onReset=()->{
            if(!current(request)||!ready())return;
            long now=System.currentTimeMillis();
            List<OrderStore.Row> changes=new ArrayList<>();
            for(Order o:rows)if(o.reserved()&&o.open()){
                o.basisReset=true;o.cost=-1;advice.remove(o.id);
                changes.add(row("orders",o.id,o.updated,o));
            }
            var summary=session.snapshot(now);
            if(summary.start()>=0)changes.add(row("sessions",runId,now,summary.closed()));
            runId=UUID.randomUUID().toString();
            changes.add(row("stock","fifo",now,List.of()));
            write(changes);
        };
    }
    OrderStore.Row row(String type,String id,long time,Object object){
        return new OrderStore.Row(profile,type,id,time,JSON.toJson(object));
    }
    void put(String type,String id,long time,Object value){write(List.of(row(type,id,time,value)));}
    void write(List<OrderStore.Row> batch){
        if(!ready()||batch.stream().anyMatch(row->!profile.equals(row.profile())))return;
        if(batch.stream().anyMatch(row->row.type().equals("orders")))revision=new Object();
        if(this.batch!=null){this.batch.addAll(batch);return;}
        if(queue!=null){queue.change(w->w.updateAlerts(batch));return;}
        try{store.putAll(batch);}
        catch(RuntimeException e){error="Не удалось сохранить историю • проверь SQLite";}
    }
    boolean clearHistory(){
        if(!ready()||uncertain()||settings.afk.readError)return false;
        try{
            // Keep only totals required by ongoing portfolios, never their deleted order IDs.
            for(var plan:settings.afk.saved)for(var r:plan.rows)for(var o:rows){
                if(o.open()||!o.planId.equals(plan.id)||!o.product.equals(r.flip().id())||o.filled<=0)continue;
                if(o.buy)r.archivePurchase(o);
                else r.archivedSold+=o.filled;
                plan.revision++;
            }
            store.clearHistory(profile,JSON.toJson(settings.afk.saved));
            rows.removeIf(o->!o.open());revision=new Object();refresh=true;
            session.clearHistory();history=List.of();unresolved.clear();alerts.clear();runId=UUID.randomUUID().toString();
            refresh=true;
            return true;
        }catch(RuntimeException e){reload();error="Ошибка очистки • проверь резервную копию";return false;}
    }
    @Override public void close(){
        if(queue!=null){queue.close();return;}
        connection++;pending.clear();loading=false;loaded=null;
        session.onTrade=null;session.onReset=null;
        if(store!=null)store.close();
    }

    private void log(Order o,long now,String text){
        log(o,now,text,null);
    }
    private void log(Order o,long now,String text,OrderParser.Event input){
        var entry=new Journal(o.id,new Event(now,text,input==null?null:o.source,
                input==null?null:input.numbers(),input==null?null:input.moneyPrecision()));
        // Same order as SQLite (time DESC, newest insertion first for ties).
        int lo=0,hi=history.size();
        while(lo<hi){
            int mid=(lo+hi)>>>1;
            if(history.get(mid).event.time()>now)lo=mid+1;else hi=mid;
        }
        if(lo<OrderStore.EVENT_WINDOW){
            var recent=new ArrayList<Journal>(Math.min(OrderStore.EVENT_WINDOW+1,history.size()+1));
            recent.addAll(history);recent.add(lo,entry);
            if(recent.size()>OrderStore.EVENT_WINDOW)recent.removeLast();
            history=Collections.unmodifiableList(recent);
        }
        write(List.of(row("orders",o.id,o.updated,o),row("events",UUID.randomUUID().toString(),now,entry)));
    }
    private static String key(String text){
        return text.strip().replace('_',' ').toLowerCase(Locale.ROOT);
    }
    private void index(JsonObject products){
        if(catalog==market.itemNames && productsCount==products.size())return;
        catalog=market.itemNames;productsCount=products.size();
        var map=new HashMap<String,String>();
        for(String id:products.keySet()){
            for(String name:List.of(id,Bazaar.displayName(id),catalog.getOrDefault(id,""))){
                if(!name.isBlank())map.merge(key(name),id,(a,b)->a.equals(b)?a:"");
            }
        }
        names=map;
    }
    private String product(String name){
        var page=market.bz.page;
        var raw=page==null?null:Bazaar.products(page.raw());
        if(raw!=null)index(raw);
        return names.getOrDefault(key(name),"");
    }
    private static boolean same(Order o,OrderParser.Event e){
        return o.open()&&o.buy==e.buy()&&o.item.equalsIgnoreCase(e.item())
                && (e.price()<=0 || o.price<=0 || Math.abs(e.price()-o.price)<.001);
    }
    private Order create(OrderParser.Event e,long now){
        Order o=new Order();
        o.item=e.item();o.quantity=e.quantity();o.price=e.price();o.buy=e.buy();o.product=product(o.item);
        if(e.kind()==SETUP){o.started=now;o.continuous=true;o.setupObserved=true;}
        else o.claimed=-1; // scan applies the first cumulative reading below.
        if(!o.buy)o.cost=session.unitCost(o.item,o.quantity);
        rows.addFirst(o);return o;
    }

    // Only parsed order observations and recognised trade lines are held, in memory
    // for this connection. Never persist chat or a shared account:unknown FIFO.
    private final class Pending {
        Context source=context();
        final String alternative=candidate;
        final long time;
        final OrderParser.Event event;
        final String trade;
        final Session.Tax tax;
        final List<OrderParser.Event> menu;
        String target=uncertain()?null:profile;
        Pending(long time,OrderParser.Event event,String trade,Session.Tax tax,List<OrderParser.Event> menu){
            this.time=time;this.event=event;this.trade=trade;this.tax=tax;this.menu=menu;
        }
    }
    private final Deque<Pending> pending=new ArrayDeque<>();
    private boolean overflow;
    int pendingCount(){return pending.size();}
    String profileWarning(){
        if(queue!=null&&queue.paused)return "Операция с базой • новые сделки потребуют сверки";
        if(reviewAfterPause)return "Есть отложенные сделки • подтверди профиль";
        if(overflow)return "Не все операции сохранены • сверь профиль и ордера";
        if(profile.endsWith(":unknown"))return "Профиль не определён • Настройки → Управление данными";
        if(disputed)return "Профиль расходится с Tab • подтверди профиль в Управлении данными";
        if(loading)return "Загружаю данные профиля…";
        return "";
    }
    private void hold(long now,OrderParser.Event event,String trade,Session.Tax tax,List<OrderParser.Event> menu){
        if(account.isEmpty()||store==null&&queue==null)return;
        if(menu!=null&&!pending.isEmpty()&&current(pending.getLast().source)
                &&pending.getLast().alternative.equals(candidate)
                &&menu.equals(pending.getLast().menu))return;
        if(pending.size()>=256){overflow=true;return;}
        pending.addLast(new Pending(now,event,trade,tax,menu));
    }
    private void replay(){
        if(!observing())return;
        Context active=context();
        for(var it=pending.iterator();it.hasNext()&&observing()&&current(active);){
            Pending p=it.next();
            if(p.source.connection()!=connection||p.source.database()!=active.database()){it.remove();continue;}
            if(!profile.equals(p.target))continue;
            if(queue!=null&&queue.depth()>=LedgerQueue.LIMIT)break;
            it.remove();
            if(p.menu!=null)scan(p.menu,p.time);
            else apply(p.event,p.trade,p.tax,p.time);
        }
    }
    void receive(String text,long now,double tax){
        receive(text,now,Session.Tax.given(tax));
    }
    void receive(String text,long now,Session.Tax tax){
        String detected=OrderParser.profile(text);
        if(!detected.isEmpty()){detect(detected,true);return;}
        var event=OrderParser.message(text);
        String trade=Session.tradeLine(text,event);
        if(event==null&&trade==null)return;
        if(canSubmit()||observing())apply(event,trade,tax,now);
        else hold(now,event,trade,tax,null);
    }
    private void apply(OrderParser.Event event,String text,Session.Tax tax,long now){
        if(queue!=null){
            if(!queue.change(w->w.apply(event,text,tax,now)))hold(now,event,text,tax,null);
            return;
        }
        if(event!=null){process(event,now);return;}
        if(text!=null&&observing()){
            session.setBazaarTax(tax);
            session.accept(text,now);
        }
    }
    void conflict(long now){
        if(!observing())return;
        if(queue!=null){queue.change(w->w.conflict(now));return;}
        alerts.send(Alerts.Kind.SYNC,null,"Данные расходятся • проверь Manage Orders",now);
    }
    private void conflict(Order o,long now){
        if(!o.needsReview){
            o.needsReview=true;
            o.outbid=false;
            advice.remove(o.id);
            put("orders",o.id,o.updated,o);
        }
        alerts.send(Alerts.Kind.SYNC,o,"Прогресс расходится • проверь "+o.item,now);
    }
    void message(String text,long now){
        receive(text,now,market.tax(settings));
    }
    private static boolean compatible(Order o,OrderParser.Event e){
        return o.buy==e.buy()&&o.item.equalsIgnoreCase(e.item())&&o.quantity==e.quantity()
                &&(e.price()<=0||o.price<=0||Math.abs(o.price-e.price())<.001);
    }
    private void saveReview(long now){
        put("reconciliation","observations",now,unresolved);
    }
    private void remember(OrderParser.Event e,long now){remember(e,now,null);}
    private void remember(OrderParser.Event e,long now,java.util.function.Supplier<Session.Trade> transfer){
        var key=e.withoutFormatting();
        if(unresolved.stream().anyMatch(u->u.event.withoutFormatting().equals(key)))return;
        boolean before=e.kind()==CLAIM&&rows.stream().noneMatch(o->o.buy==e.buy()&&o.item.equalsIgnoreCase(e.item()));
        String target=null;
        if(e.kind()==CANCEL){
            var possible=rows.stream().filter(o->o.open()&&o.buy==e.buy()&&(e.buy()
                    ?o.price>0&&(o.quantity-Math.max(0,o.filled))*o.price+.001>=e.coins()
                    :same(o,e)&&o.quantity-Math.max(0,o.filled)>=e.quantity())).toList();
            if(possible.size()==1)target=possible.getFirst().id;
        }
        unresolved.add(new Unresolved(e,now,before,target,transfer==null?null:transfer.get()));
        saveReview(now);
        alerts.send(Alerts.Kind.SYNC,null,"Проверь Manage Orders",now);
    }
    private void reconcile(long now){
        // The money was booked when the unlinked receipt arrived. Matching a later
        // observation can change the order, never book that transfer a second time.
        for(var u:List.copyOf(unresolved)){
            var e=u.event;
            if(e.kind()==CLAIM){
                var candidates=rows.stream().filter(o->same(o,e)&&
                        (o.claims.covers(e.quantity())||u.beforeOrder&&o.quantity-o.knownClaims()>=e.quantity())).toList();
                if(candidates.size()!=1)continue;
                var o=candidates.getFirst();
                boolean covered=o.claims.covers(e.quantity());
                if(!o.claims.accept(ClaimLedger.Receipt.of(e,u.time)))continue;
                o.acknowledge(covered?0:e.quantity());
                if(u.transfer!=null)proceeds(o,u.transfer);
                else if(!o.buy){o.netReceived+=e.coins();o.unpriced=true;} // Legacy receipt without basis.
                confirmed(o,now,"Получение","Выдача сверена ×"+number(e.quantity()),e);
                if(o.state.equals("CLAIMED"))alerts.send(Alerts.Kind.SLOT,o,o.item,now);
            }else if(e.kind()==CANCEL&&u.cancelTarget!=null){
                var candidates=rows.stream().filter(o->o.id.equals(u.cancelTarget)&&o.open()&&o.filled>=0
                        &&o.buy==e.buy()&&(e.buy()?Math.abs(o.price*(o.quantity-o.filled)-e.coins())<.001
                        :same(o,e)&&o.quantity-o.filled==e.quantity())).toList();
                if(candidates.size()!=1)continue;
                var o=candidates.getFirst();
                if(o.buy)session.cancelBuy();
                cancel(o,now);
                confirmed(o,now,"Чат","Отмена сверена",e);
                alerts.send(Alerts.Kind.SLOT,o,o.item,now);
            }else continue;
            unresolved.remove(u);saveReview(now);
        }
    }
    private void setup(OrderParser.Event e,long now){
        var matches=rows.stream().filter(o->o.open()&&compatible(o,e)).toList();
        if(matches.size()>1){remember(e,now);return;}
        if(!matches.isEmpty()){
            var o=matches.getFirst();
            if(o.setupObserved||o.started>0&&o.price>0){remember(e,now);return;}
            // A menu row (or an earlier FILLED) already owns this slot. Delivery
            // time of the setup message is not evidence of its actual start time.
            o.setupObserved=true;
            if(o.price<=0)o.price=e.price();
            if(o.filled<0)o.filled=0;
            confirmed(o,now,"Чат","Размещение подтверждено",e);
            return;
        }
        Order o=create(e,now);o.filled=0;
        session.setup(e);
        confirmed(o,now,"Чат","Заявка размещена",e);
    }
    private void cancel(Order o,long now){
        o.state="CANCELLED";
        if(!o.reserved())return;
        if(o.basisReset||!session.release(o.item,o.id)){
            o.needsReview=true;
            alerts.send(Alerts.Kind.SYNC,o,"Сверь остаток после отмены • "+o.item,now);
        }else put("stock","fifo",now,session.stock());
    }
    private void post(Order o,ClaimLedger.Receipt receipt){
        var trade=session.transfer(o.buy,o.item,receipt,o.id,o.reserved()?o.id:null,false);
        proceeds(o,trade);
    }
    private static void proceeds(Order o,Session.Trade trade){
        if(o.buy)return;
        o.netReceived+=trade.amount();
        o.estimate|=trade.estimated();
        o.unpriced|=trade.unknownQuantity()>0;
        if(trade.profit()!=null){
            o.realized+=trade.profit();o.consumedCost+=trade.basis();
        }
    }
    private void claim(OrderParser.Event e,long now){
        var receipt=ClaimLedger.Receipt.of(e,now);
        if(!receipt.valid()){conflict(now);return;}
        var possible=rows.stream().filter(o->same(o,e)&&
                (o.claims.covers(e.quantity())||e.quantity()<=o.quantity-o.knownClaims())).toList();
        if(possible.size()!=1){
            // An unambiguous transfer may have no unique order. Never attach it
            // to the first local id just because the amounts happen to fit.
            boolean posted=rows.stream().anyMatch(o->o.buy==e.buy()&&o.item.equalsIgnoreCase(e.item())
                    &&(e.price()<0||o.price<0||Math.abs(e.price()-o.price)<.001)
                    &&o.claims.sizes.contains(e.quantity()));
            if(posted){conflict(now);return;}
            boolean reserved=rows.stream().anyMatch(v->v.open()&&v.reserved()&&v.item.equalsIgnoreCase(e.item()));
            remember(e,now,()->session.transfer(e.buy(),e.item(),receipt,null,reserved?"unresolved":null,possible.size()>1));
            return;
        }
        var o=possible.getFirst();
        boolean covered=o.claims.covers(e.quantity());
        if(!o.claims.accept(receipt)){
            o.needsReview=true;
            put("orders",o.id,o.updated,o);
            alerts.send(Alerts.Kind.SYNC,o,"Сверь суммарную выдачу • "+o.item,now);
            return;
        }
        if(o.price<=0&&e.price()>0)o.price=e.price();
        o.acknowledge(covered?0:e.quantity());
        o.needsReview=!o.claims.pending.isEmpty()||covered&&now-o.claims.creditSince>5000;
        post(o,receipt);
        confirmed(o,now,"Получение",o.buy?"Получено ×"+number(e.quantity()):
                "Чистыми "+money(receipt.amount())+(o.unpriced?" · без цены покупки":" · итог "+(o.estimate?"≈ ":"")+delta(o.realized)),e);
        if(o.state.equals("CLAIMED"))alerts.send(Alerts.Kind.SLOT,o,o.item,now);
    }
    private void process(OrderParser.Event e,long now){
        if(e.moneyPrecision()==OrderParser.Precision.CONFLICT){
            conflict(now);
            return;
        }
        if(e.kind()==CLAIM){
            if(unresolved.stream().noneMatch(u->u.event.withoutFormatting().equals(e.withoutFormatting())))claim(e,now);
            reconcile(now);return;
        }
        if(e.kind()==SETUP){setup(e,now);reconcile(now);return;}
        var possible=new ArrayList<Order>();
        for(Order o:rows){
            if(!o.open()||o.buy!=e.buy())continue;
            if(e.kind()==CANCEL && e.buy()){
                // Refund may have no product name. Only an exact match to an outstanding amount is usable.
                if(!o.state.equals("FILLED") && o.filled>=0 && o.price>0 &&
                        Math.abs(o.price*(o.quantity-o.filled)-e.coins())<.001)possible.add(o);
                continue;
            }
            if(!same(o,e))continue;
            if(e.kind()==CANCEL && o.filled>=0 && e.quantity()==o.quantity-o.filled ||
                    (e.kind()==FILLED||e.kind()==FLIP) && e.quantity()==o.quantity)possible.add(o);
        }
        if(possible.size()!=1){
            if(possible.isEmpty()&&e.kind()==FILLED){
                if(rows.stream().anyMatch(o->!o.open()&&compatible(o,e))){remember(e,now);return;}
                possible.add(create(e,now));
            }else{
                remember(e,now);
                return;
            }
        }
        Order o=possible.getFirst();
        if(o.price<=0&&e.price()>0)o.price=e.price();
        switch(e.kind()){
            case FILLED -> {
                if(o.state.equals("FILLED"))return;
                if(o.completed==0)o.exact=o.continuous&&o.started>0&&now>o.started;
                o.filled=o.quantity;confirmed(o,now,"Чат","Заявка заполнена",e);
            }
            case FLIP -> {
                if(o.claimed>0||o.claimedMinimum>0){
                    alerts.send(Alerts.Kind.SYNC,o,"Частичный Flip • проверь "+o.item,now);
                    return;
                }
                o.state="FLIPPED";o.filled=o.quantity;o.claimed=0;
                confirmed(o,now,"Чат","Перевод в Sell Offer",e);
                var offer=new OrderParser.Event(SETUP,false,o.item,o.quantity,0,0,-1,-1,-1);
                var sale=create(offer,now);sale.cost=o.price;sale.filled=0;
                sale.flipFrom=o.id;sale.setupObserved=false;
                session.reserve(o.item,o.quantity,o.price,sale.id,now);
                sale.planId=o.planId;sale.portfolio=o.portfolio;sale.product=o.product;
                confirmed(sale,now,"Flip Order","Продажа • сверь цену",offer);
            }
            case CANCEL -> {
                if(o.buy)session.cancelBuy();
                cancel(o,now);confirmed(o,now,"Чат","Остаток отменён",e);
                alerts.send(Alerts.Kind.SLOT,o,o.item,now);
            }
            default -> {}
        }
    }

    // Only visible matching slots are reconciled. Paging or closing the GUI never cancels an order.
    void scan(List<OrderParser.Event> observations,long now){
        if(observations.isEmpty())return;
        if(canSubmit()){
            var copy=List.copyOf(observations);
            if(!queue.change(w->w.scan(copy,now)))hold(now,null,null,null,copy);
            return;
        }
        if(!observing()){hold(now,null,null,null,List.copyOf(observations));return;}
        // Only a unique match can inherit changed progress. Two identical
        // observations prove multiplicity but not the identities of the rows.
        var ordered=new ArrayList<>(observations);
        ordered.sort(Comparator.comparing(e->rows.stream().noneMatch(o->same(o,e)&&
                o.quantity==e.quantity()&&o.filled==e.filled()&&(e.claimed()<0||o.claimed==e.claimed()))));
        Set<Order> used=new HashSet<>();
        Set<Integer> slots=new HashSet<>();
        for(var e:ordered){
            if(e.kind()!=SNAPSHOT||e.quantity()<=0)continue;
            if(e.slot()>=0&&!slots.add(e.slot()))continue;
            var candidates=rows.stream().filter(o->!used.contains(o)&&same(o,e)&&o.quantity==e.quantity()).toList();
            Order o;
            if(candidates.isEmpty()){
                if(rows.stream().anyMatch(r->!r.open()&&compatible(r,e))){remember(e,now);continue;}
                o=create(e,now);
            }else{
                var matched=candidates.stream().filter(v->v.filled==e.filled()
                        &&(e.claimed()<0||v.claimed==e.claimed())).toList();
                if(candidates.size()==1)o=candidates.getFirst();
                else if(matched.size()==1)o=matched.getFirst();
                else{
                    var eligible=candidates.stream().filter(v->(e.claimed()<0||v.knownClaims()<=e.claimed())
                            &&(e.filled()<0||v.filled<=e.filled())).toList();
                    if(eligible.size()==1)o=eligible.getFirst();
                    else{
                        long identical=observations.stream().filter(v->v.buy()==e.buy()&&v.quantity()==e.quantity()
                                &&v.item().equals(e.item())&&v.price()==e.price()&&v.filled()==e.filled()
                                &&v.claimed()==e.claimed()).map(OrderParser.Event::slot).distinct().count();
                        if(matched.size()==candidates.size()&&identical>=matched.size())o=matched.getFirst();
                        else{remember(e,now);continue;}
                    }
                }
            }
            used.add(o);
            int count=e.filled();
            boolean incomplete=e.fillPrecision()!=OrderParser.Precision.EXACT;
            if(e.claimed()>=0 && e.claimed()<o.knownClaims() ||
                    !incomplete && (count>o.quantity || count<Math.max(o.filled,o.knownClaims()))){
                conflict(o,now);
                continue;
            }
            if(incomplete){
                int lower=Math.max(o.knownClaims(),e.minimum());
                if(e.claimable()>=0){
                    if(o.knownClaims()>o.quantity-e.claimable()){conflict(o,now);continue;}
                    lower=Math.max(lower,o.knownClaims()+e.claimable());
                }
                // A single zero (claimed OR available) proves no positive minimum.
                count=Math.max(o.filled,lower>0?lower:-1);
                if(!e.allowsMinimum(count)){conflict(o,now);continue;}
            }
            boolean review=incomplete && count<o.quantity||!o.claims.pending.isEmpty();
            boolean unchanged=o.updated!=0 && o.source.equals("Manage Orders")&&
                    (!o.needsReview||review) &&
                    o.filled==count && (e.claimed()<0||e.claimed()<=o.claimed) &&
                    o.price==e.price() && !o.state.equals("UNKNOWN");
            if(unchanged){
                if(o.needsReview!=review || !Objects.equals(o.reading,e.numbers()) || now-o.updated>=30000){
                    o.updated=now;o.reading=e.numbers();o.needsReview=review;
                    if(review){o.outbid=false;advice.remove(o.id);}
                    refresh=true;
                    put("orders",o.id,now,o);
                }
                continue;
            }
            o.price=e.price();
            if(e.claimed()>=o.claimedMinimum)o.observeClaims(e.claimed(),now);
            else if(!incomplete && count==0)o.claimed=0;
            var extra=o.claims.resolve();
            if(extra!=null){
                post(o,extra);
                o.acknowledge(0);
                review=incomplete&&count<o.quantity||!o.claims.pending.isEmpty();
            }
            int before=o.filled;
            o.filled=count;o.needsReview=review;
            String progress=review?(e.approximate()>=0?"Сверка • объём округлён":"Сверка • неполные данные")
                    :"Заполнено "+number(count)+" из "+number(o.quantity);
            confirmed(o,now,"Manage Orders",progress,e);
            if(extra!=null&&o.state.equals("CLAIMED"))alerts.send(Alerts.Kind.SLOT,o,o.item,now);
            if(!review&&count>Math.max(0,before)&&count<o.quantity)
                alerts.send(Alerts.Kind.PARTIAL,o,o.item+" • "+number(count)+" / "+number(o.quantity),now);
        }
        reconcile(now);
    }

    private void confirmed(Order o,long now,String source,String text,OrderParser.Event input){
        o.updated=now;o.source=source;o.reading=input.numbers();
        if((o.filled==o.quantity||!o.open())&&o.claims.pending.isEmpty()
                &&!(o.reserved()&&o.state.equals("CANCELLED")))o.needsReview=false;
        if(o.needsReview)o.outbid=false;
        boolean full=o.filled==o.quantity && o.completed==0&&!o.state.equals("CANCELLED");
        if(full)o.completed=now;
        if(o.open())o.state=o.filled==o.quantity?"FILLED":"ACTIVE";
        if(!o.active()||full){o.outbid=false;o.continuous=false;}
        if(o.product.isEmpty())o.product=product(o.item);
        if(o.planId.isEmpty()&&o.historicalPlanId.isEmpty()&&o.active()){
            if(o.buy)autoLink(o);
            else if(o.continuous)linkSale(o);
        }
        if(!o.planId.isEmpty()){
            sync(o,now);
            if(!o.buy&&full)checkSold(o,now);
        }
        log(o,now,text,input);
        advice.remove(o.id);refresh=true;
        if(full)alerts.send(Alerts.Kind.FILLED,o,o.item+" × "+number(o.quantity),now);
    }

    private AfkBook.Position position(Order o,AfkBook.Plan plan){
        if(!o.buy || plan.status==AfkBook.Status.DONE || o.price<=0)return null;
        for(var r:plan.rows){
            var f=r.flip();
            if(!o.product.isBlank()?!o.product.equals(f.id()):!key(o.item).equals(key(f.name())))continue;
            long assigned=rows.stream().filter(v->v!=o && v.buy&&v.planId.equals(plan.id)&&v.product.equals(f.id()))
                    .mapToLong(v->v.state.equals("CANCELLED")?Math.max(0,v.filled):v.quantity).sum();
            if(r.archivedBought+assigned+o.quantity<=f.quantity())return r;
        }
        return null;
    }
    private void attach(Order o,AfkBook.Plan p,AfkBook.Position slot){
        o.planId=p.id;o.portfolio=p.options.name;o.product=slot.flip().id();
        if(p.status==AfkBook.Status.PLANNED){
            p.status=AfkBook.Status.BUYING;
            if(o.started>0)p.started=o.started;
        }
    }
    private void autoLink(Order o){
        if(o.price<=0||!o.historicalPlanId.isEmpty())return;
        AfkBook.Plan candidate=null;
        AfkBook.Position slot=null;
        for(var p:settings.afk.saved){
            if(p.status==AfkBook.Status.SELLING || p.started>o.updated ||
                    o.updated-p.started>7*86400000L)continue;
            var r=position(o,p);
            if(r==null || Math.abs(r.flip().buy()-o.price)>Math.max(.10001,r.flip().buy()*.001))continue;
            if(candidate!=null)return;
            candidate=p;slot=r;
        }
        if(candidate!=null)attach(o,candidate,slot);
    }
    boolean link(Order o,AfkBook.Plan plan){
        if(!observing()||!o.open()||!rows.contains(o)||!o.planId.isEmpty()||!settings.afk.saved.contains(plan))return false;
        if(queue!=null){
            if(queue.depth()>0||position(o,plan)==null)return false;
            String orderId=o.id,planId=plan.id;
            return queue.change(w->{
                var order=w.rows.stream().filter(v->v.id.equals(orderId)).findFirst().orElseThrow();
                var target=w.settings.afk.saved.stream().filter(p->p.id.equals(planId)).findFirst().orElseThrow();
                if(!w.link(order,target))throw new IllegalStateException("Invalid portfolio link");
            });
        }
        var slot=position(o,plan);
        if(slot==null)return false;
        attach(o,plan,slot);
        long now=System.currentTimeMillis();
        sync(o,now);log(o,now,"Портфель • "+o.portfolio);
        return true;
    }
    private long sold(AfkBook.Plan plan,AfkBook.Position r,boolean reserved){
        return r.archivedSold+rows.stream().filter(v->!v.buy&&v.planId.equals(plan.id)&&v.product.equals(r.flip().id()))
                .mapToLong(v->reserved&&v.open()?v.quantity:Math.max(0,v.filled)).sum();
    }
    // Require a unique portfolio with enough claimed, unreserved stock. An unrelated
    // sale or two possible portfolios must not silently complete a plan.
    private void linkSale(Order sale){
        if(sale.cost<=0)return;
        AfkBook.Plan candidate=null;
        String product="";
        for(var p:settings.afk.saved)if(p.status==AfkBook.Status.BUYING||p.status==AfkBook.Status.SELLING){
            for(var r:p.rows){
                var f=r.flip();
                if(!sale.product.isEmpty()?!sale.product.equals(f.id()):!key(sale.item).equals(key(f.name())))continue;
                if(Math.abs(sale.cost-r.paid)>.001)continue;
                if(availableForSale(p,r)<sale.quantity)continue;
                if(candidate!=null)return;
                candidate=p;product=f.id();
            }
        }
        if(candidate!=null){sale.planId=candidate.id;sale.portfolio=candidate.options.name;sale.product=product;}
    }
    long availableForSale(AfkBook.Plan p,AfkBook.Position r){
        // A Flip goes straight into its own Sell Offer. Count both legs so that
        // this offer cannot consume ordinary claims from a different purchase.
        long supplied=r.confirmedClaims()+r.archivedFlipped+rows.stream().filter(v->v.buy
                &&v.planId.equals(p.id)&&v.product.equals(r.flip().id()))
                .mapToLong(v->v.state.equals("FLIPPED")?v.filled:v.knownClaims()).sum();
        return Math.max(0,supplied-sold(p,r,true));
    }
    private void checkSold(Order sale,long now){
        for(var p:settings.afk.saved)if(p.id.equals(sale.planId)&&p.status!=AfkBook.Status.DONE&&
                p.rows.stream().allMatch(r->r.filled==r.flip().quantity()&&sold(p,r,false)==r.filled))
            alerts.send(Alerts.Kind.SOLD,sale,p.options.name+" • проверь получение монет",now);
    }
    private void sync(Order o,long now){
        for(var plan:settings.afk.saved)if(plan.id.equals(o.planId)){
            plan.revision++;
            for(var r:plan.rows)if(r.flip().id().equals(o.product)){
                long total=r.archivedBought,booked=total;double paid=r.archivedCost;boolean uncertain=false;
                for(var v:rows)if(v.buy&&v.planId.equals(plan.id)&&v.product.equals(o.product)){
                    booked+=v.state.equals("CANCELLED")?Math.max(0,v.filled):v.quantity;
                    if(v.needsReview||v.filled<0||v.price<=0){uncertain=true;continue;}
                    total+=v.filled;paid+=v.filled*v.price;
                }
                r.booked=(int)Math.min(booked,r.flip().quantity());
                if(!uncertain && total<=r.flip().quantity()){
                    boolean changed=total!=r.filled;
                    r.filled=(int)total;
                    if(total>0)r.paid=paid/total;
                    if(changed && plan.rows.stream().allMatch(s->s.filled==s.flip().quantity()))
                        alerts.send(Alerts.Kind.READY,o,plan.options.name+" • куплены все позиции",now);
                }
            }
            savePlans();
            return;
        }
    }

    void monitor(long now){
        if(!observing())return;
        var expected=market.options(settings);
        if(queue!=null){
            if(queue.depth()>0)return;
            if(!refresh&&lastPage!=null&&lastPage==market.bz.page&&lastPage.current(now,expected)
                    &&catalog==market.itemNames)return;
            queue.change(w->w.monitor(Math.max(now,System.currentTimeMillis()),expected));
            return;
        }
        monitor(now,expected);
    }
    private void monitor(long now,Market.Options expected){
        var page=market.bz.page;
        if(page==null||!page.current(now,expected)){
            advice.clear();for(var o:rows)o.outbid=false;lastPage=null;return;
        }
        var raw=page.raw();
        if(!refresh&&catalog==market.itemNames&&page==lastPage)return;
        var products=Bazaar.products(raw);
        if(products==null)return;
        index(products);
        refresh=false;advice.clear();
        lastPage=page;
        List<Bazaar.Flip> alternatives=page.flips();
        for(var o:rows){
            if(!o.state.equals("ACTIVE")||o.needsReview)continue;
            if(o.product.isEmpty()){
                o.product=product(o.item);
                if(o.product.isEmpty())continue;
                if(o.planId.isEmpty()&&o.buy){
                    autoLink(o);
                    if(!o.planId.isEmpty())sync(o,now);
                }
                put("orders",o.id,o.updated,o);
            }
            Advice a=OrderAdvisor.evaluate(o,raw,expected.tax(),rows,alternatives,now);
            if(a==null||page.updated()<o.lastQuote||!Double.isFinite(a.suggested())||
                    a.minutes()<=0||a.faster()<=0){o.outbid=false;continue;}
            advice.put(o.id,a);
            boolean was=o.signals.containsKey(Alerts.Kind.OUTBID);
            o.outbid=o.price>0&&a.best()>0&&(o.buy?a.best()>o.price:a.best()<o.price);
            if(page.updated()==o.lastQuote)continue; // Repricing the cache is not a new observation.
            o.lastQuote=page.updated();
            alerts.market(o,a,now);
            if(was!=o.outbid)log(o,now,o.outbid?"Перебит • "+number(a.best()):"Цена снова лучшая");
            else put("orders",o.id,o.updated,o);
        }
    }
    private Market.Page lastPage;
}
