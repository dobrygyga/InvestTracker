package investtracker;

import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** BH36: exercise client-facing calls while the worker owns the SQLite monitor. */
public final class LedgerIntegrationTest {
    private static final long T=1_800_000_000_000L;
    private static final String A="test:apple",B="test:pear";
    private final Settings settings=new Settings(null);
    private final Session session=new Session();
    private final CountDownLatch network=new CountDownLatch(1),release=new CountDownLatch(1);
    private final Market market=new Market(()->T,path->{
        network.countDown();
        await(release);
        throw new java.io.IOException("offline fixture");
    });
    private final OrderTracker t=new OrderTracker(settings,session,market);

    private static void await(CountDownLatch latch){
        try{if(!latch.await(12,TimeUnit.SECONDS))throw new AssertionError("client waited on blocked worker");}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    private void idle()throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(t.queue.depth()>0){
            if(System.nanoTime()>end)throw new AssertionError("stalled: "+t.error);
            t.tick();Thread.sleep(2);
        }
    }
    private void claim(int n,long offset){
        t.receive("[Bazaar] Claimed "+n+"x Coal worth "+4*n+" coins bought for 4 each!",T+offset,.0125);
    }
    private void combined()throws Exception{
        var ui=new Dashboard(settings,session,market,()->{},t);
        var image=new BufferedImage(Dashboard.W,Dashboard.H,BufferedImage.TYPE_INT_ARGB);
        var exporting=new CountDownLatch(1);
        // The injected loader runs synchronously. Drive it on a separate thread
        // so no HTTP client, credentials or live prices are needed.
        var request=CompletableFuture.runAsync(()->market.tick(false,settings,T));
        var export=t.queue.read(db->{
            synchronized(db){
                exporting.countDown();
                await(release);
                return db.export(A,false);
            }
        });
        try{
            await(network);await(exporting);
            ui.go(Dashboard.DATA);ui.render(image,null,-1,-1,T);
            assert t.queue.depth()>=2;
            claim(200,100);claim(300,400);
            t.detect("pear",true);
            t.receive("[Bazaar] Bought 3x Iron for 9 coins!",T+600,.0125);
            ui.render(image,null,-1,-1,T+600);
            t.detect("apple",true);t.tick();
            assert t.loading()&&session.stock().isEmpty()&&!request.isDone()&&!export.isDone();
        }finally{release.countDown();}
        idle();request.get(5,TimeUnit.SECONDS);
        var data=JsonParser.parseString(Files.readString(export.get(5,TimeUnit.SECONDS))).getAsJsonArray();
        assert !data.isEmpty();
        for(var element:data){
            var row=element.getAsJsonObject();
            assert row.get("profile").getAsString().equals(A)&&!row.get("type").getAsString().equals("transactions");
        }
        assert t.ready()&&t.profile.equals(A)&&t.pendingCount()==0:t.error;
        assert t.store.count(A,"transactions")==2&&t.store.count(B,"transactions")==1;
        assert session.unitCost("Coal",500)==4&&session.unitCost("Iron",1)<0;
        ui.render(image,null,-1,-1,T+1000);idle();
    }
    private void timeout(Path dir)throws Exception{
        String url="jdbc:sqlite:"+dir.resolve("investtracker.db").toUri().toASCIIString();
        try(var db=new org.sqlite.JDBC().connect(url,new Properties());var sql=db.createStatement()){
            sql.execute("BEGIN IMMEDIATE");
            claim(100,1600);
            idle(); // keep the external lock beyond SQLite's busy_timeout
            assert !t.error.isBlank()&&session.unitCost("Coal",501)<0;
            assert t.store.count(A,"transactions")==2;
            sql.execute("ROLLBACK");
        }
        assert t.manualProfile("apple");idle();
        assert t.ready()&&session.unitCost("Coal",600)==4&&t.store.count(A,"transactions")==3:t.error;
    }
    private void overflow()throws Exception{
        var blocked=new CountDownLatch(1);
        var gate=t.queue.read(db->{await(blocked);return true;});
        try{
            while(t.queue.depth()<LedgerQueue.LIMIT)t.queue.read(db->0);
            claim(50,2100);
            assert t.queue.depth()==LedgerQueue.LIMIT&&!t.error.isBlank()&&t.pendingCount()==1;
            assert session.unitCost("Coal",601)<0;
        }finally{blocked.countDown();}
        idle();assert gate.join();
        assert t.manualProfile("apple");idle();
        assert t.ready()&&t.pendingCount()==0&&session.unitCost("Coal",650)==4:t.error;
    }
    private void run(Path dir)throws Exception{
        try{
            t.start(dir);t.connect("test");t.detect("apple",true);idle();
            t.receive("[Bazaar] Buy Order Setup! 1,000x Coal for 4,000 coins.",T,.0125);idle();
            combined();timeout(dir);overflow();
            claim(75,2600); // close must drain the last accepted write without another tick
        }finally{release.countDown();t.close();market.close();}
        try(var db=new OrderStore(dir)){
            var apple=db.loadProfile(A);var pear=db.loadProfile(B);
            assert apple.orders.size()==1&&apple.orders.getFirst().claimed==725;
            assert apple.transactions.size()==5&&apple.stock.stream().mapToInt(Session.Trade::quantity).sum()==725;
            assert apple.transactions.values().stream().mapToDouble(Session.Trade::amount).sum()==2900;
            assert pear.orders.isEmpty()&&pear.stock.size()==1&&pear.stock.getFirst().item().equals("Iron");
            assert pear.stock.getFirst().quantity()==3&&pear.stock.getFirst().amount()==9;
        }
    }
    public static void main(String[] args)throws Exception{
        var root=Files.createTempDirectory("it-bh36");
        try{new LedgerIntegrationTest().run(root);}
        finally{
            try(var files=Files.walk(root)){
                for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
        System.out.println("LedgerIntegrationTest OK (blocked export, API, A/B/A, timeout, overflow, cold restart)");
    }
}
