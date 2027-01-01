package org.navkit.tgeo;

import android.os.Looper;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import org.navkit.core.NavMode;
import org.navkit.core.NavigationTelemetry;
import org.navkit.core.NavigationTelemetryHub;
import org.navkit.core.TransitStage;

/** Exercise the production Tencent callbacks with Route / BusRouteSegment-shaped data. */
public final class TmapLiveTelemetryTest {
    private static final String PKG="com.tencent.map";
    private static final TmapLiveTelemetry SDK=TmapLiveTelemetry.INSTANCE;
    private static int checks;
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static Method callback(String name,Class<?>... args)throws Exception{
        Method m=TmapLiveTelemetry.class.getDeclaredMethod(name,args);m.setAccessible(true);return m;
    }
    private static NavigationTelemetry current(){
        NavigationTelemetry t=NavigationTelemetryHub.latestFresh(PKG);
        check(t!=null&&t.sessionId!=0,"fresh Tencent trip");
        return t;
    }
    public static final class Route {
        // Deliberately arbitrary: the implementation must read the host's constant.
        public static final int ROUTE_TYPE_ELEC_BIKE=919;
        public int type=1,distance=7600,time=1200;
        public ArrayList<Segment> allSegments=new ArrayList<>();
        public Route(Segment... parts){allSegments.addAll(Arrays.asList(parts));}
    }
    public static final class Segment {
        public static final int CYCLE=71,TAXI=81;
        public int type,distance;
        public String name,on="甲站",off="乙站";
        Segment(int kind,String title,int meters){type=kind;name=title;distance=meters;}
    }
    public static final class Manager {public Route t;}
    public static final class Info {
        public Segment t,u,v;
        public int b,x=3,z,r=120;
    }
    public static void main(String[] ignored)throws Exception {
        if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
        NavigationTelemetryHub.resetForTest();
        Method start=callback("startEngine",Object.class,NavMode.class,Object.class);
        Method stop=callback("stopEngine",Object.class);
        Method update=callback("onRouteStateShowInfo",Object.class,Object.class);
        Method push=callback("onTransitPush",String.class,String.class);
        Method merge=callback("publishNavDataUpdate");
        Method modeFor=callback("effectiveWalkBikeMode",NavMode.class);
        Object walk=new Object(),bike=new Object(),bus=new Object(),car=new Object();
        Route route=new Route();
        start.invoke(SDK,walk,NavMode.WALKING,route);
        NavigationTelemetry t=current();long walking=t.sessionId;
        check(t.mode==NavMode.WALKING&&t.modeIconKey.equals("walk")&&t.maneuver.contains("步行"),"walking start");
        check(t.remainingDistance.equals("7.6公里")&&t.remainingTime.equals("20分钟"),"walk route fields");
        merge.invoke(SDK);push.invoke(SDK,"到达加油站","前方公交站");
        check(current().mode==NavMode.WALKING&&current().sessionId==walking,"push cannot replace walking");
        start.invoke(SDK,bike,NavMode.CYCLING,route);
        long cycling=current().sessionId;
        check(cycling!=walking&&current().mode==NavMode.CYCLING,"switch to cycling");
        start.invoke(SDK,bike,NavMode.CYCLING,route);
        check(current().sessionId==cycling,"nested bike start deduplicated");
        stop.invoke(SDK,walk);
        check(current().sessionId==cycling,"late walking stop cannot clear cycling");
        Route electric=new Route();electric.type=Route.ROUTE_TYPE_ELEC_BIKE;
        start.invoke(SDK,bike,NavMode.CYCLING,electric);
        merge.invoke(SDK);
        check(current().mode==NavMode.EBIKE&&current().modeIconKey.equals("bike"),"electric route survives generic updates");
        check(modeFor.invoke(SDK,NavMode.CYCLING)==NavMode.EBIKE,"bike outputer retains electric mode");
        check(modeFor.invoke(SDK,NavMode.WALKING)==null,"old walking event ignored");
        Segment first=new Segment(0,"",320),line=new Segment(1,"12路",2600),link=new Segment(Segment.CYCLE,"",550);
        Segment rail=new Segment(2,"地铁2号线",3100),taxi=new Segment(Segment.TAXI,"",800),last=new Segment(0,"",230);
        Route mix=new Route(new Segment(3,"",0),first,line,link,rail,taxi,last,new Segment(4,"",0));
        start.invoke(SDK,bus,NavMode.MIXED,mix);
        t=current();long mixed=t.sessionId;
        check(t.mode==NavMode.MIXED&&t.legs.size()==6&&t.currentLeg==0,"sentinels excluded");
        check(t.stage==TransitStage.WALK_TO_STATION&&t.nextStepDistance.equals("320米"),"initial walking step");
        check(t.legs.get(1).label.equals("12路")&&t.legs.get(3).label.equals("地铁2号线"),"line labels");
        check(t.legs.get(2).mode==NavMode.CYCLING&&t.legs.get(4).mode==NavMode.TAXI,"host connector constants");
        Manager m=new Manager();m.t=mix;
        Info info=new Info();info.t=line;info.u=link;info.v=rail;info.b=6;
        update.invoke(SDK,m,info);
        check(current().currentLeg==1&&current().remainingStops==3,"board bus");
        info.t=link;info.u=rail;info.v=taxi;info.z=1;info.b=22;
        update.invoke(SDK,m,info);
        check(current().currentLeg==2&&current().stage==TransitStage.TRANSFER,"bike transfer");
        info.t=rail;info.u=taxi;info.v=last;info.b=10;
        update.invoke(SDK,m,info);
        check(current().currentLeg==3&&current().stage==TransitStage.WAITING_ARRIVAL,"waiting after transfer");
        check(current().remainingStops==-1&&current().sessionId==mixed,"no old stop count or new session");
        callback("onTransitRouteInit",Object.class).invoke(SDK,mix);
        check(current().currentLeg==3,"duplicate route initialization cannot rewind progress");
        info.t=last;info.u=null;info.b=20;update.invoke(SDK,m,info);
        check(current().currentLeg==5&&current().stage==TransitStage.WALK_TO_DESTINATION,"last walk");
        info.b=16;update.invoke(SDK,m,info);
        check(current().progressPercent==100&&current().currentLeg==5,"arrival keeps route context");
        stop.invoke(SDK,bus);check(NavigationTelemetryHub.latestFresh(PKG)==null,"stop clears trip");
        start.invoke(SDK,bus,NavMode.MIXED,new Route(line));
        check(current().mode==NavMode.BUS,"single bus");
        start.invoke(SDK,bus,NavMode.MIXED,new Route(rail));
        check(current().mode==NavMode.METRO,"single metro");
        start.invoke(SDK,car,NavMode.DRIVING,null);
        update.invoke(SDK,m,info);stop.invoke(SDK,bus);
        check(current().mode==NavMode.DRIVING&&current().legs.isEmpty(),"old bus callbacks cannot replace driving");
        stop.invoke(SDK,car);
        push.invoke(SDK,"前方加油站","即将到达");
        check(NavigationTelemetryHub.latestFresh(PKG)==null,"generic push does not invent a bus trip");
        System.out.println("PASS TmapLiveTelemetryTest checks="+checks);
    }
}
