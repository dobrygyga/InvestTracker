package investtracker;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPOutputStream;

public final class AuctionsTest {
    private static final long END = System.currentTimeMillis() + 3_600_000L;

    public static void main(String[] args) throws Exception {
        expiry();
        JsonObject a = lot("A", "one", 1000), b = lot("B", "two", 1501), c = lot("C", "three", 1700);
        JsonObject sample = market(c, a, b, a.deepCopy());
        var deals = Auctions.analyze(sample, 1000, .03);
        check(deals.size() == 1, "deduplicate listings and include comparables beyond budget");
        var d = deals.getFirst();
        check(d.samples() == 3 && d.price() == 1000 && d.comparable() == 1501, "three sellers");
        check(d.name().equals("Ring") && d.tier().equals("RARE") && d.uuid().equals("A")
                && d.end() == END && d.itemId().equals("RING"), "preserve identity and item ID");
        check(Math.abs(d.profit() - 455) < .001 && Math.abs(d.roi() - 45.5) < .001, "undercut, tax, ROI");
        check(Auctions.analyze(sample, 999, .03).isEmpty(), "budget");
        check(Auctions.analyze(sample, 2000, .5).isEmpty(), "negative after fee");
        check(Auctions.analyze(sample, 2000, Double.NaN).isEmpty(), "invalid fee");
        check(Auctions.analyze(null, 1000, 0).isEmpty(), "empty root");
        check(Auctions.analyze(market(a, b), 1000, 0).isEmpty(), "too few comparables");
        check(Auctions.analyze(market(a, b, c, lot("D", "one", 1001)), 1000, .03).isEmpty(),
                "next cheapest even if from the original seller");

        for (String field : List.of("tier", "category", "item_lore", "item_name")) {
            JsonObject different = b.deepCopy();
            different.addProperty(field, "Other");
            reject(a, different, c, field);
        }
        for (String bytes : List.of("invalid", item("B", "RING", 2, false), item("B", "RING", 1, true),
                item("B", "UNRELATED", 1, false), item("B", "PET", 1, false))) {
            JsonObject different = b.deepCopy();
            different.addProperty("item_bytes", bytes);
            reject(a, different, c, "invalid or different NBT");
        }
        JsonObject wrapped = b.deepCopy();
        JsonObject data = new JsonObject();
        data.add("data", b.get("item_bytes"));
        wrapped.add("item_bytes", data);
        check(Auctions.analyze(market(a, wrapped, c), 1000, .03).size() == 1, "wrapped item bytes");
        for (String field : List.of("bin", "claimed", "end", "start", "highest_bid_amount", "bids",
                "auctioneer", "uuid", "starting_bid")) {
            JsonObject bad = b.deepCopy();
            switch (field) {
                case "bin" -> bad.addProperty(field, false);
                case "claimed" -> bad.addProperty(field, true);
                case "start" -> bad.addProperty(field, END);
                case "highest_bid_amount" -> bad.addProperty(field, 1);
                case "bids" -> bad.getAsJsonArray(field).add(new JsonObject());
                case "auctioneer" -> bad.addProperty(field, "one");
                case "uuid" -> bad.addProperty(field, "A");
                default -> bad.addProperty(field, 0);
            }
            reject(a, bad, c, field);
        }
        System.out.println("AuctionsTest OK");
        if (args.length == 1 && args[0].equals("--stdin")) {
            var page = JsonParser.parseReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).getAsJsonObject();
            var live = Auctions.analyze(page, Long.MAX_VALUE, .03);
            System.out.println("Active sample candidates: " + live.size());
            live.stream().limit(3).forEach(System.out::println);
        }
    }

    private static final long START=1_800_000_000_000L, EXPIRES=START+5000;
    private static JsonObject sample(int size,int expires)throws IOException{
        JsonObject[] lots=new JsonObject[size];
        int[] prices={100,130,150,180};
        for(int i=0;i<size;i++){
            lots[i]=lot("lot"+i,"seller"+i,prices[i]);
            lots[i].addProperty("end",i==expires?EXPIRES:START+300000);
        }
        var root=market(lots);
        root.addProperty("page",0);
        root.addProperty("totalPages",20);
        root.addProperty("lastUpdated",START);
        return root;
    }

    private static void expiry()throws Exception{
        var settings=new Settings(null);
        settings.ahFee=3;
        var feed=new Market();
        var frame=new BufferedImage(Dashboard.W,Dashboard.H,BufferedImage.TYPE_INT_ARGB);
        try{
            for(int count:new int[]{3,4})for(int expiring:new int[]{1,2,0}){
                var options=feed.options(settings);
                var page=Market.analyze(sample(count,expiring),true,options,START);
                feed.ah.page=page;
                var ui=new Dashboard(settings,new Session(),feed,()->{});
                ui.switchMarket(true);
                ui.render(frame,null,0,0,EXPIRES-1);
                ui.click(710,423);
                ui.render(frame,null,0,0,EXPIRES-1);
                var before=ui.selectedBin();
                check(before!=null&&before.uuid().equals("lot0")&&before.samples()==count,"open target");
                check(before.comparable()==130&&before.resale()==129,"reference before expiry");
                check(Math.abs(before.profit()-25.13)<.00001,"initial reserve");
                check(!ui.auctionRefreshDue(EXPIRES-1)&&ui.auctionRefreshDue(EXPIRES),"refresh at boundary");
                ui.render(frame,null,0,0,EXPIRES);
                var after=ui.selectedBin();
                var list=page.quotes(EXPIRES,options).deals();
                check(page.updated()==START&&page.raw().get("lastUpdated").getAsLong()==START,"original stamp");
                check(!ui.auctionRefreshDue(EXPIRES),"no repeated repaint at boundary");
                if(count==3){
                    check(after==null&&list.isEmpty(),"two sellers cannot support comparison");
                }else if(expiring==0){
                    check(after==null&&list.getFirst().uuid().equals("lot1"),"card cannot switch to successor");
                }else{
                    check(after!=null&&after.equals(list.getFirst())&&after.samples()==3,"same live comparison");
                    long next=expiring==1?150:130;
                    double net=(next-1)*.97-100;
                    check(after.comparable()==next&&after.resale()==next-1,"new reference");
                    check(Math.abs(after.profit()-net)<.00001&&Math.abs(after.roi()-net)<.00001,"repriced ROI");
                }
                ui.escape();
                ui.render(frame,null,0,0,EXPIRES);ui.click(710,423);
                check(list.isEmpty()?ui.selectedBin()==null:list.getFirst().equals(ui.selectedBin()),"rendered list");
                check(ui.auctionRefreshDue(START+180001),"market expiry repaint");
                ui.render(frame,null,0,0,START+180001);
                check(ui.selectedBin()==null&&page.quotes(START+180001,options).deals().isEmpty(),"old market");
            }
            var duplicate=sample(4,3);
            duplicate.getAsJsonArray("auctions").get(1).getAsJsonObject().addProperty("auctioneer","seller0");
            var offers=Auctions.prepare(duplicate,100,.03,START);
            check(offers.at(START).deals().getFirst().comparable()==130,"same seller sets second price");
            check(offers.at(EXPIRES).deals().isEmpty(),"three lots, only two sellers");
            var unprofitable=sample(4,1);
            unprofitable.getAsJsonArray("auctions").get(1).getAsJsonObject().addProperty("starting_bid",101);
            var hidden=Auctions.prepare(unprofitable,100,.03,START);
            check(hidden.at(START).deals().isEmpty()&&hidden.at(EXPIRES).deals().getFirst().comparable()==150,
                    "expiry can reveal a newly profitable offer");
            var wrongPage=sample(3,1);wrongPage.addProperty("page",1);
            check(Auctions.prepare(wrongPage,100,.03,START).at(START).deals().isEmpty(),"page zero only");
            for(String id:List.of("PET","RING")){
                var invalid=sample(3,1);
                for(var entry:invalid.getAsJsonArray("auctions")){
                    var row=entry.getAsJsonObject();
                    row.addProperty("item_bytes",item(row.get("uuid").getAsString(),id,id.equals("PET")?1:64,false));
                }
                check(Auctions.prepare(invalid,100,.03,START).at(START).deals().isEmpty(),"reject entire "+id+" group");
            }
        }finally{feed.close();}
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void reject(JsonObject a, JsonObject b, JsonObject c, String message) {
        check(Auctions.analyze(market(a, b, c), Long.MAX_VALUE, .03).isEmpty(), message);
    }

    private static JsonObject market(JsonObject... lots) {
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        JsonArray entries = new JsonArray();
        for (JsonObject lot : lots) entries.add(lot);
        result.add("auctions", entries);
        return result;
    }

    private static JsonObject lot(String uuid, String seller, long price) throws IOException {
        JsonObject lot = new JsonObject();
        lot.addProperty("uuid", uuid);
        lot.addProperty("auctioneer", seller);
        lot.addProperty("starting_bid", price);
        lot.addProperty("end", END);
        lot.addProperty("bin", true);
        lot.addProperty("claimed", false);
        lot.addProperty("highest_bid_amount", 0);
        lot.add("bids", new JsonArray());
        lot.addProperty("tier", "RARE");
        lot.addProperty("category", "accessories");
        lot.addProperty("item_name", "Ring");
        lot.addProperty("item_lore", "RARE ACCESSORY");
        lot.addProperty("item_bytes", item(uuid, "RING", 1, false));
        return lot;
    }

    private static String item(String uuid, String id, int count, boolean extra) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(9); out.writeUTF("i"); out.writeByte(10); out.writeInt(1);
            out.writeByte(1); out.writeUTF("Count"); out.writeByte(count);
            out.writeByte(10); out.writeUTF("tag");
            out.writeByte(10); out.writeUTF("display");
            out.writeByte(8); out.writeUTF("Name"); out.writeUTF("Ring"); out.writeByte(0);
            out.writeByte(10); out.writeUTF("ExtraAttributes");
            out.writeByte(8); out.writeUTF("uuid"); out.writeUTF(uuid);
            out.writeByte(8); out.writeUTF("id"); out.writeUTF(id);
            if (extra) {
                out.writeByte(3); out.writeUTF("rarity_upgrades"); out.writeInt(1);
            }
            out.writeByte(0); out.writeByte(0);
            out.writeByte(2); out.writeUTF("Damage"); out.writeShort(0);
            out.writeByte(0); out.writeByte(0);
        }
        return Base64.getEncoder().encodeToString(buffer.toByteArray());
    }
}
