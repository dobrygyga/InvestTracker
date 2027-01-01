package investtracker;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import static investtracker.Paint.*;

/** Local SQLite controls. A confirmation always refers to the original profile or backup. */
final class DataPanel {
    private enum Page { HOME, PROFILE, RESTORE, CLEAR, IMPORT, TYPES, PERIOD }
    private static final DateTimeFormatter STAMP=DateTimeFormatter.ofPattern("dd.MM.yyyy  HH:mm:ss");
    private static final String[] TYPES={null,"orders","events","transactions","sessions","notifications","portfolios","stock","alerts"};
    private static final String[] LABELS={"Все записи","Ордера","События","Сделки","Сессии","Уведомления","Портфели","Остатки","Оповещения"};
    private static final int[] DAYS={0,7,30,90,365};
    private final Dashboard ui;
    private Paint p;
    private Page page=Page.HOME;
    private int type,days;
    private long refreshAt,bytes,orders,sessions,trades;
    private String loadedProfile,confirmation;
    private OrderTracker.Context confirmContext,taskContext;
    private Path lastBackup;
    private boolean available,copying;
    private CompletableFuture<Path> task;
    private record Summary(long bytes,Path backup,long orders,long trades,long sessions){}
    private CompletableFuture<Summary> summary;
    private OrderTracker.Context summaryContext;

    DataPanel(Dashboard ui){this.ui=ui;}

    void dismiss(){page=Page.HOME;confirmation=null;confirmContext=null;refreshAt=0;}
    boolean escape(){
        if(page==Page.HOME)return false;
        ui.field=ui.query="";
        dismiss();return true;
    }
    private static String profileName(String key){
        if(key==null||key.isBlank())return "не определён";
        String name=key.substring(key.lastIndexOf(':')+1);
        return name.isBlank() || name.equalsIgnoreCase("unknown")?"не определён":name;
    }
    private static String date(Path backup){
        if(backup==null)return "Копий пока нет";
        return STAMP.format(Instant.ofEpochMilli(backup.toFile().lastModified()).atZone(ZoneId.systemDefault()));
    }
    private void refresh(long now){
        var db=ui.orders.store;
        String key=ui.orders.profile;
        if(ui.orders.uncertain()){available=false;refreshAt=0;return;}
        if(ui.orders.async()){
            if(!ui.orders.current(summaryContext)){summary=null;refreshAt=0;available=false;}
            if(summary!=null&&summary.isDone()){
                try{
                    var result=summary.join();
                    bytes=result.bytes;lastBackup=result.backup;orders=result.orders;
                    trades=result.trades;sessions=result.sessions;available=true;
                }catch(RuntimeException e){ui.message("Не удалось прочитать сводку SQLite");}
                summary=null;
            }
            if(summary==null&&now>=refreshAt&&ui.orders.ready()&&!ui.orders.queue.paused){
                summaryContext=ui.orders.context();refreshAt=now+5000;
                summary=ui.orders.queue.read(s->new Summary(s.size(),s.latestBackup(),s.count(key,"orders"),
                        s.count(key,"transactions"),s.count(key,"sessions")));
            }
            return;
        }
        if(now<refreshAt && Objects.equals(loadedProfile,key))return;
        loadedProfile=key;refreshAt=now+5000;available=false;
        if(db==null)return;
        try{
            bytes=db.size();lastBackup=db.latestBackup();
            orders=db.count(key,"orders");trades=db.count(key,"transactions");sessions=db.count(key,"sessions");
            available=true;
        }catch(RuntimeException error){ui.message("Ошибка чтения SQLite. Проверь доступ к папке config/investtracker");}
    }
    private void saveFile(boolean backup,boolean csv,long now){
        var db=ui.orders.store;
        String key=ui.orders.profile,collection=TYPES[type];
        long since=days==0?0:Math.max(0,now-days*86_400_000L);
        copying=backup;
        taskContext=ui.orders.context();
        task=ui.orders.async()?ui.orders.queue.read(s->backup?s.backup():s.export(key,collection,since,csv)):
                CompletableFuture.supplyAsync(()->backup?db.backup():db.export(key,collection,since,csv));
    }
    private void confirm(Page requested){
        confirmContext=ui.orders.context();confirmation=confirmContext.profile();page=requested;
    }
    private void apply(){
        if(!ui.orders.current(confirmContext)){
            ui.message("Профиль изменился. Действие отменено");dismiss();return;
        }
        var tracker=ui.orders;
        if(tracker.async()){
            var request=confirmContext;
            var op=LedgerQueue.Service.valueOf(page.name());
            tracker.queue.service(op,lastBackup).whenComplete((message,e)->{
                refreshAt=0;
                if(!tracker.current(request)&&!(op==LedgerQueue.Service.RESTORE&&
                        request.profile().equals(tracker.profile)&&request.connection()==tracker.context().connection()))return;
                ui.message(e==null?message:e instanceof OrderStore.InvalidData?e.getMessage():"Операция отменена • проверь базу и профиль");
            });
            dismiss();return;
        }
        try{
            if(page==Page.IMPORT){
                ui.message(ui.s.afk.confirmImport(confirmation)?"Портфели перенесены":"Не удалось перенести портфели");
            }else if(page==Page.CLEAR){
                ui.message(tracker.clearHistory()?"История профиля очищена":"Не удалось очистить историю");
            }else if(page==Page.RESTORE){
                tracker.store.restore(lastBackup);
                tracker.reload();
                ui.message(tracker.error.isEmpty()?"База восстановлена. Прежнее состояние сохранено в backups":tracker.error);
            }
        }catch(OrderStore.InvalidData bad){
            ui.message(bad.getMessage());
        }catch(RuntimeException failed){
            ui.message(page==Page.RESTORE?"Ошибка восстановления. Проверь файл копии и базу":"Ошибка очистки истории");
        }finally{dismiss();}
    }
    private void profile(){
        p.bold("Указать профиль SkyBlock",300,260,31,FG);
        p.text("Введи имя профиля SkyBlock, например Apple. Проверь его в меню профилей игры.",302,344,20,GRAY);
        p.text("Выбранный профиль определяет, куда записываются новые ордера и сделки.",302,382,20,GRAY);
        boolean active="search".equals(ui.field);
        p.box(301,428,553,48,8,BLOCK);
        p.outline(301,428,553,48,8,active?ACC:LINE);
        p.fit(ui.query.isEmpty()&&!active?"Имя профиля":ui.query+(active?"│":""),319,452,22,FG,514);
        ui.hit(301,428,553,48,()->ui.field="search");
        ui.button("Отмена",301,519,200,48,false,this::escape);
        ui.button("Применить",522,519,258,48,true,()->{
            String name=ui.query.strip();
            if(name.isEmpty()){ui.message("Введите имя профиля");return;}
            try{
                if(ui.orders.manualProfile(name)){escape();ui.message(ui.orders.error.isEmpty()?"Профиль выбран":ui.orders.error);}
                else ui.message("Проверь подключение к Hypixel и имя профиля");
            }catch(RuntimeException error){ui.message("Не удалось загрузить профиль");}
        });
    }
    private void warning(){
        if(page==Page.IMPORT){
            p.bold("Перенести старые портфели?",302,267,31,FG);
            p.fit("Профиль   "+profileName(confirmation),302,340,23,ACC,1110);
            p.text("Планы из investtracker-portfolios.json будут добавлены в выбранный профиль.",302,391,20,FG);
            p.text("Исходный файл останется без изменений. Повторный перенос будет отключён.",302,432,20,GRAY);
            ui.button("Отмена",303,520,220,48,false,this::escape);
            ui.button("Перенести",561,520,343,48,true,this::apply);
            return;
        }
        boolean restore=page==Page.RESTORE;
        p.bold(restore?"Восстановить всю базу?":"Очистить историю профиля?",302,267,31,FG);
        if(restore){
            p.bold("Все профили и портфели будут заменены данными из копии",302,348,22,AMBER);
            p.fit(date(lastBackup)+"    •    "+lastBackup.getFileName(),302,395,18,FG,1110);
            p.text("Перед восстановлением будет создана резервная копия текущей базы.",302,439,20,GRAY);
        }else{
            p.fit("Профиль   "+profileName(confirmation),302,340,23,RED,1110);
            p.text("Будут удалены архивные ордера, события, уведомления, сессии и сделки.",302,391,20,FG);
            p.text("Активные ордера, портфели и остатки сохранятся. Перед очисткой создадим копию базы.",302,432,20,GRAY);
        }
        ui.button("Отмена",303,520,220,48,false,this::escape);
        String label=restore?"Восстановить все профили":"Подтвердить очистку";
        p.box(561,520,343,48,9,ui.over(561,520,343,48)?0xffa6ad:RED);
        p.mid(label,732,544,19,BG);
        ui.hit(561,520,343,48,this::apply);
    }
    private void picker(){
        boolean isType=page==Page.TYPES;
        p.bold(isType?"Тип записей для экспорта":"Период экспорта",301,258,31,FG);
        ui.button("Назад",1247,235,184,45,false,this::escape);
        for(int i=0;i<(isType?LABELS.length:DAYS.length);i++){
            int idx=i;
            String text=isType?LABELS[i]:durationLabel(DAYS[i]);
            ui.button(text,302+i%3*383,335+i/3*84,352,58,isType?i==type:DAYS[i]==days,()->{
                if(isType)type=idx;else days=DAYS[idx];
                escape();
            });
        }
        p.text("Экспортируется только текущий профиль. Период определяется по времени записи.",302,626,18,GRAY);
    }
    private static String durationLabel(int days){return days==0?"За всё время":days+" дней";}

    void draw(Paint paint,long now){
        this.p=paint;
        if(task!=null&&!ui.orders.current(taskContext)){task=null;refreshAt=0;}
        if(task!=null){
            if(!task.isDone()){
                p.mid(copying?"Создаю резервную копию…":"Сохраняю файл…",862,466,25,ACC);
                return;
            }
            try{
                Path file=task.join();
                ui.message("Сохранено в config/investtracker/"+file.getParent().getFileName()+"/");
            }catch(RuntimeException error){ui.message("Файл не сохранён. Проверь место и права доступа");}
            task=null;refreshAt=0;
        }
        if(page==Page.RESTORE||page==Page.CLEAR||page==Page.IMPORT){warning();return;}
        if(page==Page.PROFILE){profile();return;}
        if(page==Page.TYPES||page==Page.PERIOD){picker();return;}
        refresh(now);
        p.bold("Управление данными",299,254,31,FG);
        p.box(1207,233,225,40,14,TINT);p.mid("SQLite  ·  Локально",1320,253,18,ACC);
        p.fit("Профиль   "+profileName(ui.orders.profile),301,318,20,FG,620);
        ui.button("Указать профиль",1194,297,238,42,false,()->{
            ui.field="search";ui.query="";page=Page.PROFILE;
        });
        if(ui.orders.uncertain()){
            p.fit(ui.orders.profileWarning(),302,459,23,AMBER,1110);
            p.mid("Проверь имя в игре и нажми «Указать профиль»",857,510,19,GRAY);
            return;
        }
        if(ui.orders.loading()){p.mid("Загружаю данные профиля…",857,459,25,ACC);return;}
        if(!available&&summary!=null){p.mid("Читаю сводку SQLite…",857,459,25,ACC);return;}
        if(!available){
            p.fit(ui.orders.error.isEmpty()?"База SQLite недоступна":ui.orders.error,302,459,23,AMBER,1110);
            p.mid("Проверь доступ к config/investtracker и перезапусти игру",857,510,19,GRAY);
            return;
        }
        if(ui.s.afk.importPending)ui.button("Перенести старые планы",925,297,255,42,false,()->confirm(Page.IMPORT));
        p.box(293,359,1148,86,12,BLOCK);
        String[] titles={"Размер всей базы","Ордера","Сделки","Сессии"};
        String[] values={format("%.2f МБ",bytes/1048576d),number(orders),number(trades),number(sessions)};
        for(int i=0;i<4;i++){
            int x=435+287*i;
            if(i>0)p.line(x-143,373,x-143,431,LINE,1);
            p.mid(titles[i],x,382,18,GRAY);p.mid(values[i],x,417,24,FG);
        }
        p.symbol(5,314,481,ACC);p.bold("Хранение истории",345,481,21,FG);p.end("Бессрочно",1432,481,20,FG);
        p.line(295,513,1439,513,LINE,1);
        p.symbol(2,314,551,ACC);p.bold("Резервные копии",345,539,21,FG);
        p.text("Все профили   ·   "+date(lastBackup),345,568,17,GRAY);
        ui.button("Создать копию",973,530,216,44,true,()->saveFile(true,false,now));
        ui.button("Восстановить",1205,530,226,44,false,()->{
            if(lastBackup==null)ui.message("Сначала создай резервную копию");
            else confirm(Page.RESTORE);
        });
        p.line(295,592,1439,592,LINE,1);
        p.symbol(4,314,626,ACC);p.bold("Экспорт",345,626,21,FG);
        ui.button(LABELS[type],532,605,224,43,false,()->page=Page.TYPES);
        ui.button(durationLabel(days),770,605,209,43,false,()->page=Page.PERIOD);
        ui.button("Экспорт CSV",995,605,208,43,true,()->saveFile(false,true,now));
        ui.button("Экспорт JSON",1218,605,213,43,true,()->saveFile(false,false,now));
        p.line(295,661,1439,661,LINE,1);
        p.box(300,675,269,42,8,ui.over(300,675,269,42)?0x462836:BG);
        p.outline(300,675,269,42,8,RED);p.mid("Очистить историю",434,696,18,RED);
        ui.hit(300,675,269,42,()->confirm(Page.CLEAR));
        p.text("Только текущий профиль   ·   потребуется подтверждение",595,696,17,GRAY);
    }
}
