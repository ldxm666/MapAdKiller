package org.navkit.core;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.RemoteViews;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.navkit.geoassist.AmapDriveRoute;
import org.navkit.geoassist.AmapDriveRoute.Leg;

/** Unit tests for Milestone M3: Live Activity Core Engine & Host Hooks. */
public final class LiveActivityTest {
    private static int checks;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static SharedPreferences mapPrefs(final Map<String, Object> values) {
        return (SharedPreferences) Proxy.newProxyInstance(
            SharedPreferences.class.getClassLoader(),
            new Class<?>[] { SharedPreferences.class },
            (proxy, method, args) -> {
                String name = method.getName();
                if ("getAll".equals(name)) return new HashMap<>(values);
                if ("contains".equals(name)) return values.containsKey(args[0]);
                if ("getBoolean".equals(name)) {
                    Object v = values.get(args[0]);
                    return v instanceof Boolean ? v : args[1];
                }
                if ("getInt".equals(name)) {
                    Object v = values.get(args[0]);
                    return v instanceof Integer ? v : args[1];
                }
                if ("getString".equals(name)) {
                    Object v = values.get(args[0]);
                    return v instanceof String ? v : args[1];
                }
                if ("edit".equals(name)) {
                    return Proxy.newProxyInstance(
                        SharedPreferences.Editor.class.getClassLoader(),
                        new Class<?>[] { SharedPreferences.Editor.class },
                        (ed, em, ea) -> {
                            String en = em.getName();
                            if (en.startsWith("put")) {
                                values.put((String) ea[0], ea[1]);
                                return ed;
                            }
                            if ("remove".equals(en)) {
                                values.remove(ea[0]);
                                return ed;
                            }
                            if ("commit".equals(en)) return true;
                            return ed;
                        }
                    );
                }
                return null;
            }
        );
    }

    private static Context obtainSystemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                thread = at.getMethod("systemMain").invoke(null);
            }
            if (thread != null) {
                return (Context) at.getMethod("getSystemContext").invoke(thread);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static RemoteViews createRemoteViews(String pkg, int layoutId, Context sysCtx) {
        try {
            return new RemoteViews(pkg, layoutId);
        } catch (IllegalStateException e) {
            if (sysCtx != null) {
                try {
                    android.content.pm.ApplicationInfo ai = new android.content.pm.ApplicationInfo(sysCtx.getApplicationInfo());
                    ai.packageName = pkg;
                    java.lang.reflect.Constructor<RemoteViews> ctor = RemoteViews.class.getDeclaredConstructor(
                        android.content.pm.ApplicationInfo.class, int.class);
                    ctor.setAccessible(true);
                    return ctor.newInstance(ai, layoutId);
                } catch (Throwable ignored) {
                }
            }
            throw e;
        }
    }

    private static void testConfig() {
        check("nk_local_prefs".equals(LiveActivityConfig.prefGroupForPkg("com.autonavi.minimap", true)),
            "embedded Amap uses nk_local_prefs");
        check("nk_amap_prefs".equals(LiveActivityConfig.prefGroupForPkg("com.autonavi.minimap", false)),
            "module Amap uses nk_amap_prefs");
        check("nk_bgeo_prefs".equals(LiveActivityConfig.prefGroupForPkg("com.baidu.BaiduMap", true)),
            "embedded Baidu uses nk_bgeo_prefs");
        check("nk_bgeo_prefs".equals(LiveActivityConfig.prefGroupForPkg("com.baidu.BaiduMap", false)),
            "module Baidu uses nk_bgeo_prefs");
        check("nk_tgeo_prefs".equals(LiveActivityConfig.prefGroupForPkg("com.tencent.map", true)),
            "embedded Tencent uses nk_tgeo_prefs");
        check("nk_tgeo_prefs".equals(LiveActivityConfig.prefGroupForPkg("com.tencent.map", false)),
            "module Tencent uses nk_tgeo_prefs");
        check(LiveActivityConfig.prefGroupForPkg("com.unknown.app", false) == null,
            "unknown package returns null pref group");

        check(LiveActivityConfig.normalizePlatform(0) == LiveActivityConfig.PLATFORM_AUTO, "enum 0 AUTO");
        check(LiveActivityConfig.normalizePlatform(1) == LiveActivityConfig.PLATFORM_HYPEROS, "enum 1 HYPEROS");
        check(LiveActivityConfig.normalizePlatform(2) == LiveActivityConfig.PLATFORM_COLOROS, "enum 2 COLOROS");
        check(LiveActivityConfig.normalizePlatform(3) == LiveActivityConfig.PLATFORM_ANDROID_NATIVE, "enum 3 NATIVE");
        check(LiveActivityConfig.normalizePlatform(4) == LiveActivityConfig.PLATFORM_OFF, "enum 4 OFF");
        check(LiveActivityConfig.normalizePlatform(99) == LiveActivityConfig.PLATFORM_AUTO, "out-of-range normalizes to AUTO");
        check(LiveActivityConfig.normalizePlatform(-1) == LiveActivityConfig.PLATFORM_AUTO, "negative normalizes to AUTO");

        // Host read path via XposedModule.getRemotePreferences without core.App.service()
        final Map<String, Object> remoteMap = new HashMap<>();
        remoteMap.put(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, Boolean.TRUE);
        remoteMap.put(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, LiveActivityConfig.PLATFORM_HYPEROS);
        final String[] requestedGroup = new String[1];
        XposedModule fakeMod = new XposedModule() {
            @Override
            public SharedPreferences getRemotePreferences(String group) {
                requestedGroup[0] = group;
                return mapPrefs(remoteMap);
            }
        };
        LiveActivityConfig.attachHost(fakeMod, "com.autonavi.minimap", false);
        check("nk_amap_prefs".equals(requestedGroup[0]), "module-mode attachHost reads nk_amap_prefs");
        check(LiveActivityConfig.isEnabled(), "host enabled=true read from remote prefs");
        check(LiveActivityConfig.platformMode() == LiveActivityConfig.PLATFORM_HYPEROS,
            "host platform int read from remote prefs");

        remoteMap.put(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, Boolean.FALSE);
        check(!LiveActivityConfig.isEnabled(), "host enabled=false respected");
        check(LiveActivityConfig.effectivePlatformMode() == LiveActivityConfig.PLATFORM_OFF,
            "disabled live activity forces effective mode OFF");

        remoteMap.put(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, Boolean.TRUE);
        remoteMap.put(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, "2");
        check(LiveActivityConfig.platformMode() == LiveActivityConfig.PLATFORM_COLOROS,
            "stringified int platform coerces cleanly");

        // Multi-style config (STYLE_RELAY=0 default, STYLE_MIDNIGHT_TIMELINE=1, STYLE_PROGRESS=2)
        check(LiveActivityConfig.normalizeStyle(0) == LiveActivityConfig.STYLE_RELAY &&
            LiveActivityConfig.normalizeStyle(1) == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE &&
            LiveActivityConfig.normalizeStyle(2) == LiveActivityConfig.STYLE_PROGRESS &&
            LiveActivityConfig.normalizeStyle(-5) == LiveActivityConfig.STYLE_RELAY &&
            LiveActivityConfig.normalizeStyle(9) == LiveActivityConfig.STYLE_RELAY,
            "normalizeStyle clamps out-of-range values to STYLE_RELAY");
        check(LiveActivityConfig.islandStyle() == LiveActivityConfig.STYLE_RELAY,
            "unset islandStyle defaults to STYLE_RELAY");
        remoteMap.put(LiveActivityConfig.KEY_ISLAND_STYLE, LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE);
        check(LiveActivityConfig.islandStyle() == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE,
            "host islandStyle reads STYLE_MIDNIGHT_TIMELINE from remote prefs");
        remoteMap.put(LiveActivityConfig.KEY_ISLAND_STYLE, "2");
        check(LiveActivityConfig.islandStyle() == LiveActivityConfig.STYLE_PROGRESS,
            "stringified islandStyle coerces to STYLE_PROGRESS");
        remoteMap.remove(LiveActivityConfig.KEY_ISLAND_STYLE);
        check(LiveActivityConfig.islandStyle() == LiveActivityConfig.STYLE_RELAY,
            "removing islandStyle returns to default STYLE_RELAY");

        // Throttle >= 400ms & payload hash deduplication
        LiveActivityConfig.ThrottleGate gate = new LiveActivityConfig.ThrottleGate(400L);
        check(gate.shouldDeliver("nav:1", 101, 1000L), "first delivery accepted");
        check(!gate.shouldDeliver("nav:1", 101, 2000L), "identical payload hash deduplicated");
        check(!gate.shouldDeliver("nav:1", 102, 1200L), "different payload within 400ms throttled");
        check(gate.shouldDeliver("nav:1", 102, 1400L), "different payload at 400ms accepted");
        check(gate.shouldDeliver("nav:2", 102, 1410L), "separate notification key independent");
    }

    private static void testPlatform() {
        check("荣耀灵动胶囊".equals(LiveActivityPlatform.nativeSurfaceForEnv("HONOR", "Honor", 36)),
            "Android 16 HONOR reports the capsule surface");
        check("三星 Now Bar".equals(LiveActivityPlatform.nativeSurfaceForEnv("samsung", "samsung", 36)),
            "Android 16 Samsung reports Now Bar");
        check(LiveActivityPlatform.nativeSurfaceForEnv("samsung", "samsung", 35) == null &&
                LiveActivityPlatform.nativeSurfaceForEnv("HONOR", "HONOR", 35) == null,
            "older vendor firmware is not labeled as a native Live Updates target");
        check(LiveActivityPlatform.nativeSurfaceForEnv("Xiaomi", "Redmi", 36) == null,
            "HyperOS is handled by its existing strategy");
        check(!LiveActivityPlatform.canShowXiaomiFocus(null, "com.autonavi.minimap"),
            "null context canShowXiaomiFocus returns false safely");
        check(LiveActivityPlatform.probeCapabilities(null, "com.autonavi.minimap") != null,
            "probeCapabilities(null) never throws");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, true, 3, true, false, true, 36)
                == LiveActivityPlatform.Strategy.HYPEROS,
            "AUTO prefers HyperOS when protocol >= 1");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, true, 3, true, false, true, 36, true, false, true)
                == LiveActivityPlatform.Strategy.ANDROID_NATIVE,
            "AUTO routes non-root embedded China HyperOS 3+ to ANDROID_NATIVE promoted ongoing");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, true, 3, true, false, true, 36, true, true, true)
                == LiveActivityPlatform.Strategy.HYPEROS,
            "AUTO keeps HYPEROS on Global HyperOS ROM even for embedded builds");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, true, 3, true, false, false, 35, true, false, false)
                == LiveActivityPlatform.Strategy.HYPEROS,
            "AUTO falls back to HYPEROS on SDK 35 without Android 16 live update support");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, false, 0, false, true, true, 35)
                == LiveActivityPlatform.Strategy.COLOROS,
            "AUTO selects ColorOS on OPPO/OnePlus/Realme");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, false, 0, false, false, true, 36)
                == LiveActivityPlatform.Strategy.ANDROID_NATIVE,
            "AUTO selects Android Native on SDK 36+");
        check(LiveActivityPlatform.resolveStrategyForEnv(0, false, 0, false, false, false, 34)
                == LiveActivityPlatform.Strategy.NONE,
            "AUTO returns NONE on unsupported SDK 34");
        check(LiveActivityPlatform.resolveStrategyForEnv(1, false, 0, false, false, false, 30)
                == LiveActivityPlatform.Strategy.HYPEROS,
            "override=1 forces HYPEROS");
        check(LiveActivityPlatform.resolveStrategyForEnv(2, true, 3, true, false, false, 36)
                == LiveActivityPlatform.Strategy.COLOROS,
            "override=2 forces COLOROS");
        check(LiveActivityPlatform.resolveStrategyForEnv(3, true, 3, true, false, false, 36)
                == LiveActivityPlatform.Strategy.ANDROID_NATIVE,
            "override=3 forces ANDROID_NATIVE");
        check(LiveActivityPlatform.resolveStrategyForEnv(4, true, 3, true, true, true, 36)
                == LiveActivityPlatform.Strategy.NONE,
            "override=4 forces NONE");
    }

    private static void testEmbeddedPlatformFeedback() {
        Bundle metadata = new Bundle();
        String key = "com.xiaomi.xms.APP_ID";
        check(LiveActivityPlatform.xiaomiAppIdDeclared(null) == null, "unavailable app metadata stays unknown");
        check(!LiveActivityPlatform.hasXiaomiAppId(null) && !LiveActivityPlatform.hasXiaomiAppId(metadata),
            "missing App ID is not declared");
        metadata.putString("com.xiaomi.sdk.APP_ID", "123456");
        metadata.putString("com.xiaomi.push.APP_ID", "appid=123456");
        check(!LiveActivityPlatform.hasXiaomiAppId(metadata), "unrelated SDK and push declarations are not XMS");
        metadata.putString(key, "appid= ");
        check(!LiveActivityPlatform.hasXiaomiAppId(metadata), "empty App ID prefix is not a declaration");
        metadata.putString(key, "  ");
        check(!LiveActivityPlatform.hasXiaomiAppId(metadata), "blank XMS value is not a declaration");
        metadata.putString(key, "123456");
        check(LiveActivityPlatform.hasXiaomiAppId(metadata), "string App ID recognized");
        metadata.putInt(key, 123);
        check(LiveActivityPlatform.hasXiaomiAppId(metadata), "numeric manifest value recognized");
        metadata.putLong(key, 12345678901L);
        check(LiveActivityPlatform.hasXiaomiAppId(metadata), "large numeric XMS value recognized");
        metadata.putInt(key, 0);
        check(!LiveActivityPlatform.hasXiaomiAppId(metadata), "zero XMS ID rejected");
        metadata.putBoolean(key, true);
        check(!LiveActivityPlatform.hasXiaomiAppId(metadata), "boolean XMS ID rejected");
        String declared = LiveActivityPlatform.xiaomiRequestHint(3, true, true);
        check(declared.contains("v3") && declared.contains("已开启") && declared.contains("核验地图签名")
            && !declared.contains("认证通过") && !declared.contains("123456"),
            "focus permission and App ID cannot certify the map");
        check(LiveActivityPlatform.xiaomiRequestHint(2, true, false).contains("未检测到 App ID"),
            "missing declaration distinguished from permissions");
        check(LiveActivityPlatform.xiaomiRequestHint(3, false, true).contains("系统通知设置"),
            "disabled focus points to settings");
        check(LiveActivityPlatform.xiaomiRequestHint(3, null, null).contains("权限未知"),
            "provider failure must not be diagnosed as user denial");
        check(LiveActivityPlatform.xiaomiRequestHint(3, true, null).contains("App ID 未知"),
            "package query failure must not be diagnosed as missing metadata");
        Notification receipt = new Notification();
        receipt.extras = new Bundle();
        receipt.extras.putBoolean("android.requestPromotedOngoing", true);
        check(LiveActivityPublisher.testPromotionFlag(null, 35L) == null &&
            LiveActivityPublisher.testPromotionFlag(receipt, 35L) == null,
            "an absent or unrelated notification gives no confirmation");
        receipt.extras.putLong("nk.live.test.promotion_check", 35L);
        if (Build.VERSION.SDK_INT >= 36) {
            check(Boolean.FALSE.equals(LiveActivityPublisher.testPromotionFlag(receipt, 35L)),
                "the request extra alone does not prove Android promotion");
            receipt.flags |= 0x40000; // API 36 Notification.FLAG_PROMOTED_ONGOING
            check(Boolean.TRUE.equals(LiveActivityPublisher.testPromotionFlag(receipt, 35L)),
                "only the system's flag confirms promotion");
            check(LiveActivityPublisher.testPromotionFlag(receipt, 36L) == null &&
                LiveActivityPublisher.testPromotionFlag(receipt, 0L) == null,
                "late results cannot confirm a different test or Xiaomi template");
        } else {
            check(LiveActivityPublisher.testPromotionFlag(receipt, 35L) == null,
                "Android promotion status unavailable before API 36");
        }
        for (int api : new int[]{35, 36}) {
            for (boolean global : new boolean[]{false, true}) {
                for (boolean promoted : new boolean[]{false, true}) {
                    for (int mode = 0; mode <= 4; mode++) {
                        LiveActivityPlatform.Strategy strategy = LiveActivityPlatform.resolveStrategyForEnv(
                            mode, true, 3, true, false, promoted, api, true, global, false);
                        IslandCapability.Snapshot snapshot = IslandCapability.probeForEnv(
                            IslandCapability.Vendor.HYPEROS, api, true, 3, true, global, true,
                            false, false, false, 0, false, false, promoted, false);
                        IslandCapability.RenderRoute route = LiveActivityPlatform.embeddedRoute(strategy, api, mode);
                        check(route == LiveActivityPlatform.resolveRouteFromSnapshot(snapshot, mode),
                            "embedded preview and navigation agree for mode " + mode + " on API " + api);
                        if (mode == 1 || (mode == 0 && (global || api < 36))) {
                            check(route == IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2, "keep Xiaomi template");
                        } else if (mode == 0) {
                            check(route == IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE,
                                "disabled Android promotion does not grant Xiaomi authorization");
                        } else if (mode == 4) {
                            check(route == null, "off never posts");
                        }
                    }
                }
            }
        }
        LiveActivityPlatform.Strategy xiaomi = LiveActivityPlatform.Strategy.HYPEROS;
        check(new LiveActivityPublisher.PublishResult(true, xiaomi, true, true, true, false, "")
                .requestLabel().equals("已提交小米模板"), "report template submission only");
        check(new LiveActivityPublisher.PublishResult(true, xiaomi, true, true, false, true, "")
                .requestLabel().contains("Android"), "report actual extras even on a Xiaomi device");
        check(new LiveActivityPublisher.PublishResult(false, xiaomi, true, true, true, false, "")
                .requestLabel().equals("未发送"), "failed publish can't be reported as submitted");
    }

    private static void testParser() {
        // 1. Amap ongoing navigation
        Notification amap = new Notification();
        amap.flags = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE;
        amap.category = Notification.CATEGORY_NAVIGATION;
        amap.extras = new Bundle();
        amap.extras.putBoolean("com.autonavi.minimap.navigating", true);
        amap.extras.putString(Notification.EXTRA_TITLE, "前方 250 米左转进入长安街");
        amap.extras.putString(Notification.EXTRA_TEXT, "剩余 3.6 公里 · 约 11 分钟");
        amap.extras.putInt(Notification.EXTRA_PROGRESS, 35);
        amap.extras.putInt(Notification.EXTRA_PROGRESS_MAX, 100);
        NavigationNotificationParser.NavigationState sAmap = NavigationNotificationParser.parse(amap);
        check(sAmap != null, "Amap navigation parsed");
        check("left".equals(sAmap.modeIconKey), "Amap left turn icon detected");
        check(sAmap.progressPercent == 35, "Amap progress 35% extracted");
        check(sAmap.chipText.length() > 0 && sAmap.chipText.length() <= 10,
            "Amap chipText <= 10 chars: " + sAmap.chipText);

        // 2. Baidu navigation using bigText / subText / tickerText
        Notification baidu = new Notification();
        baidu.flags = Notification.FLAG_ONGOING_EVENT;
        baidu.tickerText = "百度导航：右转进入中关村大街";
        baidu.extras = new Bundle();
        baidu.extras.putString(Notification.EXTRA_BIG_TEXT, "前方 400 米右转 · 剩余 5.2 公里 15 分钟");
        baidu.extras.putString(Notification.EXTRA_SUB_TEXT, "预计 18:20 到达");
        NavigationNotificationParser.NavigationState sBaidu = NavigationNotificationParser.parse(baidu);
        check(sBaidu != null, "Baidu navigation parsed via bigText + tickerText");
        check("right".equals(sBaidu.modeIconKey), "Baidu right turn icon detected");
        check(sBaidu.chipText.length() <= 10, "Baidu chipText <= 10 chars");

        // 3. Tencent / sparse extras with RemoteViews text actions
        Context sysCtx = obtainSystemContext();
        Notification rvNav = new Notification();
        rvNav.flags = Notification.FLAG_ONGOING_EVENT;
        rvNav.extras = new Bundle();
        RemoteViews rv = createRemoteViews("com.tencent.map", android.R.layout.simple_list_item_2, sysCtx);
        rv.setTextViewText(android.R.id.text1, "直行 800 米");
        rv.setTextViewText(android.R.id.text2, "剩余 12 公里 · 18 分钟");
        rvNav.contentView = rv;
        NavigationNotificationParser.NavigationState sRv = NavigationNotificationParser.parse(rvNav);
        check(sRv != null, "RemoteViews navigation parsed when extras are sparse");
        check(sRv.title.contains("直行"), "RemoteViews title extracted: " + sRv.title);
        check("straight".equals(sRv.modeIconKey), "straight mode detected");

        // 4. Reject non-ongoing, summary, download, push/ad, keepalive
        Notification nonOngoing = new Notification();
        nonOngoing.extras = new Bundle();
        nonOngoing.extras.putString(Notification.EXTRA_TITLE, "前方左转");
        check(NavigationNotificationParser.parse(nonOngoing) == null, "non-ongoing notification rejected");

        Notification summary = new Notification();
        summary.flags = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_GROUP_SUMMARY;
        summary.category = Notification.CATEGORY_NAVIGATION;
        summary.extras = new Bundle();
        summary.extras.putString(Notification.EXTRA_TITLE, "导航中");
        check(NavigationNotificationParser.parse(summary) == null, "group summary rejected");

        Notification download = new Notification();
        download.flags = Notification.FLAG_ONGOING_EVENT;
        download.category = Notification.CATEGORY_PROGRESS;
        download.extras = new Bundle();
        download.extras.putString(Notification.EXTRA_TITLE, "正在下载离线地图包 42%");
        download.extras.putInt(Notification.EXTRA_PROGRESS, 42);
        download.extras.putInt(Notification.EXTRA_PROGRESS_MAX, 100);
        check(NavigationNotificationParser.parse(download) == null, "offline map download rejected");

        Notification promo = new Notification();
        promo.flags = Notification.FLAG_ONGOING_EVENT;
        promo.category = Notification.CATEGORY_PROMO;
        promo.extras = new Bundle();
        promo.extras.putString(Notification.EXTRA_TITLE, "领打车优惠券立减10元");
        check(NavigationNotificationParser.parse(promo) == null, "promo notification rejected");

        Notification keepalive = new Notification();
        keepalive.flags = Notification.FLAG_ONGOING_EVENT;
        keepalive.extras = new Bundle();
        keepalive.extras.putString(Notification.EXTRA_TITLE, "后台定位服务正在运行以保持连接");
        check(NavigationNotificationParser.parse(keepalive) == null, "background keepalive rejected");

        // Foreground service notifications without FLAG_ONGOING_EVENT set yet (system_server sets it later)
        Notification fgDriving = new Notification();
        fgDriving.flags = 0;
        fgDriving.extras = new Bundle();
        fgDriving.extras.putString(Notification.EXTRA_TITLE, "高德地图持续为您导航");
        fgDriving.extras.putString(Notification.EXTRA_TEXT, "正在为您驾车导航>>");
        NavigationNotificationParser.NavigationState driveState = NavigationNotificationParser.parse(fgDriving, true);
        check(driveState != null, "startForeground driving notification without FLAG_ONGOING_EVENT accepted");
        check("驾车导航".equals(driveState.chipText), "generic driving title produces concise chip: " + driveState.chipText);
        check("drive".equals(driveState.modeIconKey), "driving modeIconKey=drive");

        Notification fgBus = new Notification();
        fgBus.flags = 0;
        fgBus.extras = new Bundle();
        fgBus.extras.putString(Notification.EXTRA_TITLE, "百度地图");
        fgBus.extras.putString(Notification.EXTRA_TEXT, "实时公交下车提醒 · 还有3站");
        NavigationNotificationParser.NavigationState busState = NavigationNotificationParser.parse(fgBus, true);
        check(busState != null, "startForeground bus reminder accepted");
        check("bus".equals(busState.modeIconKey), "bus reminder modeIconKey=bus: " + busState.modeIconKey);
        check(busState.mode == NavMode.BUS, "bus reminder mode=BUS");
        check(busState.stage == TransitStage.RIDING_TRANSIT, "bus reminder stage=RIDING_TRANSIT");
        check(busState.remainingStops == 3, "bus reminder remainingStops=3");
        check(!busState.alightingReminder, "3 stops remaining does not force alightingReminder");

        Notification fgTaxi = new Notification();
        fgTaxi.flags = 0;
        fgTaxi.extras = new Bundle();
        fgTaxi.extras.putString(Notification.EXTRA_TITLE, "高德打车");
        fgTaxi.extras.putString(Notification.EXTRA_TEXT, "司机已接单，距您 450米");
        NavigationNotificationParser.NavigationState taxiState = NavigationNotificationParser.parse(fgTaxi, true);
        check(taxiState != null, "startForeground taxi notification accepted");
        check("taxi".equals(taxiState.modeIconKey), "taxi modeIconKey=taxi");

        Notification fgTraffic = new Notification();
        fgTraffic.flags = 0;
        fgTraffic.extras = new Bundle();
        fgTraffic.extras.putString(Notification.EXTRA_TITLE, "百度地图");
        fgTraffic.extras.putString(Notification.EXTRA_TEXT, "正在实时探测红绿灯和路况");
        NavigationNotificationParser.NavigationState trafficState = NavigationNotificationParser.parse(fgTraffic, true);
        check(trafficState != null, "startForeground traffic-light cruise accepted");
        check("cruise".equals(trafficState.modeIconKey), "traffic-light cruise modeIconKey=cruise");
        check("红绿灯".equals(trafficState.chipText), "traffic-light chip concise: " + trafficState.chipText);
    }

    private static void testHyperIslandPayload() throws Exception {
        NavigationNotificationParser.NavigationState state = new NavigationNotificationParser.NavigationState(
            "前方 200 米左转",
            "剩余 1.8 公里 · 约 6 分钟",
            "200米左转",
            60,
            false,
            "left"
        );

        Context sysCtx = obtainSystemContext();
        Notification notif = new Notification();
        notif.flags = Notification.FLAG_ONGOING_EVENT;
        RemoteViews contentRv = createRemoteViews("com.baidu.BaiduMap", android.R.layout.simple_list_item_1, sysCtx);
        RemoteViews bigRv = createRemoteViews("com.baidu.BaiduMap", android.R.layout.simple_list_item_2, sysCtx);
        RemoteViews headsUpRv = createRemoteViews("com.baidu.BaiduMap", android.R.layout.simple_list_item_1, sysCtx);
        notif.contentView = contentRv;
        notif.bigContentView = bigRv;
        notif.headsUpContentView = headsUpRv;

        notif.extras.putBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true);
        notif.extras.putString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT, "stale");
        // 1. Default STYLE_RELAY (Template 14-1/14-2 with iconTextInfo + PIC_KEY_RELAY_MARK)
        HyperIslandPayload.ApplyResult res = HyperIslandPayload.apply(notif, state, 3, null);
        check(res.applied, "HyperIslandPayload applied (default STYLE_RELAY)");
        check(notif.contentView == contentRv && notif.bigContentView == bigRv && notif.headsUpContentView == headsUpRv,
            "HyperIslandPayload preserves all RemoteViews intact");

        String rawParam = notif.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(rawParam != null && !rawParam.isEmpty(), "miui.focus.param attached");
        JSONObject root = new JSONObject(rawParam);
        JSONObject pv2 = root.getJSONObject("param_v2");
        check(pv2.getInt("protocol") == 3, "protocol=3");
        check(!notif.extras.containsKey(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
            && !notif.extras.containsKey(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)
            && pv2.getString("ticker").equals(notif.extras.getString(HyperIslandPayload.EXTRA_FOCUS_TICKER)),
            "Xiaomi template removes stale Android promotion and provides its own ticker");
        Notification cached = new Notification();
        cached.extras.putBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true);
        HyperIslandPayload.applyCached(cached, rawParam, null);
        check(!cached.extras.containsKey(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
            && pv2.getString("ticker").equals(cached.extras.getString(HyperIslandPayload.EXTRA_FOCUS_TICKER)),
            "cached Xiaomi template stays on the same platform");
        check("navigation".equals(pv2.getString("business")), "business=navigation");
        check(pv2.getBoolean("updatable"), "updatable=true");
        check(!pv2.getBoolean("enableFloat"), "enableFloat=false");
        check(pv2.has("iconTextInfo") && !pv2.has("baseInfo") && !pv2.has("highlightInfo"),
            "default STYLE_RELAY emits Relay iconTextInfo template: " + rawParam);
        JSONObject relayAnim = pv2.getJSONObject("iconTextInfo").getJSONObject("animIconInfo");
        check(HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(relayAnim.getString("src")) && !relayAnim.has("type"),
            "Relay animIconInfo uses PIC_KEY_RELAY_MARK without type");
        check(rawParam.getBytes("UTF-8").length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "param_v2 payload stays within 3072 UTF-8 byte ceiling");
        JSONObject island = pv2.getJSONObject("param_island");
        check(island.getInt("islandProperty") == 1 &&
            HyperIslandPayload.COLOR_RELAY_HIGHLIGHT.equals(island.getString("highlightColor")),
            "Relay param_island has islandProperty=1 and #C4ABFF highlight");
        check(island.has("smallIslandArea") && island.has("bigIslandArea") &&
            !island.getJSONObject("smallIslandArea").has("textInfo"),
            "param_island contains valid smallIslandArea (no textInfo) and bigIslandArea");
        Bundle pics = notif.extras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
        check(pics != null && pics.getParcelable(HyperIslandPayload.PIC_KEY_RELAY_MARK) instanceof Icon,
            "miui.focus.pics contains Relay mark Icon");

        // 2. Explicit STYLE_PROGRESS (discrete Template 4: baseInfo + progressInfo + PIC_KEY_NAV)
        Notification notifProg = new Notification();
        notifProg.flags = Notification.FLAG_ONGOING_EVENT;
        HyperIslandPayload.ApplyResult resProg = HyperIslandPayload.apply(
            notifProg, state, 3, null, false, null, false, LiveActivityConfig.STYLE_PROGRESS);
        check(resProg.applied, "HyperIslandPayload applied (STYLE_PROGRESS)");
        String rawProg = notifProg.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        JSONObject pv2Prog = new JSONObject(rawProg).getJSONObject("param_v2");
        check(pv2Prog.has("baseInfo") && pv2Prog.has("progressInfo") && !pv2Prog.has("highlightInfo"),
            "STYLE_PROGRESS param_v2 uses discrete Template 4 (baseInfo + progressInfo without highlightInfo soup)");
        check(!pv2Prog.getJSONObject("progressInfo").has("isAutoProgress"),
            "progressInfo never emits undocumented isAutoProgress");
        Bundle picsProg = notifProg.extras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
        check(picsProg != null && picsProg.getParcelable(HyperIslandPayload.PIC_KEY_NAV) instanceof Icon,
            "STYLE_PROGRESS miui.focus.pics contains PIC_KEY_NAV Icon");

        // Existing miui.focus.param must NOT be overwritten
        Notification hostOwned = new Notification();
        hostOwned.extras = new Bundle();
        hostOwned.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{\"business\":\"host\"}}");
        HyperIslandPayload.ApplyResult skipped = HyperIslandPayload.apply(hostOwned, state, 3, null);
        check(!skipped.applied, "existing miui.focus.param is never overwritten");
        check("{\"param_v2\":{\"business\":\"host\"}}".equals(
            hostOwned.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)),
            "host miui.focus.param remains identical");
    }

    private static void testLiveUpdateCompat() {
        NavigationNotificationParser.NavigationState state = new NavigationNotificationParser.NavigationState(
            "前方 500 米右转",
            "剩余 4.2 公里 · 12 分钟",
            "500米右转",
            40,
            false,
            "right"
        );

        // 1. Custom RemoteViews present -> MUST preserve RemoteViews and mutate extras directly
        Notification customNotif = new Notification();
        customNotif.flags = Notification.FLAG_ONGOING_EVENT;
        Context sysCtx = obtainSystemContext();
        RemoteViews rv = createRemoteViews("com.autonavi.minimap", android.R.layout.simple_list_item_1, sysCtx);
        customNotif.contentView = rv;
        LiveUpdateCompat.CompatResult preserved = LiveUpdateCompat.enhance(customNotif, state, sysCtx);
        check(preserved.applied && preserved.preservedRemoteViews && !preserved.rebuilt,
            "custom RemoteViews notification is not rebuilt");
        check(preserved.notification == customNotif && customNotif.contentView == rv,
            "RemoteViews reference preserved untouched");
        check(customNotif.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
            "android.requestPromotedOngoing set on RemoteViews notification");
        check("500米右转".equals(customNotif.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)),
            "android.shortCriticalText set on RemoteViews notification");

        // 2. Standard notification (contentView == null && bigContentView == null)
        if (sysCtx != null) {
            Context builderCtx = sysCtx;
            PendingIntent pi = null;
            try {
                Context shellCtx = sysCtx.createPackageContext("com.android.shell", 0);
                builderCtx = shellCtx;
                Intent intent = new Intent("android.intent.action.MAIN");
                pi = PendingIntent.getActivity(
                    shellCtx, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            } catch (Throwable ignored) {
            }
            Notification.Builder b = new Notification.Builder(builderCtx, "nav_channel");
            b.setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle(state.title)
                .setContentText(state.detail)
                .setOngoing(true)
                .setWhen(123456789L)
                .setCategory(Notification.CATEGORY_NAVIGATION)
                .addAction(new Notification.Action.Builder(
                    Icon.createWithResource(builderCtx, android.R.drawable.ic_menu_close_clear_cancel),
                    "结束导航", pi).build());
            if (pi != null) {
                b.setContentIntent(pi);
                b.setDeleteIntent(pi);
            }
            Notification plain = b.build();
            // (a) Default STYLE_RELAY rebuild
            LiveUpdateCompat.CompatResult rebuilt = LiveUpdateCompat.enhance(plain, state, builderCtx);
            check(rebuilt.applied && rebuilt.rebuilt && rebuilt.notification != null,
                "standard notification rebuilt cleanly (default STYLE_RELAY)");
            Notification out = rebuilt.notification;
            check("nav_channel".equals(out.getChannelId()), "channelId preserved");
            if (pi != null) {
                check(out.contentIntent == pi, "contentIntent preserved");
                check(out.deleteIntent == pi, "deleteIntent preserved");
            }
            check(out.actions == null || out.actions.length == 0, "Relay omits bulky action rows");
            check(out.when == 123456789L, "when preserved");
            check((out.flags & Notification.FLAG_ONGOING_EVENT) != 0, "FLAG_ONGOING_EVENT preserved");
            check(out.color == NavigationArtwork.COLOR_RELAY_ACCENT, "Relay accent color == #C4ABFF");
            check(!out.extras.getBoolean(Notification.EXTRA_SHOW_WHEN, true), "Relay hides timestamp");
            check(out.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                "android.requestPromotedOngoing attached");
            check("500米右转".equals(out.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)),
                "android.shortCriticalText attached");
            check(!rebuilt.progressStyleAttached, "Relay layout does not attach ProgressStyle");

            // (b) Explicit STYLE_PROGRESS rebuild preserves actions & attaches ProgressStyle on API 36+
            LiveUpdateCompat.CompatResult rebuiltProg = LiveUpdateCompat.enhance(
                plain, state, builderCtx, false, null, LiveActivityConfig.STYLE_PROGRESS);
            check(rebuiltProg.applied && rebuiltProg.rebuilt && rebuiltProg.notification != null,
                "standard notification rebuilt cleanly (STYLE_PROGRESS)");
            Notification outProg = rebuiltProg.notification;
            check("nav_channel".equals(outProg.getChannelId()), "STYLE_PROGRESS channelId preserved");
            if (pi != null) {
                check(outProg.contentIntent == pi, "STYLE_PROGRESS contentIntent preserved");
                check(outProg.deleteIntent == pi, "STYLE_PROGRESS deleteIntent preserved");
            }
            check(outProg.actions != null && outProg.actions.length == 1, "STYLE_PROGRESS actions preserved");
            check(outProg.when == 123456789L, "STYLE_PROGRESS when preserved");
            check((outProg.flags & Notification.FLAG_ONGOING_EVENT) != 0, "STYLE_PROGRESS FLAG_ONGOING_EVENT preserved");
            check(outProg.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                "STYLE_PROGRESS android.requestPromotedOngoing attached");
            check("500米右转".equals(outProg.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)),
                "STYLE_PROGRESS android.shortCriticalText attached");
            if (Build.VERSION.SDK_INT >= 36) {
                check(rebuiltProg.progressStyleAttached, "ProgressStyle attached via reflection on API 36+");
            }
        }
    }

    private static void testHookAndMainHookFilters() throws Exception {
        // Verify MainHook subprocess filters cleanly
        Method utilMethod = MainHook.class.getDeclaredMethod("isUtilitySubprocess", String.class);
        utilMethod.setAccessible(true);
        MainHook dummy = new MainHook();
        check(Boolean.TRUE.equals(utilMethod.invoke(dummy, "com.autonavi.minimap:pushservice")),
            ":pushservice filtered as utility subprocess");
        check(Boolean.TRUE.equals(utilMethod.invoke(dummy, "com.autonavi.minimap:crash")),
            ":crash filtered as utility subprocess");
        check(Boolean.TRUE.equals(utilMethod.invoke(dummy, "com.autonavi.minimap:lite1")),
            ":lite1 filtered as utility subprocess");
        check(Boolean.TRUE.equals(utilMethod.invoke(dummy, "com.baidu.BaiduMap:download")),
            ":download filtered as utility subprocess");
        check(Boolean.TRUE.equals(utilMethod.invoke(dummy, "com.tencent.map:remote")),
            ":remote filtered as utility subprocess");
        check(Boolean.FALSE.equals(utilMethod.invoke(dummy, "com.autonavi.minimap")),
            "main process not filtered");
        check(Boolean.FALSE.equals(utilMethod.invoke(dummy, "com.autonavi.minimap:locationservice")),
            ":locationservice passes utility filter for AmapSubprocess");

        Method fwdMethod = MainHook.class.getDeclaredMethod("shouldForwardSubprocess", String.class, String.class);
        fwdMethod.setAccessible(true);
        check(Boolean.TRUE.equals(fwdMethod.invoke(dummy, "com.autonavi.minimap", "com.autonavi.minimap:locationservice")),
            "Amap :locationservice forwarded");
        check(Boolean.TRUE.equals(fwdMethod.invoke(dummy, "com.autonavi.minimap", "com.autonavi.minimap:widgetProvider")),
            "Amap :widgetProvider forwarded");
        check(Boolean.TRUE.equals(fwdMethod.invoke(dummy, "com.baidu.BaiduMap", "com.baidu.BaiduMap:SandBoxProcess")),
            "Baidu :SandBoxProcess forwarded");
        check(Boolean.FALSE.equals(fwdMethod.invoke(dummy, "com.tencent.map", "com.tencent.map:pushservice")),
            "Tencent utility subprocess not forwarded");

        // Verify LiveActivityHook.enhanceNotification end-to-end with forced HyperOS mode
        final Map<String, Object> prefs = new HashMap<>();
        prefs.put(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, Boolean.TRUE);
        prefs.put(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, LiveActivityConfig.PLATFORM_HYPEROS);
        LiveActivityConfig.attachHost(new XposedModule() {
            @Override
            public SharedPreferences getRemotePreferences(String group) {
                return mapPrefs(prefs);
            }
        }, "com.autonavi.minimap", false);

        Notification nav = new Notification();
        nav.flags = Notification.FLAG_ONGOING_EVENT;
        nav.category = Notification.CATEGORY_NAVIGATION;
        nav.extras = new Bundle();
        nav.extras.putString(Notification.EXTRA_TITLE, "前方 150 米掉头");
        nav.extras.putString(Notification.EXTRA_TEXT, "剩余 2.1 公里");
        Notification out = LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "nm::1", nav);
        check(out == nav, "HyperOS enhancement mutates in-place");
        check(out.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) != null,
            "LiveActivityHook attached miui.focus.param");

        // Second rapid call with same payload hits cache and keeps miui.focus.param on a fresh Notification instance
        Notification nav2 = new Notification();
        nav2.flags = Notification.FLAG_ONGOING_EVENT;
        nav2.category = Notification.CATEGORY_NAVIGATION;
        nav2.extras = new Bundle();
        nav2.extras.putString(Notification.EXTRA_TITLE, "前方 150 米掉头");
        nav2.extras.putString(Notification.EXTRA_TEXT, "剩余 2.1 公里");
        Notification out2 = LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "nm::1", nav2);
        check(out2.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) != null,
            "cached HyperOS payload keeps island active on throttled/deduped notify()");

        // When host posts its own native Super Island (e.g. Amap id=1236), secondary keepalive
        // notifications in the same process must NOT spawn a duplicate second island.
        LiveActivityHook.resetForTest();
        Notification hostNative = new Notification();
        hostNative.flags = Notification.FLAG_ONGOING_EVENT;
        hostNative.extras = new Bundle();
        hostNative.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{\"business\":\"amap_nav\"}}");
        LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "nm::1236", hostNative);

        Notification secondaryFg = new Notification();
        secondaryFg.flags = Notification.FLAG_ONGOING_EVENT;
        secondaryFg.category = Notification.CATEGORY_NAVIGATION;
        secondaryFg.extras = new Bundle();
        secondaryFg.extras.putString(Notification.EXTRA_TITLE, "高德地图持续为您导航");
        secondaryFg.extras.putString(Notification.EXTRA_TEXT, "正在为您步行导航>>");
        LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "fg:NotifyServiceImpl:99910002", secondaryFg);
        check(secondaryFg.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) == null,
            "secondary foreground notification yields while host native Super Island is active");

        // After host cancels native focus notification, enhancement resumes cleanly
        LiveActivityHook.clearHostNativeFocus("nm::1236");
        LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "fg:NotifyServiceImpl:99910002", secondaryFg);
        check(secondaryFg.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) != null,
            "enhancement resumes cleanly after host cancels native focus notification");
        LiveActivityHook.resetForTest();
    }

    private static Notification makeOngoingNav(String title, String text, String subText, String category) {
        Notification n = new Notification();
        n.flags = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE;
        n.category = category;
        n.extras = new Bundle();
        if (title != null) n.extras.putString(Notification.EXTRA_TITLE, title);
        if (text != null) n.extras.putString(Notification.EXTRA_TEXT, text);
        if (subText != null) n.extras.putString(Notification.EXTRA_SUB_TEXT, subText);
        return n;
    }

    private static void attachPlatformPrefs(final String pkg, final int platformMode) {
        attachPlatformPrefs(pkg, platformMode, LiveActivityConfig.STYLE_RELAY);
    }

    private static void attachPlatformPrefs(final String pkg, final int platformMode, final int islandStyle) {
        final Map<String, Object> prefs = new HashMap<>();
        prefs.put(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, Boolean.TRUE);
        prefs.put(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, platformMode);
        if (islandStyle != LiveActivityConfig.STYLE_RELAY) {
            prefs.put(LiveActivityConfig.KEY_ISLAND_STYLE, islandStyle);
        }
        LiveActivityConfig.attachHost(new XposedModule() {
            @Override
            public SharedPreferences getRemotePreferences(String group) {
                return mapPrefs(prefs);
            }
        }, pkg, false);
    }

    private static Bitmap extractIconBitmap(Icon icon, Context ctx) {
        if (icon == null || ctx == null) return null;
        try {
            Drawable d = icon.loadDrawable(ctx);
            if (d instanceof BitmapDrawable) {
                return ((BitmapDrawable) d).getBitmap();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void testModuleGuidance() {
        String pkg = "com.baidu.BaiduMap";
        NavigationTelemetryHub.clear(pkg);
        NavigationTelemetryHub.updateDriving(pkg, "右转", "right", "260米", "示例路");
        for (TrafficLightState light : new TrafficLightState[] {TrafficLightState.RED, TrafficLightState.GREEN}) {
            NavigationTelemetry t = NavigationTelemetryHub.updateTrafficLight(pkg, light, 15);
            NavigationNotificationParser.NavigationState n = ModuleLiveUpdate.INSTANCE.guidance(t);
            check(n.title.contains("260米") && n.title.contains("右转"), "route title " + n.title);
            String expected = light == TrafficLightState.RED ? "红灯15秒" : "绿灯15秒";
            check(expected.equals(n.chipText), "upstream signal priority: " + n.chipText);
            check("right".equals(n.modeIconKey), "keep the turn on the expanded card");
            check((light == TrafficLightState.RED ? "light_red" : "light_green").equals(
                    ModuleLiveUpdate.INSTANCE.signalIcon(n)), "only use the reported phase");
            check((light == TrafficLightState.RED ? "🔴15秒" : "🟢15秒").equals(
                    ModuleLiveUpdate.INSTANCE.compactText(n)), "compact signal and countdown");
            check(n.trafficLightSeconds == 15 && n.trafficLightState == light, "keep upstream signal");
        }
        NavigationTelemetry zero = NavigationTelemetryHub.updateTrafficLight(pkg, TrafficLightState.RED, 0);
        check("🔴0秒".equals(ModuleLiveUpdate.INSTANCE.compactText(ModuleLiveUpdate.INSTANCE.guidance(zero))),
                "zero is not a green phase");
        NavigationTelemetry cleared = NavigationTelemetryHub.updateTrafficLight(pkg, TrafficLightState.NONE, -1);
        check("260m".equals(ModuleLiveUpdate.INSTANCE.guidance(cleared).chipText), "resume distance after signal");
        NavigationNotificationParser.NavigationState card = ModuleLiveUpdate.INSTANCE.guidance(cleared);
        check(ModuleLiveUpdate.INSTANCE.signalIcon(card) == null, "clearing a red light never implies green");
        check("260m".equals(ModuleLiveUpdate.INSTANCE.compactText(card)), "no dot without a reported phase");
        check("260米后右转".equals(card.title) && "示例路".equals(card.detail), "action above road: " + card);
        check(card.progressPercent < 0, "do not invent progress from next maneuver");
        NavigationTelemetry lane = NavigationTelemetryHub.updateDriving(pkg, "进入", "drive", "384米",
                "广顺南大街", "", "", "", "直行车道");
        card = ModuleLiveUpdate.INSTANCE.guidance(lane);
        check(card.title.equals("384米后进入广顺南大街") && !card.detail.contains("直行车道") &&
                "直行车道".equals(card.subContent), "do not repeat lane: " + card);
        NavigationTelemetry trip = NavigationTelemetryHub.updateDriving(pkg, "左转", "left", "180米",
                "示例路", "6公里", "9分钟", "", "左转车道", 35);
        card = ModuleLiveUpdate.INSTANCE.guidance(trip);
        check(card.progressPercent == 35 && card.detail.contains("示例路") && card.detail.contains("6公里")
                && card.detail.contains("9分钟") && !card.detail.contains("左转车道"), "trip summary: " + card);
        NavigationTelemetryHub.clear(pkg);
        NavigationTelemetry t = NavigationTelemetryHub.updateDriving(pkg, "进入", "drive", "1.1公里", "鼓楼西大街",
                "", "", "", "nsdk_ic_lane_turn_left_90");
        NavigationNotificationParser.NavigationState s = ModuleLiveUpdate.INSTANCE.guidance(t);
        check("1.1km".equals(s.chipText) && !s.modeIconKey.startsWith("light_"), "distance wins over stale lights");
        NavigationTelemetryHub.updateTrafficLight(pkg, TrafficLightState.RED, 20);
        NavigationTelemetry missing = NavigationTelemetryHub.updateTrafficLight(pkg, TrafficLightState.NONE, -1);
        check(!ModuleLiveUpdate.INSTANCE.guidance(missing).modeIconKey.startsWith("light_"),
                "do not show a stale lamp when a signal disappears without a turn");
        check(!s.subContent.contains("nsdk_") && !s.detail.contains("nsdk_"), "resource names are not instructions");
        NavigationTelemetryHub.clear(pkg);
        NavigationTelemetry cruise = NavigationTelemetryHub.updateTrafficLight(pkg, TrafficLightState.RED, 17);
        check(ModuleLiveUpdate.INSTANCE.guidance(cruise).chipText.contains("17"), "cruise can show a light");
        NavigationTelemetryHub.clear(pkg);
        android.graphics.Bitmap mask = HyperIslandPayload.drawNavBadgeBitmap("right", "#1A73E8", true);
        check(mask.getPixel(12, 32) == 0 && mask.getPixel(24, 32) != 0, "status icon is a mask, not a solid circle");
        android.graphics.Bitmap badge = HyperIslandPayload.drawNavBadgeBitmap("left", "#1A73E8", false, 144);
        check(badge.getPixel(0, 0) == 0 && badge.getPixel(143, 143) == 0 &&
                badge.getPixel(15, 72) != 0 && badge.getPixel(129, 72) != 0, "center the large badge");
        NavigationTelemetry walk = NavigationTelemetryHub.updateWalkBike(pkg, NavMode.WALKING, "左转", "left",
                "120米", "示例路", "600米", "8分钟", "", 40);
        card = ModuleLiveUpdate.INSTANCE.guidance(walk);
        check(card.mode == NavMode.WALKING && card.progressPercent == 40 && card.chipText.equals("120m") &&
                card.detail.contains("600米"), "walking progress is separate from turn distance: " + card);
        ModuleLiveUpdate relay = ModuleLiveUpdate.INSTANCE;
        check("left".equals(card.modeIconKey) && "walk".equals(relay.trackerKey(card.mode, card.modeIconKey)),
                "walking tracker, turn badge");
        check("drive".equals(relay.trackerKey(NavMode.DRIVING, "light_red")), "car even at a signal");
        check("bike".equals(relay.trackerKey(NavMode.CYCLING, "right")), "bike tracker");
        check("walk".equals(relay.trackerKey(NavMode.MIXED, "walk")), "walk to station");
        check("bus".equals(relay.trackerKey(NavMode.BUS, "wait")), "bus tracker");
        check("metro".equals(relay.trackerKey(NavMode.METRO, "transfer")), "metro tracker");
        check(relay.trackerKey(NavMode.UNKNOWN, "uturn") == null, "no guessed mode");
        NavigationTelemetryHub.clear(pkg);
        NavigationTelemetry next = NavigationTelemetryHub.updateDriving(pkg, "直行", "straight",
                "120米", "示例路", "600米", "8分钟", "", "", 40, 100L, "200米后右转");
        card = relay.guidance(next);
        check("120米后直行 → 200米后右转".equals(card.title) && "straight".equals(card.modeIconKey),
                "upcoming turn does not replace current instruction: " + card);
        check(java.util.Arrays.equals(new int[]{52, 72}, relay.routePoints(next)), "two scaled turn points");
        check("120m民生路".equals(relay.compactText(card, "", "民生路", .85f)), "short road after distance");
        check("120m西藏中".equals(relay.compactText(card, "", "西藏中路", .85f)), "keep direction in road label");
        check("120mG318".equals(relay.compactText(card, "", "G318", .85f)), "road number remains whole");
        long[] time = {0L};
        ModuleLiveUpdate.RoadWindow burst = new ModuleLiveUpdate.RoadWindow(() -> time[0]);
        check("120m西藏中".equals(relay.compactText(card, "", "西藏中路", .85f, burst)), "first road window");
        time[0] = 250;
        check("120m西藏中".equals(relay.compactText(card, "", "西藏中路", .85f, burst)),
                "two callbacks from one step cannot flash past a name");
        time[0] = 500;
        check("120m藏中路".equals(relay.compactText(card, "", "西藏中路", .85f, burst)), "advance without timer");
        ModuleLiveUpdate.RoadWindow scroll = new ModuleLiveUpdate.RoadWindow(() -> time[0] += 1000);
        for (String word : new String[]{"新源街", "新东路", "三元东", "元东桥", "新源街"}) {
            check(("120m" + word).equals(relay.compactText(card, "", "新源街  新东路 三元东桥", .85f, scroll)),
                    "never join different destinations: " + word);
        }
        for (String word : new String[]{"机场高", "场高速", "三环路", "三元桥"}) {
            check(("120m" + word).equals(relay.compactText(card, "", "机场高速 三环路(三元桥)", .85f, scroll)),
                    "separate destination in parentheses: " + word);
        }
        for (String word : new String[]{"东直门", "直门外", "门外斜", "外斜街", "斜街辅", "街辅路", "东直门"}) {
            check(("120m" + word).equals(relay.compactText(card, "", "东直门外斜街辅路", .85f, scroll)),
                    "advance one character per outgoing frame: " + word);
        }
        check("120m西藏中".equals(relay.compactText(card, "", "西藏中路", .85f, scroll)), "new road starts at zero");
        check("120m藏中路".equals(relay.compactText(card, "", "西藏中路", .85f, scroll)), "road suffix visible");
        check("120m民生路".equals(relay.compactText(card, "", "民生路", .85f, scroll)) &&
                "120m民生路".equals(relay.compactText(card, "", "民生路", .85f, scroll)), "short road stays still");
        check("120m".equals(relay.compactText(card, "", "G1234", 1.2f, scroll)), "do not scroll a road number");
        relay.compactText(card, "", "西藏中路", .85f, scroll);
        scroll.clear();
        check("120m西藏中".equals(relay.compactText(card, "", "西藏中路", .85f, scroll)), "reset on end");
        check("120m".equals(relay.compactText(card, "", "无名道路", .85f)), "skip placeholder");
        check("120m".equals(relay.compactText(card, "", "内部路", .85f)), "skip internal road placeholder");
        check("120m".equals(relay.compactText(card, "", "民生路", 1.3f)), "prefer distance with large fonts");
        NavigationTelemetry red = NavigationTelemetryHub.updateTrafficLight(pkg, TrafficLightState.RED,
                25, "", "", 110L, "直行");
        card = relay.guidance(red);
        check("🔴25秒↑".equals(relay.compactText(card, red.signalDirection, "西藏中路", .85f, scroll)) &&
                "120m西藏中".equals(relay.compactText(relay.guidance(next), "", "西藏中路", .85f, scroll)),
                "signal interrupts the road and the next frame starts at zero");
        check("🔴25秒↑".equals(relay.compactText(card, red.signalDirection, "民生路", .85f)), "lamp takes precedence");
        check("🔴25秒↑".equals(relay.compactText(card, red.signalDirection)) &&
                card.title.endsWith("200米后右转") && card.subContent.contains("直行信号"),
                "lamp group and later turn stay separate: " + card);
        NavigationTelemetry missingTurn = NavigationTelemetryHub.updateDriving(pkg, "左转", "left", "60米",
                "路口", "", "", "", "", -1, 120L);
        check(!relay.guidance(missingTurn).title.contains("→"), "drop the previous second step");
        check(relay.turnsIn("直行车道，右转车道") == null, "lane signs are not a sequence");
        check("30米后左转".equals(relay.turnsIn("直行，然后30米后左转").getSecond()), "explicit second action");
        org.navkit.bgeo.BaiduLiveTelemetry baidu = org.navkit.bgeo.BaiduLiveTelemetry.INSTANCE;
        Bundle first = new Bundle(), second = new Bundle();
        first.putInt("turnType", 7); first.putString("roadName", "山西南路");
        first.putInt("addDist", 1565); first.putInt("length", 26);
        second.putInt("turnType", 3); second.putString("roadName", "南苏州路");
        second.putInt("addDist", 1591); second.putInt("length", 476);
        java.util.List<Bundle> legs = java.util.Arrays.asList(first, second);
        check("26米后右转".equals(baidu.guideLeg(legs, "山西南路", "左转").getFollowing()), "Baidu adjacent turns");
        check(baidu.guideLeg(legs, "南苏州路", "右转") == null, "never skip a junction to match a road");
        check(baidu.guideLeg(legs, "山西南路", "右转") == null, "reject a mismatched panel icon");
        second.putInt("turnType", 1);
        check(baidu.guideLeg(legs, "山西南路", "左转").getFollowing().isEmpty(),
                "Baidu's planned straight can be a fork; wait for its panel");
        second.putInt("turnType", 3);
        second.putInt("addDist", 1600);
        check(baidu.guideLeg(legs, "山西南路", "左转").getFollowing().isEmpty(), "reject a gap in the leg list");
        org.navkit.tgeo.TmapLiveTelemetry tmap = org.navkit.tgeo.TmapLiveTelemetry.INSTANCE;
        check("110米后右转".equals(tmap.segmentTurn("右转", "右转", "右转", 110)), "two distinct rights");
        check(tmap.segmentTurn("右转", "左转", "右转", 26).isEmpty(), "Tencent index mismatch");
        check(tmap.segmentTurn("左转", "左转", "右转", 0).isEmpty(), "no zero-distance prediction");
        check(tmap.segmentTurn("左转", "左转", "右转", 560).isEmpty(), "distant junction");
        NavigationTelemetryHub.clear(pkg); // The previous test left an active red signal.
        NavigationTelemetry immediate = NavigationTelemetryHub.updateDriving(pkg, "向左前方行驶", "left",
                "现在", "小什字", "994米", "", "", "", 55, 125L, "220米后向右前方行驶");
        card = relay.guidance(immediate);
        check(java.util.Arrays.equals(new int[]{65}, relay.routePoints(immediate)), "keep second marker at junction");
        check("现在".equals(card.chipText) && card.title.equals("现在左前方 → 220米后右前方")
                && card.detail.contains("小什字"), "do not put the remaining trip length in an immediate turn chip: " + card);
        check(NavigationTelemetryHub.updateDriving(pkg, "左转", "left", "35米", "路口",
                "", "", "", "", -1, 130L, "", false).progressPercent == -1, "no stale progress");
        NavigationTelemetryHub.clear(pkg);
        check(relay.routePoints(NavigationTelemetryHub.updateDriving(pkg, "直行", "straight", "80米")).length == 0,
                "no made-up point when route scale is unknown");
        NavigationTelemetryHub.clear(pkg);
    }

    private static void testNativeRouteData() {
        ModuleLiveUpdate sender = ModuleLiveUpdate.INSTANCE;
        check(!LiveActivityConfig.Companion.nativeSenderActive(), "module sender must be opt-in");
        String pkg = "com.autonavi.minimap";
        NavigationTelemetryHub.clear(pkg);
        AmapDriveRoute route = new AmapDriveRoute(1977, Arrays.asList(
                new Leg("南京西路", 20, "左转"), new Leg("黄河路", 333, "右转"),
                new Leg("北京西路", 1114, "左转"), new Leg("山西南路", 29, "右转"),
                new Leg("南苏州路", 440, "右转"), new Leg("江西中路", 41, "")));
        NavigationTelemetry t = NavigationTelemetryHub.updateDriving(pkg, "左转", "left", "845米", "山西南路");
        ModuleLiveUpdate.PlannedStep step = route.enrich(t);
        check(step != null && step.getData().progressPercent == 31 && t.progressPercent == -1,
                "enrich only the outgoing snapshot");
        check("845米后左转 → 29米后右转".equals(sender.guidance(step.getData()).title),
                "action at the end of the next leg");
        for (String distance : new String[]{"1.1公里", "978米", "202米"}) {
            step = route.enrich(NavigationTelemetryHub.updateDriving(pkg, "左转", "left", distance, "山西南路"));
            check(step != null && Arrays.equals(step.getPoints(), new int[]{74, 76}),
                    "fixed positions despite rounding: " + distance);
        }
        step = route.enrich(NavigationTelemetryHub.updateDriving(pkg, "右转", "right", "26米", "南苏州路"));
        check(step != null && "440米后右转".equals(step.getData().followingTurn), "move to the next junction");
        check(route.enrich(NavigationTelemetryHub.updateDriving(pkg, "右转", "right", "80米", "山西南路")) == null,
                "wrong turn for this exit");
        check(route.enrich(NavigationTelemetryHub.updateDriving(pkg, "左转", "left", "1.5公里", "山西南路")) == null,
                "too far from this exit");
        check(route.enrich(NavigationTelemetryHub.updateDriving(pkg, "左转", "left", "未知", "山西南路")) == null,
                "no distance");
        AmapDriveRoute ambiguous = new AmapDriveRoute(2100, Arrays.asList(
                new Leg("甲路", 950, "左转"), new Leg("山西南路", 100, "右转"),
                new Leg("乙路", 950, "左转"), new Leg("山西南路", 100, "")));
        check(ambiguous.enrich(t) == null, "never guess a repeated exit");
        check(!AmapDriveRoute.Companion.sameStep(t, "山西南路", "进入", "910米") &&
                !AmapDriveRoute.Companion.sameStep(t, "乙路", "进入", "800米"), "no stale arrow");
        NavigationTelemetry ramp = NavigationTelemetryHub.updateDriving(pkg, "靠左行驶", "left", "250米", "东直门北桥");
        check(AmapDriveRoute.Companion.sameStep(ramp, "机场高速 三环路(三元桥)", "去往", "118米"),
                "a sign change on the same ramp should not lose the arrow");
        ClassLoader loader = LiveActivityTest.class.getClassLoader();
        check(AmapDriveRoute.Companion.read(loader, "{}") == null &&
                AmapDriveRoute.Companion.read(loader, "{\"routeSet\":[1],\"focusIndex\":0}") == null,
                "invalid payload or unavailable route API");
        NavigationTelemetryHub.clear(pkg);
        org.navkit.bgeo.BaiduLiveTelemetry baidu = org.navkit.bgeo.BaiduLiveTelemetry.INSTANCE;
        check(baidu.carProgress(.5f) == 50 && baidu.carProgress(1f) == 100 && baidu.carProgress(0f) == 0,
                "use engine trip fraction");
        check(baidu.carProgress(null) == -1 && baidu.carProgress(Float.NaN) == -1 &&
                baidu.carProgress(1.1f) == -1 && baidu.carProgress(-1) == -1, "reject invalid progress");
        check(baidu.panelDistance("1.9", "公里", 1900) && baidu.panelDistance("现在", "", 15) &&
                baidu.panelDistance("262", "米", 262), "same widget distance");
        check(!baidu.panelDistance("1.9", "公里", 1800) && !baidu.panelDistance("现在", "", 36) &&
                !baidu.panelDistance("262", "公里", 262), "do not borrow a stale arrow");
        TurnGlyph glyph = TurnGlyph.INSTANCE;
        byte[] mask = new byte[4096];
        check(glyph.decode(null) == null && glyph.decode(new byte[64]) == null && glyph.decode(mask) == null,
                "invalid mask falls back to a drawn icon");
        Arrays.fill(mask, 0, 1000, (byte) 255);
        Bitmap decoded = glyph.decode(mask);
        check(decoded != null && decoded.getWidth() == 64 && decoded.getPixel(0, 0) == -1 &&
                decoded.getPixel(63, 63) == 0, "fixed white alpha mask");
        Arrays.fill(mask, (byte) 255);
        check(glyph.decode(mask) == null, "reject opaque square");
    }

    private static void testRichModesAndTrafficLights() throws Exception {
        // 1. Driving with turn maneuver, next road, ETA, traffic light countdown, and lane guidance
        String[][] lightCases = new String[][] {
            { "红灯 18秒", "RED", "18", "红灯18秒", NavigationNotificationParser.COLOR_RED },
            { "绿灯 12秒", "GREEN", "12", "绿灯12秒", NavigationNotificationParser.COLOR_GREEN },
            { "黄灯 3秒", "YELLOW", "3", "黄灯3秒", NavigationNotificationParser.COLOR_AMBER }
        };
        for (String[] lc : lightCases) {
            Notification drv = makeOngoingNav(
                "前方 250 米左转进入长安街",
                "剩余 3.6 公里 · 约 11 分钟 · 预计 18:20 到达",
                lc[0] + " · 左转/直行车道",
                Notification.CATEGORY_NAVIGATION
            );
            NavigationNotificationParser.NavigationState s = NavigationNotificationParser.parse(drv);
            check(s != null, "rich driving parsed for light=" + lc[1]);
            check(s.mode == NavMode.DRIVING, "driving mode detected");
            check("left".equals(s.modeIconKey), "driving left icon preserved alongside light: " + s.modeIconKey);
            check(s.trafficLightState == TrafficLightState.valueOf(lc[1]), "light state=" + lc[1]);
            check(s.trafficLightSeconds == Integer.parseInt(lc[2]), "light seconds=" + lc[2]);
            check("左转/直行车道".equals(s.laneGuidance), "lane guidance extracted: " + s.laneGuidance);
            check(s.subContent.contains(lc[1].equals("RED") ? "红灯 18秒" : (lc[1].equals("GREEN") ? "绿灯 12秒" : "黄灯 3秒"))
                && s.subContent.contains("左转/直行车道"),
                "subContent contains light & lane: " + s.subContent);
            check(lc[3].equals(s.chipText), "chip prioritizes traffic light countdown: " + s.chipText);
            check(lc[4].equals(s.accentColorHex), "accentColor matches light state: " + s.accentColorHex);
        }

        // Driving turn icons without active light countdown
        String[][] turnCases = new String[][] {
            { "前方 300 米右转进入建国路", "right", "300米右转" },
            { "前方 150 米掉头进入复兴门内大街", "uturn", "150米掉头" },
            { "前方 400 米进入环岛出口", "roundabout", "400米环岛" },
            { "前方 800 米直行沿中关村大街行驶", "straight", "800米直行" }
        };
        for (String[] tc : turnCases) {
            NavigationNotificationParser.NavigationState s = NavigationNotificationParser.parse(
                makeOngoingNav(tc[0], "剩余 2.0 公里 · 6 分钟", "预计 18:10 到达", Notification.CATEGORY_NAVIGATION)
            );
            check(s != null && s.mode == NavMode.DRIVING, "driving turn parsed: " + tc[1]);
            check(tc[1].equals(s.modeIconKey), "turn icon=" + tc[1] + ", got " + s.modeIconKey);
            check(tc[2].equals(s.chipText), "turn chip=" + tc[2] + ", got " + s.chipText);
            check(NavigationNotificationParser.COLOR_BLUE.equals(s.accentColorHex), "default driving blue accent");
        }

        // 2. Walking & Cycling rich telemetry
        NavigationNotificationParser.NavigationState walk = NavigationNotificationParser.parse(
            makeOngoingNav("步行 120 米左转进入南长街", "剩余 680 米 · 约 9 分钟", null, Notification.CATEGORY_NAVIGATION)
        );
        check(walk != null && walk.mode == NavMode.WALKING, "walking mode detected");
        check("left".equals(walk.modeIconKey), "walking turn keeps left icon: " + walk.modeIconKey);
        check("120米左转".equals(walk.chipText), "walking chip concise: " + walk.chipText);
        check(NavigationNotificationParser.COLOR_TEAL.equals(walk.accentColorHex), "walking teal accent");

        NavigationNotificationParser.NavigationState walkGeneric = NavigationNotificationParser.parse(
            makeOngoingNav("高德地图持续为您导航", "正在为您步行导航>>", null, Notification.CATEGORY_NAVIGATION)
        );
        check(walkGeneric != null && walkGeneric.mode == NavMode.WALKING && "walk".equals(walkGeneric.modeIconKey),
            "generic walking uses walk icon");

        NavigationNotificationParser.NavigationState bike = NavigationNotificationParser.parse(
            makeOngoingNav("骑行 300 米右转进入西直门外大街", "剩余 2.4 公里 · 约 10 分钟", null, Notification.CATEGORY_NAVIGATION)
        );
        check(bike != null && bike.mode == NavMode.CYCLING, "cycling mode detected");
        check("right".equals(bike.modeIconKey), "cycling turn keeps right icon");
        check("300米右转".equals(bike.chipText), "cycling chip concise: " + bike.chipText);
        check(NavigationNotificationParser.COLOR_TEAL.equals(bike.accentColorHex), "cycling teal accent");

        NavigationNotificationParser.NavigationState bikeGeneric = NavigationNotificationParser.parse(
            makeOngoingNav("百度地图", "正在为您骑行导航 · 剩余 1.5 公里", null, Notification.CATEGORY_NAVIGATION)
        );
        check(bikeGeneric != null && bikeGeneric.mode == NavMode.CYCLING && "bike".equals(bikeGeneric.modeIconKey),
            "generic cycling uses bike icon");

        // 3. Cruise (traffic light) & Taxi
        NavigationNotificationParser.NavigationState cruise = NavigationNotificationParser.parse(
            makeOngoingNav("路况巡航", "前方路口红绿灯倒计时 绿灯 14秒", null, Notification.CATEGORY_NAVIGATION)
        );
        check(cruise != null && cruise.mode == NavMode.CRUISE, "cruise mode detected");
        check(cruise.trafficLightState == TrafficLightState.GREEN && cruise.trafficLightSeconds == 14,
            "cruise light countdown extracted");
        check("绿灯14秒".equals(cruise.chipText), "cruise light chip: " + cruise.chipText);

        NavigationNotificationParser.NavigationState taxi = NavigationNotificationParser.parse(
            makeOngoingNav("百度打车", "快车司机接驾中，距您 400米 · 2分钟", null, Notification.CATEGORY_TRANSPORT)
        );
        check(taxi != null && taxi.mode == NavMode.TAXI && "taxi".equals(taxi.modeIconKey),
            "taxi mode and icon detected");

        NavigationNotificationParser.NavigationState amapExpressTaxi = NavigationNotificationParser.parse(
            makeOngoingNav("高德快车", "司机已接单，距您 300米 · 1分钟", null, Notification.CATEGORY_TRANSPORT)
        );
        check(amapExpressTaxi != null && amapExpressTaxi.mode == NavMode.TAXI && "taxi".equals(amapExpressTaxi.modeIconKey),
            "高德快车 parses as TAXI: " + (amapExpressTaxi != null ? amapExpressTaxi.mode : null));

        NavigationNotificationParser.NavigationState busExpress = NavigationNotificationParser.parse(
            makeOngoingNav("公交300路快车 · 下一站 公主坟", "剩余 2 站 · 约 6 分钟", null, Notification.CATEGORY_TRANSPORT)
        );
        check(busExpress != null && busExpress.mode == NavMode.BUS && "bus".equals(busExpress.modeIconKey),
            "公交300路快车 parses as BUS: " + (busExpress != null ? busExpress.mode : null));

        // 4. HyperOS param_v2 + distinct vector icons in miui.focus.pics
        Context sysCtx = obtainSystemContext();
        String[] iconKeys = new String[] {
            "left", "right", "walk", "bike", "bus", "metro", "transfer", "wait",
            "light_red", "light_green", "light_yellow", "arrive"
        };
        List<Bitmap> renderedBitmaps = new ArrayList<>();
        for (String key : iconKeys) {
            NavMode m = NavMode.DRIVING;
            TransitStage stg = TransitStage.NONE;
            TrafficLightState tl = TrafficLightState.NONE;
            int tlSec = -1;
            if ("walk".equals(key)) m = NavMode.WALKING;
            else if ("bike".equals(key)) m = NavMode.CYCLING;
            else if ("bus".equals(key)) { m = NavMode.BUS; stg = TransitStage.RIDING_TRANSIT; }
            else if ("metro".equals(key)) { m = NavMode.METRO; stg = TransitStage.RIDING_TRANSIT; }
            else if ("transfer".equals(key)) { m = NavMode.MIXED; stg = TransitStage.TRANSFER; }
            else if ("wait".equals(key)) { m = NavMode.BUS; stg = TransitStage.WAITING_ARRIVAL; }
            else if ("light_red".equals(key)) { tl = TrafficLightState.RED; tlSec = 15; }
            else if ("light_green".equals(key)) { tl = TrafficLightState.GREEN; tlSec = 15; }
            else if ("light_yellow".equals(key)) { tl = TrafficLightState.YELLOW; tlSec = 3; }
            else if ("arrive".equals(key)) { stg = TransitStage.ARRIVED; }
            NavigationNotificationParser.NavigationState st = new NavigationNotificationParser.NavigationState(
                "测试标题 " + key, "测试详情", "200米", 50, false, key,
                "测试子内容", m, stg,
                tl, tlSec, "", -1, false, NavigationNotificationParser.COLOR_BLUE
            );
            Notification n = makeOngoingNav("测试", "测试", null, Notification.CATEGORY_NAVIGATION);
            HyperIslandPayload.ApplyResult res = HyperIslandPayload.apply(
                n, st, 3, sysCtx, false, null, false, LiveActivityConfig.STYLE_PROGRESS);
            check(res.applied, "HyperIslandPayload STYLE_PROGRESS applied for icon=" + key);
            JSONObject pv2 = new JSONObject(res.paramJson).getJSONObject("param_v2");
            check(!pv2.has("highlightInfo") && pv2.has("baseInfo") &&
                !pv2.getJSONObject("baseInfo").getString("title").isEmpty(),
                "discrete spec-valid baseInfo populated for " + key);
            Bundle pics = n.extras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
            Icon icon = pics != null ? (Icon) pics.getParcelable(HyperIslandPayload.PIC_KEY_NAV) : null;
            check(icon != null && icon.getType() == Icon.TYPE_BITMAP,
                "vector badge Bitmap Icon generated for " + key);
            Bitmap bmp = extractIconBitmap(icon, sysCtx);
            if (bmp != null) renderedBitmaps.add(bmp);

            // Also verify default STYLE_RELAY payload & icon for each key
            Notification nRelay = makeOngoingNav("测试", "测试", null, Notification.CATEGORY_NAVIGATION);
            HyperIslandPayload.ApplyResult resRelay = HyperIslandPayload.apply(nRelay, st, 3, sysCtx);
            check(resRelay.applied, "HyperIslandPayload default STYLE_RELAY applied for icon=" + key);
            JSONObject pv2Relay = new JSONObject(resRelay.paramJson).getJSONObject("param_v2");
            Bundle picsRelay = nRelay.extras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
            if (tl != TrafficLightState.NONE) {
                check(pv2Relay.has("baseInfo") && pv2Relay.getJSONObject("picInfo").getInt("type") == 5,
                    "traffic light keeps Template 14-2 countdown in STYLE_RELAY for " + key);
            } else {
                check(pv2Relay.has("iconTextInfo") && !pv2Relay.has("baseInfo") &&
                    picsRelay != null && picsRelay.getParcelable(HyperIslandPayload.PIC_KEY_RELAY_MARK) instanceof Icon,
                    "default STYLE_RELAY emits iconTextInfo + PIC_KEY_RELAY_MARK for " + key);
            }
        }
        if (renderedBitmaps.size() >= 2) {
            // Confirm left != right and bus != metro visually in rendered bitmaps
            check(!renderedBitmaps.get(0).sameAs(renderedBitmaps.get(1)),
                "left and right badge bitmaps are visually distinct");
            check(!renderedBitmaps.get(4).sameAs(renderedBitmaps.get(5)),
                "bus and metro badge bitmaps are visually distinct");
            check(!renderedBitmaps.get(8).sameAs(renderedBitmaps.get(9)),
                "light_red and light_green badge bitmaps are visually distinct");
        }
    }

    private static void testTransitAndMixedStages() throws Exception {
        // Test all 5 bus/metro/mixed stages + ARRIVED via parser and platform builders
        Notification walkToStation = makeOngoingNav(
            "步行至天安门西站上车",
            "乘坐地铁1号线 · 距乘车站 180 米 · 剩余 25 分钟",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s1 = NavigationNotificationParser.parse(walkToStation);
        check(s1 != null && s1.mode == NavMode.MIXED, "mixed mode detected on walk-to-station");
        check(s1.stage == TransitStage.WALK_TO_STATION, "stage=WALK_TO_STATION, got " + s1.stage);
        check("walk".equals(s1.modeIconKey), "WALK_TO_STATION icon=walk");
        check(s1.chipText.length() > 0 && s1.chipText.length() <= 10, "stage1 chip <= 10: " + s1.chipText);

        Notification waitingArrival = makeOngoingNav(
            "公交300路 · 即将到站",
            "六里桥东站上车 · 预计 3 分钟到站",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s2 = NavigationNotificationParser.parse(waitingArrival);
        check(s2 != null && s2.mode == NavMode.BUS, "bus mode detected on waiting");
        check(s2.stage == TransitStage.WAITING_ARRIVAL, "stage=WAITING_ARRIVAL, got " + s2.stage);
        check("wait".equals(s2.modeIconKey), "WAITING_ARRIVAL icon=wait");
        check(s2.chipText.contains("到站") || s2.chipText.contains("候车"), "waiting chip: " + s2.chipText);

        // Riding transit (normal vs alighting reminder)
        Notification ridingMetro = makeOngoingNav(
            "地铁1号线 · 下一站 西单",
            "剩余 4 站 · 国贸站下车 · 约 12 分钟",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s3a = NavigationNotificationParser.parse(ridingMetro);
        check(s3a != null && s3a.mode == NavMode.METRO, "metro mode detected");
        check(s3a.stage == TransitStage.RIDING_TRANSIT, "stage=RIDING_TRANSIT");
        check("metro".equals(s3a.modeIconKey), "RIDING_TRANSIT metro icon");
        check(s3a.remainingStops == 4 && !s3a.alightingReminder, "4 stops left -> no alighting alert yet");
        check("剩4站".equals(s3a.chipText), "riding chip=剩4站, got " + s3a.chipText);
        check(NavigationNotificationParser.COLOR_GREEN.equals(s3a.accentColorHex), "riding green accent");

        Notification alightingBus = makeOngoingNav(
            "公交300路 · 下一站 公主坟南",
            "剩余 1 站 · 即将到达公主坟南站，准备下车",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s3b = NavigationNotificationParser.parse(alightingBus);
        check(s3b != null && s3b.mode == NavMode.BUS, "bus mode detected on alighting");
        check(s3b.stage == TransitStage.RIDING_TRANSIT && s3b.alightingReminder, "alightingReminder=true at 1 stop");
        check("剩1站下车".equals(s3b.chipText) || "即将下车".equals(s3b.chipText), "alighting chip: " + s3b.chipText);
        check(s3b.subContent.contains("下车提醒"), "subContent carries 下车提醒: " + s3b.subContent);
        check(NavigationNotificationParser.COLOR_RED.equals(s3b.accentColorHex), "alighting red highlight");

        Notification transfer = makeOngoingNav(
            "换乘地铁2号线",
            "建国门站换乘2号线(开往积水潭) · 全程剩余 14 分钟",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s4 = NavigationNotificationParser.parse(transfer);
        check(s4 != null && s4.mode == NavMode.MIXED, "mixed mode on transfer");
        check(s4.stage == TransitStage.TRANSFER, "stage=TRANSFER, got " + s4.stage);
        check("transfer".equals(s4.modeIconKey), "TRANSFER icon=transfer");
        check(s4.chipText.contains("换乘"), "transfer chip: " + s4.chipText);
        check(NavigationNotificationParser.COLOR_AMBER.equals(s4.accentColorHex), "transfer amber accent");

        Notification walkToDest = makeOngoingNav(
            "出站步行 220 米至终点",
            "剩余 220 米 · 约 3 分钟",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s5 = NavigationNotificationParser.parse(walkToDest);
        check(s5 != null && s5.mode == NavMode.MIXED, "mixed mode on walk-to-dest");
        check(s5.stage == TransitStage.WALK_TO_DESTINATION, "stage=WALK_TO_DESTINATION");
        check("walk".equals(s5.modeIconKey), "WALK_TO_DESTINATION icon=walk");
        check(s5.chipText.startsWith("步行") || "出站步行".equals(s5.chipText), "walk-to-dest chip: " + s5.chipText);

        Notification arrived = makeOngoingNav(
            "公交到达目的地",
            "已下车，全程结束",
            null,
            Notification.CATEGORY_TRANSPORT
        );
        NavigationNotificationParser.NavigationState s6 = NavigationNotificationParser.parse(arrived);
        check(s6 != null && s6.stage == TransitStage.ARRIVED && "arrive".equals(s6.modeIconKey)
            && "已到达".equals(s6.chipText), "ARRIVED stage parsed cleanly");

        // Verify ColorOS & Android 16+ LiveUpdateCompat payloads for transit stages
        Context sysCtx = obtainSystemContext();
        NavigationNotificationParser.NavigationState[] stages = { s1, s2, s3a, s3b, s4, s5 };
        for (NavigationNotificationParser.NavigationState st : stages) {
            Notification n = makeOngoingNav(st.title, st.detail, null, Notification.CATEGORY_TRANSPORT);
            LiveUpdateCompat.CompatResult res = LiveUpdateCompat.enhance(n, st, sysCtx);
            check(res.applied && res.notification != null, "LiveUpdateCompat applied for stage " + st.stage);
            Notification out = res.notification;
            String shortCrit = out.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT);
            check(shortCrit != null && !shortCrit.isEmpty() && shortCrit.length() <= 10,
                "shortCriticalText valid (" + shortCrit + ") for " + st.stage);
            check(out.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                "requestPromotedOngoing=true for " + st.stage);
            if (!st.subContent.isEmpty()) {
                check(st.subContent.equals(out.extras.getString(Notification.EXTRA_SUB_TEXT)),
                    "EXTRA_SUB_TEXT propagated for " + st.stage);
            }
            check(!res.progressStyleAttached, "default STYLE_RELAY does not attach ProgressStyle for " + st.stage);
            if (sysCtx != null) {
                check(out.color == NavigationArtwork.COLOR_RELAY_ACCENT,
                    "default STYLE_RELAY sets lavender accent for " + st.stage);
                Notification nProg = makeOngoingNav(st.title, st.detail, null, Notification.CATEGORY_TRANSPORT);
                LiveUpdateCompat.CompatResult resProg = LiveUpdateCompat.enhance(
                    nProg, st, sysCtx, false, null, LiveActivityConfig.STYLE_PROGRESS);
                check(resProg.applied && resProg.notification != null,
                    "STYLE_PROGRESS LiveUpdateCompat applied for stage " + st.stage);
                if (Build.VERSION.SDK_INT >= 36) {
                    check(resProg.progressStyleAttached, "STYLE_PROGRESS attaches ProgressStyle on API 36+ for " + st.stage);
                }
            }
        }
    }

    private static void testTelemetryHubAndFusion() {
        NavigationTelemetryHub.resetForTest();
        final long t0 = 100_000L;
        final String bPkg = "com.baidu.BaiduMap";
        final String aPkg = "com.autonavi.minimap";
        final String tPkg = "com.tencent.map";

        // 1. Transit stage state-machine guard prevents noisy backward flicker
        NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.MIXED, TransitStage.WALK_TO_STATION,
            "地铁1号线", "", "", "天安门西站", -1, "", false, "", "180米", "4.2公里", "20分钟", "", 10, false, t0);
        NavigationTelemetry tWait = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.METRO, TransitStage.WAITING_ARRIVAL,
            "地铁1号线", "", "", "天安门西站", -1, "2站·3分钟", false, "", "", "4.0公里", "18分钟", "", 20, false, t0 + 1000L);
        check(tWait.stage == TransitStage.WAITING_ARRIVAL, "WALK_TO_STATION -> WAITING_ARRIVAL allowed");

        // Noisy backward frame to WALK_TO_STATION within guard window must be blocked
        NavigationTelemetry tFlicker = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.MIXED, TransitStage.WALK_TO_STATION,
            "地铁1号线", "", "", "天安门西站", -1, "", false, "", "50米", "", "", "", 20, false, t0 + 2000L);
        check(tFlicker.stage == TransitStage.WAITING_ARRIVAL,
            "backward flicker WAITING_ARRIVAL -> WALK_TO_STATION blocked");

        NavigationTelemetry tRide = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.METRO, TransitStage.RIDING_TRANSIT,
            "地铁1号线", "天安门西", "西单", "国贸站", 1, "", true, "", "", "3.2公里", "12分钟", "", 55, false, t0 + 3000L);
        check(tRide.stage == TransitStage.RIDING_TRANSIT && tRide.alightingReminder,
            "WAITING_ARRIVAL -> RIDING_TRANSIT allowed and alightingReminder set at 1 stop");

        // Backward RIDING_TRANSIT -> WAITING_ARRIVAL blocked
        NavigationTelemetry tFlicker2 = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.METRO, TransitStage.WAITING_ARRIVAL,
            "地铁1号线", "", "", "西单站", -1, "", false, "", "", "", "", "", 55, false, t0 + 4000L);
        check(tFlicker2.stage == TransitStage.RIDING_TRANSIT,
            "backward flicker RIDING_TRANSIT -> WAITING_ARRIVAL blocked");

        // RIDING_TRANSIT <-> TRANSFER -> WALK_TO_DESTINATION -> ARRIVED allowed
        NavigationTelemetry tTrans = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.MIXED, TransitStage.TRANSFER,
            "地铁2号线", "", "", "建国门站", -1, "", false, "换乘2号线(开往积水潭)", "", "2.1公里", "9分钟", "", 70, false, t0 + 5000L);
        check(tTrans.stage == TransitStage.TRANSFER, "RIDING_TRANSIT -> TRANSFER allowed");

        NavigationTelemetry tWalkEnd = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.MIXED, TransitStage.WALK_TO_DESTINATION,
            "", "", "", "终点", -1, "", false, "", "210米", "210米", "3分钟", "", 92, false, t0 + 6000L);
        check(tWalkEnd.stage == TransitStage.WALK_TO_DESTINATION, "TRANSFER -> WALK_TO_DESTINATION allowed");

        // Backward WALK_TO_DESTINATION -> RIDING_TRANSIT blocked, unless forceReset or recalculate or stale
        NavigationTelemetry tFlicker3 = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.METRO, TransitStage.RIDING_TRANSIT,
            "地铁2号线", "", "朝阳门", "", 3, "", false, "", "", "", "", "", 60, false, t0 + 7000L);
        check(tFlicker3.stage == TransitStage.WALK_TO_DESTINATION,
            "backward WALK_TO_DESTINATION -> RIDING_TRANSIT blocked");

        NavigationTelemetry tRecalc = NavigationTelemetryHub.publish(
            bPkg,
            new NavigationTelemetry(
                NavMode.MIXED, TransitStage.WALK_TO_STATION, "", "walk", "90米", "",
                "3.0公里", "15分钟", "", TrafficLightState.NONE, -1, "", "10路", "", "", "西单站",
                -1, "", false, "", 5, false, "recalculate", t0 + 8000L
            ),
            t0 + 8000L
        );
        check(tRecalc.stage == TransitStage.WALK_TO_STATION, "recalculate allows backward stage reset");

        // Stale timeout > STAGE_GUARD_STALE_MS allows backward transition
        NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.BUS, TransitStage.WALK_TO_DESTINATION,
            "10路", "", "", "", -1, "", false, "", "100米", "", "", "", 90, false, t0 + 9000L);
        NavigationTelemetry tStaleReset = NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.BUS, TransitStage.WALK_TO_STATION,
            "10路", "", "", "西单站", -1, "", false, "", "150米", "", "", "", 10, false,
            t0 + 9000L + NavigationTelemetryHub.STAGE_GUARD_STALE_MS + 100L);
        check(tStaleReset.stage == TransitStage.WALK_TO_STATION, "stale timeout allows backward reset");

        // 2. TTL freshness check
        check(NavigationTelemetryHub.latestFresh(bPkg, t0 + 9000L + NavigationTelemetryHub.STAGE_GUARD_STALE_MS + 100L) != null,
            "latestFresh returns entry within TTL");
        check(NavigationTelemetryHub.latestFresh(bPkg, t0 + 100_000L) == null,
            "latestFresh expires stale telemetry beyond DEFAULT_TTL_MS");

        // 3. Boilerplate fusion across Amap, Baidu, and Tencent
        NavigationTelemetryHub.resetForTest();
        long now = SystemClock.uptimeMillis();
        NavigationTelemetryHub.updateDriving(
            aPkg, "左转", "left", "320米", "东长安街", "4.5公里", "12分钟", "18:35到达", "左转车道", 40, now);
        NavigationTelemetryHub.updateTrafficLight(aPkg, TrafficLightState.RED, 16, "东长安街", "320米", now);
        Notification amapKeepalive = makeOngoingNav("高德地图持续为您导航", "正在为您驾车导航>>", null, Notification.CATEGORY_NAVIGATION);
        NavigationNotificationParser.NavigationState amapFused =
            NavigationNotificationParser.parse(amapKeepalive, true, NavigationTelemetryHub.latestFresh(aPkg, now));
        check(amapFused != null && amapFused.mode == NavMode.DRIVING, "Amap boilerplate fused to DRIVING");
        check(amapFused.title.contains("320米") && amapFused.title.contains("左转") && amapFused.title.contains("东长安街"),
            "Amap boilerplate title overridden with maneuver/road: " + amapFused.title);
        check("红灯16秒".equals(amapFused.chipText), "Amap fused chip=红灯16秒: " + amapFused.chipText);
        check(amapFused.subContent.contains("红灯 16秒") && amapFused.subContent.contains("左转车道"),
            "Amap fused subContent has light + lane: " + amapFused.subContent);

        NavigationTelemetryHub.updateTransit(
            bPkg, NavMode.METRO, TransitStage.RIDING_TRANSIT,
            "地铁10号线", "海淀黄庄", "知春里", "国贸站", 1, "", true, "", "", "2.8公里", "9分钟", "", 82, false, now);
        Notification baiduKeepalive = makeOngoingNav("百度地图伴您出行", "将在每次地铁到站时提醒您", null, Notification.CATEGORY_TRANSPORT);
        NavigationNotificationParser.NavigationState baiduFused =
            NavigationNotificationParser.parse(baiduKeepalive, true, NavigationTelemetryHub.latestFresh(bPkg, now));
        check(baiduFused != null && baiduFused.mode == NavMode.METRO && baiduFused.stage == TransitStage.RIDING_TRANSIT,
            "Baidu boilerplate fused to METRO RIDING_TRANSIT");
        check(baiduFused.alightingReminder && baiduFused.title.contains("国贸站"),
            "Baidu boilerplate shows alighting reminder for target stop: " + baiduFused.title);
        check("剩1站下车".equals(baiduFused.chipText), "Baidu fused chip=剩1站下车: " + baiduFused.chipText);

        NavigationTelemetryHub.updateWalkBike(
            tPkg, NavMode.WALKING, "右转", "right", "95米", "银科大厦通道", "420米", "6分钟", "", 65, now);
        Notification tmapKeepalive = makeOngoingNav("腾讯地图", "正在为您步行导航", null, Notification.CATEGORY_NAVIGATION);
        NavigationNotificationParser.NavigationState tmapFused =
            NavigationNotificationParser.parse(tmapKeepalive, true, NavigationTelemetryHub.latestFresh(tPkg, now));
        check(tmapFused != null && tmapFused.mode == NavMode.WALKING, "Tencent boilerplate fused to WALKING");
        check(tmapFused.title.contains("95米") && tmapFused.title.contains("右转"),
            "Tencent boilerplate walking fused title: " + tmapFused.title);
        check("95米右转".equals(tmapFused.chipText), "Tencent fused chip: " + tmapFused.chipText);

        // 4. Mode-mismatch guard rejects stale DRIVING telemetry when notification is WALKING or BUS
        NavigationTelemetry staleDrive = NavigationTelemetryHub.latestFresh(aPkg, now);
        Notification walkSwitch = makeOngoingNav("高德地图持续为您导航", "正在为您步行导航>>", null, Notification.CATEGORY_NAVIGATION);
        NavigationNotificationParser.NavigationState walkGuarded =
            NavigationNotificationParser.parse(walkSwitch, true, staleDrive);
        check(walkGuarded != null && walkGuarded.mode == NavMode.WALKING && walkGuarded.trafficLightState == TrafficLightState.NONE,
            "mode-mismatch guard rejected stale DRIVING telemetry for WALKING notification");
        check(!walkGuarded.title.contains("东长安街"), "stale driving road did not leak into walking title");

        Notification busSwitch = makeOngoingNav("高德地图", "实时公交下车提醒 · 还有3站", null, Notification.CATEGORY_TRANSPORT);
        NavigationNotificationParser.NavigationState busGuarded =
            NavigationNotificationParser.parse(busSwitch, true, staleDrive);
        check(busGuarded != null && busGuarded.mode == NavMode.BUS && busGuarded.trafficLightState == TrafficLightState.NONE,
            "mode-mismatch guard rejected stale DRIVING telemetry for BUS notification");

        NavigationTelemetryHub.resetForTest();
    }

    private static void testPlatformScopedAndBareFocusUpgrade() throws Exception {
        LiveActivityHook.resetForTest();

        // 1. Platform-scoped hasHostNativeLivePayload
        Notification hyperOnly = makeOngoingNav("导航", "前方左转", null, Notification.CATEGORY_NAVIGATION);
        hyperOnly.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{\"business\":\"amap\"}}");
        check(LiveActivityHook.hasHostNativeLivePayload(hyperOnly, LiveActivityPlatform.Strategy.HYPEROS),
            "HYPEROS detects miui.focus.param as host native payload");
        check(!LiveActivityHook.hasHostNativeLivePayload(hyperOnly, LiveActivityPlatform.Strategy.COLOROS),
            "COLOROS does NOT treat miui.focus.param alone as host native payload");
        check(!LiveActivityHook.hasHostNativeLivePayload(hyperOnly, LiveActivityPlatform.Strategy.ANDROID_NATIVE),
            "ANDROID_NATIVE does NOT treat miui.focus.param alone as host native payload");
        check(!LiveActivityHook.hasHostNativeLivePayload(hyperOnly, LiveActivityPlatform.Strategy.NONE),
            "NONE always returns false");

        Notification promotedOnly = makeOngoingNav("导航", "前方左转", null, Notification.CATEGORY_NAVIGATION);
        promotedOnly.extras.putBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true);
        check(!LiveActivityHook.hasHostNativeLivePayload(promotedOnly, LiveActivityPlatform.Strategy.HYPEROS),
            "HYPEROS does not treat requestPromotedOngoing as HyperOS focus payload");
        check(LiveActivityHook.hasHostNativeLivePayload(promotedOnly, LiveActivityPlatform.Strategy.COLOROS),
            "COLOROS detects requestPromotedOngoing");
        check(LiveActivityHook.hasHostNativeLivePayload(promotedOnly, LiveActivityPlatform.Strategy.ANDROID_NATIVE),
            "ANDROID_NATIVE detects requestPromotedOngoing");

        // On ColorOS, a notification carrying ONLY miui.focus.param still gets LiveUpdateCompat enhanced
        attachPlatformPrefs("com.autonavi.minimap", LiveActivityConfig.PLATFORM_COLOROS);
        Notification colorEnhanced = LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "nm::200", hyperOnly);
        check(colorEnhanced.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
            "ColorOS still attaches Fluid Cloud extras when only miui.focus.param is present");

        // 2. Bare-focus detection & overwriteBareFocus contract
        String bareMissingIsland = "{\"param_v2\":{\"business\":\"navigation\",\"highlightInfo\":{\"title\":\"高德地图\",\"content\":\"正在导航\"}}}";
        String bareBoilerplateIsland = "{\"param_v2\":{\"business\":\"navigation\",\"highlightInfo\":{\"title\":\"高德地图\",\"content\":\"高德地图持续为您导航\"},\"param_island\":{\"islandProperty\":1}}}";
        String richHostIsland = "{\"param_v2\":{\"business\":\"navigation\",\"highlightInfo\":{\"title\":\"前方 200 米左转\",\"content\":\"剩余 1.8 公里\"},\"param_island\":{\"islandProperty\":1}}}";
        check(HyperIslandPayload.hasBareHostFocusPayload(bareMissingIsland), "missing param_island is bare focus");
        check(HyperIslandPayload.hasBareHostFocusPayload(bareBoilerplateIsland), "boilerplate-only param_island is bare focus");
        check(!HyperIslandPayload.hasBareHostFocusPayload(richHostIsland), "rich host focus is NOT bare");

        NavigationNotificationParser.NavigationState richState = new NavigationNotificationParser.NavigationState(
            "前方 250 米右转进入长安街", "剩余 3.0 公里 · 8 分钟", "250米右转", 55, false, "right"
        );
        Notification bareNotif = makeOngoingNav("高德地图持续为您导航", "正在为您驾车导航>>", null, Notification.CATEGORY_NAVIGATION);
        bareNotif.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, bareBoilerplateIsland);
        check(!HyperIslandPayload.apply(bareNotif, richState, 3, null, false).applied,
            "overwriteBareFocus=false leaves bare focus untouched");
        HyperIslandPayload.ApplyResult upgraded = HyperIslandPayload.apply(bareNotif, richState, 3, null, true);
        check(upgraded.applied && "upgraded_bare_focus".equals(upgraded.reason),
            "overwriteBareFocus=true upgrades bare focus");
        check(upgraded.paramJson != null && (upgraded.paramJson.contains("250m右转") || upgraded.paramJson.contains("250米后右转")),
            "upgraded focus param contains rich chip: " + upgraded.paramJson);

        Notification richNotif = makeOngoingNav("前方 200 米左转", "剩余 1.8 公里", null, Notification.CATEGORY_NAVIGATION);
        richNotif.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, richHostIsland);
        check(!HyperIslandPayload.apply(richNotif, richState, 3, null, true).applied,
            "rich host focus is NEVER overwritten even when overwriteBareFocus=true");

        // 3. End-to-end LiveActivityHook bare-focus upgrade when NavigationTelemetryHub has fresh telemetry
        LiveActivityHook.resetForTest();
        attachPlatformPrefs("com.baidu.BaiduMap", LiveActivityConfig.PLATFORM_HYPEROS);
        long now = SystemClock.uptimeMillis();
        NavigationTelemetryHub.updateDriving(
            "com.baidu.BaiduMap", "左转", "left", "180米", "学院路", "2.5公里", "7分钟", "", "", 50, now);
        Notification hostBare = makeOngoingNav("百度地图", "正在导航", null, Notification.CATEGORY_NAVIGATION);
        hostBare.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, bareBoilerplateIsland);
        LiveActivityHook.enhanceNotification(null, "com.baidu.BaiduMap", "nm::777", hostBare);
        String upgradedParam = hostBare.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(upgradedParam != null && upgradedParam.contains("学院路") &&
            (upgradedParam.contains("180m左转") || upgradedParam.contains("180米后左转")),
            "LiveActivityHook upgraded bare host focus with fresh telemetry: " + upgradedParam);

        // 4. Bare host focus posted BEFORE telemetry arrives must NOT lock hostNativeFocusKey
        //    and MUST auto-upgrade via refresh loop as soon as telemetry lands.
        LiveActivityHook.resetForTest();
        attachPlatformPrefs("com.autonavi.minimap", LiveActivityConfig.PLATFORM_HYPEROS);
        final List<Notification> lateRefreshed = new ArrayList<>();
        LiveActivityHook.setRefreshDispatcherForTest((ctx, tag, id, notif) -> lateRefreshed.add(notif));
        Notification earlyBare = makeOngoingNav("高德地图", "正在导航", null, Notification.CATEGORY_NAVIGATION);
        earlyBare.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, bareBoilerplateIsland);
        LiveActivityHook.enhanceNotification(null, "com.autonavi.minimap", "nm::99910001", earlyBare, true);
        check(bareBoilerplateIsland.equals(earlyBare.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)),
            "early bare focus without telemetry stays untouched on initial pass");
        NavigationTelemetryHub.updateDriving(
            "com.autonavi.minimap", "右转", "right", "150米", "观景路二段", "2.1公里", "6分钟", "", "右转车道", 35);
        check(lateRefreshed.size() == 1,
            "incoming telemetry immediately upgrades earlier bare focus notification");
        String lateParam = lateRefreshed.get(0).extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(lateParam != null && lateParam.contains("观景路二段") &&
            (lateParam.contains("150m右转") || lateParam.contains("150米后右转")),
            "upgraded late bare focus carries rich driving telemetry: " + lateParam);

        // 5. Baidu legacy protocol=1 focus notification (flags=0, category=null, missing param_island)
        //    must upgrade directly to HyperOS 3 param_v2 + param_island while suppressing secondary fg.
        LiveActivityHook.resetForTest();
        attachPlatformPrefs("com.baidu.BaiduMap", LiveActivityConfig.PLATFORM_HYPEROS);
        Notification baiduLegacy = new Notification();
        baiduLegacy.flags = 0;
        baiduLegacy.extras = new Bundle();
        baiduLegacy.extras.putString(Notification.EXTRA_TITLE, "362米 进入");
        baiduLegacy.extras.putString(Notification.EXTRA_TEXT, "陆家嘴环路");
        baiduLegacy.extras.putString(
            HyperIslandPayload.EXTRA_FOCUS_PARAM,
            "{\"protocol\":1,\"scene\":\"templateRevertProgressScene\",\"title\":\"362米 进入\",\"content\":\"陆家嘴环路\"}"
        );
        LiveActivityHook.enhanceNotification(null, "com.baidu.BaiduMap", "nm::1798363215", baiduLegacy, false);
        String baiduUpgraded = baiduLegacy.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(baiduUpgraded != null && baiduUpgraded.contains("param_island") && baiduUpgraded.contains("陆家嘴环路"),
            "Baidu legacy protocol=1 focus upgraded to HyperOS 3 param_island: " + baiduUpgraded);
        check((baiduLegacy.flags & Notification.FLAG_ONGOING_EVENT) != 0,
            "upgraded legacy focus marked ongoing");

        // 6. Connector maneuver ("进入") must NOT duplicate into "进入进入"
        NavigationTelemetryHub.resetForTest();
        long now2 = SystemClock.uptimeMillis();
        NavigationTelemetryHub.updateDriving(
            "com.autonavi.minimap", "进入", "drive", "138米", "观景路二段", "", "", "", "", -1, now2);
        Notification connKeepalive = makeOngoingNav("高德地图", "正在导航", null, Notification.CATEGORY_NAVIGATION);
        NavigationNotificationParser.NavigationState connState =
            NavigationNotificationParser.parse(connKeepalive, true, NavigationTelemetryHub.latestFresh("com.autonavi.minimap", now2));
        check(connState != null && !connState.title.contains("进入进入") && connState.title.contains("进入观景路二段"),
            "connector maneuver does not duplicate 进入: " + (connState == null ? "null" : connState.title));

        // 7. Tencent native fkm driving island JSON (bigIslandArea + pic_nav_icon + aodTitle="导航中")
        //    must be recognized as RICH (NOT bare), and arriving MUST retroactively strip earlier
        //    enhanced KeepLiveService notification so HyperOS never renders two islands.
        String tmapFkmJson = "{\"param_v2\":{\"protocol\":1,\"business\":\"navigation\",\"aodTitle\":\"导航中\"," +
            "\"iconTextInfo\":{\"title\":\"150米\",\"content\":\"世纪大道\"}," +
            "\"baseInfo\":{\"type\":2,\"title\":\"世纪大道\",\"content\":\"150\"}," +
            "\"param_island\":{\"islandProperty\":1,\"bigIslandArea\":{" +
            "\"imageTextInfoLeft\":{\"type\":5,\"picInfo\":{\"type\":4,\"pic\":\"miui.focus.pic_nav_icon\"},\"textInfo\":{\"title\":\"\",\"content\":\"\"}}," +
            "\"textInfo\":{\"title\":\"150\",\"content\":\"米\"}}}}}";
        check(!HyperIslandPayload.hasBareHostFocusPayload(tmapFkmJson),
            "Tencent fkm native Super Island JSON is recognized as rich (not bare)");

        LiveActivityHook.resetForTest();
        attachPlatformPrefs("com.tencent.map", LiveActivityConfig.PLATFORM_HYPEROS);
        final List<Integer> strippedIds = new ArrayList<>();
        final List<Notification> strippedNotifs = new ArrayList<>();
        LiveActivityHook.setRefreshDispatcherForTest((ctx, tag, id, notif) -> {
            strippedIds.add(id);
            strippedNotifs.add(notif);
        });
        Notification tmapFg = makeOngoingNav("腾讯地图", "腾讯地图正在为您导航", null, Notification.CATEGORY_NAVIGATION);
        LiveActivityHook.enhanceNotification(null, "com.tencent.map", "nm::99910001", tmapFg, true);
        check(tmapFg.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) != null,
            "initial KeepLiveService notification gets Super Island before native island posts");
        Notification tmapNative = makeOngoingNav("腾讯地图导航", "导航中", null, Notification.CATEGORY_NAVIGATION);
        tmapNative.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, tmapFkmJson);
        LiveActivityHook.enhanceNotification(null, "com.tencent.map", "nm::499714", tmapNative, false);
        JSONObject fkm = new JSONObject(tmapNative.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM))
            .getJSONObject("param_v2");
        JSONObject fkmIsland = fkm.getJSONObject("param_island");
        JSONObject fkmBig = fkmIsland.getJSONObject("bigIslandArea");
        check(fkm.getInt("protocol") == 1 && fkm.getJSONObject("baseInfo").getInt("type") == 2 &&
                "世纪大道".equals(fkm.getJSONObject("baseInfo").getString("title")) &&
                "150米".equals(fkm.getJSONObject("iconTextInfo").getString("title")) &&
                "150".equals(fkmBig.getJSONObject("textInfo").getString("title")) &&
                "米".equals(fkmBig.getJSONObject("textInfo").getString("content")) &&
                "miui.focus.pic_nav_icon".equals(fkmBig.getJSONObject("imageTextInfoLeft")
                    .getJSONObject("picInfo").getString("pic")), "keep Tencent's native split units, route and image");
        check(!fkmBig.has("imageTextInfoRight") && !fkmIsland.has("smallIslandArea") &&
                fkmBig.getJSONObject("textInfo").getString("frontTitle").startsWith("腾讯") &&
                fkm.getJSONObject("baseInfo").getString("subContent").startsWith("腾讯地图 · ") &&
                LiveActivityHook.hasHostNativeLivePayload(tmapNative, LiveActivityPlatform.Strategy.HYPEROS),
            "Tencent native card identifies the source without inventing undocumented slots: " + fkm);
        check(strippedIds.size() == 1 && strippedIds.get(0) == 99910001,
            "secondary KeepLiveService id=99910001 retroactively stripped when native id=499714 arrives");
        check(strippedNotifs.get(0).extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) == null,
            "stripped secondary notification no longer carries miui.focus.param (zero double-island)");
        NavigationTelemetryHub.updateWalkBike("com.tencent.map", NavMode.WALKING, "右转", "right", "150米", "世纪大道");
        check(strippedIds.size() == 2 && strippedIds.get(1) == 499714, "a late mode refreshes the primary native card in place");
        JSONObject refreshedFkm = new JSONObject(strippedNotifs.get(1).extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM))
                .getJSONObject("param_v2");
        check(refreshedFkm.getJSONObject("baseInfo").getString("subContent").startsWith("腾讯地图 · 步行") &&
                "腾讯步行".equals(refreshedFkm.getJSONObject("param_island").getJSONObject("bigIslandArea")
                    .getJSONObject("textInfo").getString("frontTitle")),
            "Tencent's native island reflects late walking telemetry without creating a second card: " + refreshedFkm);

        // 8. Tencent mode-neutral channel="navi" + flags=24 (no FLAG_ONGOING_EVENT) fuses cleanly
        //    with both WALKING and MIXED bus/metro telemetry!
        NavigationTelemetryHub.resetForTest();
        long now3 = SystemClock.uptimeMillis();
        NavigationTelemetryHub.updateWalkBike(
            "com.tencent.map", NavMode.WALKING, "右转", "right", "85米", "银城中路", "620米", "8分钟", "预计18:20到达", 20, now3);
        Context sysCtx = obtainSystemContext();
        Notification tmapWalkNotif = (sysCtx != null)
            ? new Notification.Builder(sysCtx, "navi")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("腾讯地图")
                .setContentText("腾讯地图正在为您导航")
                .build()
            : makeOngoingNav("腾讯地图", "腾讯地图正在为您导航", null, null);
        tmapWalkNotif.flags = Notification.FLAG_ONLY_ALERT_ONCE | Notification.FLAG_AUTO_CANCEL; // flags=24!
        NavigationNotificationParser.NavigationState walkFused2 =
            NavigationNotificationParser.parse(tmapWalkNotif, false, NavigationTelemetryHub.latestFresh("com.tencent.map", now3));
        check(walkFused2 != null && walkFused2.mode == NavMode.WALKING,
            "Tencent channel=navi flags=24 fuses with WALKING telemetry: " + (walkFused2 == null ? "null" : walkFused2.mode));
        check("85米右转".equals(walkFused2.chipText) && walkFused2.title.contains("银城中路"),
            "Tencent walking fused chip & road: " + walkFused2.chipText + " / " + walkFused2.title);

        NavigationTelemetryHub.updateTransit(
            "com.tencent.map", NavMode.MIXED, TransitStage.WALK_TO_STATION,
            "14号线", "", "", "陆家嘴(10口)", -1, "", false, "", "322米", "4.2公里", "29分钟", "预计18:14到达", 0, true, now3);
        Notification tmapBusNotif = (sysCtx != null)
            ? new Notification.Builder(sysCtx, "navi")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("腾讯地图")
                .setContentText("腾讯地图持续为您提供公交导航服务")
                .build()
            : makeOngoingNav("腾讯地图", "腾讯地图持续为您提供公交导航服务", null, null);
        tmapBusNotif.flags = Notification.FLAG_ONLY_ALERT_ONCE | Notification.FLAG_AUTO_CANCEL; // flags=24!
        NavigationNotificationParser.NavigationState busFused2 =
            NavigationNotificationParser.parse(tmapBusNotif, false, NavigationTelemetryHub.latestFresh("com.tencent.map", now3));
        check(busFused2 != null && busFused2.mode == NavMode.MIXED && busFused2.stage == TransitStage.WALK_TO_STATION,
            "Tencent channel=navi flags=24 fuses with MIXED transit: " + (busFused2 == null ? "null" : busFused2.stage));
        check("步行322米".equals(busFused2.chipText) && busFused2.title.contains("陆家嘴"),
            "Tencent mixed transit fused chip & title: " + busFused2.chipText + " / " + busFused2.title);

        // 9. Host reusing the EXACT same Notification object across notify(id, n) and
        //    startForeground(id, n) must NOT mistake our own injected payload for a host-native island!
        LiveActivityHook.resetForTest();
        attachPlatformPrefs("com.tencent.map", LiveActivityConfig.PLATFORM_HYPEROS);
        final List<Notification> reusedRefreshes = new ArrayList<>();
        LiveActivityHook.setRefreshDispatcherForTest((ctx, tag, id, notif) -> reusedRefreshes.add(notif));
        Notification reusedNotif = makeOngoingNav("腾讯地图", "腾讯地图正在为您导航", null, Notification.CATEGORY_NAVIGATION);
        LiveActivityHook.enhanceNotification(null, "com.tencent.map", "nm::99910001", reusedNotif, false);
        check(reusedNotif.extras.getBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, false),
            "self-enhanced notification carries EXTRA_NK_SELF_ENHANCED");
        check(!LiveActivityHook.hasHostNativeLivePayload(reusedNotif, LiveActivityPlatform.Strategy.HYPEROS),
            "self-enhanced notification is never mistaken for host-native HyperOS payload");
        LiveActivityHook.enhanceNotification(null, "com.tencent.map", "fg:KeepLiveService:99910001", reusedNotif, true);
        check(reusedRefreshes.isEmpty(),
            "startForeground with same Notification instance does not trigger self-strip");
        NavigationTelemetryHub.updateDriving(
            "com.tencent.map", "右转", "right", "45米", "陆家嘴环路", "5.8公里", "19分钟", "", "", 5);
        check(reusedRefreshes.size() == 1,
            "telemetry refresh still fires cleanly after notify()+startForeground() reuse: " + reusedRefreshes.size());
        String reusedParam = reusedRefreshes.get(0).extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(reusedParam != null && reusedParam.contains("陆家嘴环路") &&
            (reusedParam.contains("45m右转") || reusedParam.contains("45米后右转")),
            "reused notification refreshed with live driving telemetry: " + reusedParam);

        testGeneratedIslandLayout();
        testNativeFocusDecoration();
        LiveActivityHook.resetForTest();
    }

    private static void testGeneratedIslandLayout() throws Exception {
        NavigationNotificationParser.NavigationState raw = new NavigationNotificationParser.NavigationState(
            "64米右转进入无名道路", "剩余814.0公里 · 10小时16分钟 · 预计18:22到达", "64米右转",
            0, false, "right", "右转车道", NavMode.DRIVING);
        NavigationNotificationParser.NavigationState card = NavigationPresentation.forMap(EmbeddedSettingsPolicy.AMAP, raw, 1f);
        // 1. Default STYLE_RELAY layout
        JSONObject relayGen = HyperIslandPayload.buildParamJson(card, 3).getJSONObject("param_v2");
        JSONObject relayIti = relayGen.getJSONObject("iconTextInfo");
        JSONObject relayIsland = relayGen.getJSONObject("param_island");
        check(relayGen.has("iconTextInfo") && !relayGen.has("baseInfo") && !relayGen.has("progressInfo") &&
                !relayGen.has("picInfo") && !relayIti.getJSONObject("animIconInfo").has("type") &&
                HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(relayIti.getJSONObject("animIconInfo").getString("src")) &&
                "64 米后右转".equals(relayIti.getString("title")) &&
                HyperIslandPayload.COLOR_RELAY_HIGHLIGHT.equals(relayIsland.getString("highlightColor")) &&
                "64m右转".equals(relayIsland.getJSONObject("bigIslandArea").getJSONObject("textInfo").getString("title")) &&
                !relayIsland.getJSONObject("smallIslandArea").has("textInfo"),
            "default STYLE_RELAY emits Template 14-1 without picInfo when no followingTurn: " + relayGen);

        // 2. Explicit STYLE_PROGRESS discrete templates (Template 4 / Template 1 / Template 19)
        JSONObject generated = HyperIslandPayload.buildParamJson(
            card, 3, null, false, LiveActivityConfig.STYLE_PROGRESS).getJSONObject("param_v2");
        JSONObject expanded = generated.getJSONObject("baseInfo");
        check(!generated.has("highlightInfo") && generated.has("progressInfo") &&
                !generated.getJSONObject("progressInfo").has("isAutoProgress") &&
                generated.getJSONObject("picInfo").getInt("type") == 1 && !expanded.has("picFunction"),
            "driving with progress emits discrete Template 4 without highlightInfo soup: " + generated);
        check("64米后右转".equals(expanded.getString("title")) &&
                "无名道路".equals(expanded.getString("content")) &&
                "高德地图 · 驾车".equals(expanded.getString("subTitle")),
            "expanded Amap Template 4 card identifies source, maneuver, and road: " + expanded);
        JSONObject island = generated.getJSONObject("param_island");
        JSONObject big = island.getJSONObject("bigIslandArea");
        JSONObject left = big.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo");
        check("高德驾车".equals(left.getString("title")) && !left.has("content") &&
                !big.has("imageTextInfoRight") &&
                "64m右转".equals(big.getJSONObject("textInfo").getString("title")),
            "the wide pill uses spec-valid Template 2 (source on left, concise turn on right): " + big);
        check(!island.getJSONObject("smallIslandArea").has("textInfo") &&
                island.getJSONObject("smallIslandArea").has("combinePicInfo") &&
                "高德·64m右转".equals(generated.getString("ticker")),
            "smallIslandArea omits invalid textInfo and ticker carries source");

        NavigationNotificationParser.NavigationState walking = NavigationPresentation.forMap(EmbeddedSettingsPolicy.BAIDU,
            new NavigationNotificationParser.NavigationState("前方 125 米后左转进入公园路", "剩余1.2公里 · 18分钟",
                "125米左转", -1, false, "left", "", NavMode.WALKING), 1.3f);
        JSONObject foot = HyperIslandPayload.buildParamJson(
            walking, 3, null, false, LiveActivityConfig.STYLE_PROGRESS).getJSONObject("param_v2");
        JSONObject footBig = foot.getJSONObject("param_island").getJSONObject("bigIslandArea");
        check(!foot.has("highlightInfo") && !foot.has("progressInfo") &&
                foot.getJSONObject("picInfo").getInt("type") == 3 &&
                "125米后左转".equals(foot.getJSONObject("baseInfo").getString("title")) &&
                "公园路".equals(foot.getJSONObject("baseInfo").getString("content")) &&
                "百度步行".equals(footBig.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").getString("title")) &&
                "125m左转".equals(footBig.getJSONObject("textInfo").getString("title")),
            "walking without progress emits discrete Template 1 with hero artwork: " + foot);

        NavigationNotificationParser.NavigationState transfer = NavigationPresentation.forMap(EmbeddedSettingsPolicy.TENCENT,
            new NavigationNotificationParser.NavigationState("换乘地铁2号线", "【步行】→地铁2号线", "换乘2号线",
                -1, false, "transfer", "站内换乘", NavMode.MIXED, TransitStage.TRANSFER), 1f);
        JSONObject mixed = HyperIslandPayload.buildParamJson(
            transfer, 3, null, false, LiveActivityConfig.STYLE_PROGRESS).getJSONObject("param_v2");
        check(!mixed.has("highlightInfo") && !mixed.has("progressInfo") &&
                mixed.has("multiProgressInfo") &&
                mixed.getJSONObject("baseInfo").getInt("type") == 2 &&
                mixed.getJSONObject("picInfo").getInt("type") == 3 &&
                mixed.getJSONObject("multiProgressInfo").getInt("points") >= 2,
            "transfer emits discrete Template 19 with multiProgressInfo and hero artwork: " + mixed);
    }

    private static void testNativeFocusDecoration() throws Exception {
        LiveActivityHook.resetForTest();
        final String tencent = EmbeddedSettingsPolicy.TENCENT;
        attachPlatformPrefs(tencent, LiveActivityConfig.PLATFORM_HYPEROS);
        final String captured = "{\"param_v2\":{\"protocol\":1,\"business\":\"navigation\"," +
            "\"iconTextInfo\":{\"title\":\"26米 进入\",\"content\":\"内部道路\",\"animIconInfo\":{\"type\":3,\"src\":\"miui.focus.pic_nav_icon\"}}," +
            "\"picInfo\":{\"type\":5,\"pic\":\"\",\"picDark\":\"\",\"title\":\"\"},\"bgInfo\":{\"type\":1,\"colorBg\":\"#212832\"}," +
            "\"baseInfo\":{\"type\":2,\"title\":\"内部道路\",\"content\":\"26\",\"showDivider\":false}," +
            "\"param_island\":{\"bigIslandArea\":{\"imageTextInfoLeft\":{\"type\":5," +
            "\"picInfo\":{\"type\":4,\"pic\":\"miui.focus.pic_nav_icon\"},\"textInfo\":{\"title\":\"\",\"content\":\"\",\"showHighlightColor\":false}}," +
            "\"textInfo\":{\"title\":\"26\",\"content\":\"米\"}}}}}";
        Notification car = makeOngoingNav("腾讯地图导航", "导航中", null, Notification.CATEGORY_NAVIGATION);
        car.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, captured);
        LiveActivityHook.enhanceNotification(null, tencent, "nm::499714", car);
        JSONObject carCard = new JSONObject(car.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)).getJSONObject("param_v2");
        check("腾讯地图 · 驾车 · 内部道路".equals(carCard.getJSONObject("iconTextInfo").getString("content")) &&
                "26米 进入".equals(carCard.getJSONObject("iconTextInfo").getString("title")) &&
                "miui.focus.pic_nav_icon".equals(carCard.getJSONObject("iconTextInfo").getJSONObject("animIconInfo").getString("src")) &&
                "#212832".equals(carCard.getJSONObject("bgInfo").getString("colorBg")) &&
                "26".equals(carCard.getJSONObject("baseInfo").getString("content")),
            "captured fkm entry identifies driving without inventing a turn direction: " + carCard);
        car.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, captured.replace("26米 进入", "26米 左转"));
        LiveActivityHook.enhanceNotification(null, tencent, "nm::499714", car);
        JSONObject left = new JSONObject(car.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)).getJSONObject("param_v2");
        check(HyperIslandPayload.PIC_KEY_TURN.equals(left.getJSONObject("iconTextInfo").getJSONObject("animIconInfo").getString("src")) &&
                left.getJSONObject("picInfo").getInt("type") == 5 && left.getJSONObject("picInfo").getString("pic").isEmpty(),
            "Tencent animIconInfo uses turn artwork independently from the special type 5 component: " + left);
        NavigationNotificationParser.NavigationState generatedState = NavigationNotificationParser.parse(
            makeOngoingNav("驾车导航 120米左转", "前往东长安街", null, Notification.CATEGORY_NAVIGATION));
        JSONObject generatedRelay = HyperIslandPayload.buildParamJson(generatedState, 3).getJSONObject("param_v2");
        check(HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(
                generatedRelay.getJSONObject("iconTextInfo").getJSONObject("animIconInfo").getString("src")) &&
                HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(
                    generatedRelay.getJSONObject("param_island").getJSONObject("smallIslandArea")
                        .getJSONObject("picInfo").getString("pic")),
            "default STYLE_RELAY places PIC_KEY_RELAY_MARK in iconTextInfo and smallIslandArea");
        JSONObject generated = HyperIslandPayload.buildParamJson(
            generatedState, 3, null, false, LiveActivityConfig.STYLE_PROGRESS).getJSONObject("param_v2");
        check(generated.getJSONObject("picInfo").getInt("type") == 3 &&
                HyperIslandPayload.PIC_KEY_HERO.equals(generated.getJSONObject("picInfo").getString("picDark")) &&
                generated.getJSONObject("param_island").getJSONObject("smallIslandArea").getJSONObject("picInfo").getInt("type") == 1,
            "generated turn artwork gets a large standalone card image and a separate small island icon");
        final String[] apps = { EmbeddedSettingsPolicy.AMAP, EmbeddedSettingsPolicy.BAIDU };
        final String[] sources = { "高德", "百度" };
        final String[] modes = { "步行", "骑行" };
        final String[] turns = { "miui.focus.pic_nav_icon", "miui.focus.pic_walkguid" };
        Context context = obtainSystemContext();
        for (int i = 0; i < apps.length; i++) {
            LiveActivityHook.resetForTest();
            attachPlatformPrefs(apps[i], LiveActivityConfig.PLATFORM_HYPEROS);
            String title = modes[i] + "导航 120米左转";
            String original = "{\"param_v2\":{\"business\":\"navigation\",\"protocol\":3,\"vendor\":{\"code\":51}," +
                "\"highlightInfo\":{\"title\":\"" + title + "\",\"content\":\"东长安街\",\"subContent\":\"预计 19:25 到达\"}," +
                "\"aodPic\":\"miui.focus.pic_traffic_light\",\"tickerPic\":\"miui.focus.pic_sp_enhance_icon\"," +
                "\"actions\":[{\"title\":\"结束导航\",\"pic\":\"" + turns[i] + "\",\"action\":\"host.exit\"}]," +
                "\"param_island\":{\"islandPriority\":7,\"bigIslandArea\":{" +
                "\"fixedWidthDigitInfo\":{\"title\":\"09\",\"content\":\"秒\"}," +
                "\"imageTextInfoLeft\":{\"type\":5,\"picInfo\":{\"type\":4,\"pic\":\"" + turns[i] + "\"}}," +
                "\"imageTextInfoRight\":{\"type\":2,\"textInfo\":{\"title\":\"左转\",\"content\":\"东长安街\"}}}," +
                "\"smallIslandArea\":{\"textInfo\":{\"title\":\"120米\"},\"picInfo\":{\"type\":1,\"pic\":\"" + turns[i] + "\"}}}}}";
            Notification n = makeOngoingNav(null, null, null, Notification.CATEGORY_NAVIGATION);
            Bundle pictures = new Bundle();
            Icon originalTurn = Icon.createWithBitmap(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888));
            pictures.putParcelable(turns[i], originalTurn);
            pictures.putParcelable("miui.focus.pic_traffic_light", originalTurn);
            pictures.putParcelable("miui.focus.pic_sp_enhance_icon", originalTurn);
            Bundle actions = new Bundle();
            actions.putString("exit", "host.exit");
            n.extras.putBundle(HyperIslandPayload.EXTRA_FOCUS_PICS, pictures);
            n.extras.putBundle(HyperIslandPayload.EXTRA_FOCUS_ACTIONS, actions);
            n.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, original);
            RemoteViews hostView = createRemoteViews(apps[i], android.R.layout.simple_list_item_1, context);
            n.contentView = hostView;
            PendingIntent open = null;
            try {
                open = PendingIntent.getActivity(context.createPackageContext("com.android.shell", 0), 790 + i,
                    new Intent(Intent.ACTION_MAIN), PendingIntent.FLAG_IMMUTABLE);
            } catch (Throwable ignored) {}
            n.contentIntent = open;
            LiveActivityHook.enhanceNotification(null, apps[i], "nm::771", n);
            String annotated = n.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
            JSONObject card = new JSONObject(annotated).getJSONObject("param_v2");
            JSONObject island = card.getJSONObject("param_island");
            JSONObject big = island.getJSONObject("bigIslandArea");
            JSONObject small = island.getJSONObject("smallIslandArea");
            JSONObject headline = card.getJSONObject("highlightInfo");
            check((sources[i] + "地图 · " + modes[i] + " · 预计 19:25 到达").equals(headline.getString("subContent")) &&
                    title.equals(headline.getString("title")) && "东长安街".equals(headline.getString("content")) &&
                    (sources[i] + modes[i] + " · 左转").equals(big.getJSONObject("imageTextInfoRight")
                        .getJSONObject("textInfo").getString("title")) &&
                    small.getJSONObject("textInfo").getString("title").startsWith(sources[i]),
                    "read mode from native JSON alone and annotate the host's visible text: " + annotated);
            check(card.getInt("protocol") == 3 && card.getJSONObject("vendor").getInt("code") == 51 &&
                    island.getInt("islandPriority") == 7 && big.getJSONObject("imageTextInfoLeft").getInt("type") == 5 &&
                    "09".equals(big.getJSONObject("fixedWidthDigitInfo").getString("title")) &&
                    "秒".equals(big.getJSONObject("fixedWidthDigitInfo").getString("content")) &&
                    card.getJSONArray("actions").toString().equals(new JSONObject(original).getJSONObject("param_v2")
                        .getJSONArray("actions").toString()) &&
                    n.extras.getBundle(HyperIslandPayload.EXTRA_FOCUS_ACTIONS) == actions &&
                    n.contentIntent == open && n.contentView == hostView, "preserve host buttons, click, countdown and views");
            Bundle pics = n.extras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
            check(HyperIslandPayload.PIC_KEY_TURN.equals(big.getJSONObject("imageTextInfoLeft").getJSONObject("picInfo")
                        .getString("pic")) && HyperIslandPayload.PIC_KEY_TURN.equals(small.getJSONObject("picInfo").getString("pic")) &&
                    pics.getParcelable(HyperIslandPayload.PIC_KEY_TURN) instanceof Icon && pics.getParcelable(turns[i]) == originalTurn &&
                    "miui.focus.pic_traffic_light".equals(card.getString("aodPic")) &&
                    "miui.focus.pic_sp_enhance_icon".equals(card.getString("tickerPic")) &&
                    pics.getParcelable("miui.focus.pic_traffic_light") == originalTurn &&
                    pics.getParcelable("miui.focus.pic_sp_enhance_icon") == originalTurn,
                    "redirect only known turn pictures while retaining the host originals");
            LiveActivityHook.enhanceNotification(null, apps[i], "nm::771", n);
            check(annotated.equals(n.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)), "native labeling is idempotent");
            n.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, original.replace("120米", "45米"));
            LiveActivityHook.enhanceNotification(null, apps[i], "nm::771", n);
            String updated = n.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
            check(updated.contains("45米左转") && !updated.contains("120米"), "fresh host instruction supersedes the snapshot");
            JSONObject plain = new JSONObject(original);
            plain.getJSONObject("param_v2").remove("actions");
            Notification barePicture = makeOngoingNav(title, "东长安街", null, Notification.CATEGORY_NAVIGATION);
            barePicture.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, plain.toString());
            LiveActivityHook.enhanceNotification(null, apps[i], "nm::773", barePicture);
            JSONObject large = new JSONObject(barePicture.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM))
                .getJSONObject("param_v2").getJSONObject("picInfo");
            check(large.getInt("type") == 3 && HyperIslandPayload.PIC_KEY_TURN.equals(large.getString("pic")) &&
                    HyperIslandPayload.PIC_KEY_TURN.equals(large.getString("picDark")),
                "expand a known turn into an available large daytime/nighttime illustration slot");
            JSONObject withJunction = plain.getJSONObject("param_v2");
            withJunction.put("picInfo", new JSONObject().put("type", 3).put("pic", "miui.focus.pic_real_junction"));
            withJunction.put("actionInfo", new JSONObject().put("action", "host.navigate"));
            barePicture.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, plain.toString());
            LiveActivityHook.enhanceNotification(null, apps[i], "nm::773", barePicture);
            JSONObject preserved = new JSONObject(barePicture.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM))
                .getJSONObject("param_v2");
            check("miui.focus.pic_real_junction".equals(preserved.getJSONObject("picInfo").getString("pic")) &&
                    "host.navigate".equals(preserved.getJSONObject("actionInfo").getString("action")),
                "preserve junction imagery and the host's action component");
        }
        for (String invalid : new String[] { "{broken", "{\"param_v2\":{\"business\":\"delivery\"," +
                "\"highlightInfo\":{\"title\":\"骑手还有120米到达\"},\"param_island\":{\"islandProperty\":1}}}" }) {
            Notification other = makeOngoingNav("配送中", "骑手还有120米到达", null, Notification.CATEGORY_STATUS);
            other.extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, invalid);
            LiveActivityHook.enhanceNotification(null, apps[1], "nm::772", other);
            check(invalid.equals(other.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)) &&
                    !other.extras.containsKey(Notification.EXTRA_SUB_TEXT), "malformed or unrelated focus is untouched");
        }
    }

    private static void testLiveHookRefreshLoopAndCancel() throws Throwable {
        LiveActivityHook.resetForTest();
        final String pkg = "com.tencent.map";
        attachPlatformPrefs(pkg, LiveActivityConfig.PLATFORM_HYPEROS);

        // Capture hooks registered by LiveActivityHook.install() so we can exercise cancelHooker directly
        final Map<String, XposedInterface.Hooker> capturedHookers = new HashMap<>();
        XposedModule recordingMod = new XposedModule() {
            @Override
            public HookBuilder hook(final Executable target) {
                return new HookBuilder() {
                    private String id = "";
                    @Override public HookBuilder setId(String id) { this.id = id; return this; }
                    @Override public HookBuilder setPriority(int p) { return this; }
                    @Override public HookBuilder setExceptionMode(ExceptionMode m) { return this; }
                    @Override public HookHandle intercept(final Hooker hooker) {
                        capturedHookers.put(id, hooker);
                        return new HookHandle() {
                            @Override public String getId() { return id; }
                            @Override public Executable getExecutable() { return target; }
                            @Override public void unhook() {}
                            @Override public HookHandle replaceHook(Hooker h) { return this; }
                        };
                    }
                };
            }
        };
        LiveActivityHook.install(recordingMod, new XposedModuleInterface.PackageReadyParam() {
            @Override public String getPackageName() { return pkg; }
            @Override public ClassLoader getClassLoader() { return LiveActivityTest.class.getClassLoader(); }
        });

        final List<Notification> dispatched = new ArrayList<>();
        final List<Integer> dispatchedIds = new ArrayList<>();
        LiveActivityHook.setRefreshDispatcherForTest((ctx, tag, id, notif) -> {
            dispatched.add(notif);
            dispatchedIds.add(id);
        });

        // 1. Host posts static mode-neutral foreground notification once
        Notification staticFg = makeOngoingNav("腾讯地图", "持续为您导航", null, Notification.CATEGORY_NAVIGATION);
        LiveActivityHook.enhanceNotification(null, pkg, "fg:NavService:5050", staticFg, true);

        // 2. Telemetry arrives -> refresh loop re-dispatches rich notification
        NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "420米", "深南大道", "6.0公里", "14分钟", "", "右转车道", 30);
        check(dispatched.size() == 1, "first telemetry material update triggers refresh dispatch");
        check(dispatchedIds.get(0) == 5050, "dispatched notification keeps original foreground id");
        Notification refreshed1 = dispatched.get(0);
        check((refreshed1.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0,
            "refreshed notification preserves FLAG_ONLY_ALERT_ONCE");
        String p1 = refreshed1.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(p1 != null && p1.contains("深南大道") && (p1.contains("420m右转") || p1.contains("420米后右转")),
            "refreshed notification contains rich HyperOS payload: " + p1);

        // 3. Intra-stage update immediately (< 1000ms) is throttled; material stage change dispatches immediately
        NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "390米", "深南大道", "5.9公里", "14分钟", "", "右转车道", 31);
        // Note: onTelemetryUpdated checks uptimeMillis() against target.lastRefreshAtMs, so <1000ms real time is throttled
        check(dispatched.size() == 1, "rapid intra-stage telemetry within 1000ms is throttled");

        NavigationTelemetry alighting = NavigationTelemetryHub.updateTransit(
            pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT,
            "M191路", "科技园", "深大北门", "世界之窗", 1, "", true, "", "", "2.0公里", "6分钟", "", 80, false);
        check(dispatched.size() == 2, "material mode/stage change bypasses 1000ms throttle immediately");
        NavigationNotificationParser.NavigationState originalReminder = NavigationNotificationParser.parse(
            makeOngoingNav("腾讯地图", "持续为您导航", null, Notification.CATEGORY_NAVIGATION), true, alighting);
        check(originalReminder != null && originalReminder.mode == NavMode.BUS &&
                originalReminder.remainingStops == 1 && originalReminder.alightingReminder &&
                "剩1站下车".equals(originalReminder.chipText), "retain the original one-stop warning before layout");
        String p2 = dispatched.get(1).extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM);
        check(p2 != null, "transit refresh includes a HyperOS payload");
        JSONObject bus = new JSONObject(p2).getJSONObject("param_v2");
        JSONObject expanded = bus.getJSONObject("iconTextInfo");
        JSONObject busIsland = bus.getJSONObject("param_island");
        String pillText = busIsland.getJSONObject("bigIslandArea")
                .getJSONObject("textInfo").getString("title");
        check(!bus.has("highlightInfo") && !bus.has("baseInfo") && !bus.has("multiProgressInfo") &&
                !bus.has("picInfo") &&
                HyperIslandPayload.COLOR_RELAY_HIGHLIGHT.equals(busIsland.getString("highlightColor")) &&
                !busIsland.getJSONObject("smallIslandArea").has("textInfo"),
            "transit refresh emits Relay Template 14-1 without smallIslandArea.textInfo: " + p2);
        check("准备下车".equals(pillText) && "准备下车".equals(bus.getString("ticker")),
            "Relay pill and ticker show urgent alighting chip: " + p2);
        check("下一站下车".equals(expanded.getString("title")) &&
                "世界之窗".equals(expanded.getString("content")),
            "material stage transition refreshed Relay island to alighting reminder: " + p2);

        // 4. Cancel hooker clears active notification and NavigationTelemetryHub state
        XposedInterface.Hooker cancel1 = capturedHookers.get("nk_live_nm_cancel_1");
        if (cancel1 != null) {
            cancel1.intercept(new XposedInterface.Chain() {
                @Override public Executable getExecutable() { return null; }
                @Override public Object getThisObject() { return null; }
                @Override public List<Object> getArgs() { return Arrays.<Object>asList(Integer.valueOf(5050)); }
                @Override public Object getArg(int index) { return Integer.valueOf(5050); }
                @Override public Object proceed() { return null; }
                @Override public Object proceed(Object[] args) { return null; }
                @Override public Object proceedWith(Object thisObject) { return null; }
                @Override public Object proceedWith(Object thisObject, Object[] args) { return null; }
            });
            check(NavigationTelemetryHub.latestFresh(pkg, SystemClock.uptimeMillis()) == null,
                "cancel(id) clears NavigationTelemetryHub when no active notifications remain");
            int countBefore = dispatched.size();
            NavigationTelemetryHub.updateDriving(
                pkg, "左转", "left", "100米", "北环大道", "1.0公里", "3分钟", "", "", 90, SystemClock.uptimeMillis());
            check(dispatched.size() == countBefore,
                "after cancel(id), no stale active notification is refreshed");
        }

        LiveActivityHook.resetForTest();

        // 5. Baidu static bus boilerplate ("将提前1站和下车时提醒您") must NOT falsely emit alightingReminder,
        //    must fuse cleanly with METRO WALK_TO_STATION telemetry, and LiveUpdateCompat rebuild must NOT
        //    let stale source.extras["android.title"] clobber the fused title/detail.
        Notification baiduBusBoiler = makeOngoingNav(
            "百度地图伴您出行, 将提前1站和下车时提醒您",
            "百度地图",
            null,
            Notification.CATEGORY_NAVIGATION
        );
        NavigationNotificationParser.NavigationState bareBoiler =
            NavigationNotificationParser.parse(baiduBusBoiler, true, null);
        check(bareBoiler != null && !bareBoiler.alightingReminder,
            "Baidu static transit boilerplate must NOT trigger alightingReminder");
        check(bareBoiler != null && !"即将下车".equals(bareBoiler.chipText),
            "Baidu static transit boilerplate chip must NOT say 即将下车: " + (bareBoiler != null ? bareBoiler.chipText : null));

        NavigationTelemetry walkToMetroTel = new NavigationTelemetry(
            NavMode.METRO,
            TransitStage.WALK_TO_STATION,
            "",
            "walk",
            "338米",
            "",
            "1.0公里",
            "25分钟",
            "19:05到达",
            TrafficLightState.NONE,
            -1,
            "",
            "地铁2号线",
            "",
            "",
            "陆家嘴站(5口)",
            -1,
            "",
            false,
            "",
            -1,
            false,
            "vendor_sdk",
            SystemClock.uptimeMillis()
        );
        NavigationNotificationParser.NavigationState fusedBaiduMetro =
            NavigationNotificationParser.parse(baiduBusBoiler, true, walkToMetroTel);
        check(fusedBaiduMetro != null && fusedBaiduMetro.stage == TransitStage.WALK_TO_STATION,
            "Baidu boilerplate fuses with METRO WALK_TO_STATION: " + (fusedBaiduMetro != null ? fusedBaiduMetro.stage : null));
        check(fusedBaiduMetro != null && !fusedBaiduMetro.alightingReminder,
            "WALK_TO_STATION must never set alightingReminder=true");
        check(fusedBaiduMetro != null && "步行338米".equals(fusedBaiduMetro.chipText),
            "fused Baidu metro walk chip=步行338米, got " + (fusedBaiduMetro != null ? fusedBaiduMetro.chipText : null));
        check(fusedBaiduMetro != null && fusedBaiduMetro.title.contains("陆家嘴站(5口)"),
            "fused Baidu metro walk title contains station: " + (fusedBaiduMetro != null ? fusedBaiduMetro.title : null));

        Context sysCtx = obtainSystemContext();
        LiveUpdateCompat.CompatResult promoted = LiveUpdateCompat.enhance(baiduBusBoiler, fusedBaiduMetro, sysCtx, true);
        check(promoted.applied && promoted.rebuilt && promoted.notification != null,
            "LiveUpdateCompat rebuilds promoted notification");
        CharSequence promotedTitle = promoted.notification.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence promotedText = promoted.notification.extras.getCharSequence(Notification.EXTRA_TEXT);
        String promotedChip = promoted.notification.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT);
        check(fusedBaiduMetro.title.equals(String.valueOf(promotedTitle)),
            "promoted rebuilt notification preserves fused title (not stale source extras): " + promotedTitle);
        check(fusedBaiduMetro.detail.equals(String.valueOf(promotedText)),
            "promoted rebuilt notification preserves fused detail (not stale source extras): " + promotedText);
        check("步行338米".equals(promotedChip),
            "promoted rebuilt notification shortCriticalText=步行338米: " + promotedChip);
    }

    private static void testNavigationSourcesAndModes() throws Exception {
        LiveActivityHook.resetForTest();
        final String[] maps = { EmbeddedSettingsPolicy.AMAP, EmbeddedSettingsPolicy.BAIDU, EmbeddedSettingsPolicy.TENCENT };
        final String[] names = { "高德", "百度", "腾讯" };
        final NavMode[] modes = { NavMode.DRIVING, NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE,
            NavMode.BUS, NavMode.METRO, NavMode.MIXED, NavMode.CRUISE };
        final String[] steps = { "驾车导航 300米右转", "步行导航 80米左转", "骑行导航 140米直行", "电动车导航 60米右转",
            "公交 300路 下一站 西单", "地铁1号线 下一站 西单", "换乘地铁2号线", "路况巡航 绿灯16秒" };
        check(NavigationSource.fromPackage("unknown.map") == null, "no inferred source from an unknown app");
        check(NavigationPresentation.acceptsReturn(maps[0], 123, maps[0], 123, true), "same-map direct activity accepted");
        check(!NavigationPresentation.acceptsReturn(maps[0], 123, maps[1], 123, true) &&
                !NavigationPresentation.acceptsReturn(maps[1], 123, maps[1], 234, true) &&
                !NavigationPresentation.acceptsReturn(maps[2], 123, maps[2], 123, false),
                "reject foreign app, different UID and non-activity return handles");
        for (int i = 0; i < maps.length; i++) {
            // (a) Default STYLE_RELAY across all 3 maps x 8 modes
            attachPlatformPrefs(maps[i], LiveActivityConfig.PLATFORM_HYPEROS);
            for (int k = 0; k < modes.length; k++) {
                Notification n = makeOngoingNav(steps[k], "剩余 6 分钟", null, Notification.CATEGORY_NAVIGATION);
                NavigationNotificationParser.NavigationState raw = NavigationNotificationParser.parse(n);
                check(raw != null && raw.mode == modes[k], "explicit mode " + steps[k]);
                NavigationNotificationParser.NavigationState card = NavigationPresentation.forMap(maps[i], raw, 1f);
                check(card.sourceName.equals(names[i] + "地图") &&
                        card.subContent.startsWith(names[i] + "地图 · " + modes[k].label), "map and mode on card " + card);
                check(card.chipText.startsWith(names[i]) && card.chipText.length() <= 10, "source on chip " + card.chipText);
                check(card == NavigationPresentation.forMap(maps[i], card, 1f), "source added once");
                LiveUpdateCompat.applyExtrasInPlace(n, card);
                check(n.extras.getString(Notification.EXTRA_SUB_TEXT).contains(card.sourceName) &&
                        n.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT).equals(card.chipText),
                        "native source for " + names[i] + " " + modes[k]);
                Notification original = makeOngoingNav(steps[k], "剩余 6 分钟", null, Notification.CATEGORY_NAVIGATION);
                Notification out = LiveActivityHook.enhanceNotification(null, maps[i], "nm::" + (400 + 10*i + k), original);
                JSONObject params = new JSONObject(out.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM))
                        .getJSONObject("param_v2");
                check(!params.has("highlightInfo") &&
                        !params.getJSONObject("param_island").getJSONObject("smallIslandArea").has("textInfo") &&
                        !params.getString("ticker").isEmpty(),
                        "HyperOS Relay invariants for " + names[i] + " " + modes[k] + ": " + params);
                if (modes[k] == NavMode.CRUISE) {
                    check(params.has("baseInfo") && params.getJSONObject("picInfo").getInt("type") == 5,
                        "traffic-light cruise keeps Template 14-2 in STYLE_RELAY: " + params);
                } else {
                    check(params.has("iconTextInfo") &&
                            HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(
                                params.getJSONObject("iconTextInfo").getJSONObject("animIconInfo").getString("src")) &&
                            HyperIslandPayload.COLOR_RELAY_HIGHLIGHT.equals(
                                params.getJSONObject("param_island").getString("highlightColor")),
                        "HyperOS default STYLE_RELAY for " + names[i] + " " + modes[k] + ": " + params);
                }
            }
            LiveActivityHook.resetForTest();

            // (b) Explicit STYLE_PROGRESS across all 3 maps x 8 modes preserves source labels
            attachPlatformPrefs(maps[i], LiveActivityConfig.PLATFORM_HYPEROS, LiveActivityConfig.STYLE_PROGRESS);
            for (int k = 0; k < modes.length; k++) {
                Notification original = makeOngoingNav(steps[k], "剩余 6 分钟", null, Notification.CATEGORY_NAVIGATION);
                Notification out = LiveActivityHook.enhanceNotification(null, maps[i], "nm::" + (500 + 10*i + k), original);
                JSONObject params = new JSONObject(out.extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM))
                        .getJSONObject("param_v2");
                JSONObject baseInfo = params.getJSONObject("baseInfo");
                String baseMeta = baseInfo.optString("subContent", "") + " " + baseInfo.optString("subTitle", "");
                String aZone = params.getJSONObject("param_island").getJSONObject("bigIslandArea")
                        .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").getString("title");
                check(!params.has("highlightInfo") && baseMeta.contains(names[i] + "地图") &&
                        aZone.startsWith(names[i]) && params.getString("ticker").startsWith(names[i]) &&
                        !params.getJSONObject("param_island").getJSONObject("smallIslandArea").has("textInfo"),
                        "HyperOS STYLE_PROGRESS source for " + names[i] + " " + modes[k] + ": " + params);
            }
            LiveActivityHook.resetForTest();
        }
        attachPlatformPrefs(maps[0], LiveActivityConfig.PLATFORM_COLOROS);
        Notification vendor = makeOngoingNav("步行导航", "120米后左转", null, Notification.CATEGORY_NAVIGATION);
        vendor.extras.putString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT, "120米左转");
        LiveActivityHook.enhanceNotification(null, maps[0], "nm::640", vendor);
        check(vendor.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT).startsWith("高德") &&
                vendor.extras.getString(Notification.EXTRA_SUB_TEXT).startsWith("高德地图") &&
                LiveActivityHook.hasHostNativeLivePayload(vendor, LiveActivityPlatform.Strategy.COLOROS),
                "source label preserves rich native ownership");
        LiveActivityHook.resetForTest();
        NavigationTelemetry bike = NavigationTelemetryHub.updateWalkBike(maps[0], NavMode.EBIKE, "左转", "left", "130米");
        NavigationNotificationParser.NavigationState fused = NavigationNotificationParser.parse(
            makeOngoingNav("前方130米左转", "剩余5分钟", null, Notification.CATEGORY_NAVIGATION), true, bike);
        check(fused.mode == NavMode.EBIKE && "bike".equals(ModuleLiveUpdate.INSTANCE.trackerKey(fused.mode, "left")),
            "a bare turn does not turn an electric bike into a car");
        check("百度·120米左转".equals(NavigationPresentation.shortText(NavigationSource.BAIDU, "120米左转", 1f)),
            "the source, distance and turn survive the compact display");
        check("百度120m←".equals(NavigationPresentation.shortText(NavigationSource.BAIDU, "百度·120米左转", 1.4f)) &&
                "百度120m←".equals(NavigationPresentation.shortText(NavigationSource.BAIDU, "百度120m←", 1.4f)),
            "narrow display keeps both distance and direction without repeating the source");
        check("腾讯1站下车".equals(NavigationPresentation.shortText(NavigationSource.TENCENT, "腾讯1站下车", 1.4f)),
            "narrow display preserves the one-stop warning after reprocessing");
        check(NavigationPresentation.shortText(NavigationSource.AMAP, "🔴25秒↑", 1f).equals("高德红25s"),
            "countdown remains complete");
        LiveActivityHook.resetForTest();
    }

    private static void testJourneyLegs() {
        final String pkg = EmbeddedSettingsPolicy.TENCENT;
        final List<NavigationLeg> legs = Arrays.asList(new NavigationLeg(NavMode.CYCLING),
            new NavigationLeg(NavMode.BUS, "300路"), new NavigationLeg(NavMode.WALKING),
            new NavigationLeg(NavMode.METRO, "地铁2号线"), new NavigationLeg(NavMode.TAXI));
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry ride = NavigationTelemetryHub.updateTransit(pkg, NavMode.MIXED, TransitStage.WALK_TO_STATION,
            "300路", "", "", "西站", -1, "", false, "", "260米", "", "", "", -1, false, 100L, legs, 0);
        NavigationNotificationParser.NavigationState first = ModuleLiveUpdate.INSTANCE.guidance(ride);
        check(first.mode == NavMode.MIXED && "bike".equals(first.modeIconKey) && first.title.startsWith("骑行260米"),
            "bike connector retains whole-trip mode");
        check("【骑行】→300路→步行→地铁2号线→打车".equals(first.route), "expanded route " + first.route);
        check("【骑行】→300路".equals(first.compactRoute), "compact route keeps current and next legs");
        check(!NavigationPresentation.routeText(legs, -1, 26).contains("【"), "unknown index has no fabricated marker");
        check(!NavigationPresentation.routeText(legs, 42, 26).contains("【"), "invalid index has no marker");
        NavigationTelemetryHub.updateTransit(pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT, "300路", "西站",
            "东站", "东站", 1, "", true, "", "", "", "", "", 33, false, 101L, legs, 1);
        NavigationTelemetry walk = NavigationTelemetryHub.updateTransit(pkg, NavMode.MIXED, TransitStage.WALK_TO_STATION,
            "", "", "", "", -1, "", false, "", "110米", "", "", "", -1, false, 102L, legs, 2);
        check(walk.stage == TransitStage.WALK_TO_STATION && walk.remainingStops == -1 && !walk.alightingReminder &&
                walk.nextStop.isEmpty() && walk.targetStop.isEmpty() && walk.lineName.isEmpty(), "new leg clears old stop data");
        NavigationTelemetryHub.updateTransit(pkg, NavMode.MIXED, TransitStage.TRANSFER, "地铁2号线", "", "", "", -1,
            "", false, "换乘地铁2号线", "", "", "", "", -1, false, 103L, legs, 3);
        NavigationTelemetry wait = NavigationTelemetryHub.updateTransit(pkg, NavMode.METRO, TransitStage.WAITING_ARRIVAL,
            "地铁2号线", "", "", "", -1, "2分钟到站", false, "", "", "", "", "", -1, false, 104L);
        check(wait.stage == TransitStage.WAITING_ARRIVAL && wait.legs.equals(legs),
            "a transfer accepts a waiting event without a repeated route");
        NavigationTelemetry train = NavigationTelemetryHub.updateTransit(pkg, NavMode.METRO, TransitStage.RIDING_TRANSIT,
            "地铁2号线", "", "建国门", "", 3, "", false, "", "", "", "", "", -1, false, 105L, legs, 3);
        check("metro".equals(ModuleLiveUpdate.INSTANCE.guidance(train).modeIconKey), "metro leg of mixed route");
        NavigationTelemetry stale = NavigationTelemetryHub.updateTransit(pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT,
            "300路", "", "", "", 1, "", true, "", "", "", "", "", -1, false, 106L, legs, 1);
        check(stale.currentLeg == 3 && stale.remainingStops == 3, "late callback from the previous leg ignored");
        NavigationTelemetry last = NavigationTelemetryHub.updateTransit(pkg, NavMode.MIXED, TransitStage.WALK_TO_DESTINATION,
            "", "", "", "", -1, "", false, "", "", "", "", "", -1, false, 107L, legs, 4);
        NavigationNotificationParser.NavigationState lastState = ModuleLiveUpdate.INSTANCE.guidance(last);
        check(lastState.title.contains("打车") && lastState.modeIconKey.equals("taxi") && !lastState.compactRoute.contains("→"),
            "last connector never invents a following leg");
        NavigationTelemetryHub.resetForTest();
    }

    private static void testNavigationArbitration() {
        final String a = EmbeddedSettingsPolicy.AMAP, b = EmbeddedSettingsPolicy.BAIDU, t = EmbeddedSettingsPolicy.TENCENT;
        NavigationArbiter<String> slots = new NavigationArbiter<>();
        check(!slots.offer(new NavigationArbiter.Entry<>(a, 0, 0, 1, 1000, false, "无会话")),
            "module rejects an unbound frame");
        check(slots.offer(new NavigationArbiter.Entry<>(a, 10, 10, 1, 1000, false, "高德步行")), "first walk");
        check(slots.offer(new NavigationArbiter.Entry<>(b, 20, 20, 1, 1000, false, "百度骑行")), "start bike");
        slots.offer(new NavigationArbiter.Entry<>(a, 10, 10, 2, 1100, false, "高德后台刷新"));
        check("百度骑行".equals(slots.winner(30).getValue()), "a background fix cannot take priority");
        check(slots.resume(a, 10, 40, 3, 40) && a.equals(slots.winner(40).getPkg()) &&
                slots.winner(40).getExpiresAt() == 1100, "deliberate resume changes priority without extending expiry");
        check(!slots.offer(new NavigationArbiter.Entry<>(a, 10, 10, 2, 1200, false, "旧帧")) &&
                !slots.end(a, 10, 2), "dropped out-of-order fix and end");
        check(slots.end(a, 10, 4) && b.equals(slots.winner(50).getPkg()), "end restores live background guidance");
        check(!slots.offer(new NavigationArbiter.Entry<>(a, 10, 40, 5, 1400, false, "迟到帧")), "closed route stays closed");
        slots.offer(new NavigationArbiter.Entry<>(a, 60, 60, 1, 90, false, "高德新路线"));
        check(!slots.end(a, 10, 6) && "高德新路线".equals(slots.winner(61).getValue()), "old end cannot cancel new route");
        slots.offer(new NavigationArbiter.Entry<>(t, 70, 70, 1, 120, true, "腾讯暂停"));
        check(a.equals(slots.winner(70).getPkg()), "paused simulation yields to active guidance");
        check(b.equals(slots.winner(90).getPkg()), "expiry restores the previous unpaused source");
        check(slots.winner(1000) == null && slots.nextExpiry() == null, "all candidates expire");
        check(!slots.resume(b, 20, 1010, 5, 1010), "resume does not revive expired directions");
        check(!slots.offer(new NavigationArbiter.Entry<>(b, 20, 20, 1, 2000, false, "过期重放")),
            "expiry does not erase the last accepted sequence");
        slots.offer(new NavigationArbiter.Entry<>(b, 20, 20, 2, 2000, false, "百度"));
        slots.discard(b);
        check(slots.winner(1100) == null &&
            !slots.offer(new NavigationArbiter.Entry<>(b, 20, 20, 2, 2000, false, "旧刷新")) &&
            slots.offer(new NavigationArbiter.Entry<>(b, 20, 20, 3, 2000, false, "恢复授权")),
            "temporary permission loss hides the card and accepts only newer updates");
        ModuleLiveUpdate sender = ModuleLiveUpdate.INSTANCE;
        check(sender.mayRenew(25000, true, false, false, false), "unchanged new SDK sample keeps guidance alive");
        check(sender.mayRenew(75000, false, true, false, false), "verified navigation service bridges poor GPS");
        check(!sender.mayRenew(120000, false, true, false, false) &&
            !sender.mayRenew(25000, false, false, false, false), "unverified frames do not live indefinitely");
        check(!sender.mayRenew(25000, true, true, true, false) &&
            !sender.mayRenew(25000, true, true, false, true), "never renew a traffic countdown or paused session");
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry cold = NavigationTelemetryHub.updateWalkBike(a, NavMode.WALKING, "右转");
        check(cold.sessionId > 0L && cold.sessionId == NavigationTelemetryHub.updateWalkBike(a, NavMode.WALKING,
                "向右前方").sessionId, "cold-start first frame establishes one session that subsequent fixes retain");
        long old = NavigationTelemetryHub.markStarted(a);
        NavigationTelemetry previous = NavigationTelemetryHub.updateWalkBike(a, NavMode.WALKING, "左转");
        check(old == NavigationTelemetryHub.markResumed(a), "resume keeps session identifier");
        long current = NavigationTelemetryHub.markStarted(a);
        check(old != current && NavigationTelemetryHub.latestFresh(a) == null, "new session starts clean");
        NavigationTelemetry fresh = NavigationTelemetryHub.updateWalkBike(a, NavMode.CYCLING, "右转");
        NavigationTelemetryHub.publish(a, previous);
        NavigationTelemetryHub.clear(a, old);
        NavigationTelemetryHub.clear(a, 0L);
        check(NavigationTelemetryHub.latestFresh(a) == fresh && fresh.sessionId == current,
                "late host publish and close cannot clear the new ride");
        NavigationTelemetryHub.clear(a, current);
        check(NavigationTelemetryHub.latestFresh(a) == null, "matching host end clears the ride");
        NavigationTelemetryHub.resetForTest();
    }

    public static void main(String[] args) throws Throwable {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        obtainSystemContext();
        testConfig();
        testPlatform();
        testEmbeddedPlatformFeedback();
        testParser();
        testHyperIslandPayload();
        testLiveUpdateCompat();
        testHookAndMainHookFilters();
        testModuleGuidance();
        testNativeRouteData();
        testRichModesAndTrafficLights();
        testTransitAndMixedStages();
        testTelemetryHubAndFusion();
        testPlatformScopedAndBareFocusUpgrade();
        testLiveHookRefreshLoopAndCancel();
        testNavigationSourcesAndModes();
        testJourneyLegs();
        testNavigationArbitration();
        System.out.println("PASS LiveActivityTest checks=" + checks);
    }
}
