package investtracker;

import java.nio.file.*;
import java.util.*;
import static investtracker.OrderTracker.JSON;

/** BH19–22. Synthetic prices, no market or player data required. */
public final class AccountingTest {
    private final Path dir;
    private final Market market=new Market();
    private final Settings settings=new Settings(null);
    private Session session;
    private OrderTracker t;
    private long now=1_800_000_000_000L;
    AccountingTest(Path dir){this.dir=dir;}
    private void open(String name){
        if(t!=null)t.close();
        session=new Session();t=new OrderTracker(settings,session,market);
        t.initialize(dir);t.connect("test");t.detect(name,true);
        assert t.ready():t.error;
    }
    private void send(String line){
        t.receive("[Bazaar] "+line,now+=500,.0125);
        assert t.error.isEmpty():t.error;
    }
    private Session.Trade last(){
        return JSON.fromJson(t.store.list(t.profile,"transactions",1).getFirst().json(),Session.Trade.class);
    }
    private void tax()throws Exception{
        for(boolean instant:List.of(true,false)){
            String name=instant?"instant":"claim";
            open(name);send("Bought 100x Coal for 1,000 coins!");
            if(instant)send("Sold 100x Coal for 1,200 coins!");
            else{
                send("Sell Offer Setup! 100x Coal for 1,200 coins.");
                send("Claimed 1,185 coins from selling 100x Coal at 12 each!");
                assert t.orders().getFirst().realized==185;
            }
            var trade=last();
            assert trade.amount()==1185&&trade.net()==1185&&trade.profit()==185&&trade.roi()==18.5:trade;
            assert trade.gross()==1200;
            assert instant?trade.taxRate()==.0125:
                    trade.taxRate()==null&&trade.taxSource().equals("ALREADY_NET");
            assert !trade.estimated()&&session.snapshot(now).money().confirmed()==185;
            session.setBazaarTax(.05);
            open(name);
            assert last().equals(trade)&&session.snapshot(now).profit()==185;
            assert session.history().getFirst().contains("18.50%")&&session.history().size()==2;
            for(boolean csv:List.of(false,true)){
                var data=Files.readString(t.store.export(t.profile,"transactions",0,csv));
                assert data.contains("1185")&&data.contains("18.5")&&data.contains(trade.taxSource());
            }
        }
        open("early");
        send("Bought 100x Coal for 1,000 coins!");
        send("Claimed 1,185 coins from selling 100x Coal at 12 each!");
        open("early");
        send("Sell Offer Setup! 100x Coal for 1,200 coins.");
        var sale=t.orders().getFirst();
        assert sale.netReceived==1185&&sale.realized==185&&sale.consumedCost==1000;
        assert t.store.count(t.profile,"transactions")==2&&session.snapshot(now).profit()==185;
        open("unknownrate");
        send("Bought 100x Coal for 1,000 coins!");
        t.receive("[Bazaar] Sold 100x Coal for 1,200 coins!",now+=500,settings.observedTax(false,false));
        assert last().estimated()&&session.snapshot(now).money().confirmed()==0;
        open("rounded");
        send("Bought 100x Coal for 1k coins!");open("rounded");
        send("Sold 100x Coal for 1,200 coins!");
        assert last().estimated()&&session.snapshot(now).estimated();
        open("net");
        send("Bought 100x Coal for 1,000 coins!");
        send("Claimed 1.2k coins from selling 100x Coal at 12 each!");
        assert last().estimated()&&last().amount()==1200&&last().profit()==200&&last().rawAmount().equals("1.2k");
    }
    private void startFlip(String profile,boolean reset){
        open(profile);
        if(!reset)send("Bought 100x Coal for 200 coins!");
        send("Buy Order Setup! 100x Coal for 400 coins.");
        send("Your Buy Order for 100x Coal was filled!");
        send("Order Flipped! 100x Coal for 99 coins of total expected profit.");
        assert t.store.count(t.profile,"transactions")== (reset?1:2);
        assert session.snapshot(now).profit()==0;
        assert session.unitCost("Coal",101)<0;
        if(reset)t.resetSession();
        open(profile);
        if(reset)send("Bought 100x Coal for 600 coins!");
    }
    private void flip(){
        startFlip("full",false);
        send("Claimed 500 coins from selling 100x Coal at 5 each!");
        assert last().profit()==100&&last().basis()==400:last();
        open("full");
        assert session.snapshot(now).profit()==100&&session.snapshot(now).invested()==200;
        assert session.unitCost("Coal",100)==2;
        startFlip("partial",false);
        send("Claimed 200 coins from selling 40x Coal at 5 each!");
        open("partial");send("Cancelled! Returned 60x Coal from cancelling Sell Offer!");
        open("partial");
        assert session.snapshot(now).profit()==40&&session.snapshot(now).invested()==440;
        assert session.unitCost("Coal",100)==2&&session.unitCost("Coal",160)==2.75;
        startFlip("other",false);
        send("Sold 100x Coal for 400 coins!");
        assert last().basis()==200&&session.unitCost("Coal",1)<0;
        send("Claimed 500 coins from selling 100x Coal at 5 each!");
        assert last().profit()==100;
        for(int n:new int[]{0,40,100}){
            String name="reset"+n;
            startFlip(name,true);
            if(n>0)send("Claimed "+(5*n)+" coins from selling "+n+"x Coal at 5 each!");
            if(n<100)send("Cancelled! Returned "+(100-n)+"x Coal from cancelling Sell Offer!");
            open(name);
            var s=session.snapshot(now);
            assert session.unitCost("Coal",100)==6&&session.unitCost("Coal",101)<0;
            assert s.invested()==600&&s.profit()==0&&s.money().unpriced()==5*n:s;
            assert t.orders().stream().anyMatch(o->o.reserved()&&o.basisReset&&(n==100||o.needsReview));
            if(n>0)assert last().profit()==null&&last().basis()==null;
        }
    }
    private void auction(){
        open("auction");
        send("Bought 2x 64x Coal for 200 coins!");
        for(int price:List.of(100,200))t.receive("You purchased 64x Coal for "+price+" coins!",now+=500,.0125);
        t.receive("You collected 300 coins from selling 64x Coal to Alex in an auction!",now+=500,.0125);
        assert last().quantity()==1&&last().estimated()&&last().missingFees()&&last().profit()==200:last();
        assert session.snapshot(false,now).invested()==200&&session.snapshot(true,now).invested()==200;
        t.receive("You collected 400 coins from selling Other to Alex in an auction!",now+=500,.0125);
        assert last().profit()==null&&session.snapshot(true,now).money().unpriced()==400;
        open("auction");assert session.snapshot(true,now).estimated();
        assert t.clearHistory();open("auction");
        assert session.stock().size()==2&&session.snapshot(now).invested()==400&&session.snapshot(now).profit()==0;
        t.resetSession();open("auction");assert session.stock().isEmpty();
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory("accounting-");
        var a=new AccountingTest(dir);
        try{a.tax();a.flip();a.auction();}
        finally{
            if(a.t!=null)a.t.close();
            a.market.close();
            try(var paths=Files.walk(dir)){
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
        System.out.println("AccountingTest OK");
    }
}
