package investtracker;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import static investtracker.OrderParser.*;
import static investtracker.OrderParser.Kind.*;

public final class OrderParserTest {
    public static void main(String[] args) throws Exception {
        var buy=message("§6[Bazaar] §aBuy Order Setup! §e2,000x Enchanted Iron Ingot for 12,400 coins.");
        assert buy.kind()==SETUP && buy.buy() && buy.quantity()==2000 && buy.coins()==12400 && buy.price()==6.2;
        var sell=message("[Bazaar] Sell Offer Setup! 447,199x Spider Essence for 486,999,711 coins.");
        assert !sell.buy() && sell.price()==1089;
        assert message("[Bazaar] Buy Order Setup! 3x Iron for 100 coins.").price()==-1;
        assert message("[Bazaar] Buy Order Setup! 1x Coal for 5k coins.").price()==-1;
        var filled=message("[Bazaar] Your Sell Offer for 2,000x Enchanted Iron Ingot was filled!");
        assert filled.kind()==FILLED && !filled.buy() && filled.filled()==2000 && filled.claimed()==-1;
        var sold=message("[Bazaar] Claimed 19.75 coins from selling 2x Iron at 10 each!");
        assert sold.kind()==CLAIM && !sold.buy() && sold.price()==10 && sold.coins()==19.75;
        var claimed=message("[Bazaar] Claimed 24x Nessie Shard worth 4.8M coins bought for 202k each!");
        assert claimed.kind()==CLAIM && claimed.buy() && claimed.quantity()==24 && claimed.coins()==4800000 && claimed.price()==-1;
        var cancel=message("[Bazaar] Cancelled! Refunded 40 coins from cancelling Buy Order!");
        assert cancel.kind()==CANCEL && cancel.buy() && cancel.item().isEmpty();
        assert message("[Bazaar] Cancelled! Refunded 4k coins from cancelling Buy Order!")==null;
        assert message("[Bazaar] Cancelled! Returned 10x Coal from cancelling Sell Offer!").kind()==CANCEL;
        var flipped=message("[Bazaar] Order Flipped! 500x Coal for 200.1 coins of total expected profit.");
        assert flipped.kind()==FLIP && flipped.coins()<0 && flipped.price()<0;
        for(String bad:List.of("Player: [Bazaar] Your Buy Order for 1x Coal was filled!",
                "[Bazaar] Buy Order Setup! 1x Coal for 0 coins.",
                "[Bazaar] Buy Order Setup! 0x Coal for 10 coins.",
                "[Bazaar] Buy Order Setup! 1,01x Coal for 10 coins.",
                "[Bazaar] Buy Order Setup! 1x Coal for 999999999999999999999 coins.",
                "[Bazaar] Your Buy Order for 999999999999999999x Coal was filled!",
                "[Bazaar] Your Buy Order for 1x Coal was filled! extra","[Bazaar] Sold 20x Coal for 50 coins!"))
            assert message(bad)==null:bad;
        assert profile("§aProfile: §6Lime ♲").equals("lime");
        assert profile("You are playing on profile: Kiwi (Co-op)").equals("kiwi");
        assert profile("Player: Profile: Kiwi").isEmpty();
        assert profile("§aProfile: Mystery Fruit").equals("mystery fruit");
        assert !isOrders("Bazaar ➜ Coal") && !isOrders("Order options");
        assert isOrders("§8Co-op Bazaar Orders") && isOrders("Your Bazaar Orders (1/2)");
        var lines=List.of("Order amount: 1,500x","Price per unit: 5,200.1 coins",
                "§aFilled: §e37/1.5k (2.5%)","You have 20 items to claim!","By: [MVP+] Alex");
        var item=row("Co-op Bazaar Orders","§a§lBUY §eGold",lines,12,"Alex");
        assert item.kind()==SNAPSHOT && item.buy() && item.slot()==12 && item.quantity()==1500;
        assert item.price()==5200.1 && item.filled()==37 && item.claimed()==17 && item.claimable()==20;
        assert !item.equals(row("Co-op Bazaar Orders","BUY Gold",lines,13,"Alex"));
        assert row("Co-op Bazaar Orders","BUY Gold",lines,12,"Steve")==null;
        assert row("Your Bazaar Orders","SELL Gold",lines,12,"Alex")==null;
        assert row("Chest","BUY Gold",lines,12,"Alex")==null;
        assert row("Your Bazaar Orders","BUY Gold",List.of("Order amount: 15x","Price per unit: 10 coins",
                "Filled: 5/11 (45.5%)"),0,"Alex")==null;
        var offer=List.of("Offer amount: 1,899x","Price per unit: 10 coins");
        assert row("Your Bazaar Orders","SELL Iron",offer,10,"Alex").filled()==-1;
        assert row("Co-op Bazaar Orders","SELL Iron",offer,10,"Alex")==null;
        assert row("Manage Orders","SELL Iron",offer,10,"Alex")==null;
        var partial=List.of(offer.get(0),offer.get(1),"Filled: 1.2k/1.9k (63%)");
        var uncertain=row("Your Bazaar Orders","SELL Iron",partial,10,"Alex");
        assert uncertain.filled()==-1 && uncertain.approximate()==1200;
        assert row("Your Bazaar Orders","SELL Iron",List.of(offer.get(0),offer.get(1),
                "Filled: 1.9k/1.9k 100%!"),10,"Alex").filled()==1899;
        assert row("Your Bazaar Orders","SELL Iron",List.of(offer.get(0),offer.get(1),
                "Filled: unknown"),10,"Alex")==null;
        ownership();
        observations();
        System.out.println("OrderParserTest OK (chat, profiles, order lore, BH03-BH05)");
    }

    private static final String PERSONAL="Your Bazaar Orders (1/2)";
    private static Event read(boolean buy,String... fields){
        var lore=new ArrayList<>(List.of((buy?"Order":"Offer")+" amount: 100x","Price per unit: 4 coins"));
        lore.addAll(List.of(fields));
        return row(PERSONAL,(buy?"BUY":"SELL")+" Coal",lore,2,"Alex");
    }

    private static void ownership(){
        for(String title:List.of(PERSONAL,"Co-op Bazaar Orders","Manage Orders","Bazaar Orders")){
            var lore=new ArrayList<>(List.of("Order amount: 100x","Price per unit: 4 coins"));
            assert (row(title,"BUY Coal",lore,0,"Alex")!=null)==title.equals(PERSONAL);
            lore.add("By: [MVP+] aLeX");
            assert row(title,"BUY Coal",lore,0,"Alex")!=null;
            assert row(title,"BUY Coal",lore,0,"Sam")==null;
            assert row(title,"??? Coal",lore,0,"Alex")==null;
            lore.add("By: Sam");
            assert row(title,"BUY Coal",lore,0,"Alex")==null;
        }
        assert read(false,"by: Sam")==null;
        assert read(true,"By: ???")==null;
        assert read(true,"Claimed: 3x","Claimed: 8x")==null;
    }

    private static void observations() throws Exception {
        var root=Files.createTempDirectory("investtracker-observation-");
        var market=new Market();
        var session=new Session();
        try(var tracker=new OrderTracker(new Settings(null),session,market)){
            tracker.initialize(root);
            tracker.connect("test");
            for(boolean buy:List.of(true,false)){
                tracker.detect(buy?"apple":"pear",true);
                Event missing=read(buy),zero=read(buy,"Filled: 0/100 (0%)");
                assert missing.filled()==-1 && missing.fillPrecision()==Precision.UNKNOWN;
                assert zero.filled()==0 && zero.fillPrecision()==Precision.EXACT;
                assert read(buy,"Claimed: 0x","You have 0 items to claim!").filled()==0;
                assert read(buy,"Claimed: 0x").filled()==-1;
                assert read(buy,"You have 0 items to claim!").filled()==-1;
                tracker.scan(List.of(missing),100);
                tracker.reload();
                var o=tracker.orders().getFirst();
                assert o.filled==-1 && o.needsReview && o.claimed==-1;
                tracker.scan(List.of(zero),200);
                assert o.filled==0 && !o.needsReview;
                tracker.scan(List.of(read(buy,"Filled: 20/100")),300);
                tracker.scan(List.of(missing),400);
                assert o.filled==20 && o.needsReview && OrderPanel.amount(o).equals("≥20 / 100");
                tracker.reload();
                o=tracker.orders().getFirst();
                assert o.filled==20 && o.needsReview && o.updated==400;
                var rounded=read(buy,"Filled: 0.1k/100");
                assert rounded.fillPrecision()==Precision.APPROXIMATE && rounded.filled()==-1;
                tracker.scan(List.of(rounded),500);
                assert o.filled==20 && o.needsReview && o.reading.filled().equals("0.1k");
                tracker.scan(List.of(read(buy,"Filled: 20/100")),600);
                assert o.filled==20 && !o.needsReview;
                var lower=read(buy,"Claimed: 25x");
                assert lower.fillPrecision()==Precision.MINIMUM && lower.minimum()==25;
                tracker.scan(List.of(lower),700);
                assert o.filled==25 && o.claimed==25 && o.needsReview;
                tracker.scan(List.of(read(buy,"Filled: 80/100","Claimed: 70x")),800);
                assert !o.needsReview;
                tracker.scan(List.of(read(buy,"Filled: 50/100")),900);
                assert o.filled==80 && o.claimed==70 && o.needsReview;
                assert tracker.alerts.notices.stream().anyMatch(n->n.kind==Alerts.Kind.SYNC);
                var side=buy?"BUY":"SELL";
                for(String field:List.of("Claimed: 1,000x","You have 1,000 items to claim!")){
                    var bad=List.of((buy?"Order":"Offer")+" amount: 1,000x","Price per unit: 4 coins",
                            "Filled: 0.1k/1k",field);
                    assert row(PERSONAL,side+" Coal",bad,2,"Alex")==null;
                }
                assert read(buy,"Filled: 101/100")==null;
                assert read(buy,"Filled: 20/100","Claimed: 30x")==null;
                assert read(buy,"Filled: 20/100","Claimed: 12x","You have 9 items to claim!")==null;
                assert tracker.error.isEmpty():tracker.error;
            }
            money(tracker,session);
        }finally{
            market.close();
            try(var paths=Files.walk(root)){
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
    }

    private static void money(OrderTracker t,Session session){
        t.detect("lemon",true);
        t.message("[Bazaar] Buy Order Setup! 100x Coal for 1,230 coins.",100);
        String line="[Bazaar] Claimed 100x Coal worth 1.2k coins bought for 12.3 each!";
        String conflict=line.replace("1.2k","1.1k");
        assert message(conflict).moneyPrecision()==Precision.CONFLICT;
        assert message(line.replace("1.2k","1,231")).moneyPrecision()==Precision.CONFLICT;
        for(String total:List.of("400","0.4k")){
            var impossible=message("[Bazaar] Claimed 100x Coal worth "+total+" coins bought for 1.2k each!");
            assert impossible.moneyPrecision()==Precision.CONFLICT && impossible.purchaseCost()<0;
        }
        assert message("[Bazaar] Claimed 24x Coal worth 4.8M coins bought for 202k each!")
                .moneyPrecision()==Precision.APPROXIMATE;
        assert message(line).moneyPrecision()==Precision.APPROXIMATE;
        assert message(line).purchaseCost()==1230;
        t.message(conflict,200);session.accept(conflict,200);
        assert t.orders().getFirst().filled==0 && session.stock().isEmpty();
        assert t.alerts.notices.stream().anyMatch(n->n.kind==Alerts.Kind.SYNC);
        t.message(line,400);session.accept(line,400);
        assert session.unitCost("Coal",100)==12.3;
        t.reload();
        var event=t.events(t.orders().getFirst().id).getFirst();
        assert event.time()==400 && event.source().equals("Получение");
        assert event.numbers().coins().equals("1.2k") && event.numbers().unit().equals("12.3");
        assert event.moneyPrecision()==Precision.APPROXIMATE;
        assert !OrderTracker.JSON.toJson(event).contains("[Bazaar]");
    }
}
