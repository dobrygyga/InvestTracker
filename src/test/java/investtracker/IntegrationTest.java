package investtracker;

import com.google.gson.JsonParser;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.impl.metadata.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;

public final class IntegrationTest {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    public static void main(String[] args)throws Exception{
        Path work=Files.createTempDirectory("it-fabric-test");
        try{
            try(var stream=IntegrationTest.class.getResourceAsStream("/fabric.mod.json")){
                var mod=ModMetadataParser.parseMetadata(stream,"InvestTracker",List.of(),
                        new VersionOverrides(),new DependencyOverrides(work),false);
                check(mod.getId().equals("investtracker"),"metadata");
                var versions=Map.of("minecraft","26.3","java","25","fabric-api","0.170.0+26.3","fabricloader","0.20.1");
                check(mod.getVersion().getFriendlyString().equals(Market.VERSION + "+mc" + versions.get("minecraft")),
                        "Fabric version must match the API client and Minecraft versions");
                for(var dep:mod.getDependencies())
                    check(dep.matches(Version.parse(versions.get(dep.getModId()))),dep.getModId());
                var type=Class.forName(mod.getEntrypoints("client").getFirst().getValue(),false,IntegrationTest.class.getClassLoader());
                check(ClientModInitializer.class.isAssignableFrom(type),"entrypoint");
                Class.forName("investtracker.InvestTracker$Panel",false,IntegrationTest.class.getClassLoader());
            }
            panel(work.resolve("settings"));
        }finally{
            Files.deleteIfExists(work.resolve("settings"));Files.deleteIfExists(work);
        }
        System.out.println("IntegrationTest OK (Fabric metadata, panel, settings, HUD)");
    }
    private static void panel(Path path){
        var s=new Settings(path);
        Session t=new Session();
        var m=new Market();
        long now=System.currentTimeMillis();
        var d=new Dashboard(s,t,m,()->{});
        var frame=new BufferedImage(Dashboard.W,Dashboard.H,BufferedImage.TYPE_INT_ARGB);
        Runnable draw=()->d.render(frame,null,0,0,now);
        check(Market.quadrupled(JsonParser.parseString("{\"perks\":[{\"name\":\"QUAD TAXES!!!\"}]}").getAsJsonObject()),"Derpy");
        check(s.tax(true)==.05,"Default tax");
        d.go(6);draw.run();d.click(960,385);draw.run();
        check(s.level==1,"Flipper");
        d.click(700,310);d.type("4");d.type("2");d.confirm();draw.run();
        check(new Settings(path).budget==42,"Budget persistence");
        d.go(1);draw.run();d.click(490,319);d.type("0");d.confirm();
        check(s.quantity==1000,"Invalid quantity");
        d.escape();draw.run();d.click(490,319);d.type("5");d.confirm();
        check(s.quantity==5,"New lot");
        m.bz.page=new Market.Page(now,1,1,List.of(new Bazaar.Flip("COAL","Coal",1,2,5,4,80,1,1,5,"Высокая",5,2,10,10)),
                Auctions.Sample.EMPTY,m.options(s),JsonParser.parseString("{\"lastUpdated\":"+now+"}").getAsJsonObject());
        d.render(frame,null,0,0,now+180001);d.click(720,426);draw.run();d.click(1000,250);
        check(s.favorites.isEmpty(),"Expired result must not open");
        draw.run();d.click(720,426);draw.run();d.click(1000,250);
        check(new Settings(path).favorites.contains("bz.COAL"),"Open row and save favorite");
        d.escape();draw.run();d.click(810,250);d.type("c");d.type("о");d.backspace();
        check(d.query.equals("c"),"search input");
        d.escape();draw.run();d.click(790,33);check(d.auction,"AH");
        t.record(false,true,"Coal",50,123,now-1000);
        for(boolean auction:new boolean[]{true,false}){
            d.switchMarket(auction);
            for(int i=0;i<Dashboard.SIDE.length;i++){d.go(i);draw.run();}
        }
        check(t.holdings(false).size()==1,"inventory");
        d.click(99,692);draw.run();d.click(600,475);
        check(t.holdings(false).isEmpty(),"Reset");
        check(Hud.menu("Bazaar ➜ Farming")==1 && Hud.menu("§8Manage Auctions")==2 && Hud.menu("Chest")==0,"HUD visibility");
        var hud=new BufferedImage(Hud.WIDTH,Hud.HEIGHT,BufferedImage.TYPE_INT_ARGB);
        Hud.render(hud,null,t.snapshot(false,now),false,0);
        int alpha=hud.getRGB(8,80)>>>24;
        check(alpha>110&&alpha<200,"overlay alpha");
        menus(now);
        m.close();
    }
    private static void menus(long now){
        check(Hud.menu("Manage Orders")==0&&Hud.menu("Manage Orders",1)==1,"order submenu needs evidence");
        check(Hud.menu("Mining ➜ Coal",1)==1&&Hud.menu("Your Bids",2)==2,"navigation");
        check(Hud.menu("BazaarStorage")==0&&Hud.menu("My Auction View chest")==0,"false matches");
        check(Hud.layout(true,true,Hud.menu("Chest"),800,480,100)==null,"ordinary chest");
        check(Hud.layout(false,true,1,800,480,100)==null&&Hud.layout(true,false,2,800,480,100)==null,"server and setting");
        var session=new Session();
        check(session.snapshot(false,now).seconds()==0,"no trades yet");
        session.accept("[Bazaar] Bought 10x Coal for 40 coins!",now);
        session.accept("You purchased Coal for 100 coins!",now+1000);
        for(boolean ah:new boolean[]{false,true}){
            int kind=Hud.menu(ah?"BIN Auction View":"Bazaar ➜ Mining");
            var box=Hud.layout(true,true,kind,800,480,100);
            check(box!=null&&box.x()>488&&box.y()>0&&box.y()==800-box.x()-box.width(),"top right");
            check(Hud.layout(true,true,kind,270,480,100)==null,"insufficient width");
            check(Hud.layout(true,true,kind,800,45,100)==null,"insufficient height");
            check(Hud.layout(true,true,0,800,480,100)==null,"menu closed");
            var snapshot=session.snapshot(ah,now+65000);
            check(snapshot.seconds()==65&&snapshot.item().equals("Coal")&&snapshot.stage().equals("Куплено")
                    &&snapshot.done()==(ah?1:10)&&snapshot.total()==snapshot.done(),"item, stage, amount and timer");
            var image=new BufferedImage(Hud.WIDTH,Hud.height(ah),BufferedImage.TYPE_INT_ARGB);
            Hud.render(image,null,snapshot,ah,1);
            check((image.getRGB(8,80)>>>24)==0xa4,"translucent HUD");
            check((image.getRGB(90,312)&0xffffff)==(Paint.ACC&0xffffff),"progress bar");
        }
        session.reset();
        check(session.snapshot(false,now+80000).seconds()==0&&session.snapshot(true,now+80000).item().isEmpty(),"manual reset");
    }
}
