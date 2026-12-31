package investtracker;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import static investtracker.AfkPlanner.*;

/** Local plans for one installation. Nothing here submits an order or books a profit. */
final class AfkBook {
    static final long LIMIT=15_000_000_000L;
    static final int WEEK=7*24*60;
    private static final Gson JSON=new Gson();
    private Path file;
    private OrderStore store;
    private String profile;
    final List<Plan> saved=new ArrayList<>();
    Plan current;
    Config config=new Config();
    long purse=-1;
    boolean readError,importPending;
    OrderTracker tracker;
    // A new profile load (including restore to the same profile) invalidates all editors.
    private Object scope=new Object();
    private Plan submitted;
    record Origin(Object scope,String id,long revision,boolean rebuild){}
    boolean sameProfile(Origin base){return scope==base.scope();}
    Origin origin(Plan p,boolean rebuild){
        if(p!=null&&p.origin!=null)return p.origin;
        if(p!=null&&!saved.contains(p))return new Origin(null,p.id,p.revision,rebuild);
        return new Origin(scope,p==null?null:p.id,p==null?-1:p.revision,rebuild);
    }
    Plan find(String id){return saved.stream().filter(p->p.id.equals(id)).findFirst().orElse(null);}
    boolean matches(Origin base){
        if(base.scope()!=scope||readError)return false;
        Plan p=find(base.id());
        return base.revision()<0?p==null:p!=null&&p.revision==base.revision()&&(!base.rebuild()||canRebuild(p));
    }
    boolean canRebuild(Plan plan){
        return plan.status==Status.PLANNED&&plan.rows.stream().noneMatch(r->r.displayFill()>0||r.archivedBought>0)
                &&(tracker==null||tracker.linked(plan.id)==null);
    }
    Plan edit(Plan plan){
        Plan draft=plan.copy();
        draft.origin=origin(plan,false);
        return draft;
    }
    void copyFrom(AfkBook source,boolean opening){
        file=source.file;
        store=source.store;profile=source.profile;readError=source.readError;importPending=source.importPending;
        String selected=current==null?null:current.id;
        boolean wasSaved=saved.contains(current);
        saved.clear();
        for(Plan p:source.saved)saved.add(p.copy());
        if(opening)scope=new Object();
        if(opening)select(saved.isEmpty()?null:saved.getFirst());
        else if(selected!=null){
            Plan replacement=saved.stream().filter(p->p.id.equals(selected)).findFirst().orElse(null);
            if(wasSaved||current==submitted)current=replacement;
        }
        submitted=null;
    }
    int view;

    enum Status {
        PLANNED("Запланирован"), BUYING("Закупка"), SELLING("Продажа"), DONE("Завершён");
        final String label;
        Status(String label){this.label=label;}
    }

    static final class Config {
        String name="Ночной";
        Strategy strategy=Strategy.BALANCED;
        int minutes=480, slots=5, reserve=10, minRoi=1, maxRisk=45;
        long limit=50_000_000;
        boolean wallet=true;

        Config copy(){
            Config c=new Config();
            c.name=name;c.strategy=strategy;c.minutes=minutes;c.slots=slots;c.reserve=reserve;
            c.minRoi=minRoi;c.maxRisk=maxRisk;c.limit=limit;c.wallet=wallet;
            return c;
        }
        boolean valid(){
            return name!=null && !name.isBlank() && name.length()<=32 && strategy!=null
                    && minutes>=1 && minutes<=WEEK && slots>=1 && slots<=28
                    && reserve>=0 && reserve<=99 && minRoi>=0 && minRoi<=100
                    && maxRisk>=0 && maxRisk<=100 && limit>=1 && limit<=LIMIT;
        }
    }

    static final class Position {
        final Pick pick;
        boolean locked;
        long quoteAt; // Older portfolios have only Plan.stamp.
        int filled=-1; // Unchecked differs from an explicitly empty order.
        Integer manualFilled;
        double manualPaid;
        long manualAt;
        int displayFill(){return filled>=0||manualFilled==null?filled:manualFilled;}
        double displayPaid(){return filled>=0||manualFilled==null?paid:manualPaid;}
        void manual(int quantity,double price,long now){
            manualFilled=quantity;manualPaid=price;manualAt=now;
        }
        int booked=-1,archivedBought,archivedSold,archivedFlipped;
        // A missing v1 claim count is unknown. New evidence still raises the lower bound.
        Integer archivedClaimed;
        int archivedClaimedMinimum;
        int confirmedClaims(){return archivedClaimed==null?archivedClaimedMinimum:archivedClaimed;}
        void archivePurchase(OrderTracker.Order order){
            int received=order.state.equals("FLIPPED")?0:order.knownClaims();
            if(order.state.equals("FLIPPED"))archivedFlipped+=order.filled;
            if(archivedBought==0)archivedClaimed=0;
            if(archivedClaimed!=null && order.claimed>=0)archivedClaimed+=received;
            else{
                archivedClaimedMinimum=confirmedClaims()+received;
                archivedClaimed=null;
            }
            archivedBought+=order.filled;
            archivedCost+=order.filled*order.price;
        }
        double archivedCost;
        double paid;
        Position(Pick pick){
            this.pick=pick;
            paid=pick.flip().buy();
        }
        Bazaar.Flip flip(){return pick.flip();}
        double cost(){return flip().buy()*flip().quantity();}
        boolean valid(){
            var f=flip();
            return quoteAt>=0 && f!=null && f.id()!=null && f.name()!=null && f.quantity()>0 && f.quantity()<=71680
                    && f.buy()>0 && f.sell()>0 && Double.isFinite(cost()) && Double.isFinite(f.profit())
                    && !f.id().isBlank()&&!f.name().isBlank()&&f.liquidity()!=null
                    && f.risk()>=0&&f.risk()<=100&&f.buysWeek()>=0&&f.sellsWeek()>=0
                    && f.minMinutes()>=0&&f.maxMinutes()>=f.minMinutes()&&pick.score()>=0&&pick.score()<=100
                    && booked>=-1&&booked<=f.quantity()&&archivedBought>=0&&archivedBought<=f.quantity()
                    && archivedSold>=0&&archivedSold<=f.quantity()&&archivedCost>=0&&Double.isFinite(archivedCost)
                    && archivedClaimedMinimum>=0&&archivedClaimedMinimum<=confirmedClaims()
                    && archivedFlipped>=0&&confirmedClaims()<=archivedBought-archivedFlipped
                    && (manualFilled==null||manualFilled>=-1&&manualFilled<=f.quantity()&&manualAt>0
                        &&manualPaid>0&&manualPaid<=500_000_000)
                    && filled>=-1 && filled<=f.quantity() && paid>0 && paid<=500_000_000;
        }
    }

    static final class Plan {
        String id=UUID.randomUUID().toString();
        Config options;
        long started, stamp, funds;
        String taxSource;
        transient long calculatedFrom;
        long revision;
        transient Origin origin;
        double tax;
        Status status=Status.PLANNED;
        List<Position> rows=new ArrayList<>();

        Plan(Config c,long start,long stamp,long funds,double tax,List<Pick> picks){
            options=c.copy();started=start;this.stamp=stamp;this.funds=funds;this.tax=tax;
            for(Pick pick:picks){
                var row=new Position(pick);
                row.quoteAt=stamp;rows.add(row);
            }
        }
        long quoted(Position row){return row.quoteAt==0?stamp:row.quoteAt;}
        boolean stale(Position row,long now,Session.Tax current){
            return !Market.fresh(quoted(row),now)||tax!=current.rate()||!Objects.equals(taxSource,current.source());
        }
        boolean stale(long now,Session.Tax current){
            return !Market.fresh(stamp,now)||rows.stream().anyMatch(r->stale(r,now,current));
        }
        Plan copy(){
            Plan q=new Plan(options,started,stamp,funds,tax,List.of());
            q.id=id;q.status=status;q.revision=revision;q.taxSource=taxSource;q.calculatedFrom=calculatedFrom;
            for(Position r:rows){
                Position s=new Position(r.pick);
                s.quoteAt=r.quoteAt;
                s.locked=r.locked;s.filled=r.filled;s.booked=r.booked;s.paid=r.paid;
                s.manualFilled=r.manualFilled;s.manualAt=r.manualAt;s.manualPaid=r.manualPaid;
                s.archivedBought=r.archivedBought;s.archivedSold=r.archivedSold;s.archivedCost=r.archivedCost;
                s.archivedFlipped=r.archivedFlipped;
                s.archivedClaimed=r.archivedClaimed;s.archivedClaimedMinimum=r.archivedClaimedMinimum;
                q.rows.add(s);
            }
            return q;
        }
        double cost(){return rows.stream().mapToDouble(Position::cost).sum();}
        double unplaced(){
            if(status==Status.SELLING||status==Status.DONE)return 0;
            return rows.stream().mapToDouble(r->r.flip().buy()*Math.max(0,r.flip().quantity()-
                    Math.max(0,Math.max(r.booked,r.filled)))).sum();
        }
        double potential(){return rows.stream().mapToDouble(r->r.flip().profit()).sum();}
        int slots(){return status==Status.DONE?0:rows.size();}
        boolean valid(){
            return id!=null && !id.isBlank() && revision>=0 && options.valid() && status!=null && started>0 && stamp>0
                    && tax>=0 && tax<1 && funds>0 && funds<=LIMIT && !rows.isEmpty()
                    && rows.size()<=options.slots && rows.stream().allMatch(Position::valid)
                    && cost()<=funds+.001;
        }
    }

    AfkBook(Path file){this(file,true);}
    AfkBook(Path file,boolean standalone){
        this.file=file;
        if(!standalone){readError=true;return;}
        if(file==null || !Files.exists(file))return;
        try{
            saved.addAll(OrderRecords.plans(Files.readString(file)));
            if(!saved.isEmpty())select(saved.getFirst());
        }catch(IOException | RuntimeException bad){
            // Preserve unreadable data instead of replacing it on the next save.
            readError=true;
        }
    }

    // Legacy JSON is kept intact. Only the first identified SkyBlock profile inherits it.
    void bind(OrderStore database,String scope,boolean identified){
        try{
            var rows=database==null?List.<OrderStore.Row>of():database.list(scope,"portfolios",1);
            install(database,scope,identified,rows.isEmpty()?null:OrderRecords.plans(rows.getFirst().json()));
        }catch(RuntimeException e){install(null,scope,false,null);}
    }
    void install(OrderStore database,String scope,boolean identified,List<Plan> plans){
        this.scope=new Object();
        saved.clear();select(null);view=0;readError=database==null;importPending=false;purse=-1;
        store=database;profile=scope;
        if(database==null)return;
        try{
            if(plans!=null)saved.addAll(plans);
            if(identified && file!=null && Files.isRegularFile(file)){
                var markers=store.list("_meta","migration");
                if(markers.isEmpty()&&plans==null)importLegacy();
                else if(!markers.isEmpty()){
                    String owner=OrderRecords.owner(markers.getFirst().json());
                    importPending=owner==null || (plans==null&&scope.equals(owner));
                }
            }
            if(!saved.isEmpty())select(saved.getFirst());
        }catch(RuntimeException e){saved.clear();select(null);readError=true;}
    }

    boolean sync(){return (tracker==null||!tracker.async())&&write(new ArrayList<>(saved));}

    private void importLegacy(){
        var legacy=new AfkBook(file);
        if(legacy.readError||!Files.isRegularFile(file))throw new IllegalArgumentException();
        List<Plan> next=new ArrayList<>(saved);
        for(var plan:legacy.saved){
            if(next.stream().anyMatch(p->p.id.equals(plan.id)))throw new IllegalArgumentException();
            next.add(plan);
        }
        long now=System.currentTimeMillis();
        store.putAll(List.of(new OrderStore.Row(profile,"portfolios","plans",now,JSON.toJson(next)),
                new OrderStore.Row("_meta","migration","v02",now,JSON.toJson(profile))));
        saved.clear();saved.addAll(next);
        importPending=false;
    }
    boolean confirmImport(String scope){
        if(!importPending||readError||!scope.equals(profile))return false;
        try{
            var markers=store.list("_meta","migration");
            if(markers.isEmpty())return false;
            String owner=OrderRecords.owner(markers.getFirst().json());
            if(owner!=null&&!scope.equals(owner))return false;
            importLegacy();
            if(current==null&&!saved.isEmpty())select(saved.getFirst());
            return true;
        }catch(RuntimeException failed){return false;}
    }

    void select(Plan plan){
        current=plan;
        if(plan!=null)config=plan.options.copy();
        else{
            config=new Config();
            if(!saved.isEmpty())config.name="Портфель "+(saved.size()+1);
        }
    }

    int slots(Plan p){
        if(tracker==null)return p.slots();
        int count=0;
        var currentOrders=tracker.openOrders();
        for(var r:p.rows){
            int open=0;
            for(var o:currentOrders)if(o.planId.equals(p.id)&&o.product.equals(r.flip().id()))open++;
            count+=Math.max(p.status==Status.DONE?0:1,open);
        }
        return count;
    }
    int used(){return saved.stream().mapToInt(this::slots).sum();}
    int free(int level){
        return Math.max(0,14+7*level-used()+(current==null?0:saved.stream()
                .filter(p->p.id.equals(current.id)).mapToInt(this::slots).sum()));
    }
    long available(){
        if(!config.wallet)return config.limit;
        if(purse<0)return -1;
        // Active Buy Orders are already withheld from Purse. Only unplaced plans compete for it.
        double pending=saved.stream().filter(p->current==null || !current.id.equals(p.id))
                .mapToDouble(Plan::unplaced).sum();
        return Math.min(config.limit,Math.max(0,purse-(long)Math.ceil(pending)));
    }
    long budget(){return Math.max(0,available())*(100-config.reserve)/100;}

    boolean save(Plan plan){
        Origin base=plan.origin;
        if(base==null){
            if(plan.revision!=0||find(plan.id)!=null)return false;
            base=new Origin(scope,plan.id,-1,true);
        }
        if(!matches(base)||!plan.id.equals(base.id())||!plan.valid())return false;
        return change(plan,base.revision(),base.rebuild(),false);
    }
    boolean delete(Plan plan){
        return saved.contains(plan)&&change(plan,plan.revision,false,true);
    }
    private boolean change(Plan plan,long expected,boolean rebuild,boolean delete){
        if(tracker!=null&&tracker.async()){
            if(!tracker.queue.plan(plan,expected,rebuild,delete))return false;
            submitted=current!=null&&plan.id.equals(current.id)?current:null;
            return true;
        }
        return apply(plan,expected,rebuild,delete);
    }
    // Run on the SQLite worker against its latest committed state, or synchronously in standalone mode.
    boolean apply(Plan plan,long expected,boolean rebuild,boolean delete){
        Plan old=find(plan.id);
        if(readError||(old==null?-1:old.revision)!=expected||delete&&old==null
                ||rebuild&&old!=null&&!canRebuild(old))return false;
        List<Plan> next=new ArrayList<>(saved);
        next.remove(old);
        if(!delete){
            plan.revision=Math.max(0,expected)+1;
            next.addFirst(plan);
        }
        if(store!=null&&tracker!=null){
            if(!tracker.persistPlans(next,delete?plan.id:null))return false;
            saved.clear();saved.addAll(next);
        }else if(!write(next))return false;
        if(!delete)plan.origin=null;
        if(current!=null&&current.id.equals(plan.id))select(delete?null:plan);
        return true;
    }
    private boolean write(List<Plan> next){
        if(readError)return false;
        try{
            if(store!=null){
                store.put(new OrderStore.Row(profile,"portfolios","plans",System.currentTimeMillis(),JSON.toJson(next)));
            }else if(profile!=null){
                return false;
            }else if(file!=null){
                Path dir=file.toAbsolutePath().getParent();
                Files.createDirectories(dir);
                Path temp=Files.createTempFile(dir,"investtracker-afk",".tmp");
                try{
                    Files.writeString(temp,JSON.toJson(next));
                    try{Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
                    catch(AtomicMoveNotSupportedException e){Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING);}
                }finally{Files.deleteIfExists(temp);}
            }
            saved.clear();saved.addAll(next);
            return true;
        }catch(IOException | RuntimeException error){return false;}
    }

    private static final Pattern PURSE=Pattern.compile(
        "(?i)^\\s*(?:Purse|Piggy)\\s*:\\s*([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?\\s*(?:\\(.*\\))?\\s*$");
    static long parsePurse(String text){
        var m=PURSE.matcher(text.replaceAll("§.","").replaceAll("[\\p{Cf}\\p{Co}]",""));
        if(!m.matches())return -1;
        try{return Long.parseLong(m.group(1).replace(",",""));}
        catch(NumberFormatException e){return -1;}
    }
}
