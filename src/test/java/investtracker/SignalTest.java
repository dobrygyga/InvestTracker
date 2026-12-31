package investtracker;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import static investtracker.Alerts.Kind.*;

/** Reopen a real profile, but use synthetic order rows, prices and notification outputs. */
public final class SignalTest {
    private static final long NOW=1_800_000_000_000L;
    private static final String BUY="[Bazaar] Buy Order Setup! 1,000x Coal for 4,000 coins.";

    private static void quote(OrderTracker t,Market market,Settings settings,long stamp,double bid){
        var raw=JsonParser.parseString("""
            {"products":{"COAL":{
              "sell_summary":[{"pricePerUnit":4.2,"amount":5000,"orders":2}],
              "buy_summary":[{"pricePerUnit":5,"amount":3000,"orders":1}],
              "quick_status":{"sellMovingWeek":10080000,"buyMovingWeek":20160000}}}}
            """).getAsJsonObject();
        raw.addProperty("lastUpdated",stamp);
        var coal=raw.getAsJsonObject("products").getAsJsonObject("COAL");
        if(bid==0)coal.remove("sell_summary");
        else coal.getAsJsonArray("sell_summary").get(0).getAsJsonObject().addProperty("pricePerUnit",bid);
        market.bz.page=Market.analyze(raw,false,market.options(settings),stamp);
        t.monitor(stamp);
    }

    private static long count(OrderTracker t,Alerts.Kind kind){
        return t.alerts.notices.stream().filter(n->n.kind==kind).count();
    }
    private static void channels(Alerts alerts){
        var opt=alerts.options;
        assert !opt.desktop(OUTBID,false)&&opt.desktop(OUTBID,true)&&opt.audible(OUTBID);
        opt.sound.remove(OUTBID);opt.windows=0;
        assert !opt.desktop(OUTBID,true)&&!opt.audible(OUTBID)&&opt.display(OUTBID);
        opt.sound.add(OUTBID);opt.windows=2;opt.quiet=true;
        assert !opt.desktop(OUTBID,true)&&!opt.audible(OUTBID)&&!opt.display(OUTBID);
        opt.quiet=false;opt.off.add(OUTBID);
        alerts.visible.clear();
        alerts.output=n->{throw new AssertionError("disabled output");};
        alerts.committed(new Alerts.Notice(OUTBID,"","Coal",NOW));
        assert alerts.visible.isEmpty()&&!opt.audible(OUTBID)&&!opt.desktop(OUTBID,true);
    }
    public static void main(String[] args)throws Exception{
        var root=Files.createTempDirectory("it-signals");
        var market=new Market();
        try{
            var settings=new Settings(null);
            try(var t=new OrderTracker(settings,new Session(),market)){
                t.initialize(root);t.connect("alex");t.detect("apple",true);
                t.alerts.options.smart=false;t.alerts.save();
                t.message(BUY,NOW);
                var o=t.orders().getFirst();
                quote(t,market,settings,NOW,4.2);
                assert Hud.coverage(t,NOW).equals(new Hud.Coverage(1,1,0));
                assert count(t,OUTBID)==1&&o.signals.get(OUTBID)==NOW;
                assert t.alerts.notices.stream().anyMatch(n->n.kind==OUTBID&&n.marketStamp==NOW);
                market.bz.page=null;t.monitor(NOW+1000);
                assert Hud.coverage(t,NOW+1000).label().equals("Нет данных (1)");
                quote(t,market,settings,NOW+2000,0);
                assert t.competition(o,NOW+2000)==OrderTracker.Competition.UNKNOWN;
                quote(t,market,settings,NOW+3000,4.2);
                assert count(t,OUTBID)==1&&t.events(o.id).stream().filter(e->e.text().startsWith("Перебит")).count()==1;
                quote(t,market,settings,NOW+4000,4);
                assert Hud.coverage(t,NOW+4000).label().equals("0");
                quote(t,market,settings,NOW+5000,4.2);
                assert count(t,OUTBID)==2;
            }
            settings=new Settings(null);
            try(var t=new OrderTracker(settings,new Session(),market)){
                t.initialize(root);t.connect("alex");t.detect("apple",true);
                assert t.ready()&&count(t,OUTBID)==2:t.error;
                assert Hud.coverage(t,NOW+6000).missing()==1;
                t.scan(List.of(OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("Order amount: 1,000x",
                        "Filled: 400/1k (40%)","Price per unit: 4 coins","You have 300 items to claim!"),1,"Alex")),NOW+6000);
                quote(t,market,settings,NOW+7000,4.2);
                assert count(t,OUTBID)==2&&Hud.coverage(t,NOW+7000).outbid()==1;
                t.monitor(NOW+190000);
                assert Hud.coverage(t,NOW+190000).missing()==1;
                quote(t,market,settings,NOW+304999,4.2);
                t.monitor(NOW+305000);
                assert count(t,OUTBID)==2;
                quote(t,market,settings,NOW+305001,4.2);
                assert count(t,OUTBID)==3;
                t.message("[Bazaar] Buy Order Setup! 100x Iron Ingot for 400 coins.",NOW+306000);
                quote(t,market,settings,NOW+307000,4.2);
                assert Hud.coverage(t,NOW+307000).equals(new Hud.Coverage(1,1,1));
                assert t.manualProfile("banana")&&t.alerts.visible.isEmpty()&&count(t,OUTBID)==0;
                t.alerts.options.smart=false;t.message(BUY,NOW+308000);
                quote(t,market,settings,NOW+309000,4.2);
                assert count(t,OUTBID)==1;
                var order=t.orders().getFirst();
                t.alerts.send(SLOT,order,"Coal",NOW+310000);
                t.alerts.send(SLOT,order,"Coal",NOW+710000);
                assert count(t,SLOT)==1;
                channels(t.alerts);
            }
        }finally{
            market.close();
            try(var paths=Files.walk(root)){
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
        System.out.println("SignalTest OK (episodes, missing data, SQLite restart, profile and channels)");
    }
}
