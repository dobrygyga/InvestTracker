package investtracker;

import java.awt.image.BufferedImage;
import java.util.Locale;
import java.util.function.Function;
import static investtracker.Paint.*;

final class Hud {
    static final int WIDTH=400, HEIGHT=330;
    static int height(boolean ah){return ah?HEIGHT:424;}
    // Only English trade menus. Avoid interpreting generic Minecraft inventories as markets.
    static int menu(String title){return menu(title,0);}
    static int menu(String title,int navigation) {
        String s=title.replaceAll("§.","").strip().toLowerCase(Locale.ROOT);
        if(s.matches("bazaar(?:\\s*[➜➤→:(].*)?")||s.contains("bazaar")&&OrderParser.isOrders(title))return 1;
        if(s.matches("(?:auction house|auctions? browser|(?:bin )?auction view|manage auctions|create (?:bin )?auction|bin auction)(?:\\s*[➜➤→:(].*)?")
                ||s.startsWith("auctions:"))return 2;
        if(navigation==1&&(OrderParser.isOrders(title)||s.contains("➜")||
                s.matches("(?:create buy order|create sell offer|buy instantly|sell instantly|buy order options|sell offer options|flip order)\\b.*")))return 1;
        if(navigation==2&&(s.startsWith("your bids")||s.contains("➜")))return 2;
        return 0;
    }
    record Layout(int kind,int x,int y,int width,int height){}
    static Layout layout(boolean hypixel,boolean enabled,int kind,int width,int height,int scale){
        if(!hypixel||!enabled||kind!=1&&kind!=2)return null;
        int gap=Math.max(3,width/72),available=(width-176)/2-2*gap;
        int w=Math.min(available,Math.min((int)(width*.24*scale/100),(height-2*gap)*WIDTH/height(kind==2)));
        return w<56?null:new Layout(kind,width-gap-w,gap,w,w*height(kind==2)/WIDTH);
    }
    static void render(BufferedImage image,Function<String,BufferedImage> icons,Session.Snapshot s,boolean ah,int count){
        render(image,icons,s,ah,count,null,0);
    }
    static void render(BufferedImage image,Function<String,BufferedImage> icons,Session.Snapshot s,boolean ah,
                       int count,OrderTracker tracker,int maxSlots){
        try(Paint p=new Paint(image,icons)) {
            boolean orders=!ah && tracker!=null && image.getHeight()>=height(false);
            p.box(0,0,WIDTH,orders?height(false):HEIGHT,14,0xa4000000);
            p.logo(20,29,8);p.bold("InvestTracker",65,29,24,FG);p.end(ah?"AH":"BAZAAR",380,29,18,ACC);
            p.line(20,55,380,55,0x494952,1);
            if(tracker!=null&&(!tracker.error.isEmpty()||!tracker.profileWarning().isEmpty())){
                p.bold(!tracker.error.isEmpty()?"Данные недоступны":tracker.loading()?"Загрузка профиля":"Требуется сверка",20,106,22,tracker.loading()?ACC:AMBER);
                p.fit(!tracker.error.isEmpty()?tracker.error:tracker.profileWarning(),20,156,18,FG,360);
                if(!tracker.loading())p.text("F8 → Управление данными",20,208,19,GRAY);
                return;
            }
            boolean unpriced=s.money()!=null&&s.money().unpriced()>0;
            String[] titles={"Сессия",s.estimated()?"Прибыль ≈":"Прибыль",unpriced?"Без цены покупки":"Монет/час","Открытые позиции"};
            String[] values={timer(s.seconds()),s.unknown()?"—":delta(s.profit()),
                    unpriced?money(s.money().unpriced()):s.seconds()<60?"—":money(s.profit()*3600/s.seconds()),""+count};
            for(int i=0;i<(orders?3:4);i++){
                p.text(titles[i],20,78+i*32,21,FG);
                p.end(values[i],380,78+i*32,21,i==2&&unpriced?AMBER:i==1 || i==2?s.profit()<0?RED:GREEN:FG);
            }
            if(orders){orders(p,tracker,maxSlots,s);return;}
            p.line(20,198,380,198,0x494952,1);
            if(s.item().isEmpty()){
                p.bold("Ожидание сделки",20,237,21,ACC);
                p.text("Данные из сообщений игры",20,277,19,FG);
            }else lastTrade(p,s,222);
        }
    }

    private static void lastTrade(Paint p,Session.Snapshot s,int y){
        p.bold("Последняя операция",20,y,18,ACC);
        p.icon(s.item(),20,y+20,32);p.fit(s.item(),64,y+33,22,FG,310);
        p.fit(s.stage(),20,y+67,20,FG,185);p.end(number(s.done())+" / "+number(s.total()),380,y+67,20,FG);
        p.box(20,y+87,360,8,4,0x545360);
        if(s.total()>0)p.box(20,y+87,(int)(360d*s.done()/s.total()),8,4,ACC);
    }
    record Coverage(int known,int outbid,int missing){
        String label(){
            if(missing==0)return known==0?"—":Integer.toString(outbid);
            return (known==0?"Нет данных":outbid+" · нет данных")+" ("+missing+")";
        }
    }
    static Coverage coverage(OrderTracker tracker,long now){
        int known=0,outbid=0,missing=0;
        for(var row:tracker.openOrders()){
            if("FILLED".equals(row.state))continue;
            switch(tracker.competition(row,now)){
                case OUTBID -> {known++;outbid++;}
                case COMPETITIVE -> known++;
                case UNKNOWN -> missing++;
            }
        }
        return new Coverage(known,outbid,missing);
    }
    private static void orders(Paint p,OrderTracker tracker,int maxSlots,Session.Snapshot s){
        var counts=tracker.slotCounts();
        int slots=counts.occupied(),unknown=counts.unknown(),ready=0;
        long now=System.currentTimeMillis();
        var coverage=coverage(tracker,now);
        OrderTracker.Order latest=null;
        for(var row:tracker.openOrders()){
            if(!row.active())continue;
            if("FILLED".equals(row.state))ready++;
            if(latest==null || row.updated>latest.updated)latest=row;
        }
        p.line(20,166,380,166,0x494952,1);
        p.text("Ордера",20,190,21,FG);
        p.end(unknown>0?slots+"  ·  сверить "+unknown:slots+" / "+maxSlots,380,190,21,unknown>0?AMBER:FG);
        p.text("Заполнены",20,222,21,FG);p.end(""+ready,380,222,21,GREEN);
        p.text("Перебиты",20,254,21,FG);
        p.end(coverage.label(),380,254,19,coverage.outbid()>0?RED:coverage.missing()>0?AMBER:GRAY);
        p.line(20,278,380,278,0x494952,1);
        if(latest==null){
            if(unknown==0&&!s.item().isEmpty()){lastTrade(p,s,304);return;}
            p.bold(unknown>0?"Нужно проверить ордера":"Нет отслеживаемых ордеров",20,321,21,ACC);
            p.text("Открой Manage Orders для сверки",20,367,19,FG);
            return;
        }
        p.icon(OrderPanel.icon(latest),20,293,32);
        p.fit(latest.item,63,309,22,FG,317);
        p.text(latest.buy?"Закупка":"Продажа",20,346,20,FG);
        p.end(OrderPanel.amount(latest),380,346,21,FG);
        OrderPanel.progress(p,latest,20,367,360,12);
        p.fit(OrderPanel.observation(latest,System.currentTimeMillis()),20,401,16,GRAY,360);
    }
}
