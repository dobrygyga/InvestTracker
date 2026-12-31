package investtracker;

import java.nio.file.*;
import java.util.*;
import com.google.gson.JsonParser;
import investtracker.OrderStore.Row;

public final class OrderStoreTest {
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory("InvestTracker заказы #1 + ");
        try{
            exercise(dir);
            invalidProfiles(dir.resolve("restore"));
            archive(dir.resolve("archive"));
            migration(dir.resolve("migration"));
            exportRanges(dir.resolve("ranges"));
        }
        finally{
            try(var files=Files.walk(dir)){
                for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
        System.out.println("OrderStoreTest OK (profiles, transaction rollback, SQLite backups, CSV and JSON)");
    }
    private static Row order(String profile,String id,long time,int filled,String item){
        var o=new OrderTracker.Order();
        o.id=id;o.updated=time;o.buy=!id.startsWith("=");o.item=item;o.quantity=100;o.filled=filled;o.source="  +1";
        return new Row(profile,"orders",id,time,OrderTracker.JSON.toJson(o));
    }
    // Controlled single-line fixtures include commas and escaped double quotes.
    private static List<String> cells(String line){
        var result=new ArrayList<String>();
        var value=new StringBuilder();
        boolean quoted=false;
        for(int i=0;i<line.length();i++){
            char ch=line.charAt(i);
            if(ch=='"'){
                if(quoted&&i+1<line.length()&&line.charAt(i+1)=='"'){value.append(ch);i++;}
                else quoted=!quoted;
            }else if(ch==','&&!quoted){
                result.add(value.toString());value.setLength(0);
            }else value.append(ch);
        }
        assert !quoted;
        result.add(value.toString());return result;
    }
    private static void exportRanges(Path dir)throws Exception{
        var keys=List.of("test:apple","test:pear");
        try(var db=new OrderStore(dir)){
            for(String key:keys){
                String item=key.equals(keys.getFirst())?"Уголь, \"ночь\"":"Железо, \"день\"";
                for(int time=9;time<=13;time++){
                    var trade=new Session.Trade(false,true,item,time,4*time,time);
                    var json=OrderTracker.JSON.toJsonTree(trade).getAsJsonObject();
                    if(time==11)json.addProperty("moneyPrecision","APPROXIMATE");
                    if(time==12)json.remove("moneyPrecision");
                    db.put(new Row(key,"transactions","tx-"+time,time,json.toString()));
                }
                db.put(order(key,"different-type",11,0,item));
            }
        }
        try(var db=new OrderStore(dir)){
            for(String key:keys){
                var json=JsonParser.parseString(Files.readString(db.export(key,"transactions",10,13,false))).getAsJsonArray();
                var csv=Files.readAllLines(db.export(key,"transactions",10,13,true));
                assert json.size()==3&&csv.size()==4;
                var header=cells(csv.getFirst().replace("\ufeff",""));
                for(int i=0;i<3;i++){
                    int time=i+10;
                    var row=json.get(i).getAsJsonObject();
                    var data=row.getAsJsonObject("data");
                    var values=cells(csv.get(i+1));
                    assert header.size()==values.size();
                    assert row.get("profile").getAsString().equals(key)&&row.get("type").getAsString().equals("transactions");
                    assert row.get("time").getAsInt()==time&&row.get("id").getAsString().equals("tx-"+time);
                    assert data.get("item").getAsString().equals(key.equals(keys.getFirst())?"Уголь, \"ночь\"":"Железо, \"день\"");
                    assert data.get("moneyPrecision").getAsString().equals(List.of("EXACT","APPROXIMATE","UNKNOWN").get(i));
                    assert data.get("taxSource").getAsString().equals("UNKNOWN");
                    assert data.get("quantity").getAsInt()==time&&data.get("amount").getAsDouble()==4*time;
                    assert JsonParser.parseString(values.get(header.indexOf("json"))).equals(data);
                    for(String field:List.of("profile","type","id","time"))
                        assert row.get(field).getAsString().equals(values.get(header.indexOf(field)));
                    for(String field:List.of("item","quantity","amount","time","moneyPrecision","taxSource"))
                        assert data.get(field).getAsString().equals(values.get(header.indexOf("data."+field)));
                }
            }
        }
    }
    private static void sql(Path file,String sql)throws Exception{
        try(var db=new org.sqlite.JDBC().connect("jdbc:sqlite:"+file.toUri().toASCIIString(),new Properties());
            var stmt=db.createStatement()){stmt.execute(sql);}
    }
    private static void invalidProfiles(Path dir)throws Exception{
        Row a=order("A","coal",1,5,"Coal"),b=order("B","coal",2,15,"Coal");
        try(var db=new OrderStore(dir)){
            db.putAll(List.of(a,b));
            Path copy=db.backup();
            Row later=order("A","coal",3,20,"Coal");
            db.put(later);
            Path damaged=copy.resolveSibling("damaged.db");
            for(String change:List.of("json=json_set(json,'$.filled',110)","json=json_set(json,'$.filled','15')",
                    "json=json_set(json,'$.claimed',16)","id='wrong'","type='unsupported'","type='events'")){
                Files.copy(copy,damaged,StandardCopyOption.REPLACE_EXISTING);
                sql(damaged,"UPDATE records SET "+change+" WHERE profile='B'");
                try{db.restore(damaged);throw new AssertionError(change);}
                catch(OrderStore.InvalidData expected){assert expected.getMessage().contains("профиль B");}
                assert db.list("A",null).equals(List.of(later))&&db.list("B",null).equals(List.of(b));
                assert db.latestBackup().equals(copy);
            }
            Files.copy(copy,damaged,StandardCopyOption.REPLACE_EXISTING);
            sql(damaged,"PRAGMA user_version=99");
            try{db.restore(damaged);throw new AssertionError();}
            catch(OrderStore.InvalidData expected){assert expected.getMessage().contains("версия");}
            assert db.list("A",null).equals(List.of(later))&&db.list("B",null).equals(List.of(b));
            var lot=new Session.Trade(false,true,"Coal",300,1200,0);
            for(var invalid:List.of(new Session.Trade(false,true,"Coal",1,0,0),
                    new Session.Trade(false,true,"Coal",1,1e15,0),
                    new Session.Trade(false,true,"x".repeat(129),1,4,0),
                    new Session.Trade(false,true," Coal ",Integer.MAX_VALUE,4,0))){
                Files.copy(copy,damaged,StandardCopyOption.REPLACE_EXISTING);
                String json=OrderTracker.JSON.toJson(List.of(lot,invalid));
                sql(damaged,"INSERT INTO records VALUES('B','stock','fifo',1,'"+json+"')");
                try{db.restore(damaged);throw new AssertionError("Bad lot accepted");}
                catch(OrderStore.InvalidData expected){assert expected.getMessage().contains("stock");}
                assert db.list("A",null).equals(List.of(later))&&db.list("B",null).equals(List.of(b));
            }
            db.restore(copy);
            assert db.list("A",null).equals(List.of(a))&&db.list("B",null).equals(List.of(b));
            assert !db.latestBackup().equals(copy);
        }
        sql(dir.resolve("investtracker.db"),"UPDATE records SET json=json_set(json,'$.filled',110) WHERE profile='B'");
        try(var ignored=new OrderStore(dir)){throw new AssertionError("Bad profile opened");}
        catch(OrderStore.InvalidData expected){assert expected.getMessage().contains("профиль B");}
    }
    private static String oldPlans(){
        var flip=new Bazaar.Flip("COAL","Coal",4,5,1000,900,22.5,1000,10,30,"Средняя",10,0,100000,100000);
        var plan=new AfkBook.Plan(new AfkBook.Config(),1,1,5000,.0125,List.of(new AfkPlanner.Pick(flip,80)));
        plan.status=AfkBook.Status.BUYING;
        var pos=plan.rows.getFirst();
        pos.filled=pos.archivedBought=500;pos.archivedCost=2000;
        var json=OrderTracker.JSON.toJsonTree(plan).getAsJsonObject();
        json.getAsJsonArray("rows").get(0).getAsJsonObject().remove("archivedClaimedMinimum");
        return "["+json+"]";
    }
    private static void archive(Path dir)throws Exception{
        String key="alex:apple";
        Path copy;
        try(var db=new OrderStore(dir)){
            db.put(new Row(key,"portfolios","plans",1,oldPlans()));
            var old=new OrderTracker.Order();
            old.planId="removed";old.portfolio="Old plan";old.item="Quartz";old.quantity=10;old.updated=1;
            db.put(new Row(key,"orders",old.id,1,OrderTracker.JSON.toJson(old)));
            copy=db.backup();
        }
        var market=new Market();
        try{
            for(int i=0;i<3;i++){
                var settings=new Settings(null);var session=new Session();
                try(var t=new OrderTracker(settings,session,market)){
                    t.initialize(dir);
                    if(i==1)t.store.restore(copy);
                    t.connect("alex");t.detect("apple",true);
                    assert t.error.isEmpty():t.error;
                    var old=t.orders().stream().filter(o->o.item.equals("Quartz")).findFirst().orElseThrow();
                    assert old.planId.isEmpty()&&old.historicalPlanId.equals("removed");
                    var pos=settings.afk.saved.getFirst().rows.getFirst();
                    assert pos.archivedBought==500&&pos.archivedClaimed==null&&pos.confirmedClaims()==0;
                    assert settings.afk.sync();
                    for(boolean csv:List.of(false,true)){
                        String data=Files.readString(t.store.export(key,"portfolios",0,csv));
                        assert data.contains("taxSource")&&data.contains("archivedCostPrecision")&&data.contains("UNKNOWN");
                        assert data.contains("archivedClaimed")&&data.contains("null");
                    }
                    if(i==2)continue;
                    session.restoreStock(List.of(new Session.Trade(false,true,"Coal",500,2000,0)));
                    t.message("[Bazaar] Sell Offer Setup! 500x Coal for 3,000 coins.",1000);
                    assert t.orders().getFirst().item.equals("Coal")&&t.orders().getFirst().cost==4;
                    assert t.orders().getFirst().planId.isEmpty();
                }
            }
        }finally{market.close();}
    }
    private static void migration(Path dir)throws Exception{
        Files.createDirectories(dir);
        Path file=dir.resolve("investtracker-portfolios.json");
        String legacy=oldPlans();Files.writeString(file,legacy);
        var book=new AfkBook(file,false);
        try(var db=new OrderStore(dir)){
            Path early=db.backup();
            Path live=dir.resolve("investtracker.db");
            sql(live,"CREATE TRIGGER interrupt BEFORE INSERT ON records WHEN NEW.type='migration' BEGIN SELECT RAISE(ABORT,'stop'); END");
            book.bind(db,"A",true);
            assert book.readError&&book.saved.isEmpty()&&db.count("A",null)==0&&db.count("_meta",null)==0;
            sql(live,"DROP TRIGGER interrupt");
            book.bind(db,"A",true);
            assert book.saved.size()==1&&!book.readError;
            book.bind(db,"B",true);
            db.restore(early);book.bind(db,"B",true);
            assert book.saved.isEmpty()&&!book.importPending&&!book.confirmImport("B");
        }
        try(var db=new OrderStore(dir)){
            book.bind(db,"B",true);
            assert book.saved.isEmpty()&&!book.importPending;
            book.bind(db,"A",true);
            assert book.importPending&&book.confirmImport("A")&&book.saved.size()==1;
        }
        Path unknown=dir.resolve("unknown");
        try(var db=new OrderStore(unknown)){db.restore(db.backup());}
        try(var db=new OrderStore(unknown)){
            book.bind(db,"B",true);
            assert book.saved.isEmpty()&&book.importPending&&!book.confirmImport("A");
            assert book.confirmImport("B")&&!book.confirmImport("B")&&book.saved.size()==1;
        }
        var settings=new Settings(dir.resolve("investtracker.properties"));
        var market=new Market();
        try(var tracker=new OrderTracker(settings,new Session(),market)){
            tracker.initialize(file); // A regular file cannot be a database directory.
            tracker.connect("alex");tracker.detect("apple",true);
            assert tracker.store==null&&settings.afk.saved.isEmpty()&&settings.afk.readError&&!settings.afk.sync();
        }finally{market.close();}
        assert Files.readString(file).equals(legacy);
    }
    private static void exercise(Path dir)throws Exception{
        Row buy=order("A","coal",1,0,"Coal");
        Row part=order("A","coal",2,5,"Coal");
        Row sell=order("A","=1+3",3,0,"Уголь, \"цена\"");
        Row event=new Row("A","events","coal",4,"{\"order\":\"coal\",\"event\":{\"time\":4,\"text\":\"filled\"}}");
        Row other=order("B","coal",2,0,"Private B");
        Path copy;
        try(OrderStore db=new OrderStore(dir)){
            assert db.latestBackup()==null;
            assert db.size()>0 && Files.isRegularFile(dir.resolve("investtracker.db"));
            db.put(buy);db.putAll(List.of(part,sell,event,other));
            assert db.count("A",null)==3 && db.count("A","orders")==2 && db.count("B","events")==0;
            assert db.list("A","orders").equals(List.of(sell,part));
            assert db.list("A",null,1).equals(List.of(event));
            assert db.list("B",null).equals(List.of(other));
            try{
                db.putAll(List.of(buy,new Row("A","orders","test",4,"invalid")));
                throw new AssertionError("Malformed JSON accepted");
            }catch(IllegalStateException expected){}
            assert db.list("A","orders").equals(List.of(sell,part));
            String csv=Files.readString(db.export("A","orders",2,true));
            assert csv.startsWith("\ufeffprofile,type,id,time,json") && csv.contains("Уголь, \"\"цена\"\"");
            assert csv.contains("\"'=1+3\"")&&csv.contains("\"'  +1\"")&&csv.contains(",-1.0,");
            assert !csv.contains("Private B")&&!csv.contains("event");
            var all=JsonParser.parseString(Files.readString(db.export("A",false))).getAsJsonArray();
            assert all.size()==3;
            var json=JsonParser.parseString(Files.readString(db.export("A",null,2,3,false))).getAsJsonArray();
            assert json.size()==1;
            assert json.get(0).getAsJsonObject().getAsJsonObject("data").get("filled").getAsInt()==5;
            copy=db.backup();
            assert db.latestBackup().equals(copy);
        }
        try(OrderStore db=new OrderStore(dir)){
            assert db.list("A",null).size()==3;
            db.delete("A","orders","coal");
            assert db.list("A","orders").equals(List.of(sell));
            db.clear("A","orders");
            assert db.list("A",null).equals(List.of(event));
            db.clear("A",null);
            assert db.list("A",null).isEmpty()&&db.list("B",null).equals(List.of(other));
            Path bad=dir.resolve("backups/bad.db");
            Files.writeString(bad,"not a database");
            try{db.restore(bad);throw new AssertionError("Bad backup accepted");}
            catch(IllegalStateException expected){}
            assert db.list("B",null).equals(List.of(other));
            db.restore(copy);
            assert db.list("A","orders").equals(List.of(sell,part));
            assert db.list("B",null).equals(List.of(other));
            db.restore(db.latestBackup());
            assert db.list("A",null).isEmpty(); // pre-restore safety copy
        }
    }
}
