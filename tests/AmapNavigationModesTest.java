package org.navkit.geoassist;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.navkit.core.NavMode;
import org.navkit.core.NavigationTelemetry;
import org.navkit.core.NavigationTelemetryHub;
import org.navkit.core.TransitStage;

/** Exercise the same AMap decoders on both CN and Play production DEX. */
public final class AmapNavigationModesTest {
    private static final String PKG = "com.autonavi.minimap";
    private static int checks;
    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }
    private static void call(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = AmapLiveTelemetry.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        method.invoke(AmapLiveTelemetry.INSTANCE, args);
    }
    private static void ride(NavMode mode, String json) throws Exception {
        call("handleFootRideJson", new Class<?>[]{NavMode.class, String.class}, mode, json.replace('\'', '"'));
    }
    private static void drive(int type, String json) throws Exception {
        call("handleDriveLiveView", new Class<?>[]{int.class, String.class}, type, json.replace('\'', '"'));
    }
    private static int meters = 8100, seconds = 3600;
    public static Object stat(String key) {
        if (key.equals("distance")) return 9000;
        if (key.equals("remainDistance")) return meters;
        if (key.equals("remainTime")) return seconds;
        return null;
    }
    private static void update(String channel, String title, String text) throws Exception {
        call("handleNotificationChannelUpdate", new Class<?>[]{String.class,String.class,String.class},channel,title,text);
    }
    private static NavigationTelemetry latest() {return NavigationTelemetryHub.latestFresh(PKG);}
    private static void driving() throws Exception {
        NavigationTelemetryHub.clear(PKG);
        Field reader = AmapLiveTelemetry.class.getDeclaredField("routeStatReader");
        reader.setAccessible(true);
        reader.set(null, AmapNavigationModesTest.class.getMethod("stat", String.class));
        call("openDrivePage", new Class<?>[]{});
        String frame = "{'distance':18,'unit':'米','nextAction':'进入','nextTarget':'无名道路'}";
        drive(3, frame);
        check(latest()!=null && latest().nextStepDistance.equals("18米") && latest().remainingTime.isEmpty()
            && latest().remainingDistance.isEmpty(), "old route counters ignored at page creation");
        meters = 4500;
        drive(3, frame);
        check(latest().remainingDistance.equals("4.5公里") && latest().remainingTime.isEmpty(),
            "a new distance cannot validate the previous trip's duration");
        seconds = 3541;
        drive(3, frame);
        drive(5, "sou2@2x.webp");
        check(latest().remainingDistance.equals("4.5公里") && latest().remainingTime.equals("1小时")
            && latest().progressPercent==50 && latest().maneuver.equals("左转"), "drive counters and icon");
        drive(3, "{'remainDistance':'-1','routeRemainDist':4200,'remainTime':3600}");
        check(latest().remainingDistance.equals("4.2公里") && latest().remainingTime.equals("1小时")
            && latest().nextStepDistance.equals("18米") && latest().nextRoadName.equals("无名道路")
            && latest().modeIconKey.equals("left"), "summary frame preserves guidance");
        call("saveDriveSummary",new Class<?>[]{String.class},"{\"remainTime\":3601}");
        drive(3, frame);
        check(latest().remainingTime.equals("1小时1分钟"), "saved continuation time is seconds");
        update("drive","剩余 3.8公里","约1小时25分钟 预计19:30到达");
        check(latest().remainingTime.equals("1小时25分钟") && latest().remainingDistance.equals("3.8公里")
            && latest().modeIconKey.equals("left") && latest().nextStepDistance.equals("18米"),
            "remaining distance and ETA are not turn instructions");
        drive(3,"{'remainTime':null,'remainDistance':'--'}");
        NavigationTelemetry old = latest();
        check(old.remainingTime.equals("1小时25分钟") && old.remainingDistance.equals("3.8公里"), "invalid counters ignored");
        int[] activations = {0};
        NavigationTelemetryHub.setListener((pkg, telemetry, changed) -> { if (changed) activations[0]++; });
        drive(6,"");
        call("beginBusiness", new Class<?>[]{int.class}, 111);
        check(latest()==old && activations[0]==0, "foreground and wearable reconnect are not resume or end");
        call("resumeDriving", new Class<?>[]{});
        check(latest()==old && activations[0]==1, "explicit continue reactivates without resetting GPS age");
        NavigationTelemetryHub.setListener(null);
        call("handleWearableBizEnd", new Class<?>[]{int.class}, 111);
        check(latest()==null, "real driving end closes session");
        drive(3, frame);
        check(latest().sessionId!=old.sessionId && latest().remainingTime.isEmpty()
            && latest().remainingDistance.isEmpty(), "next drive cannot reuse stale counters");
        reader.set(null,null);
        NavigationTelemetryHub.clear(PKG);
    }
    public static void main(String[] args) throws Exception {
        driving();
        ride(null, "{'message':{'first_desc':'前方100米直行'}}");
        check(latest()==null, "missing mode not treated as walking");
        ride(null,"{'bizType':101,'message':{'first_desc':'80米后左转','next_route_name':'湖心大道'}}");
        check(latest().mode==NavMode.WALKING && latest().maneuver.equals("左转") &&
            latest().nextRoadName.equals("湖心大道"),"walking directions");
        ride(null, "{'bizType':101,'message':{'route_remain_dist':720,'route_remain_time':418}}");
        check(latest().remainingDistance.equals("720米") && latest().remainingTime.equals("7分钟")
            && latest().nextStepDistance.equals("80米") && latest().modeIconKey.equals("left"),
            "walking counters without prose preserve the next turn");
        long first=latest().sessionId;
        call("beginBusiness",new Class<?>[]{int.class},102);
        ride(null,"{'bizType':102,'message':{'first_desc':'前方150米右转'}}");
        check(latest().mode==NavMode.CYCLING && latest().sessionId!=first &&
            latest().nextRoadName.isEmpty(), "ride begins without the old road");
        ride(NavMode.CYCLING, "{'message':{'segment_remain_dist':120,'route_remain_dist':1600,'route_total_dist':2000}}");
        update("noti_ride", "骑行导航", "还剩1.6公里 15min");
        check(latest().remainingTime.equals("15min") && latest().progressPercent==20
            && latest().modeIconKey.equals("right") && latest().nextStepDistance.equals("120米"),
            "cycling summary preserves turn and does not parse minutes as meters");
        ride(null,"{'message':{'isArrived':true}}");
        ride(NavMode.WALKING,"{'message':{'status':0}}");
        check(latest()!=null && latest().mode==NavMode.CYCLING,"late unrelated arrival ignored");
        NavigationTelemetryHub.clear(PKG);
        update("noti_ride","骑行导航","预计18:20到达");
        check(latest().mode==NavMode.CYCLING && !latest().maneuver.equals("到达"),"ETA is not arrival");
        ride(NavMode.CYCLING,"{'message':{'vehicleType':'ebike','first_desc':'450米后直行'}}");
        check(latest().mode==NavMode.EBIKE && latest().maneuver.equals("直行"),"explicit electric bike");
        ride(NavMode.CYCLING,"{'message':{'isArrived':true}}");
        check(latest()==null,"ride arrival ends the matching trip");
        update("car_cruise","巡航","前方缓行");
        check(latest().mode==NavMode.CRUISE && latest().maneuver.equals("前方缓行"),"cruise is independent");
        update("car_cruise","巡航","道路畅通");
        check(latest().maneuver.equals("道路畅通") && latest().remainingDistance.isEmpty(),"no stale cruise facts");
        NavigationTelemetryHub.clear(PKG);
        update("bus","【步行180米】→地铁2号线→公交15路→步行","");
        check(latest().mode==NavMode.MIXED && latest().legs.size()==4 && latest().currentLeg==0 &&
            latest().stage==TransitStage.WALK_TO_STATION, "explicit itinerary keeps all known steps");
        update("bus","步行180米→【地铁2号线】→公交15路→步行","");
        check(latest().currentLeg==1 && latest().nextStepDistance.isEmpty(),"new segment clears walk distance");
        NavigationTelemetryHub.clear(PKG);
        String trip="{'message':{'segments':[{'type':'walk'},{'type':'subway','lineName':'2号线'},"
            +"{'type':'bus','lineName':'15路'}],'currentSegmentIndex':1,'title':'下一站 人民公园站'}}";
        call("handleTransitJson",new Class<?>[]{String.class},trip.replace('\'', '"'));
        check(latest().legs.size()==3 && latest().currentLeg==1 && latest().lineName.equals("2号线"),"structured transit legs");
        NavigationTelemetryHub.clear(PKG);
        update("metro","地铁2号线","还有3站下车");
        check(latest().mode==NavMode.METRO && latest().remainingStops==3 && latest().legs.isEmpty(),"no fabricated route");
        NavigationTelemetryHub.clear(PKG);
        System.out.println("PASS AmapNavigationModesTest checks="+checks);
    }
}
