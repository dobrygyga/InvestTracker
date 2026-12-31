package investtracker;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.http.HttpTimeoutException;

/** BH26–27. Drive the real scheduler with local responses and a fixed clock. */
public final class MarketTest {
    private static final long START=1_800_000_000_000L;
    private long now=START;
    private int bz,ah,elections,items;
    private final Settings settings=new Settings(null);
    private final Market market=new Market(()->now,this::load);
    private JsonObject load(String path)throws Exception{
        if(path.endsWith("election")){
            elections++;
            if(elections!=2)throw new HttpTimeoutException("mayor");
            return json("""
                {"success":true,"mayor":{"perks":[{"name":"QUAD TAXES"}]}}
                """);
        }
        if(path.endsWith("items")){
            items++;
            return json("{\"success\":true,\"items\":[]}");
        }
        if(path.endsWith("bazaar")){
            bz++;
            if(bz==3)throw new HttpTimeoutException("offline");
            JsonObject data=json("{\"success\":true,\"products\":{}}");
            data.addProperty("lastUpdated",bz==2?START-1:now);
            if(bz==4)data.addProperty("products",false);
            return data;
        }
        assert path.endsWith("auctions?page=0");
        ah++;
        var data=json("{\"success\":true,\"auctions\":[],\"totalPages\":1}");
        data.addProperty("lastUpdated",ah==1?START+90000:ah==3?START+89999:now);
        if(ah==2)data.remove("totalPages"); // exception during analysis
        return data;
    }
    private static JsonObject json(String value){return JsonParser.parseString(value).getAsJsonObject();}
    private void tick(boolean auction,long offset){
        now=START+offset;market.tick(auction,settings,now);
    }
    private void bazaar(){
        tick(false,0);
        var initial=market.bz.page;
        assert initial.current(now,market.options(settings))&&!market.tax(settings).known();
        assert elections==1&&items==1&&market.itemIndex.isEmpty();
        tick(false,29999);assert bz==1;
        tick(false,30000);assert bz==2&&market.bz.page==initial&&!market.bz.error.isEmpty();
        settings.quantity++;settings.level=1;settings.levelConfirmed=true;
        tick(false,30001);
        var revised=market.bz.page;
        assert bz==2&&revised!=initial&&revised.raw()==initial.raw()&&revised.updated()==START;
        assert revised.options().tax()==settings.tax(false)&&!market.tax(settings).known();
        assert !initial.current(now,market.options(settings))&&revised.current(now,market.options(settings));
        tick(false,149999);assert bz==2;
        tick(false,150000);assert bz==3&&market.bz.page==revised;
        tick(false,180000);assert market.bz.freshPage(now)==revised;
        tick(false,180001);assert market.bz.freshPage(now)==null;
        settings.budget++;tick(false,269999);
        assert bz==3&&market.bz.page.updated()==START&&market.bz.freshPage(now)==null;
        tick(false,270000);assert bz==4&&!market.bz.error.isEmpty();
        tick(false,299999);assert elections==1;
        tick(false,300000);assert elections==2&&market.tax(settings).known();
        tick(false,300001);assert market.bz.page.options().tax()==settings.tax(true)&&market.bz.page.old(now);
        tick(false,389999);assert bz==4;
        tick(false,390000);assert bz==5&&market.bz.error.isEmpty()&&market.bz.page.updated()==now;
        tick(false,599999);assert items==1&&elections==2;
        tick(false,600000);assert items==2&&elections==3&&!market.tax(settings).known();
        assert market.tax(settings).rate()==settings.tax(false);
    }
    private void auction(){
        tick(true,0);assert market.ah.freshPage(now)!=null;
        tick(true,89999);assert ah==1;
        tick(true,90000);assert ah==2&&market.ah.page==null&&!market.ah.error.isEmpty();
        tick(true,179999);assert ah==2;
        tick(true,180000);assert ah==3&&market.ah.page==null; // regression after error
        tick(true,299999);assert ah==3;
        tick(true,300000);assert ah==4&&market.ah.freshPage(now)!=null;
    }
    public static void main(String[] args){
        assert Market.fresh(START+90000,START)&&!Market.fresh(START+90001,START);
        assert Market.fresh(START-180000,START)&&!Market.fresh(START-180001,START);
        assert !Market.fresh(0,START);
        new MarketTest().bazaar();new MarketTest().auction();
        System.out.println("MarketTest OK");
    }
}
