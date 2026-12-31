package investtracker;

import java.util.*;
import java.util.function.Consumer;
import static investtracker.Paint.*;
import static investtracker.OrderTracker.*;

final class Alerts {
    enum Kind {
        FILLED("Ордер заполнен",GREEN), OUTBID("Ордер перебит",RED),
        PARTIAL("Частичное заполнение",ACC), READY("Портфель закуплен",GREEN),
        DROP("Снижение прибыли",AMBER), LOSS("Угроза убытка",RED),
        REPRICE("Выгодно перевыставить",ACC), SLOT("Слот освобождён",GREEN),
        SYNC("Требуется сверка",AMBER), SOLD("Портфель продан",GREEN);
        final String title;
        final int color;
        Kind(String title,int color){this.title=title;this.color=color;}
        boolean important(){return color==RED||color==AMBER;}
        boolean market(){return this==OUTBID||this==REPRICE||this==DROP||this==LOSS;}
        boolean once(){return this==FILLED||this==SLOT||this==READY||this==SOLD;}
    }
    static final class Options {
        boolean enabled=true,quiet,smart=true,left;
        int priceTenths=5,delay=10,loss=15,repeat=5,seconds=5,count=3,volume=50,windows=1;
        Set<Kind> off=EnumSet.of(Kind.PARTIAL);
        Set<Kind> sound=EnumSet.of(Kind.FILLED,Kind.READY,Kind.OUTBID,Kind.LOSS,Kind.SOLD);
        boolean display(Kind kind){return enabled&&!quiet&&!off.contains(kind);}
        boolean audible(Kind kind){return display(kind)&&volume>0&&sound.contains(kind);}
        boolean desktop(Kind kind,boolean minimized){
            return display(kind)&&(windows==2||windows==1&&minimized);
        }
    }
    static final class Notice implements Cloneable {
        Notice copy(){
            try{return (Notice)super.clone();}
            catch(CloneNotSupportedException impossible){throw new AssertionError(impossible);}
        }
        String id=UUID.randomUUID().toString(),order,text;
        Kind kind;
        long time,marketStamp;
        String source;
        boolean read;
        Notice(Kind k,String order,String text,long time){
            kind=k;this.order=order;this.text=text;this.time=time;
        }
    }
    private final OrderTracker tracker;
    final List<Notice> notices=new ArrayList<>();
    final Deque<Notice> visible=new ArrayDeque<>();
    private final EnumMap<Kind,Long> general=new EnumMap<>(Kind.class);
    Options options=new Options();
    Consumer<Notice> output=n->{};
    Alerts(OrderTracker tracker){this.tracker=tracker;}
    void reset(){options=new Options();clear();}
    void copyFrom(Alerts source,boolean opening){
        if(opening)visible.clear();
        general.clear();general.putAll(source.general);
        // A previous worker result must not undo a more recent local mute.
        if(opening||!tracker.async())options=JSON.fromJson(JSON.toJsonTree(source.options),Options.class);
        notices.clear();
        for(Notice n:source.notices)notices.add(n.copy());
    }
    void committed(Notice n){
        if(!options.display(n.kind))return;
        visible.addFirst(n);
        while(visible.size()>Math.clamp(options.count,1,3))visible.removeLast();
        output.accept(n);
    }
    void clear(){notices.clear();visible.clear();general.clear();}
    void install(OrderRecords.Profile profile){
        clear();
        options=profile.options;
        notices.addAll(profile.notices);
        for(var n:notices)if(n.order.isEmpty())general.merge(n.kind,n.time,Math::max);
    }
    void save(){tracker.put("alerts","config",System.currentTimeMillis(),options);}
    void read(Notice n){
        if(!n.read){n.read=true;tracker.put("notifications",n.id,n.time,n);}
    }
    void readAll(){
        var changes=new ArrayList<OrderStore.Row>();
        for(Notice n:notices)if(!n.read){n.read=true;changes.add(tracker.row("notifications",n.id,n.time,n));}
        if(!changes.isEmpty())tracker.write(changes);
    }
    void send(Kind kind,Order order,String text,long time){
        if(!options.enabled||options.off.contains(kind))return;
        String id=order==null?"":order.id;
        var sent=order==null?general:order.signals;
        long previous=sent.getOrDefault(kind,-1L);
        if(previous>=0&&(order!=null&&kind.once()||time-previous<options.repeat*60000L))return;
        sent.put(kind,time);
        Notice n=new Notice(kind,id,text,time);
        if(order!=null){
            if(kind.market())n.marketStamp=order.lastQuote;
            else n.source=order.source;
        }
        notices.addFirst(n);
        if(notices.size()>300)notices.removeLast();
        var changes=new ArrayList<OrderStore.Row>();
        if(order!=null)changes.add(tracker.row("orders",order.id,order.updated,order));
        changes.add(tracker.row("notifications",n.id,time,n));
        tracker.write(changes);
        if(!options.quiet){
            committed(n);
        }
    }
    // Called only for a usable observation. Missing evidence leaves the episode untouched.
    private void condition(Kind kind,Order o,boolean present,boolean eligible,String text,long now){
        if(!present){o.signals.remove(kind);return;}
        o.signals.putIfAbsent(kind,-1L);
        if(eligible)send(kind,o,text,now);
    }
    void market(Order o,Advice a,long now){
        boolean useful=a.recommendation().startsWith("Перевыставить");
        boolean threshold=Math.abs(o.price-a.best())*1000>=o.price*options.priceTenths ||
                a.minutes()>0&&a.faster()>0&&a.minutes()-a.faster()>=options.delay;
        String line=o.item+"  ·  "+number(o.price)+" → "+number(a.best());
        condition(Kind.OUTBID,o,o.outbid,!options.smart||threshold&&useful,line,now);
        if(!Double.isFinite(a.keep()))return;
        condition(Kind.REPRICE,o,useful,!options.smart||threshold,o.item+"  ·  "+number(a.suggested())+" за шт.",now);
        o.peak=Math.max(o.peak,a.keep());
        condition(Kind.LOSS,o,a.keep()<0,true,o.item+"  ·  "+delta(a.keep()),now);
        boolean drop=a.keep()>=0&&o.peak>0&&a.keep()<=o.peak*(1-options.loss/100d);
        condition(Kind.DROP,o,drop,true,drop?o.item+"  ·  −"+Math.round((1-a.keep()/o.peak)*100)+"%":"",now);
    }
}
