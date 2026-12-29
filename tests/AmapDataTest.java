package org.navkit.geoassist;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs with Android's real org.json through app_process, without private user data. */
public final class AmapDataTest {
    private static int assertions;
    private static class Options implements AmapData.Settings {
        final Map<String, Boolean> values = new HashMap<String, Boolean>();
        public boolean enabled(String key) { Boolean v = values.get(key); return v == null ? !Config.K_TOOLS_ALLOWLIST.equals(key) : v; }
        public boolean selected(String key) { return Boolean.TRUE.equals(values.get(key)); }
        Options off(String key) { values.put(key, false); return this; }
        Options on(String key) { values.put(key, true); return this; }
    }
    private static void check(boolean condition, String description) {
        assertions++;
        if (!condition) throw new AssertionError(description);
    }
    private static JSONObject frame(String name, boolean done) throws Exception {
        return new JSONObject().put("is_done", done).put("has_more", true).put("session_id", "fixture")
            .put("component", new JSONObject().put("type", "container")
                .put("extra_info", new JSONObject().put("cardName", name)));
    }
    public static void main(String[] args) throws Exception {
        Options all = new Options();
        JSONArray tools = new JSONArray();
        for (String[] entry : AmapData.TOOLS)
            tools.put(new JSONObject().put("id", Integer.parseInt(entry[0])).put("schema", "action:" + entry[0]).put("name", "changed display text"));
        tools.put(new JSONObject().put("id", 9999).put("schema", "action:unknown"));
        String raw = new JSONObject().put("recommendTools", tools).put("recommendInfo", new JSONObject().put("version", 17)).toString();
        String known = AmapData.storage("recommendTools", raw, all);
        check(new JSONObject(known).getJSONArray("recommendTools").length() == tools.length() - 1, "unknown promotion has no enabled switch and is removed");
        check(known.equals(AmapData.storage("recommendTools", known, all)), "all known visible is byte preserving");
        for (String[] entry : AmapData.TOOLS) {
            Options hidden = new Options().off(Config.K_TOOL_PREFIX + entry[1]);
            String result = AmapData.storage("recommendTools", raw, hidden);
            JSONArray kept = new JSONObject(result).getJSONArray("recommendTools");
            check(kept.length() == tools.length() - 2, "one ID maps to one switch; unknown ID stays hidden " + entry[0]);
            for (int i = 0; i < kept.length(); i++) {
                JSONObject tool = kept.getJSONObject(i);
                check(!entry[0].equals(tool.optString("id")), "hidden ID absent");
                check(tool.getString("schema").equals("9999".equals(tool.optString("id")) ? "action:unknown" : "action:" + tool.optString("id")), "actions stay paired");
            }
            check(result.equals(AmapData.storage("recommendTools", result, hidden)), "idempotent filtering");
            check(known.equals(AmapData.storage("recommendTools", raw, all)), "restore uses untouched original");
        }
        check(raw.equals(AmapData.storage("unrelated", raw, new Options().off(Config.K_TOOLS_VISIBLE))), "unrelated storage untouched");
        Options allowlist = new Options().on(Config.K_TOOLS_ALLOWLIST).on("tool_骑行");
        check(AmapData.toolVisible("105", allowlist), "cycling has its own fixed-ID switch");
        check(!AmapData.toolVisible("104", allowlist), "unset walking is hidden in allowlist mode");
        check(!AmapData.toolVisible("102", allowlist), "normal default-on tools are hidden until selected");
        check(!AmapData.toolVisible("9999", allowlist), "future unknown tools are hidden in allowlist mode");
        check(new JSONObject(AmapData.storage("recommendTools", raw, allowlist)).getJSONArray("recommendTools").length() == 1, "allowlist removes unopened and unknown tools");
        check(!AmapData.toolVisible("105", allowlist.off(Config.K_TOOLS_VISIBLE)), "master switch overrides allowlist selections");
        check(!AmapData.toolVisible("105", new Options().off("tool_骑行")), "cycling off is independent of taxi");
        java.util.Set<String> ids = new java.util.HashSet<String>();
        java.util.Set<String> keys = new java.util.HashSet<String>();
        Options onlyWalking = new Options().on(Config.K_TOOLS_ALLOWLIST).on("tool_步行");
        int visible = 0;
        for (String[] entry : AmapToolCatalog.ENTRIES) {
            check(ids.add(entry[0]), "catalog IDs are unique " + entry[0]);
            check(keys.add(AmapToolCatalog.key(entry[0])), "every catalog tool has its own preference " + entry[0]);
            check(entry[3].startsWith("amapuri://"), "native route retained " + entry[0]);
            if (AmapData.toolVisible(entry[0], onlyWalking)) visible++;
        }
        check(visible == 1, "only walking enabled produces only walking from complete catalog");
        check(!AmapToolCatalog.key("145").equals(AmapToolCatalog.key("502")), "same-named transit codes are separately configurable");
        check("tool_火车票".equals(AmapToolCatalog.key("327")), "renamed native tool preserves old backup key");
        check("tool_骑行".equals(AmapToolCatalog.key("105")), "cycling preserves existing saved selection");
        check(!Config.defaultVisible(AmapToolCatalog.key("544")), "unselected super-sale promotion defaults off");
        check(Config.defaultVisible(AmapToolCatalog.key("104")), "walking default matches its setting switch");
        check(Config.defaultVisible(AmapToolCatalog.key("302")), "an unset stock charging tool is shown in the panel");
        String extraTool = AmapToolCatalog.key("9017");
        check("tool_id_9017".equals(extraTool), "new numeric tool IDs have stable preference keys");
        check(AmapData.toolKeep("9017", all) && !AmapData.toolKeep("9017", new Options().off(extraTool)), "native slots respect explicit switches on newly served IDs");
        String catalog = "{\"category\":[{\"tools\":[{\"id\":313},{\"id\":302}]}]}";
        Options fuelOff = new Options().off(AmapToolCatalog.FUEL_PROMOTION_KEY);
        String filteredCatalog = AmapData.catalog(catalog, fuelOff);
        check(!filteredCatalog.contains("313") && filteredCatalog.contains("302"), "only promotional fuel tool is removed");
        check(catalog.equals(AmapData.catalog(catalog, all)), "same native catalogue is restored immediately after reenabling fuel");
        check(filteredCatalog.equals(AmapData.catalog(catalog, fuelOff)), "the same response can be filtered again after disabling fuel");
        JSONObject template = new JSONObject().put("king_switch", "1");
        for (int i = 0; i < 4; i++) {
            String id = AmapData.TOOLS[i][0];
            template.put("id" + i, id).put("schema" + i, "action:" + id)
                .put("imageToken" + i, "icon:" + id).put("itemDataForClick" + i, "click:" + id).put("display" + i, "flex");
        }
        JSONObject compact = AmapData.toolbox(template, new Options().off("tool_公交地铁").off("tool_租车"));
        check("106".equals(compact.getString("id1")), "native slots compact in order");
        check("action:106".equals(compact.getString("schema1")) && "click:106".equals(compact.getString("itemDataForClick1")), "native click payload follows ID");
        check("icon:106".equals(compact.getString("imageToken1")), "native icon follows ID");
        check(!compact.has("id2") && !compact.has("schema2") && !compact.has("size2"), "unused tail slots cannot trigger the host fallback");
        JSONObject withPadding = new JSONObject(template.toString()).put("id4", "").put("size4", "90px").put("display4", "none");
        JSONObject padded = AmapData.toolbox(withPadding, new Options().off("tool_公交地铁").off("tool_租车"));
        check(padded.has("id2") && "".equals(padded.getString("id2")) && "90px".equals(padded.getString("size2")), "host-owned spacing template remains intact");
        check("103".equals(template.getString("id1")), "cached original not mutated");
        check("0".equals(AmapData.toolbox(template, new Options().off(Config.K_TOOLS_VISIBLE)).getString("king_switch")), "all hidden turns native panel off");
        Options noFeed = new Options().off(Config.K_FEED_BOARD).off(Config.K_FEED_CONTENT);
        check("markdown".equals(AmapData.stream(frame("tipsRanking", false), noFeed).getJSONObject("component").getString("type")), "paged rank payload removed without dropping sequence");
        check("markdown".equals(AmapData.stream(frame("contentCenterFeed", false), noFeed).getJSONObject("component").getString("type")), "content payload removed without dropping sequence");
        check(AmapData.stream(frame("taxiQS", false), all) != null, "taxi card uses its visible switch");
        check("markdown".equals(AmapData.stream(frame("taxiQS", false), new Options().off(Config.K_TAXI_CARD)).getJSONObject("component").getString("type")), "taxi card hides when its current switch is off");
        check(AmapData.stream(frame("taxiQS", false), new Options().on(Config.K_TAXI_CARD).on(Config.K_RIDE_CARD_OFF)) != null, "legacy inverted key cannot override current taxi choice");
        JSONObject navigation = frame("navContinuation", false);
        check(AmapData.stream(navigation, noFeed) == navigation, "navigation continuation preserved");
        JSONObject unknown = frame("futureCard", false);
        check(AmapData.stream(unknown, noFeed) == unknown, "unknown protocol passes through");
        JSONObject terminal = frame("tipsRanking", true);
        JSONObject finished = AmapData.stream(terminal, noFeed);
        check(finished.getBoolean("is_done") && !finished.getBoolean("has_more"), "terminal closes feed pagination when paged feed cards are off");
        check("fixture".equals(finished.getString("session_id")), "terminal metadata preserved");
        check(terminal.getBoolean("has_more"), "stream source not mutated");
        JSONObject anonymousTerminal = new JSONObject().put("is_done", true).put("has_more", true).put("hasMore", true)
            .put("session_id", "fixture").put("component", new JSONObject().put("type", "markdown").put("is_done", false));
        JSONObject anonymousClosed = AmapData.stream(anonymousTerminal, noFeed);
        check(anonymousClosed.getBoolean("is_done") && !anonymousClosed.getBoolean("has_more") && !anonymousClosed.getBoolean("hasMore"),
            "anonymous terminal envelope stops empty load-more requests");
        check(AmapData.stream(anonymousTerminal, all) == anonymousTerminal, "terminal pagination preserved when feed cards are enabled");
        check("markdown".equals(AmapData.stream(frame("hourlyWeather", false), new Options().off(Config.K_FEED_WEATHER)).getJSONObject("component").getString("type")), "weather ID filtered");
        check("markdown".equals(AmapData.stream(frame("frequentLocations", false), new Options().off(Config.K_HOME_CHIPS)).getJSONObject("component").getString("type")), "location chip ID filtered");
        check("/ws/promote/main-page/assets".equals(AmapData.requestPath("$aos.m5$/ws/promote/main-page/assets?scene=1")), "query stripped exactly");
        check(!AmapData.handles("/ws/shield/search/poi/detail"), "POI endpoint excluded");
        String promo = "{\"code\":\"1\",\"data\":[{\"campaign\":7}],\"result\":true}";
        JSONObject stripped = new JSONObject(AmapData.response("/ws/promote/main-page/assets", promo, new Options().off(Config.K_FEED_FESTIVAL)));
        check(stripped.getJSONArray("data").length() == 0 && stripped.getBoolean("result"), "promotion payload emptied, status retained");
        check(promo.equals(AmapData.response("/ws/promote/main-page/assets", promo, all)), "promotion toggle restores response");
        JSONArray mine = new JSONArray().put(new JSONObject().put("dataType", "MineMemberRecommendTaskCardV2"))
            .put(new JSONObject().put("dataType", "MineNewFootprintCard"))
            .put(new JSONObject().put("dataType", "MineNewBEntranceCardV4").put("content", new JSONObject().put("entranceList_1", new JSONArray().put(7)).put("entranceList_2", new JSONArray().put(1))));
        String mineRaw = new JSONObject().put("code", "1").put("data", new JSONObject().put("nickname", "fixture").put("cardList", mine)).toString();
        JSONObject mineOut = new JSONObject(AmapData.response("/ws/shield/dsp/profile/index/nodefaasv3", mineRaw,
            new Options().off(Config.K_MY_TASK).off(Config.K_MY_ORDER_ROW)));
        JSONArray mineCards = mineOut.getJSONObject("data").getJSONArray("cardList");
        check(mineCards.length() == 2, "mine task only removed");
        check(mineCards.getJSONObject(1).getJSONObject("content").getJSONArray("entranceList_1").length() == 0, "order row switch isolated");
        check(mineCards.getJSONObject(1).getJSONObject("content").getJSONArray("entranceList_2").length() == 1, "service row retained");
        check(mine.getJSONObject(2).getJSONObject("content").getJSONArray("entranceList_1").length() == 1, "mine input unmodified");

        String fpRaw = new JSONObject().put("version", "1").put("data", new JSONObject().put("curSwitch", 0)).toString();
        String fpHidden = AmapData.mineStorage("mineFootprintCard", fpRaw, new Options().off(Config.K_MY_FOOTPRINT));
        check(new JSONObject(fpHidden).isNull("data"), "mineFootprintCard data cleared when footprint switch is off");
        check(fpRaw.equals(AmapData.mineStorage("mineFootprintCard", fpRaw, all)), "mineFootprintCard preserved when footprint switch is on");

        JSONArray commonCard = new JSONArray()
            .put(new JSONObject().put("dataType", "MinePageConfCard").put("content", new JSONObject().put("mainEntryTitle", "编辑资料")))
            .put(new JSONObject().put("dataType", "MineNewVirtualAssetCardV3").put("content", new JSONObject().put("cardTitle", "我的导航")))
            .put(new JSONObject().put("dataType", "PopularActivitiesCardV2").put("content", new JSONObject()))
            .put(new JSONObject().put("dataType", "CommonActivityCard").put("content", new JSONObject()
                .put("activityList", new JSONArray().put(new JSONObject()
                    .put("schema", "amapuri://increase/ProductDetail?skuId=203008912010&minV=1&from=mine_banner")
                    .put("trackLog", new JSONObject().put("activityId", "lulu").put("name", "CommonActivityCard"))))
                .put("autoCarousel", false)))
            .put(new JSONObject().put("dataType", "FutureUnknownCard").put("content", new JSONObject()
                .put("activityList", new JSONArray().put(new JSONObject().put("schema", "amapuri://promo")))));
        String sceneRaw = new JSONObject().put("version", "1").put("data", new JSONObject().put("commonCard", commonCard)).toString();
        JSONObject sceneOut = new JSONObject(AmapData.mineStorage("mineSceneCard", sceneRaw, new Options().off(Config.K_MY_VOICE_CAR).off(Config.K_MY_PROMO_ROW)));
        JSONArray sceneKept = sceneOut.getJSONObject("data").getJSONArray("commonCard");
        check(sceneKept.length() == 1 && "MinePageConfCard".equals(sceneKept.getJSONObject(0).getString("dataType")),
            "mineSceneCard keeps MinePageConfCard while stripping virtual asset, CommonActivityCard, PopularActivities, and generic activityList banner");
        check(sceneRaw.equals(AmapData.mineStorage("mineSceneCard", sceneRaw, all)), "mineSceneCard preserved when switches are on");

        String incRaw = new JSONObject().put("version", "1").put("data", new JSONObject().put("title", "promo")).toString();
        check(new JSONObject(AmapData.mineStorage("PopularActivitiesIncentiveCard", incRaw, new Options().off(Config.K_MY_PROMO_ROW))).isNull("data"),
            "PopularActivitiesIncentiveCard cleared when promo row is off");

        JSONArray nodeCards = new JSONArray()
            .put(new JSONObject().put("dataType", "MinePageConfCard"))
            .put(new JSONObject().put("dataType", "MineNewVirtualAssetCardV4"))
            .put(new JSONObject().put("dataType", "CommonActivityCard").put("content", new JSONObject().put("activityList", new JSONArray())));
        String nodeRaw = new JSONObject().put("code", "1").put("data", new JSONObject().put("cardList", nodeCards)).toString();
        JSONObject nodeOut = new JSONObject(AmapData.response("/ws/shield/dsp/profile/index/nodefaasv3", nodeRaw, new Options().off(Config.K_MY_PROMO_ROW)));
        JSONArray nodeKept = nodeOut.getJSONObject("data").getJSONArray("cardList");
        check(nodeKept.length() == 2 && "MineNewVirtualAssetCardV4".equals(nodeKept.getJSONObject(1).getString("dataType")),
            "nodefaasv3 strips CommonActivityCard while preserving MinePageConfCard and MineNewVirtualAssetCardV4");
        check(AmapData.handles("/ws/shield/dsp/profile/index/nodefaasv4"), "future nodefaas version matched");

        // 17.x home main-page routing through AmapData -> AmapCardRules (replacing global HttpResponse hook in AmapFeed1521)
        check(AmapData.handles("/ws/faas/amap-navigation/main-page"), "main-page handled by AmapData");
        check(AmapData.handles("/ws/faas/amap-navigation/main-page-aiqs"), "main-page-aiqs handled by AmapData");
        check(!AmapData.handles("/ws/faas/amap-navigation/main-page-assets"), "main-page-assets excluded");
        check(!AmapData.handles("/ws/faas/amap-navigation/main-page-location"), "main-page-location excluded");
        JSONArray mainPageCards = new JSONArray()
            .put(new JSONObject().put("dataType", "ShareTripTaxiCard"))
            .put(new JSONObject().put("dataType", "hourlyWeather"))
            .put(new JSONObject().put("dataType", "tipsRanking"))
            .put(new JSONObject().put("dataType", "NavigationBusinessCard"));
        JSONArray mapBizList = new JSONArray().put(new JSONObject().put("bizId", "traffic-layer"));
        String mainPageRaw = new JSONObject().put("code", "1")
            .put("data", new JSONObject().put("cardList", mainPageCards).put("mapBizList", mapBizList)).toString();
        Options mainPageOpts = new Options().off(Config.K_TAXI_CARD).off(Config.K_FEED_BOARD);
        JSONObject mainPageOut = new JSONObject(AmapData.response("/ws/faas/amap-navigation/main-page", mainPageRaw, mainPageOpts));
        JSONArray mainPageKept = mainPageOut.getJSONObject("data").getJSONArray("cardList");
        check(mainPageKept.length() == 2
                && "hourlyWeather".equals(mainPageKept.getJSONObject(0).getString("dataType"))
                && "NavigationBusinessCard".equals(mainPageKept.getJSONObject(1).getString("dataType")),
            "main-page filters hidden cards while keeping enabled and unknown business cards");
        check(mainPageOut.getJSONObject("data").getJSONArray("mapBizList").toString().equals(mapBizList.toString()),
            "main-page preserves mapBizList intact");
        check(mainPageRaw.equals(AmapData.response("/ws/faas/amap-navigation/main-page", mainPageRaw, all)),
            "main-page returns untouched original when all cards visible");
        String mainPageNoCards = "{\"code\":\"1\",\"data\":{\"mapBizList\":[{\"bizId\":\"keep\"}]}}";
        check(mainPageNoCards.equals(AmapData.response("/ws/faas/amap-navigation/main-page", mainPageNoCards, mainPageOpts)),
            "main-page without cardList passes through unchanged");
        check(mainPageRaw.equals(AmapData.response("/ws/faas/amap-navigation/main-page-assets", mainPageRaw, mainPageOpts)),
            "main-page-assets passes through unchanged");
        check(mainPageRaw.equals(AmapData.response("/ws/faas/amap-navigation/main-page-location", mainPageRaw, mainPageOpts)),
            "main-page-location passes through unchanged");

        System.out.println("PASS " + assertions + " assertions on Android org.json");
    }
}
