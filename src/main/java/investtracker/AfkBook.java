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
    java.util.function.Predicate<List<Plan>> enqueue;
    void copyFrom(AfkBook source,boolean opening){
        file=source.file;
        store=source.store;profile=source.profile;readError=source.readError;importPending=source.importPending;
        String selected=current==null?null:current.id;
        boolean wasSaved=saved.contains(current);
        saved.clear();
        for(Plan p:source.saved){
            Plan q=new Plan(p.options,p.started,p.stamp,p.funds,p.tax,List.of());
            q.id=p.id;q.status=p.status;
            for(Position r:p.rows){
                Position s=new Position(r.pick);
                s.locked=r.locked;s.filled=r.filled;s.booked=r.booked;s.paid=r.paid;
                s.archivedBought=r.archivedBought;s.archivedSold=r.archivedSold;s.archivedCost=r.archivedCost;
                s.archivedClaimed=r.archivedClaimed;s.archivedClaimedMinimum=r.archivedClaimedMinimum;
                q.rows.add(s);
            }
            saved.add(q);
        }
        if(opening)select(saved.isEmpty()?null:saved.getFirst());
        else if(selected!=null){
            Plan replacement=saved.stream().filter(p->p.id.equals(selected)).findFirst().orElse(null);
            if(wasSaved||replacement!=null)current=replacement;
        }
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
        int filled=-1; // Unchecked differs from an explicitly empty order.
        int booked=-1,archivedBought,archivedSold;
        // A missing v1 claim count is unknown. New evidence still raises the lower bound.
        Integer archivedClaimed;
        int archivedClaimedMinimum;
        int confirmedClaims(){return archivedClaimed==null?archivedClaimedMinimum:archivedClaimed;}
        void archivePurchase(OrderTracker.Order order){
            int received=order.state.equals("FLIPPED")?0:order.knownClaims();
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
            return f!=null && f.id()!=null && f.name()!=null && f.quantity()>0 && f.quantity()<=71680
                    && f.buy()>0 && f.sell()>0 && Double.isFinite(cost()) && Double.isFinite(f.profit())
                    && !f.id().isBlank()&&!f.name().isBlank()&&f.liquidity()!=null
                    && f.risk()>=0&&f.risk()<=100&&f.buysWeek()>=0&&f.sellsWeek()>=0
                    && f.minMinutes()>=0&&f.maxMinutes()>=f.minMinutes()&&pick.score()>=0&&pick.score()<=100
                    && booked>=-1&&booked<=f.quantity()&&archivedBought>=0&&archivedBought<=f.quantity()
                    && archivedSold>=0&&archivedSold<=f.quantity()&&archivedCost>=0&&Double.isFinite(archivedCost)
                    && archivedClaimedMinimum>=0&&archivedClaimedMinimum<=confirmedClaims()&&confirmedClaims()<=archivedBought
                    && filled>=-1 && filled<=f.quantity() && paid>0 && paid<=500_000_000;
        }
    }

    static final class Plan {
        String id=UUID.randomUUID().toString();
        Config options;
        long started, stamp, funds;
        double tax;
        Status status=Status.PLANNED;
        List<Position> rows=new ArrayList<>();

        Plan(Config c,long start,long stamp,long funds,double tax,List<Pick> picks){
            options=c.copy();started=start;this.stamp=stamp;this.funds=funds;this.tax=tax;
            for(Pick pick:picks)rows.add(new Position(pick));
        }
        double cost(){return rows.stream().mapToDouble(Position::cost).sum();}
        double unplaced(){
            if(status==Status.PLANNED)return cost();
            if(status!=Status.BUYING||rows.stream().noneMatch(r->r.booked>=0))return 0;
            return rows.stream().mapToDouble(r->r.flip().buy()*Math.max(0,r.flip().quantity()-
                    Math.max(0,Math.max(r.booked,r.filled)))).sum();
        }
        double potential(){return rows.stream().mapToDouble(r->r.flip().profit()).sum();}
        int slots(){return status==Status.DONE?0:rows.size();}
        boolean valid(){
            return id!=null && !id.isBlank() && options.valid() && status!=null && started>0 && stamp>0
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

    boolean sync(){return write(new ArrayList<>(saved));}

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

    int used(){return saved.stream().mapToInt(Plan::slots).sum();}
    int free(int level){
        return Math.max(0,14+7*level-used()+(current==null?0:saved.stream()
                .filter(p->p.id.equals(current.id)).mapToInt(Plan::slots).sum()));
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
        List<Plan> next=new ArrayList<>(saved);
        next.removeIf(p->p.id.equals(plan.id));
        next.addFirst(plan);
        return write(next);
    }
    boolean delete(Plan plan){
        List<Plan> next=new ArrayList<>(saved);
        next.removeIf(p->p.id.equals(plan.id));
        if(!write(next))return false;
        if(current!=null && current.id.equals(plan.id))select(null);
        return true;
    }
    private boolean write(List<Plan> next){
        if(readError)return false;
        if(enqueue!=null)return enqueue.test(next);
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
