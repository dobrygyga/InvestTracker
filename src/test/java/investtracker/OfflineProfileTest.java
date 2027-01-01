package investtracker;

import java.nio.file.*;
import java.util.Comparator;
import java.util.concurrent.*;

/** BUG-002. Late server responses must never populate the offline profile. */
public final class OfflineProfileTest {
    private static void drain(OrderTracker tracker)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(tracker.queue.depth()>0){
            if(System.nanoTime()>deadline)throw new AssertionError("SQLite queue stalled");
            tracker.tick();Thread.sleep(2);
        }
    }

    private static void offline(OrderTracker t,Settings s,Session session)throws Exception{
        drain(t);
        assert t.ready()&&!t.observing()&&t.profile.equals("local:offline"):t.error;
        assert t.orders().isEmpty()&&session.stock().isEmpty();
        assert s.afk.saved.isEmpty()&&!s.afk.readError;
        assert !s.afk.save(OrderTrackerTest.plan("No server"));
    }

    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("it-offline-switch-");
        var settings=new Settings(root.resolve("investtracker.properties"));
        var session=new Session();
        var market=new Market();
        try(var t=new OrderTracker(settings,session,market)){
            t.start(root.resolve("investtracker"));
            offline(t,settings,session);
            long now=1_800_000_000_000L;
            t.connect("test");
            for(int step=0;step<3;step++){
                String profile=step==1?"pear":"apple";
                t.detect(profile,true);drain(t);
                assert t.observing()&&t.profile.equals("test:"+profile):t.error;
                String item=profile.equals("apple")?"Iron":"Gold";
                if(step<2){
                    assert t.orders().isEmpty()&&settings.afk.saved.isEmpty()&&session.stock().isEmpty();
                    assert settings.afk.save(OrderTrackerTest.plan(profile));drain(t);
                    t.receive("[Bazaar] Buy Order Setup! 500x "+item+" for 2,000 coins.",now++,.0125);
                    t.receive("[Bazaar] Bought 3x "+item+" for 9 coins!",now++,.0125);
                    drain(t);
                }
                assert settings.afk.saved.size()==1&&settings.afk.saved.getFirst().options.name.equals(profile);
                assert t.orders().size()==1&&t.orders().getFirst().item.equals(item);
                assert session.stock().size()==1&&session.unitCost(item,3)==3;
            }
            t.disconnect();offline(t,settings,session);
            // Hold the worker so both profile loads are still pending at disconnect.
            var gate=new CountDownLatch(1);
            var barrier=t.queue.read(db->{
                try{return gate.await(10,TimeUnit.SECONDS);}
                catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
            });
            try{
                t.connect("test");t.detect("apple",true);t.detect("pear",true);
                assert t.loading();
                t.disconnect();
                assert t.loading()&&session.stock().isEmpty()&&settings.afk.saved.isEmpty();
            }finally{gate.countDown();}
            offline(t,settings,session);
            assert barrier.join();
            assert t.store.count("local:offline",null)==0;
            // A malformed row is a real read failure, unlike a healthy empty profile.
            t.queue.read(db->{db.put(new OrderStore.Row("test:bad","orders","bad",1L,"{}"));return true;});
            t.connect("test");t.detect("bad",true);drain(t);
            assert !t.ready()&&!t.error.isBlank()&&settings.afk.readError;
            assert !settings.afk.save(OrderTrackerTest.plan("Blocked"));
            assert t.store.count("test:bad","orders")==1&&t.store.count("test:bad","portfolios")==0;
        }finally{
            market.close();
            try(var files=Files.walk(root)){
                for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
        System.out.println("OfflineProfileTest OK (offline isolation, stale loads, invalid profile)");
    }
}
