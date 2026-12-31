package investtracker;

import com.google.gson.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import static investtracker.OrderTracker.JSON;

/** Domain checks shared by v1 startup, backup restore and legacy portfolio import. */
final class OrderRecords {
    private OrderRecords(){}
    private static void require(boolean ok){
        if(!ok)throw new IllegalArgumentException("Invalid v1 record");
    }
    private static void fields(JsonObject data,String... names){
        for(String name:names)require(data.has(name)&&!data.get(name).isJsonNull());
    }
    // Gson alone coerces "12" to 12, accepts string booleans and can truncate integers.
    // Compare supplied values with the decoded representation, allowing omitted v1 fields.
    private static void types(JsonElement raw,JsonElement decoded){
        if(raw.isJsonObject()){
            var target=decoded.getAsJsonObject();
            for(var entry:raw.getAsJsonObject().entrySet()){
                var value=target.get(entry.getKey());
                if(value!=null)types(entry.getValue(),value);
                else require(entry.getValue().isJsonNull());
            }
        }else if(raw.isJsonArray()){
            var a=raw.getAsJsonArray();var b=decoded.getAsJsonArray();
            require(a.size()==b.size());
            for(int i=0;i<a.size();i++)types(a.get(i),b.get(i));
        }else if(raw.isJsonPrimitive()&&raw.getAsJsonPrimitive().isNumber()){
            require(decoded.isJsonPrimitive()&&decoded.getAsJsonPrimitive().isNumber()
                    &&raw.getAsBigDecimal().compareTo(decoded.getAsBigDecimal())==0);
        }else require(raw.equals(decoded));
    }
    private static <T> T read(JsonElement data,Class<T> type){
        T value=Objects.requireNonNull(JSON.fromJson(data,type));
        types(data,JSON.toJsonTree(value));
        return value;
    }
    static List<AfkBook.Plan> plans(String json){
        var data=JsonParser.parseString(json).getAsJsonArray();
        var plans=read(data,AfkBook.Plan[].class);
        Set<String> ids=new HashSet<>();
        for(var p:plans){
            require(p.valid()&&ids.add(p.id));
            Set<String> products=new HashSet<>();
            for(var r:p.rows)require(products.add(r.flip().id()));
        }
        return Arrays.asList(plans);
    }
    static String owner(String json){
        var value=JsonParser.parseString(json);
        if(value.isJsonNull())return null;
        require(value.isJsonPrimitive()&&value.getAsJsonPrimitive().isString());
        String scope=value.getAsString();
        require(!scope.isBlank()&&!scope.equals("_meta")&&!scope.endsWith(":unknown")&&!scope.equals("local:offline"));
        return scope;
    }
    /** Collected only when opening a single profile. Validation of backups stays streaming. */
    static final class Profile {
        List<AfkBook.Plan> plans; // null means no record, distinct from an explicitly empty list
        final List<OrderTracker.Order> orders=new ArrayList<>();
        final List<OrderTracker.Journal> history=new ArrayList<>();
        final List<Session.Trade> stock=new ArrayList<>();
        final List<Alerts.Notice> notices=new ArrayList<>();
        final List<OrderTracker.Unresolved> unresolved=new ArrayList<>();
        Alerts.Options options=new Alerts.Options();
        Session.Snapshot snapshot;
        String run;
        final Map<String,Session.Trade> transactions=new LinkedHashMap<>();
    }
    static Profile profile(ResultSet rs)throws SQLException{
        var result=new Profile();
        validate(rs,result);
        return result;
    }
    // Query is ordered by profile, then portfolios, orders, remaining records.
    // Retain only this profile's keys and plan products, never its entire journal.
    static String validate(ResultSet rs)throws SQLException{return validate(rs,null);}
    private static String validate(ResultSet rs,Profile result)throws SQLException{
        String profile=null,owner=null;
        Set<String> orders=new HashSet<>();
        Map<String,OrderTracker.Order> reservations=new HashMap<>();
        Map<String,Set<String>> plans=new HashMap<>();
        while(rs.next()){
            String key=rs.getString(1),type=rs.getString(2),id=rs.getString(3),json=rs.getString(5);
            long time=rs.getLong(4);
            if(!key.equals(profile)){profile=key;orders.clear();plans.clear();reservations.clear();}
            try{
                require(!key.isBlank()&&!id.isBlank()&&time>=0);
                if(key.equals("_meta")){
                    require(type.equals("migration")&&id.equals("v02"));
                    owner=owner(json);continue;
                }
                if(type.equals("portfolios")){
                    require(id.equals("plans"));
                    var decoded=plans(json);
                    if(result!=null)result.plans=decoded;
                    for(var p:decoded){
                        var products=new HashSet<String>();
                        for(var pos:p.rows)products.add(pos.flip().id());
                        plans.put(p.id,products);
                    }
                    continue;
                }
                var data=JsonParser.parseString(json);
                if(type.equals("stock")){
                    require(id.equals("fifo"));
                    record Product(boolean auction,String item){}
                    Map<Product,Integer> inventory=new HashMap<>();
                    for(var lot:data.getAsJsonArray()){
                        var t=trade(lot.getAsJsonObject(),true,0);
                        if(t.reservation()!=null){
                            var sale=reservations.remove(t.reservation());
                            require(sale!=null&&!sale.basisReset&&!t.auction()&&sale.item.equals(t.item())
                                    &&t.quantity()<=sale.quantity&&close(t.amount(),sale.cost*t.quantity()));
                        }
                        inventory.merge(new Product(t.auction(),t.item().strip()),t.quantity(),Math::addExact);
                        if(result!=null)result.stock.add(t);
                    }
                    continue;
                }
                if(type.equals("reconciliation")){
                    require(id.equals("observations"));
                    for(var value:data.getAsJsonArray()){
                        var observation=read(value,OrderTracker.Unresolved.class);
                        var event=observation.event();
                        require(observation.time()>=0&&event.kind()!=null&&event.item()!=null
                                &&event.quantity()>=-1&&event.quantity()<=Bazaar.MAX_QUANTITY);
                        if(event.kind()==OrderParser.Kind.CLAIM)
                            require(ClaimLedger.Receipt.of(event,observation.time()).valid());
                        if(observation.transfer()!=null){
                            var transfer=trade(value.getAsJsonObject().getAsJsonObject("transfer"),false,observation.time());
                            require(event.kind()==OrderParser.Kind.CLAIM&&!transfer.auction()&&transfer.purchase()==event.buy()
                                    &&transfer.item().equals(event.item().strip())&&transfer.quantity()==event.quantity()
                                    &&close(transfer.amount(),ClaimLedger.Receipt.of(event,observation.time()).amount()));
                        }
                        if(result!=null)result.unresolved.add(observation);
                    }
                    continue;
                }
                var obj=data.getAsJsonObject();
                switch(type){
                    case "orders" -> {
                        fields(obj,"id","item","state","buy","quantity","filled");
                        var o=read(obj,OrderTracker.Order.class);
                        require(o.lastQuote>=0&&o.signals!=null&&o.signals.values().stream().allMatch(v->v!=null&&v>=-1));
                        require(id.equals(o.id)&&orders.add(id)&&!o.item.isBlank()&&o.updated==time
                                &&o.started>=0&&o.completed>=0&&o.quantity>0&&o.quantity<=Bazaar.MAX_QUANTITY
                                &&o.filled>=-1&&o.filled<=o.quantity&&o.claimed>=-1&&o.claimedMinimum>=0
                                &&o.knownClaims()<=Math.max(0,o.filled)
                                &&o.claims.valid(o.quantity,o.knownClaims())
                                &&(o.price==-1||o.price>0)&&(o.cost==-1||o.cost>=0)&&o.peak>=0);
                        require(switch(o.state){
                            case "ACTIVE","UNKNOWN","CANCELLED" -> true;
                            case "FILLED" -> o.filled==o.quantity;
                            case "CLAIMED" -> o.filled==o.quantity&&o.claimed==o.quantity;
                            case "FLIPPED" -> o.buy&&o.filled==o.quantity&&(o.claimed==0||o.claimed==o.quantity);
                            default -> false;
                        });
                        if(!o.planId.isEmpty()&&plans.containsKey(o.planId))
                            require(plans.get(o.planId).contains(o.product));
                        require(o.netReceived>=0&&o.consumedCost>=0&&(!o.basisReset||o.reserved()&&o.cost==-1));
                        if(o.flipFrom!=null){
                            require(!o.buy&&!o.flipFrom.isBlank()&&!o.flipFrom.equals(o.id));
                            reservations.put(o.id,o);
                        }
                        if(result!=null)result.orders.add(o);
                    }
                    case "events" -> {
                        var j=read(obj,OrderTracker.Journal.class);
                        require(orders.contains(j.order())&&j.event().time()==time&&!j.event().text().isBlank());
                        if(result!=null)result.history.add(j);
                    }
                    case "notifications" -> {
                        var n=read(obj,Alerts.Notice.class);
                        require(id.equals(n.id)&&n.time==time&&n.kind!=null&&n.marketStamp>=0&&!n.text.isBlank()
                                &&(n.order.isEmpty()||orders.contains(n.order)));
                        if(result!=null)result.notices.add(n);
                    }
                    case "transactions" -> {
                        var trade=trade(obj,false,time);
                        if(result!=null)result.transactions.put(id,trade);
                    }
                    case "sessions" -> {
                        fields(obj,"seconds","profit","invested","completed","item","stage","done","total");
                        var s=read(obj,Session.Snapshot.class);
                        require(s.seconds()>=0&&s.invested()>=0&&s.completed()>=0&&s.done()>=0&&s.done()<=s.total());
                        if(s.bz()!=null||s.ah()!=null){
                            require(s.money()!=null&&s.bz()!=null&&s.ah()!=null&&s.start()>=-1);
                            require(s.money().equals(s.bz().plus(s.ah()))&&s.money().profit()==s.profit());
                            for(var totals:List.of(s.bz(),s.ah()))
                                require(totals.revenue()>=0&&totals.unpriced()>=0&&totals.unpriced()<=totals.revenue()
                                        &&totals.basis()>=0&&totals.completed()>=0);
                            if(result!=null&&s.start()>=0){result.snapshot=s;result.run=id;}
                        }
                    }
                    case "alerts" -> {
                        require(id.equals("config"));
                        var a=read(obj,Alerts.Options.class);
                        require(a.priceTenths>=1&&a.priceTenths<=50&&a.delay>=1&&a.delay<=60
                                &&a.loss>=1&&a.loss<=100&&a.repeat>=1&&a.repeat<=60&&a.volume>=0&&a.volume<=100
                                &&a.seconds>=2&&a.seconds<=20&&a.windows>=0&&a.windows<=2&&a.count>=1&&a.count<=3
                                &&a.off.stream().allMatch(Objects::nonNull)&&a.sound.stream().allMatch(Objects::nonNull));
                        if(result!=null)result.options=a;
                    }
                    default -> throw new IllegalArgumentException();
                }
            }catch(RuntimeException bad){
                var failure=new OrderStore.InvalidData("Ошибка записи «"+type+"» · профиль "+key+" · "+id);
                failure.initCause(bad);throw failure;
            }
        }
        return owner;
    }
    private static boolean close(double a,double b){
        return Math.abs(a-b)<=Math.max(1e-6,Math.ulp(Math.max(Math.abs(a),Math.abs(b)))*16);
    }
    private static Session.Trade trade(JsonObject data,boolean stock,long time){
        fields(data,"auction","purchase","item","quantity","amount","time");
        var t=read(data,Session.Trade.class);
        require(Session.validTrade(t.item(),t.quantity(),t.amount(),t.time())&&t.time()==time&&(!stock||t.purchase()));
        require(t.unknownQuantity()>=0&&t.unknownQuantity()<=t.quantity());
        if(t.taxRate()!=null)require(!t.purchase()&&!t.auction()&&t.gross()!=null&&t.taxRate()>=0
                &&t.taxRate()<1&&close(t.gross()*(1-t.taxRate()),t.amount()));
        if(t.net()!=null)require(!t.purchase()&&close(t.amount(),t.net()));
        if(t.basis()!=null||t.roi()!=null||t.profit()!=null){
            require(!t.purchase()&&t.basis()!=null&&t.basis()>0&&t.profit()!=null&&t.roi()!=null
                    &&t.unknownQuantity()<t.quantity());
            double priced=t.amount()*((double)(t.quantity()-t.unknownQuantity())/t.quantity());
            require(close(priced-t.basis(),t.profit())&&close(t.profit()*100/t.basis(),t.roi()));
        }
        if("CLAIM_SELL".equals(t.source()))require(t.taxRate()==null&&t.net()!=null);
        return t;
    }
    // Annotate the export without rewriting historical evidence in SQLite.
    static String export(String type,String json){
        if(!Set.of("portfolios","transactions","stock","events").contains(type))return json;
        var data=JsonParser.parseString(json);
        switch(type){
            case "portfolios" -> {
                for(var plan:data.getAsJsonArray()){
                    var p=plan.getAsJsonObject();
                    unknown(p,"taxSource");
                    for(var row:p.getAsJsonArray("rows")){
                        var r=row.getAsJsonObject();
                        unknown(r,"archivedCostPrecision");
                        if(!r.has("archivedClaimed"))r.add("archivedClaimed",JsonNull.INSTANCE);
                    }
                }
            }
            case "transactions" -> {
                unknown(data.getAsJsonObject(),"moneyPrecision");
                unknown(data.getAsJsonObject(),"taxSource");
            }
            case "stock" -> {for(var lot:data.getAsJsonArray())unknown(lot.getAsJsonObject(),"moneyPrecision");}
            case "events" -> unknown(data.getAsJsonObject().getAsJsonObject("event"),"moneyPrecision");
        }
        return data.toString();
    }
    private static void unknown(JsonObject obj,String key){
        if(!obj.has(key))obj.addProperty(key,"UNKNOWN");
    }
}
