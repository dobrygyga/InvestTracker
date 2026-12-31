package investtracker;

import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** No credentials or player data. Shared public snapshots for the panel and order monitor. */
final class Market {
    static final String VERSION="0.3.0-beta.3";
    static final long MAX_AGE=180_000, MAX_AHEAD=90_000;
    static boolean fresh(long stamp,long now){
        return stamp>0&&now>=0&&stamp-now<=MAX_AHEAD&&now-stamp<=MAX_AGE;
    }
    record Options(int quantity,long budget,double tax,double ahFee,String taxSource){}
    // The raw response and its derived estimates are published in one volatile write.
    record Page(long updated, int size, int pages, List<Bazaar.Flip> flips,
                Auctions.Sample bins, Options options,JsonObject raw) {
        boolean old(long now){return !fresh(updated,now);}
        boolean current(long now,Options expected){return !old(now)&&options.equals(expected);}
        Auctions.Quotes quotes(long now,Options expected){
            return current(now,expected)?bins.at(now):Auctions.Quotes.NONE;
        }
    }
    static final class Feed {
        volatile Page page;
        private long newest;
        Page freshPage(long now){
            Page value=page;
            return value==null||value.old(now)?null:value;
        }
        volatile String error="";
        volatile boolean busy;
        private volatile long next;
    }
    final Feed bz=new Feed(), ah=new Feed();
    record Mayor(boolean quad,long expires){}
    volatile Mayor mayor;
    volatile Map<String,ItemIcons.Entry> itemIndex=Map.of();
    volatile Map<String,String> itemNames=Map.of();
    private long itemRetry;
    private long mayorNext;
    interface Loader {JsonObject load(String path) throws Exception;}
    private final LongSupplier clock;
    private final Loader loader;
    private final Executor worker;
    Market(){
        clock=System::currentTimeMillis;loader=this::get;
        worker=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("InvestTracker-API").factory());
    }
    Market(LongSupplier clock,Loader loader){
        this.clock=clock;this.loader=loader;worker=Runnable::run;
    }
    private HttpClient http;
    private volatile boolean loadingMayor;

    private JsonObject get(String path) throws Exception {
        if(http==null) http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(9))
                .version(HttpClient.Version.HTTP_1_1).build();
        var request=HttpRequest.newBuilder(URI.create("https://api.hypixel.net/v2/"+path))
            .timeout(Duration.ofSeconds(18)).header("User-Agent","InvestTracker/"+VERSION+" (Fabric)").GET().build();
        var res=http.send(request,HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if(res.statusCode()!=200)throw new IOException("HTTP "+res.statusCode());
        return JsonParser.parseString(res.body()).getAsJsonObject();
    }
    private JsonObject load(String path)throws Exception{
        JsonObject o=loader.load(path);
        if(o==null||!new JsonPrimitive(true).equals(o.get("success")))throw new IOException("API");
        return o;
    }

    static boolean quadrupled(JsonObject mayor){
        for(var p:mayor.getAsJsonArray("perks"))if(quadPerk(p.getAsJsonObject()))return true;
        if(mayor.has("minister") && mayor.get("minister").isJsonObject()){
            var minister=mayor.getAsJsonObject("minister");
            if(minister.has("perk") && minister.get("perk").isJsonObject())
                return quadPerk(minister.getAsJsonObject("perk"));
        }
        return false;
    }
    private static boolean quadPerk(JsonObject perk) {
        return perk.has("name") && perk.get("name").getAsString().toUpperCase(Locale.ROOT).contains("QUAD TAXES");
    }
    Session.Tax tax(Settings s){
        Mayor value=mayor;
        boolean known=value!=null&&clock.getAsLong()<value.expires;
        return s.observedTax(known&&value.quad,known);
    }
    Options options(Settings s){
        var tax=tax(s);
        return new Options(s.quantity,s.budget,tax.rate(),s.ahFee/100d,tax.source());
    }
    Feed feed(boolean auction){return auction?ah:bz;}

    // Called on client tick. Parameter changes can re-price a cached snapshot offline.
    void tick(boolean auction,Settings settings,long now) {
        Feed f=feed(auction);
        Options opt=options(settings);
        boolean request=now>=f.next;
        if(!f.busy && (request || f.page!=null && !f.page.options().equals(opt))) {
            f.busy=true;
            if(request) f.next=now+(auction?90_000:30_000);
            worker.execute(()->{
                try {
                    Page previous=f.page;
                    JsonObject raw=previous==null?null:previous.raw;
                    if(request){
                        try {
                            JsonObject o=load(auction?"skyblock/auctions?page=0":"skyblock/bazaar");
                            var value=o.getAsJsonPrimitive("lastUpdated");
                            if(!value.isNumber())throw new IOException("timestamp");
                            long stamp=value.getAsBigDecimal().longValueExact();
                            if(!fresh(stamp,clock.getAsLong())||stamp<f.newest||
                                (auction ? !o.get("auctions").isJsonArray() : !o.get("products").isJsonObject()))
                                    throw new IOException("timestamp");
                            raw=o;
                            f.error="";
                        }catch(Exception e){
                            f.error=e.getMessage()!=null && e.getMessage().startsWith("HTTP ") ?
                                e.getMessage():"Нет свежего ответа";
                            f.next=clock.getAsLong()+120_000;
                        }
                    }
                    if(raw!=null&&(previous==null||previous.raw!=raw||!previous.options.equals(opt))){
                        Page result=analyze(raw,auction,opt,clock.getAsLong());
                        f.newest=result.updated;
                        f.page=result;
                    }
                }catch(RuntimeException invalid){
                    f.error="Формат данных изменился";
                    f.page=null;
                }finally{f.busy=false;}
            });
        }
        if(settings.derpy==0 && !loadingMayor && now>=mayorNext){
            mayorNext=now+300_000;
            loadingMayor=true;
            worker.execute(()->{
                try {
                    mayor=new Mayor(quadrupled(load("resources/skyblock/election").getAsJsonObject("mayor")),mayorNext);
                } catch(Exception e){mayor=null;} finally{loadingMayor=false;}
            });
        }
        // One shared catalogue for Bazaar, auction NBT IDs and chat display names.
        // Never block a render on the network or issue a request per icon.
        if(itemIndex.isEmpty() && now>=itemRetry){
            itemRetry=now+600_000;
            worker.execute(()->{
                try {
                    JsonObject catalogue=load("resources/skyblock/items");
                    itemIndex=ItemIcons.index(catalogue);
                    var names=new HashMap<String,String>();
                    for(var row:catalogue.getAsJsonArray("items")){
                        var item=row.getAsJsonObject();
                        if(item.has("name")&&item.has("id"))
                            names.put(item.get("id").getAsString(),item.get("name").getAsString().replaceAll("§.",""));
                    }
                    itemNames=Map.copyOf(names);
                }
                catch(Exception ignored){ /* Local sprites still work offline. */ }
            });
        }
    }
    static Page analyze(JsonObject raw,boolean auction,Options opt){
        return analyze(raw,auction,opt,System.currentTimeMillis());
    }
    static Page analyze(JsonObject raw,boolean auction,Options opt,long now){
        long stamp=raw.get("lastUpdated").getAsLong();
        if(auction) return new Page(stamp,raw.getAsJsonArray("auctions").size(),
            raw.get("totalPages").getAsInt(),List.of(),Auctions.prepare(raw,opt.budget,opt.ahFee,now),opt,raw);
        return new Page(stamp,raw.getAsJsonObject("products").size(),1,
            Bazaar.analyze(raw,opt.quantity,opt.tax,opt.budget),Auctions.Sample.EMPTY,opt,raw);
    }
    void close(){if(worker instanceof ExecutorService service)service.shutdownNow();}
}
