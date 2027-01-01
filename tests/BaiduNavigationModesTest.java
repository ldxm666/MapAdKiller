package org.navkit.bgeo;

import android.os.Looper;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.navkit.core.NavMode;
import org.navkit.core.NavigationTelemetry;
import org.navkit.core.NavigationTelemetryHub;

/** Mirrors the public 22.4.0 route protobuf shape. Each Steps group can contain alternatives. */
public final class BaiduNavigationModesTest {
    private static int checks;
    private static final String PKG = "com.baidu.BaiduMap";
    private static final BaiduLiveTelemetry live = BaiduLiveTelemetry.INSTANCE;

    private static void check(boolean success, String message) {
        checks++;
        if (!success) throw new AssertionError(message);
    }

    public static final class Cache {
        public Cache getRoute() { return this; }
        public List<Cache> getLegsList() { return Arrays.asList(this,this); }
        public List<Group> getStepsList() {
            return Arrays.asList(new Group(new Step(5,null)), new Group(new Step(3,"12路"),new Step(3,"备选路线")),
                null, new Group(new Step(7,null)), new Group(new Step(3,"地铁2号线")),new Group(new Step(8,null)));
        }
    }
    public static final class Group {
        private final List<Step> steps;
        Group(Step... steps) { this.steps = Arrays.asList(steps); }
        public List<Step> getStepList() { return steps; }
    }
    public static final class Step {
        final int type;
        final Vehicle vehicle;
        Step(int type, String line) { this.type=type; this.vehicle=line==null?null:new Vehicle(line); }
        public int getType() { return type; }
        public Vehicle getVehicle() { return vehicle; }
    }
    public static final class Vehicle {
        final String line;
        Vehicle(String line) { this.line=line; }
        public int getType() { return line.startsWith("地铁")?1:0; }
        public String getName() { return line; }
        public String getStartName() { return "东站"; }
        public String getEndName() { return "西站"; }
    }
    public static final class Guide {
        public String guideInfo="左转#进入人民路";
        public String nextDisInfo="150米";
        public int bwalkFlag=1;
    }
    public static final class Unknown {
        public String guideInfo="进入步行街";
    }
    public static final class Transfer {
        public int z=9;
        public Guide I=new Guide();
    }

    public static void main(String[] args) throws Exception {
        if (Looper.getMainLooper()==null) Looper.prepareMainLooper();
        check(live.walkBikeMode(0,"直行")==NavMode.WALKING,"explicit walk");
        check(live.walkBikeMode(1,"直行")==NavMode.CYCLING,"explicit cycle");
        check(live.walkBikeMode(1,"电动自行车导航")==NavMode.EBIKE,"explicit electric bike");
        check(live.walkBikeMode(-1,"步行导航")==NavMode.WALKING,"explicit walking text");
        check(live.walkBikeMode(-1,"骑行导航")==NavMode.CYCLING,"explicit cycling text");
        check(live.walkBikeMode(-1,"进入步行街")==NavMode.UNKNOWN,"street name cannot select a mode");
        check(live.walkBikeMode(-1,"注意电动车")==NavMode.UNKNOWN,"road warning cannot select a mode");
        Cache cache=new Cache();
        BaiduLiveTelemetry.RouteStepInfo trip=live.extractRouteStepInfo(cache,3,7,false);
        check(trip.getLegs().size()==5 && trip.getCurrentLeg()==2,"skip alternatives and null steps without shifting index");
        NavMode[] expected={NavMode.WALKING,NavMode.BUS,NavMode.CYCLING,NavMode.METRO,NavMode.TAXI};
        for(int i=0;i<expected.length;i++) check(trip.getLegs().get(i).mode==expected[i],"leg "+i);
        check(trip.getHasBus() && trip.getHasSubway(),"mixed route modes");
        check("地铁2号线".equals(trip.getNextVehicleLineName()) && "东站".equals(trip.getNextVehicleStartStop()),"next vehicle");
        trip=live.extractRouteStepInfo(cache,1,3,false);
        check("12路".equals(trip.getLineName()) && "西站".equals(trip.getStepEndName()),"selected vehicle and target");
        check(live.extractRouteStepInfo(cache,2,-1,false).getCurrentLeg()==-1,"unidentified step stays unknown");
        check(live.extractRouteStepInfo(null,-1,-1,false).getLegs().isEmpty(),"missing route stays absent");
        check(live.extractRouteStepInfo(null,2,7,false).getLegs().get(0).mode==NavMode.CYCLING,"known connector without plan");
        NavigationTelemetryHub.resetForTest();
        Method guide=BaiduLiveTelemetry.class.getDeclaredMethod("handleWalkBikeGuideInfo",Object.class,boolean.class);
        guide.setAccessible(true);
        guide.invoke(live,new Unknown(),false);
        check(NavigationTelemetryHub.latestFresh(PKG)==null,"missing flag does not publish");
        guide.invoke(live,new Guide(),false);
        NavigationTelemetry current=NavigationTelemetryHub.latestFresh(PKG);
        check(current!=null && current.mode==NavMode.CYCLING && "人民路".equals(current.nextRoadName),"guide reaches hub");
        Method end=BaiduLiveTelemetry.class.getDeclaredMethod("handleSubscribeEnd",Object.class);
        end.setAccessible(true);
        end.invoke(live,"CAR_GUIDE_INFO");
        check(NavigationTelemetryHub.latestFresh(PKG)==current,"late driving end leaves bike active");
        end.invoke(live,"POI_INFO");
        check(NavigationTelemetryHub.latestFresh(PKG)==current,"unrelated POI end leaves navigation active");
        end.invoke(live,"WALK_GUIDE_INFO");
        check(NavigationTelemetryHub.latestFresh(PKG)==null,"walk-bike end clears session");
        Method transfer=BaiduLiveTelemetry.class.getDeclaredMethod("handleExtBusGuideInfo",Object.class);
        transfer.setAccessible(true);
        transfer.invoke(live,new Transfer());
        current=NavigationTelemetryHub.latestFresh(PKG);
        check(current!=null && current.currentLeg==0 && current.legs.get(0).mode==NavMode.CYCLING,
            "native transfer retains cycling mode");
        end.invoke(live,"WALK_GUIDE_INFO");
        check(NavigationTelemetryHub.latestFresh(PKG)==current,"transfer survives walk widget teardown");
        end.invoke(live,"BUS_GUIDE_INFO");
        check(NavigationTelemetryHub.latestFresh(PKG)==null,"transit end clears transfer");
        System.out.println("BaiduNavigationModesTest: "+checks+" assertions passed");
    }
}
