package investtracker;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import static investtracker.Alerts.Kind.*;

/** Exercise the ledger through real chat and inventory parsers, including a database reopen. */
public final class OrderTrackerTest {
    private static final long NOW=1_800_000_000_000L;
    private static final String BUY="[Bazaar] Buy Order Setup! 1,000x Coal for 4,000 coins.";
    private static final String FULL="[Bazaar] Your Buy Order for 1,000x Coal was filled!";
    private static final String CLAIM="[Bazaar] Claimed 1,000x Coal worth 4,000 coins bought for 4 each!";

    private static OrderParser.Event partial(int slot){
        return OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("Order amount: 1,000x",
                "Filled: 400/1k (40%)","Price per unit: 4 coins","You have 300 items to claim!"),slot,"Alex");
    }
    static AfkBook.Plan plan(String name){
        var c=new AfkBook.Config();
        c.name=name;c.slots=1;c.wallet=false;
        var flip=new Bazaar.Flip("COAL","Coal",4,5,1000,937.5,23.44,100000,15,55,"Средняя",10,0,100000,100000);
        return new AfkBook.Plan(c,NOW-100,NOW-100,5000,.0125,List.of(new AfkPlanner.Pick(flip,80)));
    }

    private static void active(OrderTracker t,Settings settings,Market market){
        t.connect("alex");t.detect("Apple",true);
        assert t.profile.equals("alex:apple") && t.error.isEmpty():t.error;
        t.alerts.options.smart=false;
        t.alerts.options.off.remove(PARTIAL);
        t.alerts.save();
        var p=plan("Ночной");
        assert settings.afk.save(p);
        t.message(BUY,NOW);t.message(BUY,NOW+25);
        assert t.orders().size()==1 && t.slots()==1 && t.watching();
        var o=t.orders().getFirst();
        assert o.planId.equals(p.id) && p.status==AfkBook.Status.BUYING;
        assert o.quantity==1000 && o.price==4 && o.filled==0 && p.rows.getFirst().filled==0;
        var raw=JsonParser.parseString("""
                {"products":{"COAL":{
                  "sell_summary":[{"pricePerUnit":4.2,"amount":5000,"orders":2}],
                  "buy_summary":[{"pricePerUnit":5,"amount":3000,"orders":1}],
                  "quick_status":{"sellMovingWeek":10080000,"buyMovingWeek":20160000}}}}
                """).getAsJsonObject();
        raw.addProperty("lastUpdated",NOW);
        market.bz.page=Market.analyze(raw,false,market.options(settings));
        t.monitor(NOW+100);
        assert t.advice(o,NOW+180000)!=null && o.outbid && o.filled==0;
        assert t.advice(o,NOW+180001)==null;
        settings.quantity++;assert t.advice(o,NOW+100)==null;settings.quantity--;
        assert t.alerts.notices.stream().anyMatch(n->n.kind==OUTBID);
        t.monitor(NOW+181000);
        assert t.advice(o,NOW+181000)==null && !o.outbid && o.filled==0;
        t.scan(List.of(partial(1)),NOW+182000);
        assert o.filled==400 && o.claimed==100 && !o.exact && p.rows.getFirst().filled==400;
        int entries=t.events(o.id).size();
        t.scan(List.of(partial(2)),NOW+183000);
        var rounded=OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("Order amount: 1,000x",
                "Filled: 0.5k/1k (50%)","Price per unit: 4 coins"),3,"Alex");
        t.scan(List.of(rounded),NOW+183500);
        assert o.filled==400&&o.claimed==100;
        t.scan(List.of(),NOW+184000);
        assert t.orders().size()==1 && t.events(o.id).size()==entries && o.active();
        assert t.alerts.notices.stream().filter(n->n.kind==PARTIAL).count()==1;
        t.message(FULL,NOW+185000);t.message(FULL,NOW+186000);
        assert o.exact && o.completed==NOW+185000 && o.state.equals("FILLED");
        assert !t.watching() && t.slots()==1 && p.rows.getFirst().filled==1000;
        assert t.alerts.notices.stream().filter(n->n.kind==FILLED).count()==1;
        assert t.alerts.notices.stream().anyMatch(n->n.kind==READY);
        t.message("[Bazaar] Claimed 900x Coal worth 3,600 coins bought for 4 each!",NOW+187000);
        assert o.state.equals("CLAIMED") && o.claimed==1000 && t.slots()==0;
        t.scan(List.of(partial(3)),NOW+187500);
        assert t.orders().size()==1;
        t.alerts.readAll();
        assert t.error.isEmpty():t.error;
    }

    // BUG-001: a cumulative menu reading and an incremental chat message
    // can describe the same transfer. The ledger must not book it twice.
    private static void delayedClaim(OrderTracker t,Settings settings,Session session,boolean menuFirst){
        t.detect(menuFirst?"mango":"orange",true);
        var portfolio=plan("Выдача");
        assert settings.afk.save(portfolio);
        t.message(BUY,NOW);
        var o=t.orders().getFirst();
        var snapshot=OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("By: Alex","Order amount: 1,000x",
                "Filled: 200/1k (20%)","Price per unit: 4 coins","Claimed: 200x"),1,"Alex");
        String claim="[Bazaar] Claimed 200x Coal worth 800 coins bought for 4 each!";
        if(menuFirst)t.scan(List.of(snapshot),NOW+200);
        t.receive(claim,NOW+300,.0125);
        t.scan(List.of(snapshot),NOW+500);
        assert o.filled==200 && o.claimed==200 && o.claimedMinimum==200;
        assert portfolio.rows.getFirst().filled==200 && o.active() && t.slots()==1;
        assert t.store.count(t.profile,"transactions")==1 && session.unitCost("Coal",200)==4;
        assert session.unitCost("Coal",201)<0 && session.snapshot(false,NOW+500).profit()==0;
        assert t.alerts.notices.stream().noneMatch(n->n.kind==FILLED||n.kind==READY||n.kind==SLOT);
        // A repeated receipt alone cannot prove that another transfer happened.
        t.receive(claim,NOW+700,.0125);
        t.scan(List.of(snapshot),NOW+800);
        assert o.filled==200&&o.claimed==200&&o.needsReview&&session.unitCost("Coal",201)<0;
        assert t.store.count(t.profile,"transactions")==1;
        var total=new OrderParser.Event(OrderParser.Kind.SNAPSHOT,true,"Coal",1000,400,400,4,-1,1);
        t.scan(List.of(total),NOW+900);
        assert o.filled==400 && o.claimed==400 && portfolio.rows.getFirst().filled==400;
        t.reload();
        var stored=t.orders().getFirst();
        assert stored.claimed==400 && stored.filled==400 && stored.id.equals(o.id);
        assert t.store.count(t.profile,"transactions")==2 && session.unitCost("Coal",400)==4;
        assert t.error.isEmpty():t.error;
    }

    private static void claimEdges(OrderTracker t){
        t.detect("peach",true);
        t.message("[Bazaar] Sell Offer Setup! 1,000x Coal for 5,000 coins.",NOW);
        var offer=t.orders().getFirst();
        var sell=OrderParser.row("Your Bazaar Orders","SELL Coal",List.of("Offer amount: 1,000x",
                "Filled: 800/1k (80%)","Price per unit: 5 coins","Claimed: 800x"),3,"Alex");
        t.scan(List.of(sell),NOW+100);
        // Acknowledging 800 is valid even though only 200 remain.
        t.message("[Bazaar] Claimed 3,950 coins from selling 800x Coal at 5 each!",NOW+500);
        assert offer.claimed==800 && offer.filled==800 && t.alerts.notices.isEmpty();
        t.message("[Bazaar] Claimed 987.5 coins from selling 200x Coal at 5 each!",NOW+600);
        assert offer.state.equals("CLAIMED") && t.slots()==0;
        assert t.alerts.notices.stream().filter(n->n.kind==SLOT).count()==1;

        t.detect("berry",true);
        t.message(BUY,NOW);
        var o=t.orders().getFirst();
        var half=new OrderParser.Event(OrderParser.Kind.SNAPSHOT,true,"Coal",1000,500,500,4,-1,1);
        t.scan(List.of(half),NOW+100);
        String claim="[Bazaar] Claimed 500x Coal worth 2,000 coins bought for 4 each!";
        t.message(claim,NOW+500);
        assert o.filled==500 && o.claimed==500 && o.active() && t.alerts.notices.isEmpty();
        t.scan(List.of(half),NOW+700);
        t.message(claim,NOW+800);
        assert o.claimed==500&&o.needsReview&&t.slots()==1;
        t.scan(List.of(new OrderParser.Event(OrderParser.Kind.SNAPSHOT,true,"Coal",1000,1000,1000,4,-1,1)),NOW+900);
        assert o.state.equals("CLAIMED") && o.claimed==1000;

        t.detect("papaya",true);
        t.message(BUY,NOW);
        t.scan(List.of(half),NOW+100);
        t.scan(List.of(half),NOW+9900);
        t.message(claim,NOW+10000);
        assert t.orders().getFirst().claimed==500&&t.orders().getFirst().needsReview;
    }

    private static void combinedClaims(OrderTracker t,Settings settings,Session session){
        t.detect("plum",true);
        var portfolio=plan("Две выдачи");
        assert settings.afk.save(portfolio);
        t.message(BUY,NOW);
        var o=t.orders().getFirst();
        var half=OrderParser.row("Your Bazaar Orders","BUY Coal",List.of("Order amount: 1,000x",
                "Filled: 500/1k (50%)","Price per unit: 4 coins","Claimed: 500x"),1,"Alex");
        t.scan(List.of(half),NOW+500);
        // Both transfers are included in the same cumulative reading.
        for(int n:new int[]{200,300}){
            long at=NOW+3L*n;
            String claim="[Bazaar] Claimed "+n+"x Coal worth "+(4*n)+" coins bought for 4 each!";
            t.receive(claim,at,.0125);
            t.scan(List.of(half),at+50);
            assert o.claimed==500 && o.filled==500 && o.state.equals("ACTIVE");
            assert t.slots()==1 && portfolio.rows.getFirst().filled==500;
        }
        assert t.alerts.notices.stream().noneMatch(n->n.kind==FILLED||n.kind==READY||n.kind==SLOT);
        t.reload();
        var stored=t.orders().getFirst();
        assert stored.claimed==500 && stored.filled==500;
        assert t.store.count(t.profile,"transactions")==2 && session.unitCost("Coal",500)==4;
        assert session.unitCost("Coal",501)<0 && session.snapshot(false,NOW+1500).profit()==0;
    }

    private static void ambiguity(OrderTracker t,Settings settings){
        assert t.manualProfile("Banana");
        t.detect("apple",false);
        assert t.profile.equals("alex:banana") && settings.afk.saved.isEmpty();
        assert t.orders().isEmpty() && t.alerts.notices.isEmpty() && t.alerts.options.smart;
        var one=plan("Первый");
        assert settings.afk.save(one) && settings.afk.save(plan("Второй"));
        t.message(BUY,NOW);t.message(BUY,NOW+1000);
        assert t.slots()==1;
        t.scan(List.of(new OrderParser.Event(OrderParser.Kind.SNAPSHOT,true,"Coal",1000,0,0,4,-1,10),
                new OrderParser.Event(OrderParser.Kind.SNAPSHOT,true,"Coal",1000,0,0,4,-1,11)),NOW+1500);
        assert t.slots()==2 && t.orders().stream().allMatch(o->o.planId.isEmpty());
        t.message(FULL,NOW+2000);
        t.message(CLAIM,NOW+3000);
        t.message("[Bazaar] Cancelled! Refunded 4,000 coins from cancelling Buy Order!",NOW+4000);
        assert t.orders().stream().allMatch(o->o.filled==0 && o.claimed==0 && o.state.equals("ACTIVE"));
        assert t.alerts.notices.stream().anyMatch(n->n.kind==SYNC);
        assert t.link(t.orders().getFirst(),one) && !t.link(t.orders().getLast(),one);
        t.detect("lime",true);
        assert t.profile.equals("alex:lime");
        t.scan(List.of(partial(10),partial(11)),NOW);
        t.scan(List.of(partial(11),partial(10)),NOW+1000);
        assert t.slots()==2 && t.orders().stream().allMatch(o->o.started==0 && o.filled==400);
        var updated=new OrderParser.Event(OrderParser.Kind.SNAPSHOT,true,"Coal",1000,550,100,4,-1,11);
        t.scan(List.of(updated,partial(10)),NOW+2000);
        assert t.slots()==2 && t.orders().stream().allMatch(o->o.filled==400);
        t.connect("steve");t.detect("apple",true);
        assert t.profile.equals("steve:apple") && t.orders().isEmpty() && settings.afk.saved.isEmpty();
        t.message(BUY,NOW);
        t.message("[Bazaar] Cancelled! Refunded 4,000 coins from cancelling Buy Order!",NOW+1000);
        assert t.orders().getFirst().state.equals("CANCELLED") && t.slots()==0;
    }

    private static void splitPortfolio(OrderTracker t,Settings settings,Session session){
        t.connect("alex");t.detect("grape",true);
        var p=plan("Раздельная покупка");
        assert settings.afk.save(p);
        for(int i=0;i<2;i++){
            int n=i==0?300:700;
            long start=NOW+10000*i;
            t.message("[Bazaar] Buy Order Setup! "+n+"x Coal for "+(4*n)+" coins.",start);
            t.message("[Bazaar] Your Buy Order for "+n+"x Coal was filled!",start+100);
            String claim="[Bazaar] Claimed "+n+"x Coal worth "+(4*n)+" coins bought for 4 each!";
            t.receive(claim,start+500,.0125);
            if(i==0){
                assert p.unplaced()==2800;
                assert t.clearHistory();
                t.reload();p=settings.afk.saved.getFirst();
                assert t.orders().isEmpty()&&session.unitCost("Coal",300)==4;
            }
        }
        assert p.rows.getFirst().filled==1000&&p.unplaced()==0;
        t.message("[Bazaar] Sell Offer Setup! 1,000x Coal for 6,000 coins.",NOW+30000);
        assert t.orders().getFirst().planId.equals(p.id);
        t.message("[Bazaar] Your Sell Offer for 1,000x Coal was filled!",NOW+40000);
        assert t.alerts.notices.stream().anyMatch(n->n.kind==SOLD);
        assert session.snapshot(false,NOW+40000).profit()==0;
    }
    private static void inventory(OrderTracker t,Session session){
        t.connect("alex");t.detect("apple",true);
        assert session.unitCost("Coal",900)==4;
        session.reset();
        assert session.record(false,true,"Coal",600,2400,NOW);
        assert session.record(false,true,"Coal",400,2000,NOW+500);
        assert session.record(true,true,"Coal",1,100,NOW+1000);
        t.message("[Bazaar] Sell Offer Setup! 1,000x Coal for 6,000 coins.",NOW+200000);
        assert t.orders().getFirst().cost==4.4;
        assert t.store.list(t.profile,"transactions").size()==4;
        assert t.error.isEmpty():t.error;
    }

    private static void directFlip(OrderTracker t,Session session){
        t.detect("kiwi",true);
        t.message(BUY,NOW);
        var buy=t.orders().getFirst();
        t.message(FULL,NOW+500);
        t.message("[Bazaar] Order Flipped! 1,000x Coal for 937.5 coins of total expected profit.",NOW+1000);
        var sell=t.orders().getFirst();
        assert buy.state.equals("FLIPPED") && t.slots()==1 && !sell.buy && sell.cost==4;
        assert sell.price<0 && t.store.list(t.profile,"transactions").size()==1;
        assert session.snapshot(false,NOW+1000).profit()==0;
        var offer=OrderParser.row("Your Bazaar Orders","SELL Coal",
                List.of("Offer amount: 1,000x","Price per unit: 5 coins","Filled: 250/1k (25%)"),2,"Alex");
        t.scan(List.of(offer),NOW+1500);
        assert t.orders().size()==2 && sell.price==5 && sell.filled==250;
        t.message("[Bazaar] Claimed 1,234.4 coins from selling 250x Coal at 5 each!",NOW+2000);
        assert sell.claimed==250 && sell.filled==250 && sell.active();
        t.message("[Bazaar] Cancelled! Returned 750x Coal from cancelling Sell Offer!",NOW+2500);
        assert sell.state.equals("CANCELLED") && sell.filled==250 && t.slots()==0;
    }

    private static void reopen(OrderTracker t,Settings settings,Session session){
        t.connect("alex");t.detect("apple",true);
        assert t.error.isEmpty():t.error;
        assert t.orders().size()==2 && t.orders().getFirst().state.equals("UNKNOWN") && !t.watching();
        var closed=t.orders().getLast();
        assert closed.exact && closed.state.equals("CLAIMED") && t.events(closed.id).size()>=4;
        assert !t.alerts.options.smart && !t.alerts.notices.isEmpty() && t.alerts.notices.stream().allMatch(n->n.read);
        assert settings.afk.saved.getFirst().rows.getFirst().filled==1000;
        assert session.unitCost("Coal",1000)==4.4 && session.holdings(true).getFirst().cost()==100;
        assert t.store.list(t.profile,"transactions").size()==4;
        t.message("[Bazaar] Your Sell Offer for 1,000x Coal was filled!",NOW+300000);
        var sell=t.orders().getFirst();
        assert !sell.exact && sell.state.equals("FILLED") && t.slots()==1;
        assert session.record(false,false,"Coal",700,4200,NOW+301000);
        assert session.snapshot(false,NOW+301000).profit()==1300 && session.unitCost("Coal",300)==5;
        assert t.clearHistory():t.error;
        t.reload();
        assert t.error.isEmpty() && t.orders().size()==1 && t.orders().getFirst().id.equals(sell.id);
        assert t.events(sell.id).isEmpty() && t.alerts.notices.isEmpty() && !t.alerts.options.smart;
        for(String type:List.of("transactions","sessions","events","notifications"))assert t.store.list(t.profile,type).isEmpty();
        assert session.unitCost("Coal",300)==5 && settings.afk.saved.size()==1;
        t.detect("banana",true);
        assert t.orders().size()==2 && !t.alerts.notices.isEmpty();
        assert t.orders().stream().allMatch(o->o.knownClaims()==0);
        assert t.store.count(t.profile,"transactions")==1&&session.stock().size()==1;
        assert session.unitCost("Coal",1000)==4&&session.unitCost("Coal",1001)<0;
        assert !t.events(t.orders().getFirst().id).isEmpty();
        t.disconnect();
        assert t.orders().isEmpty() && !t.manualProfile("apple");
    }

    private static void profileConflict(OrderTracker t,Session session){
        t.connect("bh09",new Object());
        t.receive(CLAIM,NOW,.0125);
        assert t.pendingCount()==1&&session.stock().isEmpty();
        t.connect("bh09",new Object()); // new channel, even if no disconnect tick was seen
        assert t.pendingCount()==0&&session.stock().isEmpty();
        assert t.store.count("bh09:unknown",null)==0;
        assert t.manualProfile("Apple");
        t.detect("pear",false);t.detect("pear",false);
        assert t.profile.equals("bh09:apple")&&t.observing();
        t.receive("[Bazaar] Bought 2x Iron for 16 coins!",NOW+50,.0125);
        assert session.unitCost("Iron",2)==8&&session.stock().size()==1;
        t.receive("You are playing on profile: Pear",NOW+100,.0125);
        t.receive(BUY,NOW+200,.0125);
        t.detect("apple",false);t.detect("apple",false);
        t.receive(CLAIM,NOW+500,.0125);
        t.receive("Unrelated message",NOW+510,.0125);
        assert t.profile.equals("bh09:pear")&&!t.observing()&&t.pendingCount()==1;
        assert t.orders().getFirst().claimed==0&&session.stock().isEmpty();
        assert t.store.count(t.profile,"transactions")==0;
        t.detect("pear",false);t.detect("pear",false);
        assert t.observing()&&t.pendingCount()==0&&t.orders().getFirst().claimed==1000;
        assert session.unitCost("Coal",1000)==4&&t.store.count(t.profile,"transactions")==1;
        t.detect("apple",false);
        t.receive("[Bazaar] Sold 100x Coal for 500 coins!",NOW+1000,.02);
        assert t.manualProfile("pear")&&t.manualProfile("pear");
        assert t.store.count(t.profile,"transactions")==2&&session.snapshot(false,NOW+1500).profit()==90;
        assert t.manualProfile("apple");
        assert t.orders().isEmpty()&&session.stock().size()==1&&session.unitCost("Iron",2)==8;
        assert t.store.count(t.profile,"transactions")==1;
        t.disconnect();
        t.connect("tab");
        t.detect("apple",false);t.detect("pear",false);
        t.receive("[Bazaar] Bought 2x Iron for 16 coins!",NOW+2000,.0125);
        assert t.uncertain()&&session.stock().isEmpty();
        t.detect("apple",false);
        assert t.pendingCount()==0&&session.unitCost("Iron",2)==8;
        t.tabConflict();t.receive(CLAIM,NOW+2500,.0125);
        assert t.pendingCount()==1;
        t.disconnect();t.connect("tab");t.detect("pear",false);
        assert t.pendingCount()==0&&session.stock().isEmpty();
        t.disconnect();
        t.connect("manual");t.detect("apple",false);
        t.receive(BUY,NOW,.0125);t.detect("pear",false);
        t.receive(CLAIM,NOW+500,.0125);
        assert t.manualProfile("apple")&&t.pendingCount()==0;
        assert t.orders().getFirst().claimed==1000&&session.unitCost("Coal",1000)==4;
        t.detect("pear",true);
        assert t.store.count(t.profile,"transactions")==0&&session.stock().isEmpty();
        t.disconnect();
    }
    private static void loadIsolation(OrderTracker t,Settings settings,Session session){
        t.connect("bh10");t.detect("apple",true);
        assert settings.afk.save(plan("Apple"));
        t.receive(BUY,NOW,.0125);t.receive(FULL,NOW+100,.0125);
        t.receive("[Bazaar] Bought 2x Iron for 16 coins!",NOW+200,.0125);
        assert t.slots()==1&&!t.alerts.visible.isEmpty();
        String apple=t.profile;
        var fifo=t.store.list(apple,"stock").getFirst();
        for(boolean stock:List.of(false,true)){
            var broken=stock?new OrderStore.Row(apple,"stock","fifo",NOW,"[{}]"):
                    new OrderStore.Row(apple,"orders","second",1,"{}");
            t.store.put(broken);t.reload();
            assert !t.ready()&&!t.error.isBlank()&&t.orders().isEmpty()&&t.slots()==0;
            assert session.stock().isEmpty()&&settings.afk.saved.isEmpty()&&settings.afk.current==null;
            assert t.alerts.visible.isEmpty()&&t.alerts.notices.isEmpty()&&!t.watching();
            if(stock)t.store.put(fifo);else t.store.delete(apple,"orders","second");
            if(stock)t.receive(CLAIM,NOW+400,.0125);
            t.reload();
            assert t.ready()&&t.orders().size()==1&&session.unitCost("Iron",2)==8;
            assert settings.afk.saved.size()==1&&!t.alerts.notices.isEmpty();
        }
        t.reload();
        assert t.store.count(apple,"transactions")==2&&session.unitCost("Coal",1000)==4;
        var oldCallback=session.onTrade;
        var oldA=t.beginLoad();var dataA=t.store.loadProfile(apple);
        t.detect("pear",true);
        t.receive(BUY,NOW+500,.0125);t.receive(FULL,NOW+600,.0125);
        assert !t.alerts.visible.isEmpty();
        var oldB=t.beginLoad();var dataB=t.store.loadProfile(t.profile);
        t.detect("apple",true);
        var live=t.orders().getFirst();
        t.publish(oldB,dataB);t.publish(oldA,dataA);t.loadFailed(oldB);
        oldCallback.accept(new Session.Trade(false,true,"Old",1,1,NOW+700));
        assert t.profile.equals(apple)&&t.ready()&&t.orders().getFirst()==live&&t.slots()==0;
        assert t.alerts.visible.isEmpty()&&t.store.count(apple,"transactions")==2;
        var backup=t.store.backup();
        var beforeRestore=t.beginLoad();
        t.receive(BUY,NOW+800,.0125);
        t.store.restore(backup);
        t.publish(beforeRestore,dataA);
        assert !t.ready()&&t.orders().isEmpty();
        t.reload();
        assert t.ready()&&t.pendingCount()==0&&t.orders().size()==1;
        t.disconnect();
    }
    private static void protectedPlans(OrderTracker t,Settings settings,Session session){
        t.connect("afktest");t.detect("papaya",true);
        var book=settings.afk;
        var p=plan("Утро");assert book.save(p);
        var replacement=plan("Пересборка");replacement.id=p.id;replacement.origin=book.origin(p,true);
        assert book.save(replacement);
        var stale=plan("Старый расчёт");stale.id=p.id;stale.origin=book.origin(replacement,true);
        t.message(BUY,NOW);
        var order=t.orders().getFirst();
        assert order.planId.equals(p.id)&&!book.matches(stale.origin);
        var stage=book.edit(replacement);stage.status=AfkBook.Status.PLANNED;
        assert book.save(stage)&&stage.unplaced()==0;
        assert !book.canRebuild(stage)&&!book.save(stale);
        stale.origin=book.origin(stage,true);
        assert !book.save(stale);
        var review=book.edit(stage);review.rows.getFirst().manual(900,5,NOW);
        t.receive("[Bazaar] Claimed 100x Coal worth 400 coins bought for 4 each!",NOW+500,.0125);
        assert !book.save(review)&&stage.rows.getFirst().filled==100&&stage.rows.getFirst().manualFilled==null;
        var next=book.edit(stage);next.rows.getFirst().manual(900,5,NOW+600);
        assert book.save(next)&&next.rows.getFirst().displayFill()==100;
        assert t.availableForSale(next,next.rows.getFirst())==100;
        assert book.delete(next)&&order.open()&&order.planId.isEmpty()&&order.historicalPlanId.equals(p.id);
        t.reload();order=t.orders().getFirst();
        assert order.open()&&order.historicalPlanId.equals(p.id)&&book.saved.isEmpty();
        var other=plan("Новый");assert book.save(other)&&t.link(order,other);
        assert other.rows.getFirst().filled==100&&session.unitCost("Coal",100)==4;
        var draft=book.edit(other);
        t.detect("melon",true);
        assert !book.save(draft)&&book.saved.isEmpty();
        t.detect("papaya",true);
        assert !book.save(draft)&&book.saved.getFirst().rows.getFirst().filled==100;
        assert t.orders().getFirst().historicalPlanId.equals(p.id)&&t.store.count(t.profile,"transactions")==1;
    }
    private static void reserves(OrderTracker t,Settings settings,Session session){
        t.detect("lime",true);
        var book=settings.afk;
        var p=plan("Два ордера");assert book.save(p);
        t.message("[Bazaar] Buy Order Setup! 300x Coal for 1,200 coins.",NOW);
        t.message("[Bazaar] Your Buy Order for 300x Coal was filled!",NOW+100);
        t.receive("[Bazaar] Claimed 100x Coal worth 400 coins bought for 4 each!",NOW+500,.0125);
        t.message("[Bazaar] Buy Order Setup! 700x Coal for 2,800 coins.",NOW+1000);
        assert book.used()==2&&p.unplaced()==0;
        t.message("[Bazaar] Cancelled! Refunded 2,800 coins from cancelling Buy Order!",NOW+1500);
        assert p.rows.getFirst().filled==300&&p.unplaced()==2800&&book.used()==1;
        assert t.availableForSale(p,p.rows.getFirst())==100;
        t.message("[Bazaar] Sell Offer Setup! 60x Coal for 300 coins.",NOW+2000);
        assert t.availableForSale(p,p.rows.getFirst())==40&&book.used()==2;
        assert t.clearHistory();t.reload();p=book.saved.getFirst();
        assert t.availableForSale(p,p.rows.getFirst())==40&&book.used()==2&&p.unplaced()==2800;
        // The plan keeps its reservations. After reconnect the HUD awaits fresh slot evidence.
        assert session.unitCost("Coal",100)==4&&t.slots()==0;
        assert t.orders().size()==2&&t.orders().stream().allMatch(o->o.state.equals("UNKNOWN"));
        t.detect("mixed",true);
        p=plan("Flip и обычная выдача");assert book.save(p);
        t.message("[Bazaar] Buy Order Setup! 300x Coal for 1,200 coins.",NOW);
        t.receive("[Bazaar] Claimed 300x Coal worth 1,200 coins bought for 4 each!",NOW+500,.0125);
        t.message("[Bazaar] Buy Order Setup! 700x Coal for 2,800 coins.",NOW+1000);
        t.message("[Bazaar] Your Buy Order for 700x Coal was filled!",NOW+1500);
        t.message("[Bazaar] Order Flipped! 700x Coal for 650 coins of total expected profit.",NOW+2000);
        assert t.orders().getFirst().reserved()&&t.availableForSale(p,p.rows.getFirst())==300;
        assert t.clearHistory();t.reload();p=book.saved.getFirst();
        assert p.rows.getFirst().confirmedClaims()==300&&p.rows.getFirst().archivedFlipped==700;
        assert t.availableForSale(p,p.rows.getFirst())==300;
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("investtracker-ledger-");
        var market=new Market();
        try{
            var settings=new Settings(null);
            var session=new Session();
            try(var t=new OrderTracker(settings,session,market)){
                t.initialize(root);
                profileConflict(t,session);
                loadIsolation(t,settings,session);
                active(t,settings,market);
                delayedClaim(t,settings,session,true);
                delayedClaim(t,settings,session,false);
                claimEdges(t);
                combinedClaims(t,settings,session);
                ambiguity(t,settings);
                splitPortfolio(t,settings,session);
                directFlip(t,session);
                inventory(t,session);
                protectedPlans(t,settings,session);
                reserves(t,settings,session);
            }
            settings=new Settings(null);
            session=new Session();
            try(var t=new OrderTracker(settings,session,market)){
                t.initialize(root);
                reopen(t,settings,session);
            }
        }finally{
            market.close();
            try(var paths=Files.walk(root)){
                for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
        System.out.println("OrderTrackerTest OK");
    }
}
