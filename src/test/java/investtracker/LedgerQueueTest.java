package investtracker;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static investtracker.LedgerQueue.Service.*;

public final class LedgerQueueTest {
    private static final long NOW=1_800_000_000_000L;
    private static final String A="test:apple",B="test:pear";
    private final Market market=new Market();
    private final Settings settings=new Settings(null);
    private final Session session=new Session();
    private final OrderTracker t=new OrderTracker(settings,session,market);
    private final Path dir;
    private int signals;
    LedgerQueueTest(Path dir){this.dir=dir;}
    private void idle()throws Exception{
        idle(t);
    }
    private static void idle(OrderTracker t)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while(t.queue.depth()!=0){
            if(System.nanoTime()>deadline)throw new AssertionError("queue stalled "+t.error);
            t.tick();Thread.sleep(2);
        }
    }
    private static void offlineStartup(Path root)throws Exception{
        var dir=root.resolve("investtracker");
        var market=new Market();
        try{
            for(int run=0;run<2;run++){
                var settings=new Settings(root.resolve("investtracker.properties"));
                try(var tracker=new OrderTracker(settings,new Session(),market)){
                    tracker.start(dir);
                    tracker.disconnect();idle(tracker);
                    assert tracker.ready()&&!settings.afk.readError:tracker.error;
                    assert tracker.profile.equals("local:offline")&&!tracker.observing();
                    assert tracker.orders().isEmpty()&&settings.afk.saved.isEmpty();
                    assert tracker.store.count("local:offline",null)==0;
                    long generation=tracker.generation();
                    tracker.disconnect();tracker.tick();
                    assert tracker.generation()==generation&&tracker.queue.depth()==0;
                    if(run==0){
                        tracker.connect("test");tracker.detect("apple",true);idle(tracker);
                        tracker.receive("[Bazaar] Buy Order Setup! 500x Coal for 2,000 coins.",NOW,.0125);
                        idle(tracker);
                        assert tracker.observing()&&tracker.orders().size()==1;
                        tracker.disconnect();idle(tracker);
                        assert tracker.ready()&&!tracker.observing()&&tracker.orders().isEmpty();
                    }
                    assert tracker.store.count(A,"orders")==1;
                }
            }
            // Invalid schema must still report the original database error.
            try(var db=new org.sqlite.JDBC().connect("jdbc:sqlite:"+dir.resolve("investtracker.db").toUri().toASCIIString(),new Properties());
                var sql=db.createStatement()){
                sql.execute("PRAGMA user_version=999");
            }
            var settings=new Settings(root.resolve("investtracker.properties"));
            try(var tracker=new OrderTracker(settings,new Session(),market)){
                tracker.start(dir);idle(tracker);
                assert !tracker.ready()&&!tracker.loading()&&settings.afk.readError;
                assert tracker.error.contains("Несовместимая версия базы"):tracker.error;
            }
        }finally{market.close();}
    }
    private Connection connection()throws Exception{
        return new org.sqlite.JDBC().connect("jdbc:sqlite:"+dir.resolve("investtracker.db").toUri().toASCIIString(),new Properties());
    }
    private void claim(int n,long ms){
        t.receive("[Bazaar] Claimed "+n+"x Coal worth "+(4*n)+" coins bought for 4 each!",NOW+ms,.0125);
    }
    private void buy(long ms){t.receive("[Bazaar] Buy Order Setup! 500x Coal for 2,000 coins.",NOW+ms,.0125);}
    private void run()throws Exception{
        t.start(dir);t.connect("test");t.detect("apple",true);
        t.alerts.output=n->signals++;
        idle();assert t.ready():t.error;
        buy(1);idle();assert t.orders().size()==1:t.error;
        try(var lock=connection();var s=lock.createStatement()){
            s.execute("BEGIN IMMEDIATE");
            long at=System.nanoTime();
            claim(200,100);claim(300,400);
            assert System.nanoTime()-at<TimeUnit.SECONDS.toNanos(1);
            Thread.sleep(60);t.tick();
            assert session.stock().isEmpty()&&t.orders().getFirst().claimed==0&&signals==0;
            t.detect("pear",true);t.detect("apple",true);
            s.execute("ROLLBACK");
        }
        idle();
        assert t.ready()&&signals==0&&t.store.count(A,"transactions")==2&&t.store.count(B,null)==0:t.error;
        assert session.unitCost("Coal",500)==4&&t.orders().getFirst().claimed==500;
        assert t.store.list(A,"transactions").stream().mapToDouble(r->OrderTracker.JSON.fromJson(r.json(),Session.Trade.class).amount()).sum()==2000;
        Path copy=t.queue.read(OrderStore::backup).get(5,TimeUnit.SECONDS);idle();
        buy(800);idle();
        long rows=t.store.count(A,null);
        try(var db=connection();var s=db.createStatement()){
            s.execute("CREATE TRIGGER reject BEFORE INSERT ON records WHEN NEW.type='stock' BEGIN SELECT RAISE(ABORT,'test'); END");
            claim(200,1000);claim(300,1300);idle();
            assert !t.error.isEmpty()&&signals==0&&t.store.count(A,null)==rows;
            assert t.orders().getFirst().claimed==0&&session.unitCost("Coal",501)<0;
            assert t.queue.service(RESTORE,copy).isCompletedExceptionally();
            s.execute("DROP TRIGGER reject");
        }
        assert t.manualProfile("apple");idle();
        assert t.ready()&&t.store.count(A,"transactions")==4&&session.unitCost("Coal",1000)==4:t.error;
        assert t.orders().getFirst().claimed==500;
        var gate=new CountDownLatch(1);
        t.queue.read(db->{try{gate.await(4,TimeUnit.SECONDS);}catch(InterruptedException e){throw new RuntimeException(e);}return 0;});
        while(t.queue.depth()<LedgerQueue.LIMIT)t.queue.read(db->0);
        t.receive("[Bazaar] Bought 5x Iron for 15 coins!",NOW+1500,.0125);
        assert !t.error.isEmpty()&&t.pendingCount()==1&&session.unitCost("Iron",1)<0;
        gate.countDown();idle();assert t.manualProfile("apple");idle();
        assert t.ready()&&t.store.count(A,"transactions")==5&&session.unitCost("Iron",5)==3:t.error;
        try(var db=connection();var s=db.createStatement()){
            s.execute("BEGIN IMMEDIATE");
            t.receive("[Bazaar] Bought 6x Gold for 30 coins!",NOW+1800,.0125);
            var restored=t.queue.service(RESTORE,copy);
            t.detect("pear",true);
            t.receive("[Bazaar] Bought 3x Iron for 9 coins!",NOW+2000,.0125);
            assert !restored.isDone()&&t.pendingCount()==1;
            s.execute("ROLLBACK");idle();restored.join();
        }
        assert t.profile.equals(B)&&t.store.count(A,"transactions")==2&&t.store.count(B,null)==0;
        assert t.pendingCount()==1&&t.manualProfile("pear");idle();
        assert session.unitCost("Iron",3)==3&&t.store.count(B,"transactions")==1:t.error;
        var reset=t.queue.service(RESET,null);idle();reset.join();
        assert session.stock().isEmpty()&&t.store.count(A,"transactions")==2;
        var clear=t.queue.service(CLEAR,null);idle();clear.join();
        assert t.store.count(B,"transactions")==0&&t.store.count(A,"transactions")==2;
        var book=settings.afk;
        var plan=OrderTrackerTest.plan("Очередь");
        assert book.save(plan)&&book.saved.isEmpty();idle();
        var draft=book.edit(book.saved.getFirst());
        buy(2100);assert !book.save(draft);idle();
        assert !book.save(draft)&&t.orders().getFirst().planId.equals(plan.id);
        assert book.delete(book.saved.getFirst());idle();
        assert book.saved.isEmpty()&&t.orders().getFirst().historicalPlanId.equals(plan.id);
        assert t.store.loadProfile(B).orders.getFirst().planId.isEmpty();
        t.detect("apple",true);idle();
        t.receive("[Bazaar] Bought 1x Gold for 5 coins!",NOW+2500,.0125);
        t.receive("[Bazaar] Bought 2x Iron for 6 coins!",NOW+2800,.0125);
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory("ledger-queue");
        var test=new LedgerQueueTest(dir);
        try{
            offlineStartup(dir.resolve("offline"));
            try{test.run();}finally{test.t.close();test.market.close();}
            try(var db=new OrderStore(dir)){
                assert db.count(A,"transactions")==4;
                var lots=db.loadProfile(A).stock;
                assert lots.size()==4&&lots.containsAll(List.of(
                        new Session.Trade(false,true,"Coal",200,800,0),
                        new Session.Trade(false,true,"Coal",300,1200,0),
                        new Session.Trade(false,true,"Gold",1,5,0),
                        new Session.Trade(false,true,"Iron",2,6,0))):lots;
                assert db.loadProfile(B).stock.isEmpty();
            }
        }finally{
            try(var paths=Files.walk(dir)){
                for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
            }
        }
        System.out.println("LedgerQueueTest OK");
    }
}
