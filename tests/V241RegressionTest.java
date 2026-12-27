package org.navkit.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.navkit.bgeo.BaiduSandboxKeepAlive;
import org.navkit.bgeo.BaiduSdkBlock;
import org.navkit.geoassist.AmapMsgTip;
import org.navkit.geoassist.AmapPlaceAds;
import org.navkit.geoassist.Config;
import org.navkit.geoassist.Perf;
import org.navkit.tgeo.TmapAds;

/** Regression tests for v2.4.1 fixes (#80/#81/#82/#83, always-on ads, Baidu crash guards). */
public final class V241RegressionTest {
    private static int checks;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    public static final class FakeTTCallback {
        int code;
        String msg;
        public void fail(int c, String m) { code = c; msg = m; }
    }

    public static final class FakeGdtListener {
        Exception err;
        public void onStartFailed(Exception e) { err = e; }
    }

    public static void main(String[] args) throws Exception {
        // 1. Version metadata & Tencent 11.9.0 target
        check("2.4.2.1".equals(Version.NAME), "version name is 2.4.2.1");
        check("2.4.2.1".equals(Version.LABEL), "version label is 2.4.2.1");
        check(Version.CODE == 24201, "version code is 24201");
        boolean foundTmap1190 = false;
        for (String[] row : Version.TARGETS) {
            if ("com.tencent.map".equals(row[0]) && row.length >= 3 && "11.9.0".equals(row[2])) {
                foundTmap1190 = true;
            }
        }
        check(foundTmap1190, "Tencent target bumped to 11.9.0");

        // 2. Amap top blue bar & location-top FirstPoint closable bubble
        check(AmapMsgTip.shouldBlock(false), "non-emergency Amap blue bar message blocked");
        check(!AmapMsgTip.shouldBlock(true), "emergency Amap alert preserved");

        JSONObject firstPoint = new JSONObject()
                .put("poiid", "B001")
                .put("extra", new JSONObject().put("showFirstBubble", 1).put("other", "keep"));
        Object stripped = AmapPlaceAds.stripFirstBubble(
                "path://amap_bundle_poi/src/FirstPoint.page.js", firstPoint.toString());
        check(stripped instanceof String, "FirstPoint payload stays string");
        JSONObject parsed = new JSONObject((String) stripped);
        check(parsed.getJSONObject("extra").getInt("showFirstBubble") == 0,
                "FirstPoint showFirstBubble forced to 0");
        check("keep".equals(parsed.getJSONObject("extra").getString("other")),
                "FirstPoint unrelated extra preserved");
        Object untouched = AmapPlaceAds.stripFirstBubble(
                "path://amap_bundle_poi/src/PoiDetail.page.js", firstPoint.toString());
        check(untouched == null || untouched.equals(firstPoint.toString()),
                "non-FirstPoint AJX payload untouched");

        // 3. Amap always-on ad policy, removed FC bypass keys (#87), & #81-3 144Hz stop in AmapPanel
        Set<String> removedAmapKeys = new HashSet<>(Arrays.asList(
                Config.K_ALIMAMA_SPLASH_OFF, Config.K_ALIMAMA_LOG_OFF, Config.K_HOTWORD_OFF,
                Config.K_FEED_OTHER, Config.K_HOME_MSG_BAR, Config.K_MAP_PROMO,
                Config.K_PLACE_RECOMMEND, Config.K_TAXI_ACTIVITY, Config.K_TAXI_COUPON,
                Config.K_TAXI_AD, Config.K_TAXI_OPERATION, Config.K_TAXI_TASK,
                Config.K_TAXI_VIP, Config.K_TAXI_MILEAGE, Config.K_MY_TASK,
                Config.K_MY_PROMO_ROW, Config.K_MY_GUESS,
                "amap_fc_freq_bypass", "amap_fc_bypass"
        ));
        boolean has144Stop = false;
        boolean hasPoiFirstBubble = false;
        for (PanelTypes.Group g : AmapPanel.groups()) {
            if (g.sections != null) {
                for (Object[] sec : g.sections) {
                    for (PanelTypes.Item item : (PanelTypes.Item[]) sec[1]) {
                        check(!removedAmapKeys.contains(item.key), "removed switch absent from AmapPanel: " + item.key);
                        if (Config.K_POI_FIRST_BUBBLE.equals(item.key)) hasPoiFirstBubble = true;
                    }
                }
            }
            if (g.items != null) {
                for (PanelTypes.Item item : g.items) {
                    check(!removedAmapKeys.contains(item.key), "removed switch absent from AmapPanel: " + item.key);
                    if (Config.K_POI_FIRST_BUBBLE.equals(item.key)) hasPoiFirstBubble = true;
                }
            }
            if (g.metrics != null) {
                for (PanelTypes.Metric m : g.metrics) {
                    if (Config.K_AMAP_FPS_TARGET.equals(m.key)) {
                        for (int v : m.values) if (v == 144) has144Stop = true;
                    }
                }
            }
        }
        check(has144Stop, "Amap FPS choices include 144Hz (#81-3)");
        check(hasPoiFirstBubble, "AmapPanel exposes poi_first_bubble switch");
        check(!Config.defaultVisible(Config.K_TRACK_OFF), "Amap K_TRACK_OFF defaults false");
        check(!Perf.enabled, "Perf.enabled defaults false in release");
        check(!Config.ALWAYS_BLOCKED_SHOW_KEYS.contains(Config.K_POI_FIRST_BUBBLE)
                && !Config.ALWAYS_BLOCKED_OFF_KEYS.contains(Config.K_POI_FIRST_BUBBLE),
                "Amap K_POI_FIRST_BUBBLE is not always-blocked");
        check(!Config.defaultVisible(Config.K_POI_FIRST_BUBBLE),
                "Amap K_POI_FIRST_BUBBLE defaults false");

        // 4. Tencent #82 helpers & always-on ad policy
        check(TmapAds.shouldStripToolbarItem("顺路赚钱", "", ""), "strip 顺路赚钱 by text");
        check(TmapAds.shouldStripToolbarItem("", "点击进入任务大厅", ""), "strip 任务大厅 by accessibility");
        check(TmapAds.shouldStripToolbarItem("更多", "",
                "https://4gimg.map.qq.com/map/06ef82e717a17e4423ad25a78bdce836.png"),
                "strip rider task hall by light icon url");
        check(TmapAds.shouldStripToolbarItem("更多", "",
                "https://4gimg.map.qq.com/map/bb8b2fa803810d2e66bc4639e4a668e9.png"),
                "strip rider task hall by dark icon url");
        check(!TmapAds.shouldStripToolbarItem("更多", "更多路线选项", "https://example.com/more.png"),
                "preserve normal route toolbar item");
        check(TmapAds.shouldBlockGlobalPopup("global_popup"), "block startup global_popup (#82-4)");
        check(!TmapAds.shouldBlockGlobalPopup("poi_marker"), "preserve poi_marker");
        check(!TmapAds.shouldBlockGlobalPopup("app_icon"), "preserve app_icon");

        for (org.navkit.tgeo.Spec.Cat cat : org.navkit.tgeo.Spec.cats()) {
            check(cat.id != org.navkit.tgeo.Spec.CAT_CONTENT, "Tencent CAT_CONTENT removed");
            for (org.navkit.tgeo.Spec.Row row : cat.rows) {
                check(!org.navkit.tgeo.Spec.isAlwaysBlocked(row.key),
                        "Tencent pure ad switch removed: " + row.key);
            }
        }

        // 5. Baidu crash guards (#Baidu crash) & always-on ad policy
        check(!BaiduSandboxKeepAlive.canRestart(false, 100L, 5000L, 0L),
                "never restart SandBoxService when client is null");
        check(!BaiduSandboxKeepAlive.canRestart(true, 0L, 5000L, 0L),
                "never restart SandBoxService before first host start");
        check(BaiduSandboxKeepAlive.canRestart(true, 100L, 5000L, 0L),
                "allow restart when host initialized SandBoxService");
        check(!BaiduSandboxKeepAlive.canRestart(true, 100L, 6500L, 5000L),
                "respect 3s restart cooldown");
        check(BaiduSandboxKeepAlive.canRestart(true, 100L, 8000L, 5000L),
                "allow restart after 3s cooldown");

        FakeTTCallback ttCb = new FakeTTCallback();
        check(BaiduSdkBlock.invokeTTAdFail(ttCb, -1, "blocked"), "TTAdSdk callback fail invoked");
        check(ttCb.code == -1 && "blocked".equals(ttCb.msg), "TTAdSdk callback received fail args");

        FakeGdtListener gdtCb = new FakeGdtListener();
        check(BaiduSdkBlock.invokeGdtStartFailed(gdtCb, "blocked"), "GDTAdSdk onStartFailed invoked");
        check(gdtCb.err != null && "blocked".equals(gdtCb.err.getMessage()), "GDTAdSdk received exception");

        for (org.navkit.bgeo.Spec.Cat cat : org.navkit.bgeo.Spec.cats()) {
            check(cat.id != org.navkit.bgeo.Spec.CAT_FEED
                    && cat.id != org.navkit.bgeo.Spec.CAT_POI
                    && cat.id != org.navkit.bgeo.Spec.CAT_ROUTE,
                    "Baidu pure-ad category removed: " + cat.id);
            for (org.navkit.bgeo.Spec.Row row : cat.rows) {
                check(!org.navkit.bgeo.Spec.isAlwaysBlocked(row.key),
                        "Baidu pure-ad switch removed: " + row.key);
            }
        }
        check(org.navkit.bgeo.Spec.defaultVisible(org.navkit.bgeo.Spec.K_FEED),
                "Baidu K_FEED container stays true to preserve weather/commute cards");
        check(!org.navkit.bgeo.Spec.defaultVisible(org.navkit.bgeo.Spec.K_FEED_CHIPS)
                && !org.navkit.bgeo.Spec.defaultVisible(org.navkit.bgeo.Spec.K_FEED_QUALITY),
                "Baidu feed chips and promo content always blocked");

        check(!org.navkit.bgeo.Spec.isAlwaysBlocked(org.navkit.bgeo.Spec.K_POI_HOTEL_INFO),
                "Baidu K_POI_HOTEL_INFO is not always-blocked");
        check(!org.navkit.bgeo.Spec.defaultVisible(org.navkit.bgeo.Spec.K_POI_HOTEL_INFO),
                "Baidu K_POI_HOTEL_INFO defaults false");
        check(!org.navkit.tgeo.Spec.isAlwaysBlocked(org.navkit.tgeo.Spec.K_POI_SPECIAL_GOODS),
                "Tencent K_POI_SPECIAL_GOODS is not always-blocked");
        check(!org.navkit.tgeo.Spec.defaultVisible(org.navkit.tgeo.Spec.K_POI_SPECIAL_GOODS),
                "Tencent K_POI_SPECIAL_GOODS defaults false");

        Map<String, Object> amapVals = new HashMap<>();
        amapVals.put(Config.K_HOME_MSG_BAR, true);
        amapVals.put(Config.K_PLACE_RECOMMEND, true);
        amapVals.put(Config.K_ALIMAMA_SPLASH_OFF, false);
        amapVals.put(Config.K_POI_FIRST_BUBBLE, true);
        check(!Config.readVisible(amapVals, Config.K_HOME_MSG_BAR), "Amap K_HOME_MSG_BAR ignores legacy true");
        check(!Config.readVisible(amapVals, Config.K_PLACE_RECOMMEND), "Amap K_PLACE_RECOMMEND ignores legacy true");
        check(Config.readVisible(amapVals, Config.K_ALIMAMA_SPLASH_OFF), "Amap K_ALIMAMA_SPLASH_OFF ignores legacy false");
        check(Config.readVisible(amapVals, Config.K_POI_FIRST_BUBBLE), "Amap K_POI_FIRST_BUBBLE honors explicit true");

        System.out.println("PASS V241RegressionTest checks=" + checks);
    }
}
