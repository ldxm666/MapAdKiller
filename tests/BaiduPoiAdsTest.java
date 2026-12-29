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
                if (m.getName().equals("contains")) return values.containsKey(a[0]);
                if (m.getName().startsWith("get")) return values.containsKey(a[0]) ? values.get(a[0]) : a[1];
                return null;
            });
        setCfg("localCache", prefs);
        setCfg("resolved", prefs);
        setCfg("embState", 1);
        setCfg("backendState", Cfg.BACKEND_LOCAL);
        setCfg("expires", 0L);

        // 1. BaiduPoiAds card blocklist + ugcbgccard allowlist + poi_hotel_info toggle
        check(!Spec.isAlwaysBlocked(Spec.K_POI_HOTEL_INFO), "poi_hotel_info is not always blocked");
        check(!Spec.defaultVisible(Spec.K_POI_HOTEL_INFO), "poi_hotel_info defaults to false");
        Spec.Cat searchCat = Spec.cat(Spec.CAT_SEARCH);
        check("搜索与地点详情".equals(searchCat.title), "CAT_SEARCH renamed to 搜索与地点详情");
        boolean hasHotelRow = false;
        for (Spec.Row row : searchCat.rows) {
            if (Spec.K_POI_HOTEL_INFO.equals(row.key) && "酒店价格与预订介绍".equals(row.title)) {
                hasHotelRow = true;
            }
        }
        check(hasHotelRow, "CAT_SEARCH contains poi_hotel_info row");

        List<String> hidden = Arrays.asList(BaiduPoiAds.hiddenCards());
        for (String expected : new String[]{
                "phoenix_dom_travelguide", "travelguide",
                "phoenix_dom_poilocalrec", "poilocalrec",
                "hotelbookingsuite", "hotelnearbyhotsale2",
                "ctservicecardnew", "carcouponsnew", "cardcoupon",
                "hotelnewuserplan", "hotelfloatrecommend", "hotellottiecard"}) {
            check(hidden.contains(expected), "hiddenCards contains " + expected + " when poi_hotel_info=false");
            check(BaiduPoiAds.shouldDropCard(expected), "shouldDropCard(" + expected + ") when poi_hotel_info=false");
        }
        check(!BaiduPoiAds.shouldDropCard("hotelbookingv2") && !BaiduPoiAds.shouldDropCard("hotelinfo"),
                "hotel own room booking cards preserved");
        check(BaiduRoute.isPromoRouteTip("一键打车 立享优惠"), "POI taxi tip bubble detected");
        check(!BaiduRoute.isPromoRouteTip("前方500米右转"), "normal navigation tip preserved");
        String yfSample = "var x=1;Object.keys(i).length>0&&\"hotel_accurate\"===i.container_name&&(i.container_name=\"hotel_reduce_accurate\");this.data.set(\"accurateCard\",i);";
        String yfPatched = BaiduPageScripts.filterRouteYfPage(yfSample);
        check(!yfPatched.equals(yfSample) && yfPatched.contains("hotel_reduce_accurate") && yfPatched.contains("i={}"),
                "BMNavTalosYFPage strips hotel_accurate / hotel_reduce_accurate bargain card");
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
        check(patched.contains("\"hotelbookingsuite\":1") && patched.contains("\"hotelnearbyhotsale2\":1"), "JS preamble blocks hotel cards when poi_hotel_info=false");
        check(patched.contains("\"travelguide\":1") && patched.contains("\"poilocalrec\":1"), "JS preamble blocks normalized travelguide/poilocalrec");
        int allowIdx = patched.indexOf("window.__mcA[");
        int blockIdx = patched.indexOf("window.__mcB[");
        check(allowIdx > 0 && blockIdx > allowIdx, "JS allowlist checked before blocklist");

        // Toggle poi_hotel_info=true: hotel cards preserved, non-hotel cards remain blocked
        values.put(Spec.K_POI_HOTEL_INFO, true);
        setCfg("expires", 0L);
        List<String> hiddenHotelOn = Arrays.asList(BaiduPoiAds.hiddenCards());
        for (String hotelCard : new String[]{"hotelbookingsuite", "hotelnearbyhotsale2", "ctservicecardnew"}) {
            check(!hiddenHotelOn.contains(hotelCard), "hiddenCards preserves " + hotelCard + " when poi_hotel_info=true");
            check(!BaiduPoiAds.shouldDropCard(hotelCard), "shouldDropCard(" + hotelCard + ") false when poi_hotel_info=true");
        }
        for (String nonHotelCard : new String[]{
                "phoenix_dom_travelguide", "travelguide", "phoenix_dom_poilocalrec", "poilocalrec",
                "carcouponsnew", "ampicquerycard", "detailpagebanner", "adcpccard"}) {
            check(hiddenHotelOn.contains(nonHotelCard), "non-hotel card still hidden when poi_hotel_info=true: " + nonHotelCard);
            check(BaiduPoiAds.shouldDropCard(nonHotelCard), "shouldDropCard(" + nonHotelCard + ") still true when poi_hotel_info=true");
        }
        String patchedHotelOn = BaiduPoiAds.patch(appJs, BaiduPoiAds.hiddenCards(), true);
        check(!patchedHotelOn.contains("\"hotelbookingsuite\":1")
                && !patchedHotelOn.contains("\"hotelnearbyhotsale2\":1")
                && !patchedHotelOn.contains("\"ctservicecardnew\":1"),
                "JS preamble omits hotel cards when poi_hotel_info=true");
        check(patchedHotelOn.contains("\"carcouponsnew\":1") && patchedHotelOn.contains("\"travelguide\":1"),
                "JS preamble still blocks non-hotel cards when poi_hotel_info=true");
        values.put(Spec.K_POI_HOTEL_INFO, false);
        setCfg("expires", 0L);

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

        // 3b. poi_hotel_info=false vs true + isHotelCtx exemption across Talos banner, head bubble, nearby pins
        String hotelBigPromo = "{\"title\":\"酒店限时大促·周边好房5折起\",\"action\":\"去订房\"}";
        String hitchBanner = "{\"text\":\"长途出行就选顺风车\"}";
        String couponBanner = "{\"text\":\"领券立减 大额红包 借钱 商户年付\"}";
        String hotelBubble = "订周边酒店/特价房限时抢 waterdrop_close";
        String ownHotelBubble = "如家酒店 hotel ¥199起";
        String nonHotelBubble = "大额红包 限时抢 waterdrop_close";

        // poi_hotel_info=false: non-hotel POI drops hotel promos, hotel POI self-exempted
        values.put(Spec.K_POI_HOTEL_INFO, false);
        setCfg("expires", 0L);
        FakePoiDetailTalosPresenter hotelSelfPresenter = new FakePoiDetailTalosPresenter();
        check(!BaiduPoiMapAds.handleTalosUpdate(
                hotelSelfPresenter, "PoiDetailTalosPresenter",
                new FakeTemplate(hotelBigPromo), getTalos, talosDataField, setVis, true),
                "isHotelCtx=true preserves hotel POI own Talos banner even when poi_hotel_info=false");
        check(hotelSelfPresenter.containerVisibility == View.VISIBLE,
                "hotel POI Talos container stays VISIBLE");
        check(!BaiduPoiMapAds.handleTalosRawData(
                hotelSelfPresenter, "PoiDetailTalosPresenter", "loadTalosView",
                hotelBigPromo, talosDataField, setVis, true),
                "isHotelCtx=true preserves hotel POI raw Talos banner when poi_hotel_info=false");
        check(BaiduPoiMapAds.handleTalosRawData(
                hotelSelfPresenter, "PoiDetailTalosPresenter", "loadTalosView",
                hitchBanner, talosDataField, setVis, true),
                "non-hotel 顺风车 Talos banner still dropped on hotel POI");

        check(BaiduPoiMapAds.shouldSimplifyHeadBubble(hotelBubble, false),
                "hotel head bubble stripped on non-hotel POI when poi_hotel_info=false");
        check(!BaiduPoiMapAds.shouldSimplifyHeadBubble(hotelBubble, true),
                "hotel head bubble exempted when isHotelCtx=true");
        check(!BaiduPoiMapAds.shouldSimplifyHeadBubble(ownHotelBubble, true),
                "hotel POI own bubble with 'hotel' keyword exempted when isHotelCtx=true");
        check(BaiduPoiMapAds.shouldSimplifyHeadBubble(nonHotelBubble, false),
                "non-hotel 大额红包 bubble stripped when poi_hotel_info=false");
        check(BaiduPoiMapAds.shouldDropNearbyPinText("如家酒店 特价房限时抢 大促", false),
                "nearby hotel pin stripped when poi_hotel_info=false");

        // poi_hotel_info=true: hotel banners/bubbles/pins preserved (hotel classified first before 大促/限时抢/waterdrop_close),
        // while non-hotel ads & non-hotel 饭店 purple pins remain blocked
        values.put(Spec.K_POI_HOTEL_INFO, true);
        setCfg("expires", 0L);
        FakePoiDetailTalosPresenter hotelOnPresenter = new FakePoiDetailTalosPresenter();
        check(!BaiduPoiMapAds.handleTalosUpdate(
                hotelOnPresenter, "PoiDetailTalosPresenter",
                new FakeTemplate(hotelBigPromo), getTalos, talosDataField, setVis, false),
                "poi_hotel_info=true preserves hotel Talos banner despite 大促 keyword");
        check(!BaiduPoiMapAds.handleTalosRawData(
                hotelOnPresenter, "PoiDetailTalosPresenter", "loadTalosView",
                escapedPromo, talosDataField, setVis, false),
                "poi_hotel_info=true preserves escaped hotel Talos banner");
        check(BaiduPoiMapAds.handleTalosRawData(
                hotelOnPresenter, "PoiDetailTalosPresenter", "loadTalosView",
                hitchBanner, talosDataField, setVis, false),
                "poi_hotel_info=true still blocks 顺风车 Talos banner");
        check(BaiduPoiMapAds.handleTalosRawData(
                hotelOnPresenter, "PoiDetailTalosPresenter", "loadTalosView",
                couponBanner, talosDataField, setVis, false),
                "poi_hotel_info=true still blocks 领券/大额红包/借钱/商户年付 Talos banner");

        check(!BaiduPoiMapAds.shouldSimplifyHeadBubble(hotelBubble, false),
                "poi_hotel_info=true preserves hotel head bubble despite 限时抢/waterdrop_close");
        check(BaiduPoiMapAds.shouldSimplifyHeadBubble(nonHotelBubble, false),
                "poi_hotel_info=true still simplifies non-hotel 大额红包 bubble");
        check(!BaiduPoiMapAds.shouldSimplifyHeadBubble("故宫博物院", false),
                "benign head bubble preserved");

        check(!BaiduPoiMapAds.shouldDropNearbyPinText("如家酒店 特价房限时抢 大促", false),
                "poi_hotel_info=true preserves nearby hotel pin despite 限时抢/大促");
        check(!BaiduPoiMapAds.shouldDropNearbyPinText("希尔顿Hotel", false),
                "poi_hotel_info=true preserves nearby Hotel pin");
        check(BaiduPoiMapAds.shouldDropNearbyPinText("老王饭店 限时特惠", false),
                "poi_hotel_info=true still strips non-hotel 饭店 purple pin");
        check(!BaiduPoiMapAds.shouldDropNearbyPinText("老王饭店", true),
                "饭店 pin still exempted in hotel/饭店 context");
        check(!BaiduPoiMapAds.shouldDropNearbyPinText("东门停车场", false),
                "safe facility pin kept when poi_hotel_info=true");

        // 3c. BaiduSearchAds: hotel sug vs AI/guide promo under poi_hotel_info=false and true
        values.put(Spec.K_POI_HOTEL_INFO, false);
        setCfg("expires", 0L);
        check(BaiduSearchAds.shouldDropSugText("故宫附近酒店 立即查看 >"),
                "hotel sug dropped when poi_hotel_info=false");
        check(BaiduSearchAds.shouldDropSugItem(20, false, "{\"btn\":\"立即查看\"}", null, null, null),
                "type=20 hotel sug dropped when poi_hotel_info=false");
        check(BaiduSearchAds.shouldDropSugItem(0, true, "{\"btn\":\"立即查看\"}", null, null, null),
                "isHotelInCard sug dropped when poi_hotel_info=false");
        check(BaiduSearchAds.shouldDropSugItem(0, false, "{\"btn\":\"立即查看 >\"}", null, "附近酒店", null),
                "cross-field hotel sug dropped when poi_hotel_info=false");
        check(BaiduSearchAds.shouldDropSugText("问一问AI >"),
                "AI sug dropped when poi_hotel_info=false");
        check(BaiduSearchAds.shouldDropSugText("游玩攻略 立即查看"),
                "guide sug dropped when poi_hotel_info=false");

        values.put(Spec.K_POI_HOTEL_INFO, true);
        setCfg("expires", 0L);
        check(!BaiduSearchAds.shouldDropSugText("故宫附近酒店 立即查看 >"),
                "poi_hotel_info=true preserves 附近酒店 立即查看 > sug");
        check(!BaiduSearchAds.shouldDropSugText("特价房 立即查看"),
                "poi_hotel_info=true preserves 特价房 sug");
        check(!BaiduSearchAds.shouldDropSugText("订酒店 hotel 立即查看"),
                "poi_hotel_info=true preserves 订酒店/hotel sug");
        check(!BaiduSearchAds.shouldDropSugItem(20, false, "{\"btn\":\"立即查看\"}", null, null, null),
                "poi_hotel_info=true preserves type=20 hotel sug");
        check(!BaiduSearchAds.shouldDropSugItem(0, true, "{\"btn\":\"立即查看\"}", null, null, null),
                "poi_hotel_info=true preserves isHotelInCard sug");
        check(!BaiduSearchAds.shouldDropSugItem(0, false, "{\"btn\":\"立即查看 >\"}", null, "附近酒店", null),
                "poi_hotel_info=true preserves cross-field hotel + 立即查看 sug");
        check(BaiduSearchAds.shouldDropSugText("问一问AI >"),
                "poi_hotel_info=true still blocks 问一问AI >");
        check(BaiduSearchAds.shouldDropSugText("问一问"),
                "poi_hotel_info=true still blocks 问一问");
        check(BaiduSearchAds.shouldDropSugText("{\"biz\":\"aimode\"}"),
                "poi_hotel_info=true still blocks aimode");
        check(BaiduSearchAds.shouldDropSugText("游玩攻略"),
                "poi_hotel_info=true still blocks 游玩攻略");
        check(BaiduSearchAds.shouldDropSugText("帮我介绍"),
                "poi_hotel_info=true still blocks 帮我介绍");
        check(BaiduSearchAds.shouldDropSugText("问一问AI 附近酒店游玩攻略"),
                "poi_hotel_info=true still blocks AI card mentioning 附近酒店");
        check(!BaiduSearchAds.shouldDropSugItem(0, false, null, "uid123", "北京饭店", null),
                "normal POI with uid always preserved");

        values.put(Spec.K_POI_HOTEL_INFO, false);
        setCfg("expires", 0L);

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
