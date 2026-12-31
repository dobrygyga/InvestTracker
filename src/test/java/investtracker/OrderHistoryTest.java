package investtracker;

import com.google.gson.JsonParser;
import java.nio.file.*;
import java.time.ZoneOffset;
import java.util.*;
import static investtracker.OrderTracker.*;

/** BH30–31: screen history, durable ledger and evidence of execution have separate lifetimes. */
public final class OrderHistoryTest {
    private static final long NOW=1_800_000_000_000L;
    private static void recheck(OrderTracker t){
        t.connect("history");t.detect("apple",true);
        t.message("[Bazaar] Buy Order Setup! 1,000x Coal for 4,000 coins.",NOW);
        t.message("[Bazaar] Your Buy Order for 1,000x Coal was filled!",NOW+60000);
        var id=t.orders().getFirst().id;
        assert t.slots()==1&&t.order(id).exact;
        t.reload();
        assert t.slotCounts().equals(new Slots(0,1))&&t.order(id).executed();
        t.scan(List.of(),NOW+61000);
        assert t.slotCounts().equals(new Slots(0,1));
        var menu=OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("Order amount: 1,000x",
                "Filled: 1,000/1,000 (100%)","Price per unit: 4 coins","You have 1,000 items to claim!"),1,"Alex");
        t.scan(List.of(menu),NOW+62000);
        assert t.order(id).state.equals("FILLED")&&t.slotCounts().equals(new Slots(1,0));
        assert t.order(id).completed==NOW+60000&&t.order(id).exact;
        assert t.alerts.notices.stream().filter(n->n.kind==Alerts.Kind.FILLED).count()==1;
    }
    private static void archive(OrderTracker t,Session session)throws Exception{
        t.detect("pear",true);
        assert Double.isNaN(OrderPanel.stats(t.orders(),null,NOW,0,ZoneOffset.UTC).fillRate());
        int i=0;
        for(String state:List.of("FILLED","CLAIMED","CANCELLED","ACTIVE")){
            var o=new Order();
            o.id="order"+i;o.item="Coal";o.product="COAL";o.state=state;
            o.started=NOW-600000;o.updated=NOW-100000;o.quantity=100;o.price=4;o.buy=i!=1;
            o.filled=i<2?100:0;o.claimed=i==1?100:0;
            if(i<2){o.completed=o.started+(i+1)*60000L;o.exact=true;}
            t.put("orders",o.id,o.updated,o);i++;
        }
        t.put("stock","fifo",1,List.of(new Session.Trade(false,true,"Coal",100,400,0)));
        int written=0;
        for(int n:new int[]{0,1,4999,5000,5001}){
            var additions=new ArrayList<OrderStore.Row>();
            while(written<n){
                int k=++written;
                var journal=new Journal(k==1?"order0":"order1",new Event(k,"Event "+k,null,null,null));
                additions.add(t.row("events","e"+k,k,journal));
            }
            if(!additions.isEmpty())t.store.putAll(additions);
            t.reload();assert t.ready():t.error;
            assert t.events("order0").size()+t.events("order1").size()==Math.min(n,5000);
            assert t.events("order0").isEmpty()==(n==0||n==5001);
            assert t.store.count(t.profile,"events")==n;
            var stats=OrderPanel.stats(t.orders(),null,NOW,0,ZoneOffset.UTC);
            assert stats.total()==4&&stats.filled()==2&&stats.cancelled()==1&&stats.fillRate()==2d/3;
            assert stats.samples()==2&&stats.median()[0]==1&&stats.median()[1]==2;
            assert session.unitCost("Coal",100)==4&&t.archive().size()==2&&t.openOrders().size()==2;
        }
        var json=t.store.export(t.profile,"events",0,false);
        assert JsonParser.parseString(Files.readString(json)).getAsJsonArray().size()==5001;
        try(var lines=Files.lines(t.store.export(t.profile,"events",0,true))){assert lines.count()==5002;}
        t.message("[Bazaar] Buy Order Setup! 50x Iron for 200 coins.",NOW+500);
        assert t.events("order1").size()==4999&&t.store.count(t.profile,"events")==5002;
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory("invest-history-");
        var session=new Session();var market=new Market();
        try(var t=new OrderTracker(new Settings(null),session,market)){
            t.initialize(dir);recheck(t);archive(t,session);
        }finally{
            market.close();
            try(var paths=Files.walk(dir)){
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
        System.out.println("OrderHistoryTest OK");
    }
}
