package investtracker;

import com.google.gson.JsonParser;
import com.google.gson.stream.JsonWriter;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * One local SQLite connection per installation. All times are epoch milliseconds.
 * A record belongs to a profile and a collection, e.g. orders, events, portfolios.
 * OrderRecords checks the v1 payloads on open and before restoring any profile.
 */
final class OrderStore implements AutoCloseable {
    record Row(String profile,String type,String id,long time,String json) {
        Row {
            if(profile==null||profile.isBlank()||type==null||type.isBlank()
                    ||id==null||id.isBlank()||time<0||json==null)throw new IllegalArgumentException("Invalid record");
        }
    }
    private static final int APP_ID=0x49565452; // IVTR
    private static final int VERSION=1;
    private final Connection db;
    private volatile long generation;
    long generation(){return generation;}
    private final Path file,backups,exports;

    OrderStore(Path directory){
        Path base=directory.toAbsolutePath().normalize();
        file=base.resolve("investtracker.db");
        backups=base.resolve("backups");
        exports=base.resolve("exports");
        try{
            Files.createDirectories(base);
            // Explicit driver works even when DriverManager hasn't scanned Fabric's classloader.
            db=new org.sqlite.JDBC().connect("jdbc:sqlite:"+file.toUri().toASCIIString(),new Properties());
            try{initialize();}
            catch(SQLException | RuntimeException e){db.close();throw e;}
        }catch(IOException | SQLException | LinkageError e){throw failure(e);}
    }
    private static IllegalStateException failure(Throwable e){return new IllegalStateException("InvestTracker SQLite",e);}
    private void initialize()throws SQLException{
        try(Statement s=db.createStatement()){
            s.execute("PRAGMA busy_timeout=2000");
            s.execute("PRAGMA trusted_schema=OFF");
            s.execute("PRAGMA secure_delete=ON");
            if(integer(s,"PRAGMA application_id")==0 && integer(s,"PRAGMA user_version")==0
                    && integer(s,"SELECT count(*) FROM sqlite_schema")==0){
                transaction(()->{
                    s.execute("""
                        CREATE TABLE records (
                            profile TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL,
                            time INTEGER NOT NULL CHECK(time>=0),
                            json TEXT NOT NULL CHECK(json_valid(json)),
                            PRIMARY KEY(profile,type,id)
                        ) STRICT
                        """);
                    s.execute("CREATE INDEX by_type_time ON records(profile,type,time DESC)");
                    s.execute("CREATE INDEX by_time ON records(profile,time DESC)");
                    s.execute("PRAGMA application_id="+APP_ID);
                    s.execute("PRAGMA user_version="+VERSION);
                });
            }else transaction(()->checkDatabase(s,"main"));
        }
    }
    private static int integer(Statement s,String sql)throws SQLException{
        try(ResultSet rs=s.executeQuery(sql)){
            if(!rs.next())throw new SQLException("Missing database metadata");
            return rs.getInt(1);
        }
    }
    private static String checkDatabase(Statement s,String schema)throws SQLException{
        if(integer(s,"PRAGMA "+schema+".application_id")!=APP_ID
                ||integer(s,"PRAGMA "+schema+".user_version")!=VERSION)
            throw new InvalidData("Несовместимая версия базы InvestTracker");
        if(integer(s,"SELECT count(*) FROM "+schema+".sqlite_schema WHERE type IN ('trigger','view')")!=0
                ||integer(s,"SELECT count(*) FROM pragma_table_list WHERE schema='"+schema+
                    "' AND name='records' AND type='table' AND strict=1 AND ncol=5 AND wr=0")!=1)
            throw new InvalidData("Неверная структура базы InvestTracker");
        try(ResultSet rs=s.executeQuery("PRAGMA "+schema+".table_info(records)")){
            int i=0;
            for(String name:List.of("profile","type","id","time","json")){
                if(!rs.next()||!name.equals(rs.getString("name"))||rs.getInt("notnull")!=1
                        ||rs.getInt("pk")!=(i<3?i+1:0)
                        ||!(i==3?"INTEGER":"TEXT").equalsIgnoreCase(rs.getString("type")))
                    throw new InvalidData("Неверные поля или ключи базы InvestTracker");
                i++;
            }
        }
        try(ResultSet rs=s.executeQuery("PRAGMA "+schema+".quick_check")){
            if(!rs.next()||!"ok".equals(rs.getString(1)))throw new InvalidData("Повреждена база SQLite");
        }
        try(ResultSet rs=s.executeQuery("SELECT profile,type,id,time,json FROM "+schema+
                ".records ORDER BY profile, CASE type WHEN 'portfolios' THEN 0 WHEN 'orders' THEN 1 ELSE 2 END")){
            return OrderRecords.validate(rs);
        }
    }
    static final class InvalidData extends IllegalStateException {
        InvalidData(String message){super(message);}
    }
    @FunctionalInterface private interface Change {void run()throws SQLException;}
    private void transaction(Change change)throws SQLException{
        db.setAutoCommit(false);
        try{change.run();db.commit();}
        catch(SQLException | RuntimeException e){db.rollback();throw e;}
        finally{db.setAutoCommit(true);}
    }

    void put(Row row){putAll(List.of(row));}
    synchronized void putAll(List<Row> rows){
        try(PreparedStatement p=db.prepareStatement("""
                INSERT INTO records(profile,type,id,time,json) VALUES(?,?,?,?,?)
                ON CONFLICT(profile,type,id) DO UPDATE SET time=excluded.time,json=excluded.json
                """)){
            for(Row row:rows){
                p.setString(1,row.profile());p.setString(2,row.type());p.setString(3,row.id());
                p.setLong(4,row.time());p.setString(5,row.json());p.addBatch();
            }
            transaction(p::executeBatch);
        }catch(SQLException e){throw failure(e);}
    }
    List<Row> list(String profile,String type){return list(profile,type,Integer.MAX_VALUE);}
    static final int EVENT_WINDOW=5000;
    // A single SELECT gives all panels the same SQLite snapshot. The limits apply only
    // to the display history, never to orders, portfolios or the stock ledger.
    synchronized OrderRecords.Profile loadProfile(String profile){
        try(PreparedStatement p=db.prepareStatement("""
                SELECT profile,type,id,time,json FROM records
                WHERE profile=?1 AND (type IN ('portfolios','orders','stock','alerts','reconciliation')
                  OR rowid=(SELECT rowid FROM records WHERE profile=?1 AND type='sessions' ORDER BY rowid DESC LIMIT 1)
                  OR rowid IN (SELECT rowid FROM records WHERE profile=?1 AND type='transactions' ORDER BY rowid DESC LIMIT 200)
                  OR rowid IN (SELECT rowid FROM records WHERE profile=?1 AND type='events'
                               ORDER BY time DESC,rowid DESC LIMIT ?2)
                  OR rowid IN (SELECT rowid FROM records WHERE profile=?1 AND type='notifications'
                               ORDER BY time DESC,rowid DESC LIMIT 300))
                ORDER BY CASE type WHEN 'portfolios' THEN 0 WHEN 'orders' THEN 1 ELSE 2 END,
                         time DESC,rowid DESC
                """)){
            p.setString(1,profile);
            p.setInt(2,EVENT_WINDOW);
            try(ResultSet rs=p.executeQuery()){return OrderRecords.profile(rs);}
        }catch(SQLException e){throw failure(e);}
    }
    synchronized long count(String profile,String type){
        try(PreparedStatement p=db.prepareStatement("SELECT count(*) FROM records WHERE profile=?"+(type==null?"":" AND type=?"))){
            p.setString(1,profile);
            if(type!=null)p.setString(2,type);
            try(ResultSet rs=p.executeQuery()){return rs.next()?rs.getLong(1):0;}
        }catch(SQLException e){throw failure(e);}
    }
    synchronized List<Row> list(String profile,String type,int limit){
        if(limit<0)throw new IllegalArgumentException("Negative limit");
        String sql="SELECT profile,type,id,time,json FROM records WHERE profile=?"
                +(type==null?"":" AND type=?")+" ORDER BY time DESC,rowid DESC LIMIT ?";
        try(PreparedStatement p=db.prepareStatement(sql)){
            p.setString(1,profile);
            if(type!=null)p.setString(2,type);
            p.setInt(type==null?2:3,limit);
            List<Row> rows=new ArrayList<>();
            try(ResultSet rs=p.executeQuery()){
                while(rs.next())rows.add(new Row(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getString(5)));
            }
            return rows;
        }catch(SQLException e){throw failure(e);}
    }
    synchronized void delete(String profile,String type,String id){
        try(PreparedStatement p=db.prepareStatement("DELETE FROM records WHERE profile=? AND type=? AND id=?")){
            p.setString(1,profile);p.setString(2,type);p.setString(3,id);p.executeUpdate();
        }catch(SQLException e){throw failure(e);}
    }
    synchronized void clear(String profile,String type){
        try(PreparedStatement p=db.prepareStatement("DELETE FROM records WHERE profile=?"+(type==null?"":" AND type=?"))){
            p.setString(1,profile);if(type!=null)p.setString(2,type);p.executeUpdate();
        }catch(SQLException e){throw failure(e);}
    }
    /** Archive counters and history deletions must either both commit or both roll back. */
    synchronized void clearHistory(String profile,String plans){
        backup();
        try(PreparedStatement remove=db.prepareStatement("""
                DELETE FROM records WHERE profile=? AND (
                    type IN ('events','transactions','notifications','sessions','reconciliation')
                    OR (type='orders' AND json_extract(json,'$.state') IN ('CLAIMED','CANCELLED','FLIPPED')))
                """);
            PreparedStatement save=db.prepareStatement("""
                UPDATE records SET json=?,time=? WHERE profile=? AND type='portfolios' AND id='plans'
                """)){
            transaction(()->{
                save.setString(1,plans);save.setLong(2,System.currentTimeMillis());save.setString(3,profile);
                save.executeUpdate();
                remove.setString(1,profile);remove.executeUpdate();
            });
        }catch(SQLException e){throw failure(e);}
    }
    synchronized long size(){
        try{return Files.size(file);}catch(IOException e){throw failure(e);}
    }

    // VACUUM INTO makes a consistent standalone copy even with outstanding SQLite journal files.
    synchronized Path backup(){
        Path tmp=snapshot();
        try{return publish(tmp);}finally{discard(tmp);}
    }
    private static void discard(Path tmp){
        try{Files.deleteIfExists(tmp);}catch(IOException ignored){/* Unpublished .tmp, never offered for restore. */}
    }
    private Path publish(Path tmp){
        try{return Files.move(tmp,backups.resolve("orders-"+System.currentTimeMillis()+"-"+UUID.randomUUID()+".db"));}
        catch(IOException e){throw failure(e);}
    }
    private Path snapshot(){
        try{
            Files.createDirectories(backups);
            Path tmp=Files.createTempFile(backups,"snapshot-",".tmp");
            try(PreparedStatement p=db.prepareStatement("VACUUM INTO ?")){
                p.setString(1,tmp.toUri().toASCIIString());p.execute();
                return tmp;
            }catch(SQLException|RuntimeException failed){discard(tmp);throw failed;}
        }catch(IOException | SQLException e){throw failure(e);}
    }
    synchronized Path latestBackup(){
        if(!Files.isDirectory(backups))return null;
        try(var files=Files.list(backups)){
            return files.filter(p->Files.isRegularFile(p,NOFOLLOW_LINKS)
                    && p.getFileName().toString().matches("orders-[0-9]+-[a-f0-9-]+[.]db"))
                    .max(Comparator.naturalOrder()).orElse(null);
        }catch(IOException e){throw failure(e);}
    }
    /** Restore all profiles in one transaction. Keep a safety copy of the pre-restore state. */
    synchronized void restore(Path backup){
        Path source=backup.toAbsolutePath().normalize();
        if(!backups.equals(source.getParent())||!Files.isRegularFile(source,NOFOLLOW_LINKS)
                ||!source.getFileName().toString().endsWith(".db"))throw new IllegalArgumentException("Expected local backup");
        Path safety=snapshot();
        try(Statement s=db.createStatement()){
            try(PreparedStatement attach=db.prepareStatement("ATTACH DATABASE ? AS recovery")){
                attach.setString(1,source.toUri().toASCIIString()+"?mode=ro");attach.execute();
            }
            try{
                transaction(()->{
                    String incoming=checkDatabase(s,"recovery");
                    String owner=null;
                    try(ResultSet rs=s.executeQuery("SELECT json FROM main.records WHERE profile='_meta' AND type='migration' AND id='v02'")){
                        if(rs.next())owner=OrderRecords.owner(rs.getString(1));
                    }
                    if(owner!=null && incoming!=null && !owner.equals(incoming))
                        throw new InvalidData("Разные владельцы старого файла портфелей");
                    publish(safety);
                    s.executeUpdate("DELETE FROM main.records");
                    s.executeUpdate("""
                        INSERT INTO main.records(profile,type,id,time,json)
                        SELECT profile,type,id,time,json FROM recovery.records ORDER BY rowid
                        """);
                    // Verify every copied key and payload while a mismatch can still roll back.
                    if(integer(s,"SELECT EXISTS(SELECT * FROM main.records EXCEPT SELECT * FROM recovery.records)")!=0
                            ||integer(s,"SELECT EXISTS(SELECT * FROM recovery.records EXCEPT SELECT * FROM main.records)")!=0)
                        throw new InvalidData("Расхождение при восстановлении базы");
                    // A NULL JSON value is a durable hold, never an invitation to auto-import.
                    try(PreparedStatement guard=db.prepareStatement("""
                        INSERT INTO main.records(profile,type,id,time,json) VALUES('_meta','migration','v02',?,?)
                        ON CONFLICT(profile,type,id) DO UPDATE SET json=excluded.json
                        """)){
                        guard.setLong(1,System.currentTimeMillis());
                        guard.setString(2,OrderTracker.JSON.toJson(owner!=null?owner:incoming));
                        guard.executeUpdate();
                    }
                });
                generation++;
            }finally{s.execute("DETACH DATABASE recovery");}
        }catch(SQLException e){throw failure(e);}
        finally{discard(safety);}
    }
    Path export(String profile,boolean csv){return export(profile,null,0,csv);}
    Path export(String profile,String type,long since,boolean csv){return export(profile,type,since,Long.MAX_VALUE,csv);}
    synchronized Path export(String profile,String type,long since,long until,boolean csv){
        if(since<0||until<since)throw new IllegalArgumentException("Invalid date range");
        String sql="SELECT profile,type,id,time,json FROM records WHERE profile=? AND time>=? AND time<?"
                +(type==null?"":" AND type=?")+" ORDER BY time,rowid";
        try(PreparedStatement p=db.prepareStatement(sql)){
            p.setString(1,profile);p.setLong(2,since);p.setLong(3,until);if(type!=null)p.setString(4,type);
            Files.createDirectories(exports);
            Path tmp=Files.createTempFile(exports,"export-",".tmp");
            try{
                try(BufferedWriter out=Files.newBufferedWriter(tmp)){
                    if(csv)csv(p,out);else json(p,out);
                }
                return Files.move(tmp,exports.resolve("export-"+System.currentTimeMillis()+"-"+UUID.randomUUID()+(csv?".csv":".json")));
            }finally{Files.deleteIfExists(tmp);}
        }catch(IOException | SQLException e){throw failure(e);}
    }
    private static void json(PreparedStatement p,Writer out)throws IOException,SQLException{
        try(ResultSet rs=p.executeQuery();JsonWriter j=new JsonWriter(out)){
            j.beginArray();
            while(rs.next()){
                j.beginObject().name("profile").value(rs.getString(1)).name("type").value(rs.getString(2))
                 .name("id").value(rs.getString(3)).name("time").value(rs.getLong(4))
                 .name("data").jsonValue(OrderRecords.export(rs.getString(2),rs.getString(5))).endObject();
            }
            j.endArray();
        }
    }
    // Excel-friendly UTF-8 BOM, CRLF and separate columns for top-level payload fields.
    private static void csv(PreparedStatement p,Writer out)throws IOException,SQLException{
        Set<String> columns=new TreeSet<>();
        try(ResultSet rs=p.executeQuery()){
            while(rs.next()){
                var data=JsonParser.parseString(OrderRecords.export(rs.getString(2),rs.getString(5)));
                if(data.isJsonObject())columns.addAll(data.getAsJsonObject().keySet());
            }
        }
        out.write("\ufeffprofile,type,id,time,json");
        for(String key:columns)out.write(","+cell("data."+key));
        out.write("\r\n");
        try(ResultSet rs=p.executeQuery()){
            while(rs.next()){
                String json=OrderRecords.export(rs.getString(2),rs.getString(5));
                out.write(cell(rs.getString(1))+","+cell(rs.getString(2))+","+cell(rs.getString(3))+","
                        +rs.getLong(4)+","+cell(json));
                var data=JsonParser.parseString(json);
                for(String key:columns){
                    out.write(',');
                    var v=data.isJsonObject()?data.getAsJsonObject().get(key):null;
                    if(v==null||v.isJsonNull())continue;
                    if(v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber())out.write(v.getAsString());
                    else out.write(cell(v.isJsonPrimitive()?v.getAsString():v.toString()));
                }
                out.write("\r\n");
            }
        }
    }
    private static String cell(String text){
        // Quoting alone does not prevent spreadsheets from evaluating user data as formulas.
        String stripped=text.stripLeading();
        if(!stripped.isEmpty()&&"=+-@".indexOf(stripped.charAt(0))>=0)text="'"+text;
        return "\""+text.replace("\"","\"\"")+"\"";
    }
    @Override public synchronized void close(){
        try{db.close();}catch(SQLException e){throw failure(e);}
    }
}
