package investtracker;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-memory ledger of observed personal trades. Feed plain system messages on the
 * Minecraft client only. Public order-book changes cannot identify a player's fills.
 * Inventory is costed FIFO per market and displayed name, not by item UUID.
 */
public final class Session {
    record Totals(double revenue,double unpriced,double basis,double profit,double confirmed,int completed,
                  boolean estimated,boolean missingFees) {
        Totals plus(Totals other){
            return new Totals(revenue+other.revenue,unpriced+other.unpriced,basis+other.basis,
                    profit+other.profit,confirmed+other.confirmed,completed+other.completed,
                    estimated||other.estimated,missingFees||other.missingFees);
        }
        Double roi(){return basis>0?profit*100/basis:null;}
    }
    public record Snapshot(long seconds, double profit, double invested, int completed,
                           String item, String stage, int done, int total,Totals money,
                           Totals bz,Totals ah,long start,boolean lastAuction) {
        Snapshot(long seconds,double profit,double invested,int completed,String item,String stage,int done,int total){
            this(seconds,profit,invested,completed,item,stage,done,total,null,null,null,-1,false);
        }
        boolean estimated(){return money!=null&&money.estimated();}
        Snapshot closed(){return new Snapshot(seconds,profit,invested,completed,item,stage,done,total,money,bz,ah,-1,lastAuction);}
        boolean unknown(){return money!=null&&money.unpriced()>0&&money.basis()==0;}
    }
    record Tax(double rate,String source,boolean known){
        static Tax given(double rate){
            return Double.isFinite(rate)&&rate>=0&&rate<1?new Tax(rate,"EXPLICIT",true):new Tax(.0125,"UNKNOWN",false);
        }
    }

    private static final String BZ = "\\[Bazaar] ";
    private static final String AH = "(?:\\[Auction] )?";
    private static final String NUM = "(?:\\d{1,3}(?:,\\d{3})++|\\d++)";
    private static final String AMOUNT = NUM + "(?:\\.\\d++)?[kKmMbB]?";
    private static final String ITEMS = "(" + NUM + ") ?x (.{1,128}?)";
    private static final String COINS = "(" + AMOUNT + ") coins?";
    private static final Pattern INSTANT = Pattern.compile(BZ + "(Bought|Sold) " + ITEMS + " for " + COINS + "!");

    private static final Pattern BIN = Pattern.compile(AH + "You purchased (.{1,128}?) for " + COINS + "!");
    private static final Pattern COLLECT = Pattern.compile(AH + "You collected " + COINS
        + " from selling (.{1,128}?) to (?:\\[[^\\]]{1,20}] )?[\\w+]{1,24} in an auction!");
    private static final Pattern COLORS = Pattern.compile("(?i)§[0-9a-fk-orx]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private record Entry(boolean auction, String text) {}
    private record Lot(int quantity,double cost,String reservation,boolean estimated) {}

    private static final class Position {
        final ArrayDeque<Lot> lots = new ArrayDeque<>();
        int bought;
        int sold;
    }

    private static final class Ledger {
        final Map<String, Position> stock = new HashMap<>();
        double profit;
        double revenue,unpriced,basis,confirmed;
        boolean estimated,missingFees;
        Totals totals(){return new Totals(revenue,unpriced,basis,profit,confirmed,completed,estimated,missingFees);}
        void restore(Totals t){
            revenue=t.revenue;unpriced=t.unpriced;basis=t.basis;profit=t.profit;confirmed=t.confirmed;
            completed=t.completed;estimated=t.estimated;missingFees=t.missingFees;
        }
        double invested;
        int completed;
        String item = "";
        String stage = "";
        int done;
        int total;
        Ledger copy(){
            Ledger out=new Ledger();
            out.restore(totals());out.invested=invested;
            out.item=item;out.stage=stage;out.done=done;out.total=total;
            stock.forEach((name,p)->{
                Position q=new Position();
                q.bought=p.bought;q.sold=p.sold;q.lots.addAll(p.lots);
                out.stock.put(name,q);
            });
            return out;
        }
    }

    // Retain just enough context to price a direct Buy Order -> Sell Offer flip.
    // A duplicated product, cancellation or partial claim invalidates that inference.
    private record Pending(int quantity, double cost, int claimed) {}
    private static final Pending AMBIGUOUS = new Pending(0, 0, 0);
    private final Map<String, Pending> orders = new HashMap<>();
    private final LinkedHashMap<String, Long> recentlySeen = new LinkedHashMap<>();
    private final ArrayDeque<Entry> events = new ArrayDeque<>();
    private Ledger bazaar = new Ledger();
    private Ledger auctions = new Ledger();
    private Ledger current = bazaar;
    private Tax tax = new Tax(.0125,"UNKNOWN",false);
    private long started = -1;
    record Trade(boolean auction,boolean purchase,String item,int quantity,double amount,long time,
                 String reservation,String orderId,String source,String rawAmount,String moneyPrecision,
                 Double gross,Double net,Double taxRate,String taxSource,Double basis,Double profit,Double roi,
                 int unknownQuantity,boolean estimated,boolean missingFees){
        Trade(boolean auction,boolean purchase,String item,int quantity,double amount,long time){
            this(auction,purchase,item,quantity,amount,time,null,null,null,null,"EXACT",
                    null,null,null,null,null,null,null,0,false,false);
        }
    }
    private record Input(String source,String raw,boolean approximate,String reservation,
                         String orderId,Double gross,Tax tax,boolean uncertain){
        static Input plain(String source,String raw){
            return new Input(source,raw,shortened(raw),null,null,null,null,false);
        }
    }
    private static boolean shortened(String token){
        return token!=null&&!token.isEmpty()&&Character.isLetter(token.charAt(token.length()-1));
    }
    static boolean validTrade(String item,int quantity,double amount,long time){
        return item!=null&&!item.isBlank()&&item.length()<=128&&item.chars().noneMatch(Character::isISOControl)
                &&quantity>0&&validAmount(amount)&&time>=0;
    }
    java.util.function.Consumer<Trade> onTrade;
    Runnable onReset;
    synchronized void clearHistory(){
        var inventory=stock();
        var reset=onReset;onReset=null;
        try{reset();restoreStock(inventory);}finally{onReset=reset;}
    }
    /** A direct FLIP is a single acquisition reserved for exactly one sell offer. */
    synchronized void reserve(String item,int count,double price,String sale,long time){
        orders.remove(item);
        if(price<=0)return;
        if(!book(false,true,item,count,count*price,time,
                new Input("FLIP",null,false,sale,sale,null,null,false)))
            throw new IllegalStateException("Invalid FLIP");
    }
    synchronized boolean release(String item,String sale){
        var position=bazaar.stock.get(item);
        if(position==null)return false;
        boolean found=false;
        for(int i=position.lots.size();i>0;i--){
            var lot=position.lots.removeFirst();
            if(sale.equals(lot.reservation)){
                lot=new Lot(lot.quantity,lot.cost,null,lot.estimated);
                found=true;
            }
            position.lots.addLast(lot);
        }
        return found;
    }
    synchronized void restoreStock(List<Trade> lots){
        var listener=onTrade;onTrade=null;
        try{
            for(var lot:lots){
                boolean estimate=lot.estimated||!"EXACT".equals(lot.moneyPrecision);
                if(!book(lot.auction,true,lot.item,lot.quantity,lot.amount,lot.time,
                        new Input("STOCK",null,estimate,lot.reservation,null,null,null,false)))
                    throw new IllegalArgumentException("Invalid stock");
            }
            events.clear();started=-1;
            for(var ledger:List.of(bazaar,auctions)){
                ledger.item="";ledger.stage="";ledger.done=ledger.total=0;
            }
        }finally{onTrade=listener;}
    }
    /** Transfer a fully validated inventory without recording trades or invoking a prior profile's reset. */
    synchronized void install(Session staged){
        onTrade=null;onReset=null;reset();
        bazaar=staged.bazaar;auctions=staged.auctions;current=staged.current;started=staged.started;
        events.addAll(staged.events);
    }
    void restoreTotals(Snapshot snapshot){
        if(snapshot==null||snapshot.bz==null||snapshot.ah==null||snapshot.start<0)return;
        started=snapshot.start;bazaar.restore(snapshot.bz);auctions.restore(snapshot.ah);
        current=snapshot.lastAuction?auctions:bazaar;
        current.item=snapshot.item;current.stage=snapshot.stage;current.done=snapshot.done;current.total=snapshot.total;
    }
    // Immutable lots, pending orders and log entries can be shared across snapshots.
    synchronized void copyFrom(Session source){
        bazaar=source.bazaar.copy();auctions=source.auctions.copy();
        current=source.current==source.bazaar?bazaar:auctions;
        started=source.started;tax=source.tax;
        orders.clear();orders.putAll(source.orders);
        recentlySeen.clear();recentlySeen.putAll(source.recentlySeen);
        events.clear();events.addAll(source.events);
    }
    synchronized List<Trade> stock(){
        var result=new java.util.ArrayList<Trade>();
        for(boolean ah:new boolean[]{false,true}){
            (ah?auctions:bazaar).stock.forEach((name,p)->{
                for(var lot:p.lots)result.add(new Trade(ah,true,name,lot.quantity,lot.cost,0,
                        lot.reservation,null,null,null,lot.estimated?"APPROXIMATE":"EXACT",
                        null,null,null,null,null,null,null,0,lot.estimated,false));
            });
        }
        return result;
    }
    double unitCost(String item,int volume){
        Position p=bazaar.stock.get(item);
        if(p==null || volume<=0 || p.bought-p.sold<volume)return -1;
        int left=volume;double cost=0;
        for(var lot:p.lots){
            if(lot.reservation!=null)continue;
            int used=Math.min(left,lot.quantity);
            cost+=lot.cost*used/lot.quantity;left-=used;
            if(left==0)break;
        }
        return left==0?cost/volume:-1;
    }

    /** Fraction applied to gross instant sales only. Claimed proceeds are already net. */
    public synchronized void setBazaarTax(double fraction) {
        tax=Tax.given(fraction);
    }
    synchronized void setBazaarTax(Tax captured){tax=captured;}

    public synchronized void reset() {
        if(onReset!=null)onReset.run();
        started = -1;
        orders.clear();
        recentlySeen.clear();
        events.clear();
        current = bazaar = new Ledger();
        auctions = new Ledger();
    }

    static String tradeLine(String message,OrderParser.Event event){
        if(event!=null)return null;
        if(message==null||message.length()>1024)return null;
        String text=WHITESPACE.matcher(COLORS.matcher(message).replaceAll("").replace('\u00a0',' ')).replaceAll(" ").strip();
        if(INSTANT.matcher(text).matches()
                ||BIN.matcher(text).matches()||COLLECT.matcher(text).matches())return text;
        return null;
    }

    private Trade latest;
    synchronized Trade transfer(boolean buy,String item,ClaimLedger.Receipt receipt,
                                String id,String reservation,boolean uncertain){
        var input=new Input(buy?"CLAIM_BUY":"CLAIM_SELL",receipt.raw(),receipt.estimated(),
                reservation,id,receipt.gross(),null,uncertain||receipt.raw()==null);
        if(!book(false,buy,item,receipt.quantity(),receipt.amount(),receipt.time(),input))
            throw new IllegalStateException("Unusable Bazaar transfer");
        Pending order=orders.get(item);
        if(buy&&order!=null&&order!=AMBIGUOUS){
            long total=(long)order.claimed+receipt.quantity();
            if(total>=order.quantity)orders.remove(item);
            else orders.put(item,new Pending(order.quantity,order.cost,(int)total));
            if(total<=order.quantity){bazaar.done=(int)total;bazaar.total=order.quantity;}
        }
        return latest;
    }
    synchronized void setup(OrderParser.Event e){
        if(e.buy()){
            if(validAmount(e.coins())&&(orders.size()<64||orders.containsKey(e.item())))
                orders.merge(e.item(),new Pending(e.quantity(),e.coins(),0),(a,b)->AMBIGUOUS);
        }else{
            var position=bazaar.stock.get(e.item());
            if(position!=null&&e.quantity()<=position.bought-position.sold)showSale(e.item());
        }
    }
    synchronized void cancelBuy(){orders.clear();}

    /** Unknown messages, sell notifications and unclaimed fills carry no cash flow. */
    public synchronized void accept(String message, long nowMillis) {
        if (message == null || message.length() > 1024 || nowMillis < 0) return;
        String text = WHITESPACE.matcher(COLORS.matcher(message).replaceAll("").replace('\u00a0', ' '))
            .replaceAll(" ").strip();
        if (!(text.startsWith("[Bazaar] ") || text.startsWith("You purchased ")
            || text.startsWith("You collected ") || text.startsWith("[Auction] "))) return;
        // A client may forward the same packet twice within a tick. A longer cooldown
        // would swallow legitimate repeated purchases at the same price.
        Long previous = recentlySeen.get(text);
        if (previous != null && nowMillis >= previous && nowMillis - previous < 100) return;
        recentlySeen.put(text, nowMillis);
        if (recentlySeen.size() > 64) recentlySeen.pollFirstEntry();

        Matcher match = INSTANT.matcher(text);
        if (match.matches()) {
            boolean buy = match.group(1).equals("Bought");
            String raw=match.group(4);
            double gross=coins(raw);
            book(false,buy,match.group(3),quantity(match.group(2)),buy?gross:gross*(1-tax.rate),nowMillis,
                    new Input("INSTANT",raw,shortened(raw),null,null,buy?null:gross,buy?null:tax,false));
            return;
        }
        // Standalone Session users also go through the common Bazaar parser.
        var e=OrderParser.message(text);
        if(e!=null){
            switch(e.kind()){
                case CLAIM -> {
                    var r=ClaimLedger.Receipt.of(e,nowMillis);
                    if(r.valid())transfer(e.buy(),e.item(),r,null,!e.buy()&&localFlip(e.item())?"local":null,false);
                }
                case SETUP -> setup(e);
                case CANCEL -> {if(e.buy())cancelBuy();else release(e.item(),"local");}
                case FLIP -> {
                    var order=orders.remove(e.item());
                    if(order!=null&&order.claimed==0&&order.quantity==e.quantity())
                        reserve(e.item(),order.quantity,order.cost/order.quantity,"local",nowMillis);
                }
                default -> {}
            }
            return;
        }
        match = BIN.matcher(text);
        if (match.matches()) {
            book(true,true,match.group(1),1,coins(match.group(2)),nowMillis,Input.plain("BIN",match.group(2)));
            return;
        }
        match = COLLECT.matcher(text);
        if (match.matches()) {
            // A BIN lot may contain a stack. Treat the entire named lot as one item.
            book(true,false,match.group(2),1,coins(match.group(1)),nowMillis,Input.plain("COLLECT",match.group(1)));
        }
    }

    private boolean localFlip(String item){
        var p=bazaar.stock.get(item);
        return p!=null&&p.lots.stream().anyMatch(lot->"local".equals(lot.reservation));
    }
    // Display the full tracked position even when it is split across several offers.
    private void showSale(String item) {
        Position position = bazaar.stock.get(item);
        current = bazaar;
        bazaar.item = item;
        bazaar.stage = "Продано";
        bazaar.done = position.sold;
        bazaar.total = position.bought;
    }

    /**
     * Record a missing fill manually using its total purchase cost or net proceeds.
     * AH listing costs are not present in the collection message. Include them in
     * manually recorded trade costs when available.
     */
    public synchronized boolean record(boolean auction, boolean purchase, String item, int quantity,
                                       double amount, long nowMillis) {
        return book(auction,purchase,item,quantity,amount,nowMillis,Input.plain("MANUAL",null));
    }

    private boolean book(boolean auction,boolean purchase,String item,int quantity,double amount,long nowMillis,Input input){
        if(!validTrade(item,quantity,amount,nowMillis))return false;
        item=item.strip();
        Ledger ledger=auction?auctions:bazaar;
        Position position=ledger.stock.get(item);
        if(purchase&&position!=null&&quantity>Integer.MAX_VALUE-position.bought)return false;
        if(started<0)started=nowMillis;
        boolean fees=auction&&!purchase&&"COLLECT".equals(input.source);
        boolean estimate=input.uncertain||input.approximate||fees||input.tax!=null&&!input.tax.known;
        int unknown=0;
        Double basis=null,profit=null,roi=null;
        if(purchase){
            if(position==null){position=new Position();ledger.stock.put(item,position);}
            position.lots.addLast(new Lot(quantity,amount,input.reservation,estimate));
            position.bought+=quantity;
            ledger.invested+=amount;
            ledger.done=ledger.total=position.bought;
        }else{
            unknown=quantity;
            double cost=0;
            if(position!=null){
                if(auction&&position.lots.stream().mapToDouble(l->l.cost/l.quantity).distinct().limit(2).count()>1)
                    estimate=true;
                // One pass, retaining the original FIFO position of every unused lot.
                for(int i=position.lots.size();i>0;i--){
                    var lot=position.lots.removeFirst();
                    if(unknown==0||!java.util.Objects.equals(lot.reservation,input.reservation)){
                        position.lots.addLast(lot);continue;
                    }
                    int used=Math.min(unknown,lot.quantity);
                    double consumed=lot.cost*((double)used/lot.quantity);
                    if(used<lot.quantity)position.lots.addLast(new Lot(lot.quantity-used,lot.cost-consumed,
                            lot.reservation,lot.estimated));
                    estimate|=lot.estimated;
                    unknown-=used;cost+=consumed;position.sold+=used;
                }
                if(position.lots.isEmpty()){
                    ledger.completed++;ledger.stock.remove(item);
                }
            }
            double priced=amount*((double)(quantity-unknown)/quantity);
            ledger.revenue+=amount;ledger.unpriced+=amount-priced;
            ledger.missingFees|=fees;ledger.estimated|=estimate;
            if(unknown<quantity){
                basis=cost;profit=priced-cost;roi=profit*100/cost;
                ledger.basis+=cost;ledger.profit+=profit;
                if(!estimate)ledger.confirmed+=profit;
                ledger.invested=ledger.stock.isEmpty()?0:Math.max(0,ledger.invested-cost);
            }
            ledger.done=position==null?quantity:position.sold;
            ledger.total=position==null?quantity:position.bought;
        }
        current=ledger;
        ledger.item=item;
        ledger.stage=purchase?"Куплено":"Продано";
        if("FLIP".equals(input.source)){
            ledger.stage="В продаже";ledger.done=0;ledger.total=quantity;
        }
        String precision=input.approximate?"APPROXIMATE":"EXACT";
        String taxSource=input.tax!=null?input.tax.source:"CLAIM_SELL".equals(input.source)?"ALREADY_NET":"NOT_APPLICABLE";
        latest=new Trade(auction,purchase,item,quantity,amount,nowMillis,input.reservation,input.orderId,input.source,
                input.raw,precision,input.gross,purchase?null:amount,input.tax==null?null:input.tax.rate,
                taxSource,basis,profit,roi,unknown,estimate,fees);
        events.addFirst(describe(latest));
        if(events.size()>200)events.removeLast();
        if(onTrade!=null)onTrade.accept(latest);
        return true;
    }
    void restoreEntry(Trade trade){events.addLast(describe(trade));}
    private static Entry describe(Trade t){
        String detail=t.unknownQuantity>0?" · без цены покупки ×"+t.unknownQuantity:"";
        if(t.profit!=null)detail+=String.format(Locale.ROOT," · %s%+.2f · ROI %.2f%%",t.estimated?"≈":"",t.profit,t.roi);
        if(t.missingFees)detail+=" · комиссия листинга неизвестна";
        if(t.taxRate!=null&&t.taxSource!=null&&t.taxSource.contains("UNKNOWN"))detail+=" · налог оценочный";
        String stage="FLIP".equals(t.source)?"Flip Order":t.purchase?"Куплено":"Продано";
        return new Entry(t.auction,String.format(Locale.ROOT,"%s · %s ×%d %s · %s%.2f%s",
                t.auction?"AH":"BZ",stage,t.quantity,t.item,t.estimated?"≈":"",t.amount,detail));
    }

    public record Holding(String name, int bought, int sold, double cost) {}

    /** Only purchased inventory still held. This is not a server-side open-order count. */
    public synchronized List<Holding> holdings(boolean auction) {
        Ledger ledger = auction ? auctions : bazaar;
        return ledger.stock.entrySet().stream().map(e -> {
            Position p = e.getValue();
            return new Holding(e.getKey(), p.bought, p.sold,
                p.lots.stream().mapToDouble(Lot::cost).sum());
        }).sorted(java.util.Comparator.comparingDouble(Holding::cost).reversed()
            .thenComparing(Holding::name)).toList();
    }

    public synchronized List<String> history() {
        return events.stream().map(Entry::text).toList();
    }

    public synchronized List<String> history(boolean auction) {
        return events.stream().filter(e -> e.auction == auction).map(Entry::text).toList();
    }

    public synchronized Snapshot snapshot(long nowMillis) {
        return new Snapshot(seconds(nowMillis), bazaar.profit + auctions.profit,
            bazaar.invested + auctions.invested, bazaar.completed + auctions.completed,
            current.item,current.stage,current.done,current.total,bazaar.totals().plus(auctions.totals()),
            bazaar.totals(),auctions.totals(),started,current==auctions);
    }

    public synchronized Snapshot snapshot(boolean auction, long nowMillis) {
        Ledger ledger = auction ? auctions : bazaar;
        return new Snapshot(seconds(nowMillis), ledger.profit, ledger.invested, ledger.completed,
            ledger.item,ledger.stage,ledger.done,ledger.total,ledger.totals(),null,null,started,auction);
    }

    private long seconds(long nowMillis) {
        return started < 0 || nowMillis <= started ? 0 : (nowMillis - started) / 1000;
    }

    private static boolean validAmount(double amount) {
        return Double.isFinite(amount) && amount > 0 && amount < 1e15;
    }

    private static int quantity(String text) {
        try {
            return Integer.parseInt(text.replace(",", ""));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static double coins(String value) {
        double factor = switch (value.charAt(value.length() - 1)) {
            case 'k', 'K' -> 1e3;
            case 'm', 'M' -> 1e6;
            case 'b', 'B' -> 1e9;
            default -> 1;
        };
        String number = factor == 1 ? value : value.substring(0, value.length() - 1);
        return Double.parseDouble(number.replace(",", "")) * factor;
    }
}
