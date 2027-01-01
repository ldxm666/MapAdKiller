package org.navkit.core;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** Exercises migration, separate groups, unset choices and a failed second-group commit. */
public final class ConfigBackupTest {
    private static int assertions;
    private static void check(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }
    private static final class Memory implements ConfigBackup.Store {
        final Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        String failOnce;
        public Map<String, Object> read(String group) {
            if (!groups.containsKey(group)) groups.put(group, new LinkedHashMap<String, Object>());
            return new LinkedHashMap<>(groups.get(group));
        }
        public boolean write(String group, Map<String, ? extends Object> values) {
            read(group);
            for (Map.Entry<String, ? extends Object> value : values.entrySet()) {
                if (value.getValue() == null) groups.get(group).remove(value.getKey());
                else groups.get(group).put(value.getKey(), value.getValue());
            }
            if (group.equals(failOnce)) { failOnce = null; return false; }
            return true;
        }
        void put(String group, String key, Object value) { read(group); groups.get(group).put(key, value); }
    }
    public static void main(String[] args) throws Exception {
        Map<String, Set<String>> schema = new LinkedHashMap<>();
        schema.put(ConfigBackup.AMAP, new LinkedHashSet<>(Arrays.asList("debug_log", "ui_tools_allowlist", "tool_骑行", ConfigBackup.LEARNED)));
        schema.put(ConfigBackup.BAIDU, new LinkedHashSet<>(Arrays.asList("debug_log", "home_banner", "mine_apply")));
        schema.put(ConfigBackup.UI, new LinkedHashSet<>(Arrays.asList("hide_icon_v2")));
        Memory original = new Memory();
        original.put(ConfigBackup.AMAP, "debug_log", true);
        original.put(ConfigBackup.AMAP, "ui_tools_allowlist", true);
        original.put(ConfigBackup.AMAP, ConfigBackup.LEARNED, new LinkedHashSet<>(Arrays.asList("fixture.ad.sdk")));
        original.put(ConfigBackup.BAIDU, "debug_log", false);
        original.put(ConfigBackup.BAIDU, "home_banner", false);
        original.put(ConfigBackup.BAIDU, "mine_apply", true);
        original.put(ConfigBackup.BAIDU, "app_token", "private-fixture-token");
        original.put(ConfigBackup.UI, "hide_icon_v2", false);
        JSONObject exported = ConfigBackup.encode(original, schema, "fixture");
        check(exported.getInt("_ver") == 2, "versioned export");
        check(exported.getJSONObject("groups").getJSONObject(ConfigBackup.BAIDU).getBoolean("mine_apply"), "Baidu settings exported");
        check(exported.getJSONObject("groups").getJSONObject(ConfigBackup.AMAP).isNull("tool_骑行"), "unset allowlist tool preserved");
        check(!exported.toString().contains("private-fixture-token"), "diagnostic token excluded");
        Memory target = new Memory();
        target.put(ConfigBackup.AMAP, "tool_骑行", true);
        target.put(ConfigBackup.BAIDU, "app_token", "target-token");
        int count = ConfigBackup.apply(target, ConfigBackup.decode(new JSONObject(exported.toString()), schema));
        check(count == 8, "all groups committed");
        check(Boolean.TRUE.equals(target.read(ConfigBackup.AMAP).get("debug_log")), "AMap debug key restored");
        check(Boolean.FALSE.equals(target.read(ConfigBackup.BAIDU).get("debug_log")), "same-named Baidu debug key stays separate");
        check(Boolean.FALSE.equals(target.read(ConfigBackup.BAIDU).get("home_banner")), "false Baidu flag restored");
        check(Boolean.TRUE.equals(target.read(ConfigBackup.BAIDU).get("mine_apply")), "true Baidu flag restored");
        check(!target.read(ConfigBackup.AMAP).containsKey("tool_骑行"), "import clears tool previously set on target");
        check(target.read(ConfigBackup.AMAP).get(ConfigBackup.LEARNED) instanceof Set, "SDK string set round trips");
        check("target-token".equals(target.read(ConfigBackup.BAIDU).get("app_token")), "target diagnostic token retained");
        Map<String, Object> baiduBefore = target.read(ConfigBackup.BAIDU);
        JSONObject legacy = new JSONObject().put("_ver", 1).put("debug_log", false).put("unknown", true);
        ConfigBackup.apply(target, ConfigBackup.decode(legacy, schema));
        check(Boolean.FALSE.equals(target.read(ConfigBackup.AMAP).get("debug_log")), "legacy AMap restored");
        check(baiduBefore.equals(target.read(ConfigBackup.BAIDU)), "legacy backup leaves Baidu unchanged");
        boolean rejected = false;
        try { ConfigBackup.decode(new JSONObject().put("debug_log", "false"), schema); }
        catch (IllegalArgumentException expected) { rejected = true; }
        check(rejected, "malformed boolean rejected instead of becoming default true");
        target.put(ConfigBackup.AMAP, "tool_骑行", false);
        target.put(ConfigBackup.BAIDU, "home_banner", true);
        Map<String, Object> amapBefore = target.read(ConfigBackup.AMAP);
        baiduBefore = target.read(ConfigBackup.BAIDU);
        target.failOnce = ConfigBackup.BAIDU;
        rejected = false;
        try { ConfigBackup.apply(target, ConfigBackup.decode(exported, schema)); }
        catch (IllegalStateException expected) { rejected = true; }
        check(rejected, "failed group commit is reported");
        check(amapBefore.equals(target.read(ConfigBackup.AMAP)), "earlier AMap write rolled back");
        check(baiduBefore.equals(target.read(ConfigBackup.BAIDU)), "partially applied failed Baidu write rolled back");
        Map<String,Set<String>> cardSchema=new LinkedHashMap<>();
        Set<String> cardKeys=new LinkedHashSet<>(Arrays.asList(FeedCardConfig.KEY,"feed_weather"));
        cardKeys.addAll(Arrays.asList(FeedCardConfig.LEGACY_KEYS));
        cardSchema.put(ConfigBackup.AMAP,cardKeys);
        for(int bits=0;bits<8;bits++){
            Memory oldCards=new Memory();oldCards.put(ConfigBackup.AMAP,"feed_weather",true);
            JSONObject oldFlat=new JSONObject().put("feed_weather",true);
            for(int i=0;i<FeedCardConfig.LEGACY_KEYS.length;i++){
                boolean enabled=(bits&(1<<i))!=0;String key=FeedCardConfig.LEGACY_KEYS[i];
                oldCards.put(ConfigBackup.AMAP,key,enabled);oldFlat.put(key,enabled);
            }
            JSONObject newExport=ConfigBackup.encode(oldCards,cardSchema,"fixture");
            check(newExport.getJSONObject("groups").getJSONObject(ConfigBackup.AMAP).getBoolean(FeedCardConfig.KEY)==(bits!=0),"export records effective merged choice for old settings");
            for(JSONObject oldBackup:new JSONObject[]{oldFlat,new JSONObject().put("_ver",2).put("groups",new JSONObject().put(ConfigBackup.AMAP,oldFlat))}){
                Memory newer=new Memory();newer.put(ConfigBackup.AMAP,FeedCardConfig.KEY,bits==0);
                newer.put(ConfigBackup.AMAP,"unrelated",true);
                ConfigBackup.apply(newer,ConfigBackup.decode(oldBackup,cardSchema));
                check(newer.read(ConfigBackup.AMAP).get(FeedCardConfig.KEY).equals(bits!=0),"old flat/versioned backup replaces stale merged preference");
                check(Boolean.TRUE.equals(newer.read(ConfigBackup.AMAP).get("feed_weather"))&&Boolean.TRUE.equals(newer.read(ConfigBackup.AMAP).get("unrelated")),"migration preserves weather and unrelated values");
            }
        }
        Memory cards=new Memory();cards.put(ConfigBackup.AMAP,FeedCardConfig.KEY,false);cards.put(ConfigBackup.AMAP,"feed_board",true);cards.put(ConfigBackup.AMAP,"feed_weather",true);
        JSONObject cardExport=ConfigBackup.encode(cards,cardSchema,"fixture");
        check(!cardExport.getJSONObject("groups").getJSONObject(ConfigBackup.AMAP).getBoolean(FeedCardConfig.KEY),"new explicit off dominates legacy on in export");
        Memory restored=new Memory();ConfigBackup.apply(restored,ConfigBackup.decode(cardExport,cardSchema));
        check(!FeedCardConfig.enabled(restored.read(ConfigBackup.AMAP)),"merged choice round trips without resurrecting old flags");
        ConfigBackup.apply(restored,ConfigBackup.decode(new JSONObject().put(FeedCardConfig.KEY,JSONObject.NULL),cardSchema));
        check(!FeedCardConfig.enabled(restored.read(ConfigBackup.AMAP))&&!restored.read(ConfigBackup.AMAP).containsKey("feed_board"),"explicit unset clears legacy fallback so reset remains off");
        rejected=false;try{ConfigBackup.decode(new JSONObject().put(FeedCardConfig.KEY,"false"),cardSchema);}catch(IllegalArgumentException expected){rejected=true;}
        check(rejected,"merged switch rejects non-boolean backup values");
        cards.put(ConfigBackup.AMAP,FeedCardConfig.KEY,"false");
        rejected=false;try{ConfigBackup.encode(cards,cardSchema,"fixture");}catch(IllegalArgumentException expected){rejected=true;}
        check(rejected,"corrupted stored merged value is rejected during export instead of silently defaulting");
        cards.put(ConfigBackup.AMAP,FeedCardConfig.KEY,false);
        Map<String,Object> beforeCards=cards.read(ConfigBackup.AMAP);cards.failOnce=ConfigBackup.AMAP;
        rejected=false;try{ConfigBackup.apply(cards,ConfigBackup.decode(new JSONObject().put("feed_content",true),cardSchema));}catch(IllegalStateException expected){rejected=true;}
        check(rejected&&cards.read(ConfigBackup.AMAP).equals(beforeCards),"failed legacy import rolls back its generated merged key and legacy changes");
        ConfigBackup.apply(cards,ConfigBackup.decode(new JSONObject().put("feed_weather",false),cardSchema));
        check(Boolean.FALSE.equals(cards.read(ConfigBackup.AMAP).get(FeedCardConfig.KEY)),"weather-only partial backup does not replace the merged choice");

        // TMAP + integer slider keys + dynamic Baidu/Tencent tools + BOM/markdown text import
        Map<String, Set<String>> extSchema = new LinkedHashMap<>();
        extSchema.put(ConfigBackup.AMAP, new LinkedHashSet<>(Arrays.asList("amap_fps_on", "amap_fps_target", "navi_info_percent")));
        extSchema.put(ConfigBackup.BAIDU, new LinkedHashSet<>(Arrays.asList("ui_tool_grid")));
        extSchema.put(ConfigBackup.TMAP, new LinkedHashSet<>(Arrays.asList("ui_bottom_bar", "ui_home_feed")));
        Memory extOrig = new Memory();
        extOrig.put(ConfigBackup.AMAP, "amap_fps_on", true);
        extOrig.put(ConfigBackup.AMAP, "amap_fps_target", 90);
        extOrig.put(ConfigBackup.AMAP, "navi_info_percent", 120);
        extOrig.put(ConfigBackup.BAIDU, "ui_tool_grid", true);
        extOrig.put(ConfigBackup.BAIDU, "tool_地铁图", false);
        extOrig.put(ConfigBackup.TMAP, "ui_bottom_bar", false);
        extOrig.put(ConfigBackup.TMAP, "tool_bus", true);
        JSONObject extJson = ConfigBackup.encode(extOrig, extSchema, "ext");
        String wrapped = "\uFEFF```json\n" + extJson.toString(2) + "\n```";
        Memory extRestored = new Memory();
        int extCount = ConfigBackup.apply(extRestored, ConfigBackup.parseImportText(wrapped, extSchema));
        check(extCount == 8, "extended export/import round-trips TMAP, INT_KEYS, and dynamic tools");
        check(Integer.valueOf(90).equals(extRestored.read(ConfigBackup.AMAP).get("amap_fps_target")), "int FPS target preserved");
        check(Boolean.FALSE.equals(extRestored.read(ConfigBackup.BAIDU).get("tool_地铁图")), "dynamic Baidu tool key preserved");
        check(Boolean.FALSE.equals(extRestored.read(ConfigBackup.TMAP).get("ui_bottom_bar")), "Tencent bottom bar preserved");
        check(Boolean.TRUE.equals(extRestored.read(ConfigBackup.TMAP).get("tool_bus")), "dynamic Tencent tool key preserved");

        // Legacy float metrics (float_ball_size stored as Float) must export/import as Int
        // instead of aborting with 「配置类型错误：float_ball_size」.
        Map<String, Set<String>> metricSchema = new LinkedHashMap<>();
        metricSchema.put(ConfigBackup.AMAP, new LinkedHashSet<>(Arrays.asList(
                FloatingConfig.K_FLOAT_BALL_SIZE, FloatingConfig.K_FLOAT_BALL_ALPHA,
                FloatingConfig.K_FLOAT_PANEL_WIDTH, FloatingConfig.K_FLOAT_PANEL_ALPHA, "amap_fps_on")));
        Memory legacyMetrics = new Memory();
        legacyMetrics.put(ConfigBackup.AMAP, FloatingConfig.K_FLOAT_BALL_SIZE, 52.0f);
        legacyMetrics.put(ConfigBackup.AMAP, FloatingConfig.K_FLOAT_BALL_ALPHA, 80L);
        legacyMetrics.put(ConfigBackup.AMAP, FloatingConfig.K_FLOAT_PANEL_ALPHA, 100);
        legacyMetrics.put(ConfigBackup.AMAP, "amap_fps_on", true);
        JSONObject metricJson = ConfigBackup.encode(legacyMetrics, metricSchema, "fixture");
        check(metricJson.getJSONObject("groups").getJSONObject(ConfigBackup.AMAP).getInt(FloatingConfig.K_FLOAT_BALL_SIZE) == 52,
                "legacy Float orb size exported as Int");
        Memory metricTarget = new Memory();
        ConfigBackup.apply(metricTarget, ConfigBackup.decode(metricJson, metricSchema));
        check(Integer.valueOf(52).equals(metricTarget.read(ConfigBackup.AMAP).get(FloatingConfig.K_FLOAT_BALL_SIZE)),
                "legacy Float orb size imports back as Int");
        JSONObject decimalJson = new JSONObject().put("_ver", 2).put("groups", new JSONObject().put(ConfigBackup.AMAP,
                new JSONObject().put(FloatingConfig.K_FLOAT_BALL_SIZE, 60.0).put(FloatingConfig.K_FLOAT_BALL_ALPHA, "70")));
        Memory decimalTarget = new Memory();
        ConfigBackup.apply(decimalTarget, ConfigBackup.decode(decimalJson, metricSchema));
        check(Integer.valueOf(60).equals(decimalTarget.read(ConfigBackup.AMAP).get(FloatingConfig.K_FLOAT_BALL_SIZE))
                        && Integer.valueOf(70).equals(decimalTarget.read(ConfigBackup.AMAP).get(FloatingConfig.K_FLOAT_BALL_ALPHA)),
                "decimal/string numeric metric values normalise to Int");

        // v2.4.2.1: hotel/POI switches + track_off round-trip, and legacy v2.4.2 backup with removed FC keys
        Map<String, Set<String>> v2421Schema = new LinkedHashMap<>();
        v2421Schema.put(ConfigBackup.AMAP, new LinkedHashSet<>(Arrays.asList(
                "poi_first_bubble", "track_off")));
        v2421Schema.put(ConfigBackup.BAIDU, new LinkedHashSet<>(Arrays.asList("poi_hotel_info")));
        v2421Schema.put(ConfigBackup.TMAP, new LinkedHashSet<>(Arrays.asList("ui_poi_special_goods")));
        Memory v2421Orig = new Memory();
        v2421Orig.put(ConfigBackup.AMAP, "poi_first_bubble", true);
        v2421Orig.put(ConfigBackup.AMAP, "track_off", false);
        v2421Orig.put(ConfigBackup.BAIDU, "poi_hotel_info", true);
        v2421Orig.put(ConfigBackup.TMAP, "ui_poi_special_goods", true);
        JSONObject v2421Export = ConfigBackup.encode(v2421Orig, v2421Schema, "v2421");
        Memory v2421Target = new Memory();
        int v2421Count = ConfigBackup.apply(v2421Target, ConfigBackup.decode(new JSONObject(v2421Export.toString()), v2421Schema));
        check(v2421Count == 4, "v2.4.2.1 hotel switches and track_off round-trip cleanly");
        check(Boolean.TRUE.equals(v2421Target.read(ConfigBackup.AMAP).get("poi_first_bubble")), "poi_first_bubble round-trips");
        check(Boolean.FALSE.equals(v2421Target.read(ConfigBackup.AMAP).get("track_off")), "track_off round-trips");
        check(Boolean.TRUE.equals(v2421Target.read(ConfigBackup.BAIDU).get("poi_hotel_info")), "poi_hotel_info round-trips");
        check(Boolean.TRUE.equals(v2421Target.read(ConfigBackup.TMAP).get("ui_poi_special_goods")), "ui_poi_special_goods round-trips");

        JSONObject legacyV242Backup = new JSONObject()
                .put("_ver", 2)
                .put("groups", new JSONObject()
                        .put(ConfigBackup.AMAP, new JSONObject()
                                .put("amap_fc_freq_bypass", true)
                                .put("amap_fc_bypass", false)
                                .put("amap_fake_login", true)
                                .put("track_off", false))
                        .put(ConfigBackup.BAIDU, new JSONObject()
                                .put("poi_hotel_info", false))
                        .put(ConfigBackup.TMAP, new JSONObject()
                                .put("ui_poi_special_goods", false)));
        Memory legacyTarget = new Memory();
        int legacyCount = ConfigBackup.apply(legacyTarget, ConfigBackup.decode(legacyV242Backup, v2421Schema));
        check(legacyCount == 3, "legacy backup restores only supported settings");
        check(!legacyTarget.read(ConfigBackup.AMAP).containsKey("amap_fc_freq_bypass")
                        && !legacyTarget.read(ConfigBackup.AMAP).containsKey("amap_fc_bypass"),
                "removed FC keys are ignored and never written on import");
        check(!legacyTarget.read(ConfigBackup.AMAP).containsKey("amap_fake_login")
                        && Boolean.FALSE.equals(legacyTarget.read(ConfigBackup.AMAP).get("track_off")),
                "retired account settings are ignored while supported Amap preferences survive");

        Map<String,Set<String>> poiSchema = new LinkedHashMap<>();
        poiSchema.put(ConfigBackup.TMAP, new LinkedHashSet<>(Arrays.asList(
                "ui_poi_transport","ui_poi_parking","ui_poi_bus","ui_poi_sports","ui_poi_restroom")));
        JSONObject oldPoi = new JSONObject().put("_ver",2).put("groups",new JSONObject().put(ConfigBackup.TMAP,
                new JSONObject().put("ui_poi_transport",false).put("ui_poi_bus",true)));
        Map<String,?> restoredPoi = ConfigBackup.decode(oldPoi,poiSchema).get(ConfigBackup.TMAP);
        check(restoredPoi.containsKey("ui_poi_parking") && restoredPoi.get("ui_poi_parking")==null,
                "legacy transport restore clears stale child override");
        check(Boolean.TRUE.equals(restoredPoi.get("ui_poi_bus")) && !restoredPoi.containsKey("ui_poi_sports")
                && !restoredPoi.containsKey("ui_poi_restroom"), "explicit child wins and unrelated families stay untouched");
        System.out.println("PASS " + assertions + " backup assertions");
    }
}
