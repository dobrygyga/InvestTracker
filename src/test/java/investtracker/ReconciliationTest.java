package investtracker;

import java.nio.file.*;
import java.util.*;
import static investtracker.Alerts.Kind.*;
import static investtracker.OrderParser.Kind.SNAPSHOT;

/** BH14–BH18 use the same single input path as the Fabric callback. */
public final class ReconciliationTest {
    private static final String BUY="[Bazaar] Buy Order Setup! 1,000x Coal for 4,000 coins.";
    private static final String SELL="[Bazaar] Sell Offer Setup! 1,000x Coal for 5,000 coins.";
    private static final String FULL="[Bazaar] Your Buy Order for 1,000x Coal was filled!";
    private static final String SOLD="[Bazaar] Claimed 3,950 coins from selling 800x Coal at 5 each!";
    private final Market market=new Market();
    private final Session session=new Session();
    private final OrderTracker t=new OrderTracker(new Settings(null),session,market);
    private long now=1_800_000_000_000L;
    private void profile(String name){
        t.detect(name,true);assert t.ready():t.error;now+=60000;
    }
    private void chat(String line){t.receive(line,now++,.0125);assert t.error.isEmpty():t.error;}
    private void claim(int n){chat("[Bazaar] Claimed "+n+"x Coal worth "+4*n+" coins bought for 4 each!");}
    private OrderParser.Event row(boolean buy,int n,int slot){
        return new OrderParser.Event(SNAPSHOT,buy,"Coal",1000,n,n,buy?4:5,-1,slot);
    }
    private void menu(boolean buy,int n){t.scan(List.of(row(buy,n,1)),now++);}
    private void totals(int n,int transactions){
        assert t.store.count(t.profile,"transactions")==transactions:t.profile;
        assert session.unitCost("Coal",n)==4&&session.unitCost("Coal",n+1)<0:t.profile;
        assert session.snapshot(false,now).profit()==0;
        var o=t.orders().getFirst();
        assert o.knownClaims()==n&&o.filled==n:t.profile;
    }
    private void mixed(){
        for(int first:List.of(200,300))for(int mode=0;mode<4;mode++){
            profile("mixed"+first+mode);chat(BUY);
            if(mode==0)menu(true,first);
            if(mode==1){menu(true,first);menu(true,500);}
            if(mode==2){menu(true,500);t.reload();}
            claim(first);
            if(mode==3)menu(true,first);
            if(mode==0||mode==3)menu(true,500);
            now+=10000;claim(500-first);menu(true,500);
            totals(500,2);assert t.slots()==1;
            assert t.alerts.notices.stream().noneMatch(n->n.kind==FILLED||n.kind==SLOT||n.kind==READY);
            t.reload();totals(500,2);assert t.slots()==0&&t.orders().getFirst().state.equals("UNKNOWN");
        }
    }
    private void repeat(){
        for(int gap:new int[]{99,100,300,400,4999,5000,5001,10000}){
            profile("gap"+gap);chat(BUY);menu(true,500);claim(500);
            long at=now-1;menu(true,500);
            if(gap>=5000)t.reload();
            now=at+gap;claim(500);menu(true,500);
            totals(500,1);assert t.orders().getFirst().needsReview;
            assert t.alerts.notices.stream().noneMatch(n->n.kind==SLOT||n.kind==READY||n.kind==FILLED);
            t.reload();totals(500,1);assert t.orders().getFirst().needsReview;
            menu(true,1000);menu(true,1000);totals(1000,2);
            assert t.orders().getFirst().state.equals("CLAIMED")&&t.slots()==0;
            assert t.alerts.notices.stream().filter(n->n.kind==SLOT).count()==1;
        }
    }
    private void identity(){
        profile("earlyclaim");claim(200);t.reload();chat(BUY);
        totals(200,1);assert t.slots()==1;
        profile("earlyfilled");chat(FULL);t.reload();chat(BUY);
        assert t.orders().size()==1&&t.slots()==1&&t.orders().getFirst().filled==1000;
        assert !t.orders().getFirst().exact;
        profile("setup");menu(true,200);
        String id=t.orders().getFirst().id;
        chat(BUY);assert t.slots()==1&&t.orders().getFirst().id.equals(id)&&t.orders().getFirst().filled==200;
        assert t.orders().getFirst().started==0;
        profile("twins");chat(BUY);menu(true,0);
        assert t.orders().size()==1;
        t.scan(List.of(row(true,0,1),row(true,0,2)),now++);
        assert t.slots()==2;
        menu(true,300);
        assert t.orders().stream().allMatch(o->o.filled==0);
        profile("closed");chat(BUY);chat(FULL);claim(1000);
        id=t.orders().getFirst().id;
        for(int i=0;i<2;i++){
            now+=3000;chat(FULL);menu(true,0);
            assert t.orders().size()==1&&t.slots()==0&&t.orders().getFirst().id.equals(id);
            assert t.alerts.notices.stream().filter(n->n.kind==FILLED).count()==1;
            t.reload();
        }
        chat(BUY);menu(true,0);assert t.slots()==1&&t.orders().size()==2;
        profile("filled");chat(BUY);chat(FULL);t.reload();
        assert t.slots()==0&&t.orders().getFirst().filled==1000;
        chat(FULL);assert t.slots()==1&&t.alerts.visible.isEmpty();
    }
    private void sales(){
        profile("earlycancel");chat(SELL);
        chat("[Bazaar] Cancelled! Returned 200x Coal from cancelling Sell Offer!");
        t.reload();chat(SOLD);
        assert t.slots()==0&&t.orders().getFirst().state.equals("CANCELLED");
        assert t.store.count(t.profile,"transactions")==1;
        profile("earlyrefund");chat(BUY);
        chat("[Bazaar] Cancelled! Refunded 3,200 coins from cancelling Buy Order!");
        t.reload();claim(200);totals(200,1);
        assert t.slots()==0&&t.orders().getFirst().state.equals("CANCELLED");
        for(boolean cancel:List.of(false,true)){
            profile(cancel?"cancel":"sale");chat(SELL);
            if(cancel)menu(false,800);
            chat(SOLD);menu(false,800);chat(SOLD);
            assert t.store.count(t.profile,"transactions")==1;
            if(cancel)chat("[Bazaar] Cancelled! Returned 200x Coal from cancelling Sell Offer!");
            else chat("[Bazaar] Claimed 987.5 coins from selling 200x Coal at 5 each!");
            assert t.slots()==0;
            double net=t.store.list(t.profile,"transactions").stream()
                .mapToDouble(r->OrderTracker.JSON.fromJson(r.json(),Session.Trade.class).amount()).sum();
            assert net==(cancel?3950:4937.5):net;
        }
        profile("unlinked");t.scan(List.of(row(false,0,1),row(false,0,2)),now++);
        chat(SOLD);t.reload();chat(SOLD);
        assert t.store.count(t.profile,"transactions")==1;
        assert t.orders().stream().allMatch(o->o.knownClaims()==0);
    }
    public static void main(String[] args)throws Exception{
        var test=new ReconciliationTest();Path dir=Files.createTempDirectory("reconcile-");
        try{
            try{
                test.t.initialize(dir);test.t.connect("test");
                test.mixed();test.repeat();test.identity();test.sales();
            }finally{test.t.close();test.market.close();}
            try(var db=new OrderStore(dir)){assert db.count("test:gap10000","transactions")==2;}
        }finally{
            try(var paths=Files.walk(dir)){
                for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
            }
        }
        System.out.println("ReconciliationTest OK");
    }
}
