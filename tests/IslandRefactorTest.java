package org.navkit.core;

import android.app.Notification;
import android.content.Context;
import android.os.Bundle;
import android.os.Parcel;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.jvm.functions.Function0;
import org.json.JSONArray;
import org.json.JSONObject;
import org.navkit.core.ColorOsFluidCloudAdapter.ColorOsMode;
import org.navkit.core.IslandCapability.RenderRoute;
import org.navkit.core.IslandCapability.Snapshot;
import org.navkit.core.IslandCapability.Vendor;
import org.navkit.core.LiveUpdateCompat.ProgressPlan;
import org.navkit.core.LiveUpdateCompat.ProgressSegmentSpec;
import org.navkit.core.NavigationNotificationParser.NavigationState;

/**
 * Unit tests for the v2.4.4 Native Island refactor:
 * - IslandCapability vendor/version detection and fallback route matrix
 * - ColorOsFluidCloudAdapter mode routing, options JSON, and chip sanitization
 * - SystemUiCrashGuard per-hook auto-disable and safe execution (reflection-guarded for slim APKs)
 * - Anti-flicker content/pill signatures and stationary state stability
 * - HyperOS custom RemoteViews & discrete param_v2 templates (added once HyperIslandPayload lands)
 */
public final class IslandRefactorTest {
    private static int checks;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static void testIslandCapabilityMatrix() {
        IslandCapability.resetForTest();

        // 1. Vendor detection across all 6 OEM buckets
        check(IslandCapability.detectVendorForEnv("Xiaomi", "Redmi") == Vendor.HYPEROS,
            "Xiaomi/Redmi -> HYPEROS");
        check(IslandCapability.detectVendorForEnv("unknown", "unknown", "OS2.0.1.0", "", "", false) == Vendor.HYPEROS,
            "ro.mi.os.version.name -> HYPEROS");
        check(IslandCapability.detectVendorForEnv("unknown", "unknown", "", "", "", true) == Vendor.HYPEROS,
            "persist.sys.feature.island -> HYPEROS");
        check(IslandCapability.detectVendorForEnv("OPPO", "OPPO") == Vendor.COLOROS,
            "OPPO -> COLOROS");
        check(IslandCapability.detectVendorForEnv("OnePlus", "OnePlus") == Vendor.COLOROS,
            "OnePlus -> COLOROS");
        check(IslandCapability.detectVendorForEnv("realme", "realme") == Vendor.COLOROS,
            "realme -> COLOROS");
        check(IslandCapability.detectVendorForEnv("unknown", "unknown", "", "", "", false, "V15.0.0") == Vendor.COLOROS,
            "oplusrom prop -> COLOROS");
        check(IslandCapability.detectVendorForEnv("samsung", "samsung") == Vendor.SAMSUNG,
            "Samsung -> SAMSUNG");
        check(IslandCapability.detectVendorForEnv("vivo", "iQOO") == Vendor.ORIGINOS,
            "vivo/iQOO -> ORIGINOS");
        check(IslandCapability.detectVendorForEnv("meizu", "meizu") == Vendor.FLYME,
            "Meizu -> FLYME");
        check(IslandCapability.detectVendorForEnv("unknown", "unknown", "", "", "", false, "", "", "", "Flyme 11.0")
                == Vendor.FLYME,
            "Flyme displayId -> FLYME");
        check(IslandCapability.detectVendorForEnv("Google", "google") == Vendor.AOSP_OTHER,
            "Pixel -> AOSP_OTHER");

        // 2. ColorOS version parsing
        check(IslandCapability.parseColorOsVersion("V16.0.0") == 16, "parse V16.0.0 -> 16");
        check(IslandCapability.parseColorOsVersion("V15.0.1") == 15, "parse V15.0.1 -> 15");
        check(IslandCapability.parseColorOsVersion("ColorOS 14.1") == 14, "parse ColorOS 14.1 -> 14");
        check(IslandCapability.parseColorOsVersion("") == 0, "empty ColorOS version -> 0");
        check(IslandCapability.parseColorOsVersion(null) == 0, "null ColorOS version -> 0");
        check(IslandCapability.parseColorOsVersion("invalid") == 0, "invalid ColorOS version -> 0");

        // 3. Full fallback route matrix (all 10+ scenarios)
        // (a) HyperOS CN Root + customFocus unlocked + proto>=2 -> HYPEROS_CUSTOM_RV
        Snapshot s1 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, false, 3, true, false, false, true, true, true, 0, false, false, true, false);
        check(s1.preferredRoute == RenderRoute.HYPEROS_CUSTOM_RV,
            "HyperOS CN Root customFocus unlocked -> HYPEROS_CUSTOM_RV, got " + s1.preferredRoute);

        // (b) HyperOS CN Root + xmsUnlocked only (customFocus=false) + proto>=1 -> HYPEROS_TEMPLATE_V2
        Snapshot s2 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, false, 3, true, false, false, true, false, true, 0, false, false, true, false);
        check(s2.preferredRoute == RenderRoute.HYPEROS_TEMPLATE_V2,
            "HyperOS CN Root xmsUnlocked only -> HYPEROS_TEMPLATE_V2, got " + s2.preferredRoute);

        // (c) HyperOS Global + proto>=2 + non-embedded -> HYPEROS_CUSTOM_RV
        Snapshot s3 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 35, false, 2, true, true, false, false, false, false, 0, false, false, false, false);
        check(s3.preferredRoute == RenderRoute.HYPEROS_CUSTOM_RV,
            "HyperOS Global proto>=2 non-embedded -> HYPEROS_CUSTOM_RV, got " + s3.preferredRoute);

        // (d) HyperOS Global + proto==1 + non-embedded -> HYPEROS_TEMPLATE_V2
        Snapshot s4 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 35, false, 1, true, true, false, false, false, false, 0, false, false, false, false);
        check(s4.preferredRoute == RenderRoute.HYPEROS_TEMPLATE_V2,
            "HyperOS Global proto==1 non-embedded -> HYPEROS_TEMPLATE_V2, got " + s4.preferredRoute);

        // (e) HyperOS CN Non-Root embedded + API 36 + canPostPromoted=true -> ANDROID_LIVE_UPDATE
        Snapshot s5 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, true, 3, true, false, false, false, false, false, 0, false, false, true, false);
        check(s5.preferredRoute == RenderRoute.ANDROID_LIVE_UPDATE,
            "HyperOS CN embedded API 36 promoted -> ANDROID_LIVE_UPDATE, got " + s5.preferredRoute);

        // (f) HyperOS CN Non-Root embedded + API 36 + hyperIslandFeature=true + canPostPromoted=false -> ANDROID_LIVE_UPDATE
        Snapshot s6 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, true, 3, true, false, false, false, false, false, 0, false, false, false, false);
        check(s6.preferredRoute == RenderRoute.ANDROID_LIVE_UPDATE,
            "HyperOS CN embedded API 36 islandFeature -> ANDROID_LIVE_UPDATE, got " + s6.preferredRoute);

        // (g) HyperOS CN Non-Root embedded + API 35 + hostAuthorizedHyperOs=true + proto>=1 -> HYPEROS_TEMPLATE_V2
        Snapshot s7 = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 35, true, 3, true, false, true, false, false, false, 0, false, false, false, true);
        check(s7.preferredRoute == RenderRoute.HYPEROS_TEMPLATE_V2,
            "HyperOS CN embedded API 35 hostAuthorized -> HYPEROS_TEMPLATE_V2, got " + s7.preferredRoute);

        // (h) ColorOS Root + colorOsSystemUiHookActive=true + non-embedded -> COLOROS_ROOT_FLUID_CLOUD
        Snapshot s8 = IslandCapability.probeForEnv(
            Vendor.COLOROS, 35, false, 0, false, false, false, false, false, false, 15, true, true, false, false);
        check(s8.preferredRoute == RenderRoute.COLOROS_ROOT_FLUID_CLOUD,
            "ColorOS Root hook active -> COLOROS_ROOT_FLUID_CLOUD, got " + s8.preferredRoute);

        // (i) ColorOS Non-Root embedded + API 36 + canPostPromoted=true -> ANDROID_LIVE_UPDATE
        Snapshot s9 = IslandCapability.probeForEnv(
            Vendor.COLOROS, 36, true, 0, false, false, false, false, false, false, 16, false, false, true, false);
        check(s9.preferredRoute == RenderRoute.ANDROID_LIVE_UPDATE,
            "ColorOS Non-Root embedded API 36 -> ANDROID_LIVE_UPDATE, got " + s9.preferredRoute);

        // (j) ColorOS Non-Root embedded + API 35 + canPostPromoted=false -> STANDARD_RICH_NOTIFICATION
        Snapshot s10 = IslandCapability.probeForEnv(
            Vendor.COLOROS, 35, true, 0, false, false, false, false, false, false, 15, false, false, false, false);
        check(s10.preferredRoute == RenderRoute.STANDARD_RICH_NOTIFICATION,
            "ColorOS Non-Root embedded API 35 -> STANDARD_RICH_NOTIFICATION, got " + s10.preferredRoute);

        // (k) ColorOS Non-Root standalone + API 35 + canPostPromoted=false -> NATIVE_CUSTOM_REMOTE_VIEWS
        Snapshot s10b = IslandCapability.probeForEnv(
            Vendor.COLOROS, 35, false, 0, false, false, false, false, false, false, 15, false, false, false, false);
        check(s10b.preferredRoute == RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS,
            "ColorOS Non-Root standalone API 35 -> NATIVE_CUSTOM_REMOTE_VIEWS, got " + s10b.preferredRoute);

        // (l) AOSP / Samsung / OriginOS + API 36 + canPostPromoted=true -> ANDROID_LIVE_UPDATE
        for (Vendor v : new Vendor[] { Vendor.AOSP_OTHER, Vendor.SAMSUNG, Vendor.ORIGINOS, Vendor.FLYME }) {
            Snapshot sv = IslandCapability.probeForEnv(
                v, 36, false, 0, false, false, false, false, false, false, 0, false, false, true, false);
            check(sv.preferredRoute == RenderRoute.ANDROID_LIVE_UPDATE,
                v + " API 36 promoted -> ANDROID_LIVE_UPDATE, got " + sv.preferredRoute);
        }

        // (m) AOSP API 34 non-embedded -> NATIVE_CUSTOM_REMOTE_VIEWS; embedded -> STANDARD_RICH_NOTIFICATION
        Snapshot s12a = IslandCapability.probeForEnv(Vendor.AOSP_OTHER, 34, false);
        check(s12a.preferredRoute == RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS,
            "AOSP API 34 standalone -> NATIVE_CUSTOM_REMOTE_VIEWS, got " + s12a.preferredRoute);
        Snapshot s12b = IslandCapability.probeForEnv(Vendor.AOSP_OTHER, 34, true);
        check(s12b.preferredRoute == RenderRoute.STANDARD_RICH_NOTIFICATION,
            "AOSP API 34 embedded -> STANDARD_RICH_NOTIFICATION, got " + s12b.preferredRoute);

        // (n) Embedded mode MUST NEVER select HYPEROS_CUSTOM_RV or COLOROS_ROOT_FLUID_CLOUD even if hook flags are true
        Snapshot sEmbHyper = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, true, 3, true, true, true, true, true, true, 0, false, false, true, true);
        check(sEmbHyper.preferredRoute != RenderRoute.HYPEROS_CUSTOM_RV,
            "embedded build never selects HYPEROS_CUSTOM_RV: " + sEmbHyper.preferredRoute);
        Snapshot sEmbColor = IslandCapability.probeForEnv(
            Vendor.COLOROS, 35, true, 0, false, false, false, false, false, false, 15, true, true, false, false);
        check(sEmbColor.preferredRoute == RenderRoute.STANDARD_RICH_NOTIFICATION,
            "embedded build never selects COLOROS_ROOT_FLUID_CLOUD: " + sEmbColor.preferredRoute);

        // (o) Hook probe cache updates & safeMode override + summary formatting
        Bundle hyperPong = new Bundle();
        hyperPong.putString("vendor", "hyperos");
        hyperPong.putBoolean("active", true);
        hyperPong.putBoolean("customFocus", true);
        hyperPong.putBoolean("passXms", true);
        hyperPong.putBoolean("safeMode", false);
        IslandCapability.updateHookProbeFromBundle(hyperPong);
        check(s1.summaryText().contains("route=HYPEROS_CUSTOM_RV") && s1.summaryText().contains("vendor=HYPEROS"),
            "Snapshot.summaryText formats HyperOS fields: " + s1.summaryText());
        check(s8.summaryText().contains("route=COLOROS_ROOT_FLUID_CLOUD") && s8.summaryText().contains("coloros=15"),
            "Snapshot.summaryText formats ColorOS fields: " + s8.summaryText());

        Bundle safeModePong = new Bundle();
        safeModePong.putString("vendor", "coloros");
        safeModePong.putBoolean("active", true);
        safeModePong.putBoolean("customViewReady", true);
        safeModePong.putBoolean("safeMode", true);
        IslandCapability.updateHookProbeFromBundle(safeModePong);
        IslandCapability.resetForTest();
    }

    private static void testColorOsFluidCloudAdapter() throws Exception {
        // 1. Mode resolution matrix
        check(ColorOsFluidCloudAdapter.resolveMode(true, 34, false) == ColorOsMode.ROOT_FLUID_CLOUD,
            "ColorOS Root API 34 -> ROOT_FLUID_CLOUD");
        check(ColorOsFluidCloudAdapter.resolveMode(true, 36, false) == ColorOsMode.ROOT_FLUID_CLOUD,
            "ColorOS Root API 36 -> ROOT_FLUID_CLOUD");
        check(ColorOsFluidCloudAdapter.resolveMode(true, 36, true) == ColorOsMode.NON_ROOT_API36_PROMOTED,
            "ColorOS embedded API 36 never enters ROOT_FLUID_CLOUD");
        check(ColorOsFluidCloudAdapter.resolveMode(true, 35, true) == ColorOsMode.NON_ROOT_LEGACY_RICH,
            "ColorOS embedded API 35 never enters ROOT_FLUID_CLOUD");
        check(ColorOsFluidCloudAdapter.resolveMode(false, 36, false) == ColorOsMode.NON_ROOT_API36_PROMOTED,
            "ColorOS Non-Root API 36 standalone -> NON_ROOT_API36_PROMOTED");
        check(ColorOsFluidCloudAdapter.resolveMode(false, 36, true) == ColorOsMode.NON_ROOT_API36_PROMOTED,
            "ColorOS Non-Root API 36 embedded -> NON_ROOT_API36_PROMOTED");
        check(ColorOsFluidCloudAdapter.resolveMode(false, 35, false) == ColorOsMode.NON_ROOT_LEGACY_CUSTOM_RV,
            "ColorOS Non-Root API 35 standalone -> NON_ROOT_LEGACY_CUSTOM_RV");
        check(ColorOsFluidCloudAdapter.resolveMode(false, 35, true) == ColorOsMode.NON_ROOT_LEGACY_RICH,
            "ColorOS Non-Root API 35 embedded -> NON_ROOT_LEGACY_RICH");

        // 2. Promotion-safety guard: custom RemoteViews strictly OFF on API 36+, Root, or Embedded
        check(!ColorOsFluidCloudAdapter.shouldUseCustomRemoteViews(36, false, false),
            "API 36+ standalone MUST NOT use custom RemoteViews");
        check(!ColorOsFluidCloudAdapter.shouldUseCustomRemoteViews(36, true, false),
            "API 36+ embedded MUST NOT use custom RemoteViews");
        check(!ColorOsFluidCloudAdapter.shouldUseCustomRemoteViews(35, false, true),
            "Root Fluid Cloud hook MUST NOT use legacy custom RemoteViews");
        check(!ColorOsFluidCloudAdapter.shouldUseCustomRemoteViews(35, true, false),
            "Embedded API 35 MUST NOT use module custom RemoteViews");
        check(ColorOsFluidCloudAdapter.shouldUseCustomRemoteViews(35, false, false),
            "Standalone Non-Root API 35 allows legacy custom RemoteViews");

        // 3. oplusLiveAlertOptions JSON schema
        JSONObject first = new JSONObject(ColorOsFluidCloudAdapter.buildLiveAlertOptionsJson(true));
        check(!first.getBoolean("isMilestone"), "first frame isMilestone=false");
        check(first.getInt("remindType") == ColorOsFluidCloudAdapter.REMIND_TYPE_EXPAND_3S,
            "first frame remindType=11: " + first);
        check(first.getJSONObject("extensibleActionMap").getBoolean("isDismissible"),
            "default isDismissible=true");
        JSONArray showHosts = first.getJSONArray("showHostMap");
        JSONArray lockHosts = first.getJSONArray("lockScreenShowHostMap");
        check(showHosts.length() == 1 && showHosts.getInt(0) == ColorOsFluidCloudAdapter.HOST_NOTIFICATION_LIST,
            "showHostMap=[16]: " + showHosts);
        check(lockHosts.length() == 1 && lockHosts.getInt(0) == ColorOsFluidCloudAdapter.HOST_NOTIFICATION_LIST,
            "lockScreenShowHostMap=[16]: " + lockHosts);

        JSONObject update = new JSONObject(ColorOsFluidCloudAdapter.buildLiveAlertOptionsJson(false));
        check(update.getInt("remindType") == ColorOsFluidCloudAdapter.REMIND_TYPE_NONE,
            "subsequent update remindType=0 (no repeated expansion): " + update);
        check(update.has("showHostMap") && update.has("lockScreenShowHostMap"),
            "subsequent update retains host maps");

        JSONObject noLock = new JSONObject(
            ColorOsFluidCloudAdapter.buildLiveAlertOptionsJson(false, false, true, false));
        check(!noLock.getJSONObject("extensibleActionMap").getBoolean("isDismissible"),
            "dismissible=false propagated");
        check(noLock.has("showHostMap") && !noLock.has("lockScreenShowHostMap"),
            "showOnLockScreen=false omits lockScreenShowHostMap");

        JSONObject noList = new JSONObject(
            ColorOsFluidCloudAdapter.buildLiveAlertOptionsJson(false, true, false, true));
        check(!noList.has("showHostMap") && !noList.has("lockScreenShowHostMap"),
            "showInNotificationList=false omits both host maps");

        // 4. Chip sanitization (whitespace/control stripping + code-point clamping <= 7)
        check("剩3站下车".equals(ColorOsFluidCloudAdapter.sanitizeChipText("  剩3站 下车\n\t")),
            "whitespace/control stripped");
        check("1234567".equals(ColorOsFluidCloudAdapter.sanitizeChipText("1234567890")),
            "clamped to 7 code points");
        check("12345".equals(ColorOsFluidCloudAdapter.sanitizeChipText("1234567890", 5)),
            "custom maxCodePoints respected");
        String emojiChip = ColorOsFluidCloudAdapter.sanitizeChipText("\uD83D\uDE8C300路下一站西单", 4);
        check(emojiChip.codePointCount(0, emojiChip.length()) == 4 && !Character.isHighSurrogate(emojiChip.charAt(emojiChip.length() - 1)),
            "surrogate-safe clamping: " + emojiChip);
        check("".equals(ColorOsFluidCloudAdapter.sanitizeChipText("   \n\r  ")),
            "blank string sanitizes to empty");
    }

    private static void testSystemUiCrashGuard() throws Exception {
        // SystemUiCrashGuard is pruned from the 4 non-root embedded APKs by tools/build_variant.py.
        // Load reflectively so this test executes in full on the Root module APK and skips cleanly
        // on pruned embedded APKs without NoClassDefFoundError.
        final Class<?> guardClass;
        try {
            guardClass = Class.forName("org.navkit.core.SystemUiCrashGuard");
        } catch (ClassNotFoundException prunedInNonRootVariant) {
            return;
        }
        Object guard = guardClass.getField("INSTANCE").get(null);
        Method isSafeMode = guardClass.getMethod("isSafeMode", Context.class);
        Method isHookDisabled = guardClass.getMethod("isHookDisabled", String.class);
        Method recordHookError = guardClass.getMethod("recordHookError", String.class, Throwable.class);
        Method statusSummary = guardClass.getMethod("statusSummary");
        Method runSafe = guardClass.getMethod("runSafe", String.class, Object.class, Function0.class);

        Object safeObj = isSafeMode.invoke(guard, new Object[] { null });
        check(safeObj instanceof Boolean, "SystemUiCrashGuard.isSafeMode returns boolean");
        String summary = String.valueOf(statusSummary.invoke(guard));
        check(summary.contains("safeMode="), "statusSummary includes safeMode: " + summary);

        // Per-hook error threshold = 5 auto-disables that specific tag without affecting other tags
        String tag = "nk_test_disable_" + System.nanoTime();
        String unaffectedTag = "nk_test_healthy_" + System.nanoTime();
        check(Boolean.FALSE.equals(isHookDisabled.invoke(guard, tag)),
            "fresh hook tag starts enabled");
        for (int i = 1; i <= 4; i++) {
            recordHookError.invoke(guard, tag, new RuntimeException("err-" + i));
            check(Boolean.FALSE.equals(isHookDisabled.invoke(guard, tag)),
                "hook remains enabled after " + i + " error(s)");
        }
        recordHookError.invoke(guard, tag, new RuntimeException("err-5"));
        check(Boolean.TRUE.equals(isHookDisabled.invoke(guard, tag)),
            "hook auto-disables after 5 consecutive errors");
        check(Boolean.FALSE.equals(isHookDisabled.invoke(guard, unaffectedTag)),
            "disabling one hook tag does not disable unrelated tags");

        // runSafe catches Throwable, returns fallback, and skips block once disabled
        String safeTag = "nk_test_runsafe_" + System.nanoTime();
        final AtomicInteger invocations = new AtomicInteger(0);
        Object okVal = runSafe.invoke(guard, safeTag, "fallback", (Function0<String>) () -> {
            invocations.incrementAndGet();
            return "ok";
        });
        check("ok".equals(okVal) && invocations.get() == 1, "runSafe returns block result on success");

        for (int i = 1; i <= 5; i++) {
            Object fb = runSafe.invoke(guard, safeTag, "fallback", (Function0<String>) () -> {
                invocations.incrementAndGet();
                throw new IllegalStateException("boom");
            });
            check("fallback".equals(fb), "runSafe returns fallback on exception #" + i);
        }
        check(Boolean.TRUE.equals(isHookDisabled.invoke(guard, safeTag)),
            "runSafe auto-disables tag after 5 caught exceptions");
        int countAfterFive = invocations.get();
        Object skipped = runSafe.invoke(guard, safeTag, "fallback", (Function0<String>) () -> {
            invocations.incrementAndGet();
            return "should_not_run";
        });
        check("fallback".equals(skipped) && invocations.get() == countAfterFive,
            "disabled tag short-circuits without invoking block");
    }

    private static void testAntiFlickerAndStationarySignatures() {
        NavigationTelemetryHub.resetForTest();
        String pkg = EmbeddedSettingsPolicy.AMAP;
        List<NavigationLeg> legs = Arrays.asList(
            new NavigationLeg(NavMode.WALKING, "350米"),
            new NavigationLeg(NavMode.METRO, "2号线"),
            new NavigationLeg(NavMode.WALKING, "180米"),
            new NavigationLeg(NavMode.BUS, "101路"),
            new NavigationLeg(NavMode.WALKING, "220米")
        );

        // Stationary driving state across identical ticks -> identical contentSignature & pillSignature
        NavigationState driveState = NavigationPresentation.forMap(
            pkg, new NavigationState("250米后右转", "剩余 3.2 公里 · 9 分钟", "250米右转", 40, false, "right", "", NavMode.DRIVING), 1f);
        NavigationTelemetry t1 = NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "250米", "长安街", "3.2公里", "9分钟", "");
        NavigationTelemetry t2 = NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "250米", "长安街", "3.2公里", "9分钟", "");
        NavigationCardData c1 = NavigationCardData.fromState(driveState, t1);
        NavigationCardData c2 = NavigationCardData.fromState(driveState, t2);
        check(c1.contentSignature().equals(c2.contentSignature()),
            "stationary driving tick yields identical contentSignature (anti-flicker)");
        check(c1.pillSignature().equals(c2.pillSignature()),
            "stationary driving tick yields identical pillSignature");

        // Distance change updates both signatures
        NavigationTelemetry t3 = NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "200米", "长安街", "3.1公里", "9分钟", "");
        NavigationCardData c3 = NavigationCardData.fromState(driveState, t3);
        check(!c1.contentSignature().equals(c3.contentSignature()),
            "distance change updates contentSignature");
        check(!c1.pillSignature().equals(c3.pillSignature()),
            "distance change updates pillSignature");

        // Transit stop count change updates signature; identical stop preserves signature
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry busA = NavigationTelemetryHub.updateTransit(
            pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT, "101路", "", "体育馆站", "体育中心站",
            3, "", false, "", "", "2.4公里", "8分钟", "", 50, false, 1000L, legs, 3);
        NavigationTelemetry busSame = NavigationTelemetryHub.updateTransit(
            pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT, "101路", "", "体育馆站", "体育中心站",
            3, "", false, "", "", "2.4公里", "8分钟", "", 50, false, 1500L, legs, 3);
        NavigationTelemetry busNext = NavigationTelemetryHub.updateTransit(
            pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT, "101路", "", "体育中心站", "体育中心站",
            2, "", false, "", "", "1.8公里", "6分钟", "", 65, false, 2000L, legs, 3);
        NavigationState busState = NavigationPresentation.forMap(
            pkg, new NavigationState("101路", "剩余 3 站", "剩3站", 50, false, "bus", "", NavMode.BUS, TransitStage.RIDING_TRANSIT), 1f);
        NavigationCardData b1 = NavigationCardData.fromState(busState, busA);
        NavigationCardData b2 = NavigationCardData.fromState(busState, busSame);
        NavigationCardData b3 = NavigationCardData.fromState(busState, busNext);
        check(b1.contentSignature().equals(b2.contentSignature()),
            "stationary bus tick keeps identical contentSignature");
        check(!b1.contentSignature().equals(b3.contentSignature()),
            "remaining stop decrement updates contentSignature");
        check(!b1.pillSignature().equals(b3.pillSignature()),
            "remaining stop decrement updates pillSignature");

        // NativeIslandRemoteViews safe degradation when context is null
        check(!NativeIslandRemoteViews.isAvailable(null), "NativeIslandRemoteViews.isAvailable(null) == false");
        check(NativeIslandRemoteViews.build(null, b1, CardDensity.EXPANDED) == null,
            "NativeIslandRemoteViews.build(null) returns null safely");
        check(NativeIslandRemoteViews.buildAll(null, b1) == null,
            "NativeIslandRemoteViews.buildAll(null) returns null safely");

        NavigationTelemetryHub.resetForTest();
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

    private static void testHyperIslandCustomAndDiscreteTemplates() throws Exception {
        NavigationTelemetryHub.resetForTest();
        String pkg = EmbeddedSettingsPolicy.AMAP;
        List<NavigationLeg> legs = Arrays.asList(
            new NavigationLeg(NavMode.WALKING, "350米"),
            new NavigationLeg(NavMode.METRO, "2号线"),
            new NavigationLeg(NavMode.WALKING, "180米"),
            new NavigationLeg(NavMode.BUS, "101路"),
            new NavigationLeg(NavMode.WALKING, "220米")
        );

        // 1. Custom Focus JSON (miui.focus.param.custom) — first frame vs update frame
        NavigationTelemetry busTel = NavigationTelemetryHub.updateTransit(
            pkg, NavMode.BUS, TransitStage.RIDING_TRANSIT, "101路", "", "体育馆站", "体育中心站",
            3, "", false, "", "", "2.4公里", "8分钟", "", 60, false, 1000L, legs, 3);
        NavigationState busState = NavigationPresentation.forMap(
            pkg, new NavigationState("101路", "剩余 3 站 · 体育中心站下车", "剩3站",
                60, false, "bus", "", NavMode.BUS, TransitStage.RIDING_TRANSIT), 1f);
        NavigationCardData busCard = NavigationCardData.fromState(busState, busTel);

        String customFirstStr = HyperIslandPayload.buildCustomParamJson(busState, busCard, true, true);
        check(customFirstStr.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "custom focus JSON <= 3072 UTF-8 bytes");
        JSONObject customFirst = new JSONObject(customFirstStr);
        check(!customFirst.has("param_v2"), "custom focus JSON sits at root with NO param_v2 wrapper");
        check(customFirst.getBoolean("updatable"), "custom focus updatable=true");
        check(customFirst.getBoolean("enableFloat") && customFirst.getBoolean("islandFirstFloat"),
            "first frame sets enableFloat=true and islandFirstFloat=true");
        check(customFirst.getInt("timeout") == 30,
            "custom focus timeout is 30 minutes (not ms): " + customFirst.opt("timeout"));
        check(HyperIslandPayload.PIC_KEY_NAV.equals(customFirst.getString("tickerPic")) &&
            HyperIslandPayload.PIC_KEY_NAV.equals(customFirst.getString("tickerPicDark")) &&
            HyperIslandPayload.PIC_KEY_NAV.equals(customFirst.getString("aodPic")),
            "hasIcon=true reuses single PIC_KEY_NAV across tickerPic, tickerPicDark, and aodPic");
        JSONObject customIsland = customFirst.getJSONObject("param_island");
        JSONObject customBig = customIsland.getJSONObject("bigIslandArea");
        JSONObject customSmall = customIsland.getJSONObject("smallIslandArea");
        check(customBig.has("imageTextInfoLeft") && customBig.has("textInfo") && !customBig.has("imageTextInfoRight"),
            "custom bigIslandArea uses spec-valid Template 2 without invalid imageTextInfoRight");
        check(!customSmall.has("textInfo"), "smallIslandArea never emits undocumented textInfo");
        check(customSmall.has("combinePicInfo"), "smallIslandArea uses combinePicInfo when progress in 0..100");

        String customUpdateStr = HyperIslandPayload.buildCustomParamJson(busState, busCard, false, false);
        JSONObject customUpdate = new JSONObject(customUpdateStr);
        check(!customUpdate.getBoolean("enableFloat") && !customUpdate.getBoolean("islandFirstFloat"),
            "subsequent update sets enableFloat=false and islandFirstFloat=false (anti-flicker)");
        check(customUpdate.getInt("timeout") == 30, "update frame retains timeout=30 minutes");
        check(!customUpdate.has("tickerPic") && !customUpdate.has("tickerPicDark") && !customUpdate.has("aodPic"),
            "hasIcon=false omits tickerPic, tickerPicDark, and aodPic");

        // Binder-lean applyCustomFocus slot & IPC size verification (graceful on contexts without layouts)
        Context sysCtx = obtainSystemContext();
        if (sysCtx != null) {
            Bundle noLayoutExtras = new Bundle();
            Notification.Builder sysBuilder = new Notification.Builder(sysCtx, "nav_custom_test")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            check(!HyperIslandPayload.applyCustomFocus(sysCtx, sysBuilder, noLayoutExtras, busState, busCard, true),
                "applyCustomFocus returns false cleanly when context lacks nk_island_card_* layouts");
            check(noLayoutExtras.isEmpty(), "failed applyCustomFocus leaves extras untouched");

            Context modCtx = null;
            try {
                modCtx = sysCtx.createPackageContext("org.navkit.geoassist", 0);
            } catch (Throwable ignored) {
            }
            if (modCtx != null && NativeIslandRemoteViews.isAvailable(modCtx)) {
                Bundle rvExtras = new Bundle();
                rvExtras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{}}");
                rvExtras.putBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true);
                Notification.Builder modBuilder = new Notification.Builder(modCtx, "nav_custom_test")
                    .setSmallIcon(android.R.drawable.ic_menu_compass);
                check(HyperIslandPayload.applyCustomFocus(modCtx, modBuilder, rvExtras, busState, busCard, true),
                    "applyCustomFocus succeeds when module layouts are available");
                check(rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV_ISLAND_EXPAND) &&
                    rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV) &&
                    rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV_TINY),
                    "applyCustomFocus populates the 3 required RemoteViews slots");
                check(!rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV_NIGHT) &&
                    !rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV_AOD) &&
                    !rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV_FULL_AOD) &&
                    !rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV_TINY_NIGHT),
                    "applyCustomFocus omits redundant dark/AOD RemoteViews duplicates to stay Binder-lean");
                check(!rvExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM) &&
                    !rvExtras.containsKey(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING) &&
                    !rvExtras.containsKey(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS),
                    "applyCustomFocus strips conflicting standard focus & promoted keys");
                Bundle pics = rvExtras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
                check(pics != null && pics.size() == 1 && pics.containsKey(HyperIslandPayload.PIC_KEY_NAV),
                    "applyCustomFocus reuses a single PIC_KEY_NAV icon in miui.focus.pics");
                Parcel parcel = Parcel.obtain();
                try {
                    rvExtras.writeToParcel(parcel, 0);
                    int parcelBytes = parcel.dataSize();
                    check(parcelBytes < 350_000,
                        "applyCustomFocus Binder Bundle size stays well under 1MB limit: " + parcelBytes + " B");
                } finally {
                    parcel.recycle();
                }
            }
        }

        // 2. Discrete Standard param_v2 Templates (STYLE_PROGRESS: never mix conflicting blocks; no isAutoProgress; <= 3072 bytes)
        // (a) Template 19: Transit multi-stage combo
        String t19Str = HyperIslandPayload.buildParamJson(
            busState, 3, busCard, false, LiveActivityConfig.STYLE_PROGRESS).toString();
        check(t19Str.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "Template 19 JSON <= 3072 UTF-8 bytes");
        check(!t19Str.contains("isAutoProgress"), "Template 19 never emits undocumented isAutoProgress");
        JSONObject t19 = new JSONObject(t19Str).getJSONObject("param_v2");
        check(!t19.getBoolean("reopen") && t19.getInt("timeout") == HyperIslandPayload.CUSTOM_TIMEOUT_MINUTES,
            "progress template declares a timeout and preserves dismissal");
        check(t19.has("baseInfo") && t19.has("multiProgressInfo") && !t19.has("highlightInfo") && !t19.has("progressInfo"),
            "Transit combo uses discrete Template 19 (baseInfo + multiProgressInfo only): " + t19Str);
        check(t19.getJSONObject("baseInfo").getInt("type") == 2 && t19.getJSONObject("picInfo").getInt("type") == 3,
            "Template 19 uses baseInfo(2) + picInfo(3)");
        JSONObject mp = t19.getJSONObject("multiProgressInfo");
        check(mp.getInt("points") >= 2 && mp.getInt("points") <= 4 && mp.getInt("progress") >= 0 && mp.getInt("progress") <= 100,
            "Template 19 multiProgressInfo has valid points & progress: " + mp);
        check(!t19.getJSONObject("param_island").getJSONObject("smallIslandArea").has("textInfo"),
            "Template 19 smallIslandArea has no textInfo");

        // (b) Template 4: Driving with route progress (0..100)
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry drvTel = NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "300米", "东长安街", "4.5公里", "12分钟", "18:30到达", "", 45);
        NavigationState drvProgState = NavigationPresentation.forMap(
            pkg, new NavigationState("前方 300 米右转进入东长安街", "剩余 4.5 公里 · 12 分钟", "300米右转",
                45, false, "right", "", NavMode.DRIVING), 1f);
        NavigationCardData drvProgCard = NavigationCardData.fromState(drvProgState, drvTel);
        String t4Str = HyperIslandPayload.buildParamJson(
            drvProgState, 3, drvProgCard, false, LiveActivityConfig.STYLE_PROGRESS).toString();
        check(t4Str.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "Template 4 JSON <= 3072 UTF-8 bytes");
        check(!t4Str.contains("isAutoProgress"), "Template 4 never emits undocumented isAutoProgress");
        JSONObject t4 = new JSONObject(t4Str).getJSONObject("param_v2");
        check(t4.has("baseInfo") && t4.has("progressInfo") && !t4.has("highlightInfo") && !t4.has("multiProgressInfo"),
            "Driving with progress uses discrete Template 4 (baseInfo + progressInfo only): " + t4Str);
        check(t4.getJSONObject("baseInfo").getInt("type") == 2 && t4.getJSONObject("picInfo").getInt("type") == 1,
            "Template 4 uses baseInfo(2) + picInfo(1)");
        JSONObject pi = t4.getJSONObject("progressInfo");
        check(pi.getInt("progress") == 45 && !pi.has("isAutoProgress") &&
            HyperIslandPayload.PIC_KEY_PROGRESS_FORWARD.equals(pi.getString("picForward")),
            "Template 4 progressInfo has progress=45, picForward, no isAutoProgress");

        // (c) Template 1: Driving/walking without route progress (progressPercent == -1)
        NavigationState drvNoProgState = NavigationPresentation.forMap(
            pkg, new NavigationState("前方 120 米左转进入公园路", "剩余 1.2 公里", "120米左转",
                -1, false, "left", "", NavMode.WALKING), 1f);
        NavigationCardData drvNoProgCard = NavigationCardData.fromState(drvNoProgState);
        String t1Str = HyperIslandPayload.buildParamJson(
            drvNoProgState, 3, drvNoProgCard, false, LiveActivityConfig.STYLE_PROGRESS).toString();
        JSONObject t1 = new JSONObject(t1Str).getJSONObject("param_v2");
        check(t1.has("baseInfo") && t1.has("picInfo") && !t1.has("highlightInfo") &&
            !t1.has("progressInfo") && !t1.has("multiProgressInfo"),
            "Walk without progress uses discrete Template 1: " + t1Str);
        check(t1.getJSONObject("baseInfo").getInt("type") == 1 && t1.getJSONObject("picInfo").getInt("type") == 3,
            "Template 1 uses baseInfo(1) + picInfo(3)");
        check(!t1.getJSONObject("param_island").getJSONObject("smallIslandArea").has("textInfo") &&
            t1.getJSONObject("param_island").getJSONObject("smallIslandArea").has("picInfo"),
            "Template 1 smallIslandArea uses picInfo without textInfo");

        // (d) Template 14-2: Traffic light countdown (active in both STYLE_RELAY and STYLE_PROGRESS)
        NavigationState lightState = NavigationPresentation.forMap(
            pkg, new NavigationState("前方 100 米直行", "红灯 18秒", "红灯18秒",
                -1, false, "straight", "红灯 18秒", NavMode.DRIVING, TransitStage.NONE,
                TrafficLightState.RED, 18, "", -1, false, NavigationNotificationParser.COLOR_RED), 1f);
        NavigationCardData lightCard = NavigationCardData.fromState(lightState);
        String t14Str = HyperIslandPayload.buildParamJson(lightState, 3, lightCard, false).toString();
        JSONObject t14 = new JSONObject(t14Str).getJSONObject("param_v2");
        check(t14.has("baseInfo") && t14.has("picInfo") && !t14.has("highlightInfo") &&
            !t14.has("progressInfo") && !t14.has("multiProgressInfo"),
            "Traffic light uses discrete Template 14-2: " + t14Str);
        check(t14.getJSONObject("picInfo").getInt("type") == 5 &&
            "18".equals(t14.getJSONObject("picInfo").getString("title")),
            "Template 14-2 picInfo(5) carries countdown seconds");

        // (e) 3072 UTF-8 byte hard ceiling enforcement under pathological long strings
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 600; i++) huge.append("超长路名信息");
        NavigationState hugeState = new NavigationState(
            huge.toString(), huge.toString(), "100米右转", 50, false, "right", huge.toString(), NavMode.DRIVING);
        NavigationCardData hugeCard = new NavigationCardData(
            "高德地图", "驾车", "100", "米", huge.toString(), huge.toString(), huge.toString(),
            "right", legs, 2, "100m右转", TransitStage.RIDING_TRANSIT, 50, NavMode.BUS);
        String boundedRelay = HyperIslandPayload.buildParamJson(
            hugeState, 3, hugeCard, false, LiveActivityConfig.STYLE_RELAY).toString();
        String boundedStandard = HyperIslandPayload.buildParamJson(
            hugeState, 3, hugeCard, false, LiveActivityConfig.STYLE_PROGRESS).toString();
        String boundedCustom = HyperIslandPayload.buildCustomParamJson(hugeState, hugeCard, false, true);
        check(boundedRelay.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "oversized relay param_v2 stays <= 3072 UTF-8 bytes: " + boundedRelay.getBytes(StandardCharsets.UTF_8).length);
        check(boundedStandard.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "oversized standard param_v2 stays <= 3072 UTF-8 bytes: " + boundedStandard.getBytes(StandardCharsets.UTF_8).length);
        check(boundedCustom.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "oversized custom param stays <= 3072 UTF-8 bytes: " + boundedCustom.getBytes(StandardCharsets.UTF_8).length);

        NavigationTelemetryHub.resetForTest();
    }

    private static void testLiveUpdateProgressPlanAndPromotionGuard() {
        String pkg = EmbeddedSettingsPolicy.AMAP;
        List<NavigationLeg> legs = Arrays.asList(
            new NavigationLeg(NavMode.WALKING, "350米"),
            new NavigationLeg(NavMode.METRO, "2号线"),
            new NavigationLeg(NavMode.WALKING, "180米"),
            new NavigationLeg(NavMode.BUS, "101路"),
            new NavigationLeg(NavMode.WALKING, "220米")
        );

        // 1. Multi-leg 5-stage ProgressPlan: segments sum to 100, colors match DONE / CURRENT / PENDING, 4 transfer points
        NavigationState busState = NavigationPresentation.forMap(
            pkg, new NavigationState("101路", "剩余 3 站", "剩3站", -1, false, "bus", "",
                NavMode.BUS, TransitStage.RIDING_TRANSIT), 1f);
        NavigationCardData busCard = new NavigationCardData(
            "高德地图", "乘坐 101 路", "3", "站", "后下车", "体育中心站下车", "下车后 · 步行 220 米",
            "bus", legs, 3, "剩3站下车", TransitStage.RIDING_TRANSIT, -1, NavMode.BUS);
        ProgressPlan comboPlan = LiveUpdateCompat.buildProgressPlan(busState, busCard);
        check(!comboPlan.indeterminate && comboPlan.segments.size() == 5, "5-leg combo emits 5 segments");
        int sum = 0;
        for (ProgressSegmentSpec seg : comboPlan.segments) sum += seg.length;
        check(sum == 100, "combo segments sum to 100, got " + sum);
        check(comboPlan.segments.get(0).color == NavigationSymbols.COLOR_RAIL_DONE_LINE &&
            comboPlan.segments.get(2).color == NavigationSymbols.COLOR_RAIL_DONE_LINE &&
            comboPlan.segments.get(3).color == NavigationSymbols.COLOR_RAIL_CURRENT_BG &&
            comboPlan.segments.get(4).color == NavigationSymbols.COLOR_RAIL_PENDING_LINE,
            "combo segment colors match DONE/CURRENT/PENDING palette");
        check(comboPlan.points.size() == 4, "5-leg combo emits 4 boundary transfer points");
        check(comboPlan.progress >= 60 && comboPlan.progress <= 80,
            "combo progress positioned inside active 4th leg: " + comboPlan.progress);

        // 2. Driving ProgressPlan with explicit progress & upcoming maneuver points
        NavigationState drvState = NavigationPresentation.forMap(
            pkg, new NavigationState("250米后右转", "剩余 3.2 公里", "250米右转", 40, false, "right", "", NavMode.DRIVING), 1f);
        NavigationCardData drvCard = NavigationCardData.fromState(drvState);
        ProgressPlan drvPlan = LiveUpdateCompat.buildProgressPlan(drvState, drvCard, new int[] { 20, 55, 78, 100 });
        check(!drvPlan.indeterminate && drvPlan.segments.size() == 2 &&
            drvPlan.segments.get(0).length == 40 && drvPlan.segments.get(1).length == 60,
            "driving 40% splits into 40+60 segments");
        check(drvPlan.points.size() == 2 && drvPlan.points.get(0).position == 55 && drvPlan.points.get(1).position == 78,
            "driving maneuver points keep only future positions in (progress+1)..99");

        // 3. Driving without route progress -> indeterminate 100-unit segment
        NavigationState unknownProg = NavigationPresentation.forMap(
            pkg, new NavigationState("250米后右转", "剩余未知", "250米右转", -1, false, "right", "", NavMode.DRIVING), 1f);
        ProgressPlan indPlan = LiveUpdateCompat.buildProgressPlan(unknownProg, NavigationCardData.fromState(unknownProg));
        check(indPlan.indeterminate && indPlan.segments.size() == 1 && indPlan.segments.get(0).length == 100,
            "unknown progress produces indeterminate 100-unit segment");

        // 4. LiveActivityPlatform.resolveRouteFromSnapshot user override behavior
        Snapshot hyperRoot = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, false, 3, true, false, false, true, true, true, 0, false, false, true, false);
        check(LiveActivityPlatform.resolveRouteFromSnapshot(hyperRoot, LiveActivityConfig.PLATFORM_OFF) == null,
            "PLATFORM_OFF resolves to null route");
        check(LiveActivityPlatform.resolveRouteFromSnapshot(hyperRoot, LiveActivityConfig.PLATFORM_HYPEROS)
                == RenderRoute.HYPEROS_CUSTOM_RV,
            "PLATFORM_HYPEROS with unlocked customFocus -> HYPEROS_CUSTOM_RV");
        check(LiveActivityPlatform.resolveRouteFromSnapshot(hyperRoot, LiveActivityConfig.PLATFORM_ANDROID_NATIVE)
                == RenderRoute.ANDROID_LIVE_UPDATE,
            "PLATFORM_ANDROID_NATIVE on API 36 -> ANDROID_LIVE_UPDATE");
        Snapshot embeddedCn = IslandCapability.probeForEnv(
            Vendor.HYPEROS, 36, true, 3, true, false, true, false, false, false, 0, false, false, true, false);
        check(LiveActivityPlatform.resolveRouteFromSnapshot(embeddedCn, LiveActivityConfig.PLATFORM_AUTO)
            == RenderRoute.ANDROID_LIVE_UPDATE, "focus whitelist alone cannot grant CN template authentication");
        check(LiveActivityPlatform.resolveRouteFromSnapshot(embeddedCn, LiveActivityConfig.PLATFORM_HYPEROS)
            == RenderRoute.HYPEROS_TEMPLATE_V2, "explicit Xiaomi test must remain a template request");
        Snapshot aosp34 = IslandCapability.probeForEnv(Vendor.AOSP_OTHER, 34, false);
        check(LiveActivityPlatform.resolveRouteFromSnapshot(aosp34, LiveActivityConfig.PLATFORM_ANDROID_NATIVE)
                == RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS,
            "PLATFORM_ANDROID_NATIVE on API 34 standalone -> NATIVE_CUSTOM_REMOTE_VIEWS");

        // 5. applyPromotedLiveUpdate strips MIUI focus keys & never attaches custom RemoteViews (promotion hygiene)
        Context sysCtx = obtainSystemContext();
        if (sysCtx != null) {
            Notification.Builder b = new Notification.Builder(sysCtx, "nav_promoted_test")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            Bundle dirty = new Bundle();
            dirty.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{}}");
            dirty.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM, "{}");
            b.setExtras(dirty);
            LiveUpdateCompat.applyPromotedLiveUpdate(sysCtx, b, busState, busCard);
            Notification built = b.build();
            check(built.contentView == null && built.bigContentView == null && built.headsUpContentView == null,
                "applyPromotedLiveUpdate MUST NOT attach custom RemoteViews");
            check(built.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                "applyPromotedLiveUpdate sets android.requestPromotedOngoing=true");
            String crit = built.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT);
            check(crit != null && !crit.isEmpty() && crit.codePointCount(0, crit.length()) <= 7,
                "applyPromotedLiveUpdate sets <=7-char shortCriticalText: " + crit);
            check(!built.extras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM) &&
                !built.extras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM),
                "applyPromotedLiveUpdate strips MIUI focus keys");
            check((built.flags & Notification.FLAG_ONGOING_EVENT) != 0 &&
                (built.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0,
                "applyPromotedLiveUpdate sets ongoing + onlyAlertOnce flags");
            check(!built.extras.getBoolean(Notification.EXTRA_COLORIZED, false),
                "applyPromotedLiveUpdate keeps colorized=false");

            // Also verify STYLE_PROGRESS promotion hygiene explicitly
            Notification.Builder bProg = new Notification.Builder(sysCtx, "nav_promoted_prog_test")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            Bundle dirtyProg = new Bundle();
            dirtyProg.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{}}");
            dirtyProg.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM, "{}");
            bProg.setExtras(dirtyProg);
            LiveUpdateCompat.applyPromotedLiveUpdate(
                sysCtx, bProg, busState, busCard, null, null, null, LiveActivityConfig.STYLE_PROGRESS);
            Notification builtProg = bProg.build();
            check(builtProg.contentView == null && builtProg.bigContentView == null && builtProg.headsUpContentView == null,
                "STYLE_PROGRESS applyPromotedLiveUpdate MUST NOT attach custom RemoteViews");
            check(builtProg.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                "STYLE_PROGRESS applyPromotedLiveUpdate sets android.requestPromotedOngoing=true");
            check(!builtProg.extras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM) &&
                !builtProg.extras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM),
                "STYLE_PROGRESS applyPromotedLiveUpdate strips MIUI focus keys");
            check(!builtProg.extras.getBoolean(Notification.EXTRA_COLORIZED, false),
                "STYLE_PROGRESS applyPromotedLiveUpdate keeps colorized=false");
        }
    }

    private static void testRelayStyleAndTemplates() throws Exception {
        // 1. LiveActivityConfig multi-style constants, normalization, labels, and default STYLE_RELAY
        check(LiveActivityConfig.STYLE_RELAY == 0 &&
            LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE == 1 &&
            LiveActivityConfig.STYLE_PROGRESS == 2 &&
            LiveActivityConfig.DEFAULT_ISLAND_STYLE == LiveActivityConfig.STYLE_RELAY,
            "LiveActivityConfig style enum constants");
        check(LiveActivityConfig.normalizeStyle(0) == LiveActivityConfig.STYLE_RELAY &&
            LiveActivityConfig.normalizeStyle(1) == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE &&
            LiveActivityConfig.normalizeStyle(2) == LiveActivityConfig.STYLE_PROGRESS &&
            LiveActivityConfig.normalizeStyle(-1) == LiveActivityConfig.STYLE_RELAY &&
            LiveActivityConfig.normalizeStyle(99) == LiveActivityConfig.STYLE_RELAY,
            "LiveActivityConfig.normalizeStyle clamps out-of-range values to STYLE_RELAY");
        String l0 = LiveActivityConfig.styleLabel(LiveActivityConfig.STYLE_RELAY);
        String l1 = LiveActivityConfig.styleLabel(LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE);
        String l2 = LiveActivityConfig.styleLabel(LiveActivityConfig.STYLE_PROGRESS);
        check(!l0.isEmpty() && !l1.isEmpty() && !l2.isEmpty() &&
            !l0.equals(l1) && !l1.equals(l2) && !l0.equals(l2),
            "distinct non-empty style labels: " + l0 + " / " + l1 + " / " + l2);
        check(!LiveActivityConfig.styleDescription(LiveActivityConfig.STYLE_RELAY).isEmpty() &&
            !LiveActivityConfig.styleDescription(LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE).isEmpty() &&
            !LiveActivityConfig.styleDescription(LiveActivityConfig.STYLE_PROGRESS).isEmpty(),
            "non-empty style descriptions");
        check(LiveActivityConfig.islandStyle() == LiveActivityConfig.STYLE_RELAY,
            "default islandStyle() is STYLE_RELAY");

        // 2. Xiaomi Relay Template 14-2 (5-stage Metro riding with next-step transfer "转 101 路")
        NavigationTelemetryHub.resetForTest();
        String pkg = EmbeddedSettingsPolicy.AMAP;
        List<NavigationLeg> legs = Arrays.asList(
            new NavigationLeg(NavMode.WALKING, "350米"),
            new NavigationLeg(NavMode.METRO, "2号线"),
            new NavigationLeg(NavMode.WALKING, "180米"),
            new NavigationLeg(NavMode.BUS, "101路"),
            new NavigationLeg(NavMode.WALKING, "220米")
        );
        NavigationTelemetry metroTel = NavigationTelemetryHub.updateTransit(
            pkg, NavMode.MIXED, TransitStage.RIDING_TRANSIT, "2号线", "", "中山站", "人民公园站",
            3, "", false, "", "", "4.2公里", "11分钟", "", 40, false, 1000L, legs, 1);
        NavigationState metroState = NavigationPresentation.forMap(
            pkg, new NavigationState("地铁 2 号线", "人民公园站下车 · 剩余 3 站", "剩3站",
                40, false, "metro", "", NavMode.MIXED, TransitStage.RIDING_TRANSIT), 1f);
        NavigationCardData metroCard = NavigationCardData.fromState(metroState, metroTel);
        NavigationCardData.RelayPresentation metroRelay =
            NavigationCardData.toRelayPresentation(metroCard, metroState, metroTel);
        check(metroRelay.getHasNext() && "转 101 路".equals(metroRelay.getNextText()),
            "metro relay hasNext=true with 转 101 路");

        String relay142Str = HyperIslandPayload.buildRelayParamJson(metroState, 3, metroCard, metroRelay, true).toString();
        check(relay142Str.getBytes(StandardCharsets.UTF_8).length <= HyperIslandPayload.MAX_FOCUS_PARAM_BYTES,
            "Relay Template 14-2 JSON <= 3072 UTF-8 bytes");
        JSONObject relay142 = new JSONObject(relay142Str).getJSONObject("param_v2");
        check(relay142.has("iconTextInfo") && relay142.has("picInfo") &&
            !relay142.has("baseInfo") && !relay142.has("progressInfo") &&
            !relay142.has("multiProgressInfo") && !relay142.has("highlightInfo"),
            "Relay Template 14-2 uses iconTextInfo + picInfo only: " + relay142Str);
        JSONObject iti142 = relay142.getJSONObject("iconTextInfo");
        JSONObject anim142 = iti142.getJSONObject("animIconInfo");
        check("人民公园站下车".equals(iti142.getString("title")) &&
            "还有 3 站".equals(iti142.getString("content")) &&
            HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(anim142.getString("src")) &&
            HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(anim142.getString("srcDark")) &&
            !anim142.has("type"),
            "Relay Template 14-2 iconTextInfo trims compound subtitle to prevent right-side ellipsis and omits animIconInfo.type: " + iti142);
        JSONObject pic142 = relay142.getJSONObject("picInfo");
        check(pic142.getInt("type") == 5 &&
            "转 101 路".equals(pic142.getString("title")) &&
            HyperIslandPayload.COLOR_RELAY_HIGHLIGHT.equals(pic142.getString("colorTitleDark")) &&
            HyperIslandPayload.PIC_KEY_RELAY_NEXT.equals(pic142.getString("pic")) &&
            HyperIslandPayload.PIC_KEY_RELAY_NEXT.equals(pic142.getString("picDark")),
            "Relay Template 14-2 picInfo(5) carries lavender nextText and PIC_KEY_RELAY_NEXT: " + pic142);
        JSONObject island142 = relay142.getJSONObject("param_island");
        check(HyperIslandPayload.COLOR_RELAY_HIGHLIGHT.equals(island142.getString("highlightColor")) &&
            "3站换乘".equals(island142.getJSONObject("bigIslandArea").getJSONObject("textInfo").getString("title")) &&
            HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(
                island142.getJSONObject("bigIslandArea").getJSONObject("imageTextInfoLeft")
                    .getJSONObject("picInfo").getString("pic")) &&
            !island142.getJSONObject("smallIslandArea").has("textInfo") &&
            HyperIslandPayload.PIC_KEY_RELAY_MARK.equals(
                island142.getJSONObject("smallIslandArea").getJSONObject("picInfo").getString("pic")),
            "Relay param_island uses #C4ABFF highlight and omits smallIslandArea.textInfo: " + island142);
        check(relay142.getBoolean("enableFloat") && relay142.getBoolean("islandFirstFloat") &&
            !relay142.getBoolean("reopen") &&
            relay142.getInt("timeout") == HyperIslandPayload.CUSTOM_TIMEOUT_MINUTES,
            "Relay Template 14-2 firstFrame float flags & 30m timeout");

        // Default buildParamJson() (without 5th arg) also delegates to Relay Template 14-2
        JSONObject defaultMetro = HyperIslandPayload.buildParamJson(metroState, 3, metroCard, false)
            .getJSONObject("param_v2");
        check(defaultMetro.has("iconTextInfo") && defaultMetro.has("picInfo") &&
            !defaultMetro.getBoolean("enableFloat") && !defaultMetro.getBoolean("islandFirstFloat"),
            "default buildParamJson routes to Relay Template 14-2 with anti-flicker flags");

        Bundle pics142 = HyperIslandPayload.buildRelayPicsBundle(metroCard, metroRelay);
        check(pics142.containsKey(HyperIslandPayload.PIC_KEY_RELAY_MARK) &&
            pics142.containsKey(HyperIslandPayload.PIC_KEY_RELAY_NEXT),
            "buildRelayPicsBundle attaches both PIC_KEY_RELAY_MARK and PIC_KEY_RELAY_NEXT when hasNext=true");

        // 3. Xiaomi Relay Template 14-1 (sparse driving without followingTurn -> hasNext=false omits picInfo)
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry sparseTel = NavigationTelemetryHub.updateDriving(
            pkg, "右转", "right", "120米", "滨江路", "2.1公里", "6分钟", "");
        NavigationState sparseState = NavigationPresentation.forMap(
            pkg, new NavigationState("120米后右转进入滨江路", "剩余 2.1 公里 · 6 分钟", "120米右转",
                -1, false, "right", "", NavMode.DRIVING), 1f);
        NavigationCardData sparseCard = NavigationCardData.fromState(sparseState, sparseTel);
        NavigationCardData.RelayPresentation sparseRelay =
            NavigationCardData.toRelayPresentation(sparseCard, sparseState, sparseTel);
        check(!sparseRelay.getHasNext(), "sparse driving hasNext=false");

        String relay141Str = HyperIslandPayload.buildRelayParamJson(sparseState, 3, sparseCard, sparseRelay, false).toString();
        JSONObject relay141 = new JSONObject(relay141Str).getJSONObject("param_v2");
        check(relay141.has("iconTextInfo") && !relay141.has("picInfo") &&
            !relay141.has("baseInfo") && !relay141.has("progressInfo"),
            "Relay Template 14-1 omits picInfo completely when !hasNext: " + relay141Str);
        Bundle pics141 = HyperIslandPayload.buildRelayPicsBundle(sparseCard, sparseRelay);
        check(pics141.containsKey(HyperIslandPayload.PIC_KEY_RELAY_MARK) &&
            !pics141.containsKey(HyperIslandPayload.PIC_KEY_RELAY_NEXT),
            "buildRelayPicsBundle omits PIC_KEY_RELAY_NEXT when !hasNext");

        // 4. applyRelayTemplate & LiveUpdateCompat.applyPromotedRelay end-to-end on system Context
        Context sysCtx = obtainSystemContext();
        if (sysCtx != null) {
            Bundle relayExtras = new Bundle();
            relayExtras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM, "{}");
            relayExtras.putBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true);
            relayExtras.putString(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS, "stale");
            relayExtras.putString(HyperIslandPayload.EXTRA_FOCUS_RV, "stale");
            Notification.Builder b142 = new Notification.Builder(sysCtx, "nav_relay_test")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            check(HyperIslandPayload.applyRelayTemplate(sysCtx, b142, relayExtras, metroState, metroCard, true, metroRelay),
                "applyRelayTemplate succeeds for Template 14-2");
            check(!relayExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM) &&
                !relayExtras.containsKey(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING) &&
                !relayExtras.containsKey(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS) &&
                !relayExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_RV),
                "applyRelayTemplate strips conflicting custom/promoted/progress keys");
            check(relayExtras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM) &&
                relayExtras.getBoolean(HyperIslandPayload.EXTRA_ENABLE_FLOAT, false) &&
                relayExtras.getBoolean(HyperIslandPayload.EXTRA_ISLAND_FIRST_FLOAT, false) &&
                !relayExtras.getBoolean(HyperIslandPayload.EXTRA_ISLAND_UPDATE_NO_FLOAT, true) &&
                relayExtras.getBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, false),
                "applyRelayTemplate writes param & first-frame anti-flicker flags");
            Bundle appliedPics142 = relayExtras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
            check(appliedPics142 != null &&
                appliedPics142.containsKey(HyperIslandPayload.PIC_KEY_RELAY_MARK) &&
                appliedPics142.containsKey(HyperIslandPayload.PIC_KEY_RELAY_NEXT),
                "applyRelayTemplate attaches mark + next pics for 14-2");

            // Transition same Bundle to Template 14-1 (!hasNext): must remove stale PIC_KEY_RELAY_NEXT
            Notification.Builder b141 = new Notification.Builder(sysCtx, "nav_relay_test")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            check(HyperIslandPayload.applyRelayTemplate(sysCtx, b141, relayExtras, sparseState, sparseCard, false, sparseRelay),
                "applyRelayTemplate succeeds for Template 14-1");
            Bundle appliedPics141 = relayExtras.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS);
            check(appliedPics141 != null &&
                appliedPics141.containsKey(HyperIslandPayload.PIC_KEY_RELAY_MARK) &&
                !appliedPics141.containsKey(HyperIslandPayload.PIC_KEY_RELAY_NEXT),
                "applyRelayTemplate removes stale PIC_KEY_RELAY_NEXT when transitioning to 14-1");
            check(!relayExtras.getBoolean(HyperIslandPayload.EXTRA_ENABLE_FLOAT, true) &&
                !relayExtras.getBoolean(HyperIslandPayload.EXTRA_ISLAND_FIRST_FLOAT, true) &&
                relayExtras.getBoolean(HyperIslandPayload.EXTRA_ISLAND_UPDATE_NO_FLOAT, false),
                "applyRelayTemplate sets update-frame anti-flicker flags");

            // Android 16 Relay (hasNext=true -> BigTextStyle with 下一步 · 转 101 路)
            Notification.Builder a16Next = new Notification.Builder(sysCtx, "nav_a16_relay")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            Bundle dirtyA16 = new Bundle();
            dirtyA16.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, "{\"param_v2\":{}}");
            dirtyA16.putString(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS, "stale");
            a16Next.setExtras(dirtyA16);
            boolean bigTextAttached = LiveUpdateCompat.applyPromotedRelay(sysCtx, a16Next, metroState, metroCard, metroRelay);
            check(bigTextAttached, "applyPromotedRelay returns true (BigTextStyle) when hasNext=true");
            Notification nA16Next = a16Next.build();
            check(nA16Next.color == NavigationArtwork.COLOR_RELAY_ACCENT,
                "Android 16 Relay accent color == #C4ABFF");
            check(!nA16Next.extras.getBoolean(Notification.EXTRA_COLORIZED, false),
                "Android 16 Relay keeps colorized=false");
            check(nA16Next.contentView == null && nA16Next.bigContentView == null && nA16Next.headsUpContentView == null,
                "Android 16 Relay attaches zero RemoteViews");
            check(!nA16Next.extras.containsKey(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS) &&
                !nA16Next.extras.containsKey(HyperIslandPayload.EXTRA_FOCUS_PARAM),
                "Android 16 Relay strips progressSegments and MIUI focus keys");
            check(!nA16Next.extras.getBoolean(Notification.EXTRA_SHOW_WHEN, true),
                "Android 16 Relay hides timestamp (EXTRA_SHOW_WHEN=false)");
            check(nA16Next.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                "Android 16 Relay sets android.requestPromotedOngoing=true");
            String critNext = nA16Next.extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT);
            check(critNext != null && !critNext.isEmpty() && critNext.codePointCount(0, critNext.length()) <= 6,
                "Android 16 Relay shortCriticalText <= 6 code points: " + critNext);
            String tplNext = nA16Next.extras.getString(Notification.EXTRA_TEMPLATE);
            CharSequence bigTxt = nA16Next.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
            check(tplNext != null && tplNext.contains("BigTextStyle"),
                "Android 16 Relay with hasNext uses BigTextStyle: " + tplNext);
            check(bigTxt != null && bigTxt.toString().contains("下一步") && bigTxt.toString().contains("转 101 路"),
                "Android 16 Relay BigText carries 下一步 · 转 101 路: " + bigTxt);

            // Android 16 Relay (hasNext=false -> clean Standard promoted layout, no BigTextStyle/ProgressStyle)
            Notification.Builder a16Std = new Notification.Builder(sysCtx, "nav_a16_relay")
                .setSmallIcon(android.R.drawable.ic_menu_compass);
            boolean stdBigText = LiveUpdateCompat.applyPromotedRelay(sysCtx, a16Std, sparseState, sparseCard, sparseRelay);
            check(!stdBigText, "applyPromotedRelay returns false (Standard) when !hasNext");
            Notification nA16Std = a16Std.build();
            String tplStd = nA16Std.extras.getString(Notification.EXTRA_TEMPLATE);
            check(tplStd == null || (!tplStd.contains("BigTextStyle") && !tplStd.contains("ProgressStyle")),
                "Android 16 Relay without hasNext uses clean Standard template: " + tplStd);
            check(nA16Std.color == NavigationArtwork.COLOR_RELAY_ACCENT &&
                !nA16Std.extras.getBoolean(Notification.EXTRA_SHOW_WHEN, true) &&
                nA16Std.extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false) &&
                nA16Std.contentView == null && nA16Std.bigContentView == null && nA16Std.headsUpContentView == null &&
                !nA16Std.extras.containsKey(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS),
                "Android 16 Standard Relay preserves lavender accent & strict promotion hygiene");
        }

        NavigationTelemetryHub.resetForTest();
    }

    public static void main(String[] args) throws Exception {
        testIslandCapabilityMatrix();
        testColorOsFluidCloudAdapter();
        testSystemUiCrashGuard();
        testAntiFlickerAndStationarySignatures();
        testHyperIslandCustomAndDiscreteTemplates();
        testLiveUpdateProgressPlanAndPromotionGuard();
        testRelayStyleAndTemplates();
        System.out.println("PASS IslandRefactorTest checks=" + checks);
    }
}
