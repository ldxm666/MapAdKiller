package org.navkit.bgeo;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Looper;
import android.view.View;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;

/** Tests Baidu 22.3.0 POI detail card filtering, ugcbgccard preservation, nearby 饭店 exemption, Talos banner drop, and multi-user data roots. */
public final class BaiduPoiAdsTest {
    private static int checks;

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private static void setCfg(String name, Object value) throws Exception {
        Field f = Cfg.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    public static final class FakePoiContent {
        private final String uid;
        private final String name;
        private final String stdTag;
        FakePoiContent(String uid, String name, String stdTag) {
            this.uid = uid;
            this.name = name;
            this.stdTag = stdTag;
        }
        public String getUid() { return uid; }
        public String getName() { return name; }
        public String getStdTag() { return stdTag; }
    }

    public static final class FakeInf {
        private final FakePoiContent content;
        FakeInf(FakePoiContent content) { this.content = content; }
        public FakePoiContent getContent() { return content; }
    }

    public static final class FakePoiResult {
        private final List<FakePoiContent> items;
        FakePoiResult(List<FakePoiContent> items) { this.items = items; }
        public int getContentsCount() { return items.size(); }
        public FakePoiContent getContents(int idx) { return items.get(idx); }
    }

    public static final class FakeTemplate {
        private final String talosAboveDetailhead;
        FakeTemplate(String talosAboveDetailhead) { this.talosAboveDetailhead = talosAboveDetailhead; }
        public String getTalosAboveDetailhead() { return talosAboveDetailhead; }
    }

    public static class FakeBaseTalosPresenter {
        public String talosData = "initial";
        public int containerVisibility = View.VISIBLE;
        public int setVisCalls = 0;
        public void setTalosContainerVisibility(int visibility) {
            containerVisibility = visibility;
            setVisCalls++;
        }
    }

    public static final class FakePoiDetailTalosPresenter extends FakeBaseTalosPresenter {
    }

    public static final class FakeSimplifyPoiDetailTalosPresenter extends FakeBaseTalosPresenter {
    }

    public static void main(String[] args) throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Context baseCtx = (Context) at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));

        Map<String, Object> values = new HashMap<>();
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
            SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class},
            (p, m, a) -> {
                if (m.getName().equals("getAll")) return new HashMap<>(values);
                if (m.getName().startsWith("get")) return values.containsKey(a[0]) ? values.get(a[0]) : a[1];
                return null;
            });
        setCfg("localCache", prefs);
        setCfg("resolved", prefs);
        setCfg("embState", 1);
        setCfg("backendState", Cfg.BACKEND_LOCAL);
        setCfg("expires", 0L);

        // 1. BaiduPoiAds card blocklist + ugcbgccard allowlist
        List<String> hidden = Arrays.asList(BaiduPoiAds.hiddenCards());
        for (String expected : new String[]{
                "phoenix_dom_travelguide", "travelguide",
                "phoenix_dom_poilocalrec", "poilocalrec",
                "ctservicecardnew", "carcouponsnew"}) {
            check(hidden.contains(expected), "hiddenCards contains " + expected);
            check(BaiduPoiAds.shouldDropCard(expected), "shouldDropCard(" + expected + ")");
        }
        check(BaiduPoiAds.ALLOWED_CARDS.contains("ugcbgccard"), "ugcbgccard in ALLOWED_CARDS");
        check(BaiduPoiAds.isCardAllowed("ugcbgccard"), "isCardAllowed(ugcbgccard)");
        check(BaiduPoiAds.isCardAllowed("phoenix_dom_ugcbgccard"), "isCardAllowed(phoenix_dom_ugcbgccard)");
        check(!BaiduPoiAds.shouldDropCard("ugcbgccard"), "ugcbgccard never dropped");
        check(!BaiduPoiAds.shouldDropCard("phoenix_dom_ugcbgccard"), "phoenix_dom_ugcbgccard never dropped");

        String appJs = "var s={mutations:{setPageData:function(e,t){var a=t||{},n=a.tabs,r=a.groupDataList,o=a.cards;"
                + "e.tabs=n||[],e.groupDataList=r||[],e.cards=o||[]}}};";
        String patched = BaiduPoiAds.patch(appJs, BaiduPoiAds.hiddenCards(), true);
        check(!patched.equals(appJs), "app.js patched");
        check(patched.contains("window.__mcA={\"ugcbgccard\":1}"), "JS preamble emits __mcA allowlist");
        check(patched.contains("\"ctservicecardnew\":1") && patched.contains("\"carcouponsnew\":1"), "JS preamble blocks new 22.3.0 cards");
        check(patched.contains("\"travelguide\":1") && patched.contains("\"poilocalrec\":1"), "JS preamble blocks normalized travelguide/poilocalrec");
        int allowIdx = patched.indexOf("window.__mcA[");
        int blockIdx = patched.indexOf("window.__mcB[");
        check(allowIdx > 0 && blockIdx > allowIdx, "JS allowlist checked before blocklist");

        // 2. Nearby 饭店 pin promo vs primary 饭店 exemption
        check(BaiduPoiMapAds.shouldDropNearbyPinText("老王饭店 限时特惠", false), "nearby 饭店 pin stripped on non-hotel POI");
        check(BaiduPoiMapAds.shouldDropNearbyPinText("如家酒店", false), "nearby hotel pin stripped on non-hotel POI");
        check(!BaiduPoiMapAds.shouldDropNearbyPinText("东门停车场", false), "safe facility pin kept");
        check(!BaiduPoiMapAds.shouldDropNearbyPinText("老王饭店", true), "饭店 pin exempted in hotel/饭店 context");

        check(BaiduPoiMapAds.isHotelInf(new FakeInf(new FakePoiContent("u1", "北京饭店", "餐饮"))), "isHotelInf matches 饭店 name");
        check(BaiduPoiMapAds.isHotelInf(new FakeInf(new FakePoiContent("u2", "全聚德", "美食;饭店"))), "isHotelInf matches 饭店 tag");
        check(!BaiduPoiMapAds.isHotelInf(new FakeInf(new FakePoiContent("u3", "故宫博物院", "景点"))), "isHotelInf false for non-hotel");

        FakePoiResult singleFandian = new FakePoiResult(Collections.singletonList(new FakePoiContent("u4", "和平饭店", "酒店")));
        FakePoiResult singleMuseum = new FakePoiResult(Collections.singletonList(new FakePoiContent("u5", "国家博物馆", "景点")));
        FakePoiResult multiFandian = new FakePoiResult(Arrays.asList(
                new FakePoiContent("u6", "老张饭店", "餐饮"),
                new FakePoiContent("u7", "四川饭店", "餐饮"),
                new FakePoiContent("u8", "北京饭店", "酒店")));
        FakePoiResult multiNonHotel = new FakePoiResult(Arrays.asList(
                new FakePoiContent("u9", "清华大学", "教育"),
                new FakePoiContent("u10", "北京大学", "教育"),
                new FakePoiContent("u11", "周边饭店", "餐饮")));
        check(BaiduPoiMapAds.isHotelSearchResult(singleFandian), "single-result 饭店 detail exempted");
        check(!BaiduPoiMapAds.isHotelSearchResult(singleMuseum), "single-result non-hotel detail not exempted");
        check(BaiduPoiMapAds.isHotelSearchResult(multiFandian), "multi-result 饭店 search exempted");
        check(!BaiduPoiMapAds.isHotelSearchResult(multiNonHotel), "unrelated multi-result search not exempted");

        // 3. Talos banner drop across PoiDetailTalosPresenter & SimplifyPoiDetailTalosPresenter + unicode JSON decode
        String escapedPromo = "{\"title\":\"\\u9152\\u5e97\\u9650\\u65f6\\u5927\\u4fc3\",\"action\":\"\\u53bb\\u8ba2\\u623f\"}";
        String nestedPromo = "{\"payload\":\"{\\\"biz\\\":\\\"travelguide\\\",\\\"text\\\":\\\"\\u9886\\u5238\\\"}\"}";
        String benignJson = "{\"title\":\"\\u5b9e\\u65f6\\u516c\\u4ea4\\u63d0\\u9192\",\"status\":\"ok\"}";
        check(BaiduPoiMapAds.isTalosPromo(escapedPromo), "decodes \\uXXXX escaped promo JSON");
        check(BaiduPoiMapAds.isTalosPromo(nestedPromo), "decodes nested JSON promo payload");
        check(!BaiduPoiMapAds.isTalosPromo(benignJson), "does not drop benign Talos JSON");

        Method getTalos = FakeTemplate.class.getMethod("getTalosAboveDetailhead");
        Field talosDataField = FakeBaseTalosPresenter.class.getField("talosData");
        Method setVis = FakeBaseTalosPresenter.class.getMethod("setTalosContainerVisibility", int.class);

        FakePoiDetailTalosPresenter detailPresenter = new FakePoiDetailTalosPresenter();
        boolean detailDropped = BaiduPoiMapAds.handleTalosUpdate(
                detailPresenter, "PoiDetailTalosPresenter",
                new FakeTemplate(escapedPromo), getTalos, talosDataField, setVis);
        check(detailDropped, "PoiDetailTalosPresenter drops escaped promo");
        check(detailPresenter.talosData == null && detailPresenter.containerVisibility == View.GONE,
                "PoiDetailTalosPresenter clears talosData and collapses container");
        detailPresenter.containerVisibility = View.VISIBLE;
        BaiduPoiMapAds.enforceTalosCollapsedIfDropped(detailPresenter, talosDataField, setVis);
        check(detailPresenter.containerVisibility == View.GONE,
                "onStateChanged keeps dropped PoiDetailTalosPresenter collapsed");

        FakeSimplifyPoiDetailTalosPresenter simplifyPresenter = new FakeSimplifyPoiDetailTalosPresenter();
        boolean simplifyDropped = BaiduPoiMapAds.handleTalosUpdate(
                simplifyPresenter, "SimplifyPoiDetailTalosPresenter",
                new FakeTemplate(nestedPromo), getTalos, talosDataField, setVis);
        check(simplifyDropped, "SimplifyPoiDetailTalosPresenter drops nested promo");
        check(simplifyPresenter.talosData == null && simplifyPresenter.containerVisibility == View.GONE,
                "SimplifyPoiDetailTalosPresenter clears talosData and collapses container");
        simplifyPresenter.containerVisibility = View.VISIBLE;
        BaiduPoiMapAds.enforceTalosCollapsedIfDropped(simplifyPresenter, talosDataField, setVis);
        check(simplifyPresenter.containerVisibility == View.GONE,
                "onStateChanged keeps dropped SimplifyPoiDetailTalosPresenter collapsed");

        // Non-promo update clears dropped state
        boolean benignDropped = BaiduPoiMapAds.handleTalosUpdate(
                simplifyPresenter, "SimplifyPoiDetailTalosPresenter",
                new FakeTemplate(benignJson), getTalos, talosDataField, setVis);
        check(!benignDropped, "benign Talos update is not dropped");
        simplifyPresenter.containerVisibility = View.VISIBLE;
        BaiduPoiMapAds.enforceTalosCollapsedIfDropped(simplifyPresenter, talosDataField, setVis);
        check(simplifyPresenter.containerVisibility == View.VISIBLE,
                "benign update unmarks dropped presenter");

        boolean rawDropped = BaiduPoiMapAds.handleTalosRawData(
                simplifyPresenter, "SimplifyPoiDetailTalosPresenter", "loadTalosView",
                "{\"text\":\"\\u987a\\u98ce\\u8f66\\u4f18\\u60e0\"}", talosDataField, setVis);
        check(rawDropped && simplifyPresenter.containerVisibility == View.GONE,
                "handleTalosRawData drops \\u987a\\u98ce\\u8f66 and collapses container");

        // 4. Multi-user data roots & trailing-slash prefix safety
        Field rememberedField = org.navkit.core.HostPrefs.class.getDeclaredField("remembered");
        rememberedField.setAccessible(true);
        Object prevRemembered = rememberedField.get(null);
        try {
            final ApplicationInfo fakeAi = new ApplicationInfo();
            fakeAi.packageName = MainHook.PKG_BMAP;
            fakeAi.dataDir = "/data/user/10/com.baidu.BaiduMap/";
            Context multiUserCtx = new ContextWrapper(baseCtx) {
                @Override public String getPackageName() { return MainHook.PKG_BMAP; }
                @Override public ApplicationInfo getApplicationInfo() { return fakeAi; }
            };
            rememberedField.set(null, multiUserCtx);
            List<String> roots = H.hostDataRoots(MainHook.PKG_BMAP);
            check(roots.contains("/data/user/10/com.baidu.BaiduMap"), "hostDataRoots includes user 10 dataDir");
            check(H.isWithinHostSubdir(
                    "/data/user/10/com.baidu.BaiduMap/files/talos/dpmbundles/userCore/index.android.bundle",
                    MainHook.PKG_BMAP, "files/talos/dpmbundles"),
                    "isWithinHostSubdir accepts user 10 bundle path");
            check(!H.isWithinHostSubdir(
                    "/data/user/10/com.baidu.BaiduMap/files/talos/dpmbundles_evil/userCore/index.android.bundle",
                    MainHook.PKG_BMAP, "files/talos/dpmbundles"),
                    "isWithinHostSubdir rejects trailing-slash prefix collision");
            check(BaiduPoiAds.acceptTemplatePath(
                    "/data/user/10/com.baidu.BaiduMap/files/component3/runtime/map.android.baidu.comdetailtmpl_5.8.9/running/web"),
                    "BaiduPoiAds accepts user 10 detail template path");
            check(!BaiduPoiAds.acceptTemplatePath(
                    "/sdcard/Download/files/component3/runtime/map.android.baidu.comdetailtmpl_5.8.9/running/web"),
                    "BaiduPoiAds rejects external sdcard template path");
        } finally {
            rememberedField.set(null, prevRemembered);
        }

        System.out.println("PASS BaiduPoiAdsTest " + checks + " assertions");
    }
}
