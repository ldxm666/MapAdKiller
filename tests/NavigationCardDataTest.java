package org.navkit.core;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import kotlin.ranges.IntRange;
import org.navkit.core.NavigationNotificationParser.NavigationState;

/** Exercise only the compact relay payload and display values, without a map, view or location. */
public final class NavigationCardDataTest {
    private static int checks;
    private static final String AMAP = EmbeddedSettingsPolicy.AMAP;
    private static final List<NavigationLeg> LEGS = Arrays.asList(
        new NavigationLeg(NavMode.WALKING, "350米"),
        new NavigationLeg(NavMode.METRO, "2号线"),
        new NavigationLeg(NavMode.WALKING, "180米"),
        new NavigationLeg(NavMode.BUS, "101路"),
        new NavigationLeg(NavMode.WALKING, "220米"));

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }

    private static NavigationState state(String pkg, NavMode mode, String title, String icon) {
        return NavigationPresentation.forMap(pkg,
            new NavigationState(title, "", "64米右转", -1, false, icon, "", mode), 1f);
    }

    private static NavigationCardData card(NavigationTelemetry input, NavigationState state) {
        Bundle payload = new Bundle();
        NavigationCardData.write(payload, input);
        for (String key : payload.keySet()) {
            Object value = payload.get(key);
            check(value instanceof String || value instanceof Integer || value instanceof Boolean ||
                value instanceof String[], "plain data only " + key);
        }
        payload.putString("sourceName", "incorrect map");
        payload.putString("chip", "incorrect chip");
        NavigationCardData result = NavigationCardData.read(payload, state);
        check(state.sourceName.equals(result.getSource()) && state.chipText.equals(result.getChip()),
            "source and chip come exclusively from the presented state");
        return result;
    }

    private static NavigationCardData journey(TransitStage stage, int index, String step,
            String target, String next, int stops, String hint) {
        NavigationTelemetryHub.resetForTest();
        String line = index == 1 || index == 0 ? "2号线" : index == 4 ? "" : "101路";
        NavigationTelemetry t = NavigationTelemetryHub.updateTransit(AMAP, NavMode.MIXED, stage,
            line, stage == TransitStage.WAITING_ARRIVAL ? "公园东站" : "", next, target, stops, "",
            false, hint, step, "", "", "", -1, false, 100L, LEGS, index);
        return card(t, state(AMAP, NavMode.MIXED, "组合出行", t.modeIconKey));
    }

    public static void main(String[] args) {
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry driving = NavigationTelemetryHub.updateDriving(AMAP, "右转", "right",
            "64米", "无名道路", "8.1公里", "23分钟", "预计15:45到达");
        NavigationCardData car = card(driving, state(AMAP, NavMode.DRIVING, "64米后右转", "right"));
        check(car.getSource().equals("高德地图") && car.getMode().equals("驾车") &&
            car.getMetric().equals("64") && car.getUnit().equals("米后") &&
            car.getInstruction().equals("右转") && car.getSymbol().equals("right") &&
            car.getRoad().equals("无名道路"), "driving instruction");
        check(car.getDetail().equals("剩余 8.1 公里 · 约 23 分钟") && car.getLegs().isEmpty() &&
            car.getCurrentLeg() == -1, "driving summary and no fabricated route");

        for (NavMode mode : new NavMode[] { NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE }) {
            NavigationTelemetry t = NavigationTelemetryHub.updateWalkBike(AMAP, mode,
                "向左前方行驶", "left", "1.2km", "湖心大道");
            NavigationCardData active = card(t, state(EmbeddedSettingsPolicy.BAIDU, mode,
                "1.2km后向左前方行驶", "left"));
            check(active.getMode().equals(mode.label) && active.getSource().equals("百度地图") &&
                active.getInstruction().equals("向左前方行驶") && active.getSymbol().equals("slight_left")
                && active.getMetric().equals("1.2") && active.getUnit().equals("公里后"),
                "walking and riding preserve slight turns " + mode);
        }

        NavigationCardData first = journey(TransitStage.WALK_TO_STATION, 0, "350米", "地铁站 A 口", "", -1, "");
        check(first.getMetric().equals("350") && first.getInstruction().equals("后进站") &&
            first.getDetail().equals("下一段 · 地铁 2 号线") && first.getRoad().equals("前往 地铁站 A 口"),
            "connector to metro");
        NavigationCardData metro = journey(TransitStage.RIDING_TRANSIT, 1, "", "人民公园站", "中山站", 3, "");
        check(metro.getSymbol().equals("metro") && metro.getMode().equals("地铁 2 号线") &&
            metro.getRoad().equals("人民公园站下车") && metro.getMetric().equals("3"), "metro alighting");
        NavigationCardData transfer = journey(TransitStage.TRANSFER, 2, "180米", "", "", -1, "出 B 口，前往公交站");
        check(transfer.getMode().equals("步行换乘") && transfer.getSymbol().equals("walk") &&
            transfer.getRoad().equals("出 B 口，前往公交站") && transfer.getMetric().equals("180"),
            "transfer uses its own segment");
        NavigationCardData wait = journey(TransitStage.WAITING_ARRIVAL, 3, "", "体育中心站", "", -1, "");
        check(wait.getMetric().equals("101") && wait.getUnit().equals("路") &&
            wait.getInstruction().equals("候车中") && wait.getRoad().equals("在 公园东站上车") &&
            wait.getDetail().isEmpty(), "boarding stop and no guessed wait time");
        NavigationCardData bus = journey(TransitStage.RIDING_TRANSIT, 3, "", "体育中心站", "体育馆站", 2, "");
        check(bus.getMode().equals("乘坐 101 路") && bus.getSymbol().equals("bus") &&
            bus.getMetric().equals("2") && bus.getUnit().equals("站") &&
            bus.getInstruction().equals("后下车") && bus.getRoad().equals("体育中心站下车") &&
            bus.getDetail().equals("下车后 · 步行 220 米"), "bus instruction and next connector");
        check(bus.getCurrentLeg() == 3 && LEGS.equals(bus.getLegs()), "complete trip and true current segment");
        NavigationCardData none = journey(TransitStage.RIDING_TRANSIT, 3, "", "", "体育馆站", -1, "");
        check(none.getMetric().isEmpty() && none.getInstruction().equals("下一站") &&
            none.getRoad().equals("体育馆站"), "unknown remaining stops are not zero");
        NavigationCardData alight = journey(TransitStage.RIDING_TRANSIT, 3, "", "体育中心站", "", 0, "");
        check(alight.getMetric().isEmpty() && alight.getInstruction().equals("请下车"), "zero stops");
        NavigationCardData last = journey(TransitStage.WALK_TO_DESTINATION, 4, "220米", "", "", -1, "");
        check(last.getMode().equals("步行到终点") && last.getCurrentLeg()==4 && last.getSymbol().equals("arrive")
            && last.getRoad().isEmpty() && last.getMetric().equals("220"), "last leg has no stale stop");

        NavigationState raw = state(EmbeddedSettingsPolicy.TENCENT, NavMode.DRIVING, "前方 120米后右转进入春晖路", "right");
        NavigationCardData fallback = card(null, raw);
        check(fallback.getMetric().equals("120") && fallback.getUnit().equals("米后") &&
            fallback.getRoad().equals("春晖路") &&
            fallback.getInstruction().equals("右转") && fallback.getSource().equals("腾讯地图"),
            "notification-only guidance");
        NavigationCardData summary = card(null, state(AMAP, NavMode.DRIVING, "剩余5.2公里", "drive"));
        check(summary.getMetric().isEmpty() && summary.getRoad().isEmpty(), "trip distance is not a turn");
        NavigationCardData cruise = card(null, state(AMAP, NavMode.CRUISE, "前方缓行", "cruise"));
        check(cruise.getInstruction().equals("前方缓行") && cruise.getSymbol().equals("cruise"),
            "cruise text is not a distance prefix");
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry along = NavigationTelemetryHub.updateWalkBike(AMAP, NavMode.WALKING,
            "", "walk", "120米", "体育路");
        NavigationCardData walk = card(along, state(AMAP, NavMode.WALKING, "沿体育路步行", "walk"));
        check(walk.getInstruction().isEmpty() && walk.getMetric().equals("120") &&
            walk.getRoad().equals("体育路"), "no fabricated turn from road or mode");
        Bundle signal = new Bundle();
        signal.putString("signal", "light_red");
        signal.putInt("seconds", 17);
        NavigationCardData light = NavigationCardData.read(signal, summaryState());
        check(light.getMetric().equals("17") && light.getUnit().equals("秒") &&
            light.getSymbol().equals("light_red"), "live signal is distinct from a turn distance");
        Bundle malformed = new Bundle();
        malformed.putStringArray("card.legs", new String[]{"WALKING|", "UNKNOWN_TYPE|bad"});
        malformed.putInt("card.index", 9);
        malformed.putString("card.road", "31.23456,121.34567");
        NavigationCardData invalid = NavigationCardData.read(malformed, summaryState());
        check(invalid.getCurrentLeg()==-1 && invalid.getLegs().isEmpty() && invalid.getRoad().isEmpty(),
            "bad route and coordinates omitted");
        NavigationTelemetry oversized = NavigationTelemetryHub.updateTransit(AMAP, NavMode.MIXED,
            TransitStage.RIDING_TRANSIT, "", "", "", "", -1, "", false, "", "", "", "", "",
            -1, true, 200L, Collections.nCopies(100, LEGS.get(3)), 99);
        NavigationCardData capped = card(oversized, state(AMAP, NavMode.MIXED, "组合出行", "bus"));
        check(capped.getLegs().isEmpty() && capped.getCurrentLeg()==-1, "never renumber a truncated trip");

        testUnifiedCardHelpersAndExtras(car, first, metro, wait, bus);
        testSymbolsAndArtworkCache(bus, car);
        testRelayPresentationAndArtwork(car, metro, bus, alight);

        NavigationTelemetryHub.resetForTest();
        System.out.println("PASS NavigationCardDataTest checks="+checks);
    }

    private static void testUnifiedCardHelpersAndExtras(
            NavigationCardData car,
            NavigationCardData first,
            NavigationCardData metro,
            NavigationCardData wait,
            NavigationCardData bus) {
        // CardDensity enum sanity
        check(CardDensity.values().length == 3 &&
            CardDensity.valueOf("EXPANDED") == CardDensity.EXPANDED &&
            CardDensity.valueOf("LIMITED") == CardDensity.LIMITED &&
            CardDensity.valueOf("COLLAPSED") == CardDensity.COLLAPSED,
            "CardDensity exposes EXPANDED/LIMITED/COLLAPSED");

        // Brand/source labels & timeline flags
        check("高德".equals(car.getSourceShortName()), "sourceShortName strips 地图: " + car.getSourceShortName());
        check("高德地图 · 驾车".equals(car.getSourceLabel()), "sourceLabel: " + car.getSourceLabel());
        check(!car.getHasTimelineRail() && !car.isTransitOrCombo(), "driving card has no timeline rail");
        check("高德地图 · 驾车".equals(car.headerText(false)) && "高德 · 驾车".equals(car.headerText(true)),
            "driving headerText compact vs full");

        check(metro.getHasTimelineRail() && metro.isTransitOrCombo(), "metro multi-leg card has timeline rail");
        check("高德地图 · 地铁 2 号线 · 第 2 / 5 段".equals(metro.headerText(false)),
            "metro full headerText: " + metro.headerText(false));
        check("高德 · 地铁 2 号线 · 第 2 / 5 段".equals(metro.headerText(true)),
            "metro compact headerText: " + metro.headerText(true));

        // Concise pill chips (<= 7 chars core)
        check("剩3站下车".equals(metro.pillChip(false)) && metro.pillChip(false).length() <= 7,
            "metro riding pillChip: " + metro.pillChip(false));
        check("101路候车".equals(wait.pillChip(false)) && wait.pillChip(false).length() <= 7,
            "bus waiting pillChip: " + wait.pillChip(false));
        check("步行350m".equals(first.pillChip(false)) && first.pillChip(false).length() <= 7,
            "walk-to-station pillChip: " + first.pillChip(false));
        check("64m右转".equals(car.pillChip(false)) && car.pillChip(false).length() <= 7,
            "driving pillChip: " + car.pillChip(false));
        check("高德·64m右转".equals(car.pillChip(true)),
            "driving pillChip with source: " + car.pillChip(true));

        // Deterministic contentSignature & pillSignature
        NavigationTelemetryHub.resetForTest();
        NavigationCardData carClone = NavigationCardData.fromState(
            state(AMAP, NavMode.DRIVING, "64米后右转", "right"),
            NavigationTelemetryHub.updateDriving(AMAP, "右转", "right",
                "64米", "无名道路", "8.1公里", "23分钟", "预计15:45到达"));
        check(car.contentSignature().equals(carClone.contentSignature()),
            "identical navigation state yields identical contentSignature");
        check(car.pillSignature().equals(carClone.pillSignature()),
            "identical navigation state yields identical pillSignature");
        check(!car.contentSignature().equals(bus.contentSignature()),
            "distinct states yield distinct contentSignature");

        NavigationCardData roadOnlyChanged = new NavigationCardData(
            car.getSource(), car.getMode(), car.getMetric(), car.getUnit(), car.getInstruction(),
            "长安街", car.getDetail(), car.getSymbol(), car.getLegs(), car.getCurrentLeg(),
            car.getChip(), car.getStage(), car.getProgressPercent(), car.getNavMode(),
            car.getAccentColorHex(), car.getPartialSegmentOnly());
        check(!car.contentSignature().equals(roadOnlyChanged.contentSignature()),
            "road change updates contentSignature");
        check(car.pillSignature().equals(roadOnlyChanged.pillSignature()),
            "road-only change preserves pillSignature");

        // Notification extras round-trip (nk.island.card.*, strictly zero Parcelables)
        Bundle notifExtras = new Bundle();
        notifExtras.putString("unrelated.key", "keep");
        NavigationCardData.writeToNotificationExtras(notifExtras, bus);
        int prefixedCount = 0;
        for (String key : notifExtras.keySet()) {
            if (key != null && key.startsWith(NavigationCardData.EXTRA_PREFIX)) {
                prefixedCount++;
                Object v = notifExtras.get(key);
                check(v instanceof String || v instanceof Integer || v instanceof Boolean || v instanceof String[],
                    "notification extras key " + key + " must be primitive/String/String[] only");
            }
        }
        check(prefixedCount >= 14, "wrote nk.island.card.* schema keys: " + prefixedCount);

        NavigationCardData roundTripped = NavigationCardData.readFromNotificationExtras(notifExtras);
        check(roundTripped != null, "readFromNotificationExtras parses valid bundle");
        check(bus.getSource().equals(roundTripped.getSource()) &&
            bus.getMode().equals(roundTripped.getMode()) &&
            bus.getMetric().equals(roundTripped.getMetric()) &&
            bus.getUnit().equals(roundTripped.getUnit()) &&
            bus.getInstruction().equals(roundTripped.getInstruction()) &&
            bus.getRoad().equals(roundTripped.getRoad()) &&
            bus.getDetail().equals(roundTripped.getDetail()) &&
            bus.getSymbol().equals(roundTripped.getSymbol()) &&
            bus.getStage() == roundTripped.getStage() &&
            bus.getCurrentLeg() == roundTripped.getCurrentLeg() &&
            bus.getLegs().equals(roundTripped.getLegs()) &&
            bus.contentSignature().equals(roundTripped.contentSignature()),
            "nk.island.card.* round-trip preserves all card fields and signature");

        NavigationCardData.clearNotificationExtras(notifExtras);
        check(NavigationCardData.readFromNotificationExtras(notifExtras) == null,
            "clearNotificationExtras removes all nk.island.card.* keys");
        check("keep".equals(notifExtras.getString("unrelated.key")),
            "clearNotificationExtras preserves unrelated notification extras");

        // Malformed / empty notification extras rejected cleanly
        check(NavigationCardData.readFromNotificationExtras(null) == null, "null extras returns null");
        check(NavigationCardData.readFromNotificationExtras(new Bundle()) == null, "empty extras returns null");
        Bundle badVersion = new Bundle();
        badVersion.putInt(NavigationCardData.EXTRA_PREFIX + "v", 0);
        badVersion.putString(NavigationCardData.EXTRA_PREFIX + "source", "高德地图");
        check(NavigationCardData.readFromNotificationExtras(badVersion) == null, "version=0 rejected");
        Bundle emptyFields = new Bundle();
        emptyFields.putInt(NavigationCardData.EXTRA_PREFIX + "v", 1);
        check(NavigationCardData.readFromNotificationExtras(emptyFields) == null, "blank fields rejected");
    }

    private static void testSymbolsAndArtworkCache(NavigationCardData bus, NavigationCardData car) {
        // NavigationSymbols leg helpers & visible window
        check(NavigationSymbols.isTurnKey("left") && NavigationSymbols.isTurnKey("slight_right") &&
            NavigationSymbols.isTurnKey("uturn") && NavigationSymbols.isTurnKey("roundabout") &&
            !NavigationSymbols.isTurnKey("bus") && !NavigationSymbols.isTurnKey("metro"),
            "isTurnKey classifies turn vs mode symbols");
        check("metro".equals(NavigationSymbols.symbolKeyForLeg(LEGS.get(1))), "metro leg symbol");
        check("walk".equals(NavigationSymbols.symbolKeyForLeg(LEGS.get(2), NavMode.METRO, NavMode.BUS)),
            "walking connector symbol");
        check("2号线".equals(NavigationSymbols.labelForLeg(new NavigationLeg(NavMode.METRO, "地铁2号线"))),
            "metro leg label strips 地铁 prefix");
        check("换乘".equals(NavigationSymbols.labelForLeg(LEGS.get(2), NavMode.METRO, NavMode.BUS)),
            "walking between metro and bus labels as 换乘");
        check("步行".equals(NavigationSymbols.labelForLeg(LEGS.get(0), null, NavMode.METRO)),
            "initial walking leg labels as 步行");

        IntRange emptyWin = NavigationSymbols.visibleLegWindow(Collections.emptyList(), 0, 5);
        check(emptyWin.isEmpty(), "empty legs yields empty window");
        IntRange exact5 = NavigationSymbols.visibleLegWindow(LEGS, 3, 5);
        check(exact5.getFirst() == 0 && exact5.getLast() == 4, "5 legs fits in 5-slot window");
        IntRange limStart = NavigationSymbols.visibleLegWindow(LEGS, 0, 3);
        check(limStart.getFirst() == 0 && limStart.getLast() == 2, "limited window at start");
        IntRange limMid = NavigationSymbols.visibleLegWindow(LEGS, 2, 3);
        check(limMid.getFirst() == 1 && limMid.getLast() == 3, "limited window centered on mid");
        IntRange limEnd = NavigationSymbols.visibleLegWindow(LEGS, 4, 3);
        check(limEnd.getFirst() == 2 && limEnd.getLast() == 4, "limited window clamped at end");

        // Direct Canvas drawGlowingHeroIcon & drawStageBadge
        Bitmap heroCanvasBmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        NavigationSymbols.drawGlowingHeroIcon(new Canvas(heroCanvasBmp), "bus", 48f, 48f, 96f);
        check(hasNonTransparentPixel(heroCanvasBmp), "drawGlowingHeroIcon draws visible pixels");

        Bitmap stageCanvasBmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
        NavigationSymbols.drawStageBadge(
            new Canvas(stageCanvasBmp), "metro", 24f, 24f, 18f, NavigationSymbols.StageBadgeState.CURRENT);
        check(hasNonTransparentPixel(stageCanvasBmp), "drawStageBadge draws visible pixels");

        // NavigationArtwork LRU cache identity reuse & visual distinctness
        NavigationArtwork.clearCache();
        Bitmap bg1 = NavigationArtwork.cardBackground(200, 100, 16f);
        Bitmap bg2 = NavigationArtwork.cardBackground(200, 100, 16f);
        check(bg1 != null && bg1.getWidth() == 200 && bg1.getHeight() == 100,
            "cardBackground renders requested 200x100 bitmap");
        check(bg1 == bg2, "cardBackground returns cached Bitmap instance on repeat call");

        Bitmap hero1 = NavigationArtwork.iconForCard(bus, 112, false);
        Bitmap hero2 = NavigationArtwork.iconForCard(bus, 112, false);
        Bitmap carHero = NavigationArtwork.iconForCard(car, 112, false);
        check(hero1 != null && hero1.getWidth() == 112 && hero1.getHeight() == 112,
            "iconForCard renders 112x112 bitmap");
        check(hero1 == hero2, "iconForCard reuses LRU cached Bitmap instance");
        check(!hero1.sameAs(carHero), "bus and right-turn hero icons are visually distinct");

        Bitmap doneBadge = NavigationArtwork.stageBadge("metro", NavigationSymbols.StageBadgeState.DONE, 48);
        Bitmap curBadge1 = NavigationArtwork.stageBadge("metro", NavigationSymbols.StageBadgeState.CURRENT, 48);
        Bitmap curBadge2 = NavigationArtwork.stageBadge("metro", NavigationSymbols.StageBadgeState.CURRENT, 48);
        Bitmap pendBadge = NavigationArtwork.stageBadge("metro", NavigationSymbols.StageBadgeState.PENDING, 48);
        check(curBadge1 == curBadge2, "stageBadge reuses LRU cached Bitmap instance");
        check(!doneBadge.sameAs(curBadge1) && !curBadge1.sameAs(pendBadge),
            "DONE / CURRENT / PENDING stage badges are visually distinct");

        Bitmap pill1 = NavigationArtwork.pillIcon("bus", 48);
        Bitmap pill2 = NavigationArtwork.pillIcon("bus", 48);
        check(pill1 != null && pill1.getWidth() == 48 && pill1 == pill2,
            "pillIcon renders 48x48 and reuses LRU cache");
    }

    private static void testRelayPresentationAndArtwork(
            NavigationCardData car,
            NavigationCardData metro,
            NavigationCardData bus,
            NavigationCardData alight) {
        // 1. Line badge number extraction across metro, bus, commuter rail, and non-transit text
        check("2".equals(NavigationCardData.extractLineBadgeNum("地铁 2 号线")),
            "extractLineBadgeNum(地铁 2 号线) == 2");
        check("101".equals(NavigationCardData.extractLineBadgeNum("公交 101 路")),
            "extractLineBadgeNum(公交 101 路) == 101");
        check("S5124".equals(NavigationCardData.extractLineBadgeNum("城际铁路 S5124")),
            "extractLineBadgeNum(城际铁路 S5124) == S5124");
        check("10".equals(NavigationCardData.extractLineBadgeNum("地铁10号线")),
            "extractLineBadgeNum(地铁10号线) == 10");
        check("".equals(NavigationCardData.extractLineBadgeNum("步行导航")),
            "non-transit walking yields empty badge num");
        check("".equals(NavigationCardData.extractLineBadgeNum("滨江路")),
            "road name without number yields empty badge num");
        check("".equals(NavigationCardData.extractLineBadgeNum("")),
            "empty string yields empty badge num");

        // 2. 5-stage Metro riding -> Relay previews transfer bus & preserves walk distance in subtitle
        NavigationCardData.RelayPresentation metroRelay = NavigationCardData.toRelayPresentation(metro);
        check("2".equals(metroRelay.getLineBadgeNum()), "metro badge num=2: " + metroRelay.getLineBadgeNum());
        check("地铁 2 号线".equals(metroRelay.getHeader()), "metro header: " + metroRelay.getHeader());
        check("人民公园站下车".equals(metroRelay.getTitle()), "metro title: " + metroRelay.getTitle());
        check("还有 3 站 · 步行 180 米".equals(metroRelay.getSubtitle()),
            "metro subtitle includes stops and transfer walk: " + metroRelay.getSubtitle());
        check(metroRelay.getHasNext() && "转 101 路".equals(metroRelay.getNextText()) &&
            "bus".equals(metroRelay.getNextIconKey()),
            "metro next relay previews bus 101: " + metroRelay.getNextText() + "/" + metroRelay.getNextIconKey());
        check(metroRelay.isTransit() && !metroRelay.isArrived(), "metro relay flags");
        check("3站下车".equals(metroRelay.getAndroidChip()) &&
            metroRelay.getAndroidChip().codePointCount(0, metroRelay.getAndroidChip().length()) <= 6,
            "metro androidChip <= 6: " + metroRelay.getAndroidChip());
        check("3站换乘".equals(metroRelay.getXiaomiChip()) &&
            metroRelay.getXiaomiChip().codePointCount(0, metroRelay.getXiaomiChip().length()) <= 6,
            "metro xiaomiChip=3站换乘: " + metroRelay.getXiaomiChip());

        // 3. 5-stage Bus riding -> Relay previews final walk connector
        NavigationCardData.RelayPresentation busRelay = NavigationCardData.toRelayPresentation(bus);
        check("101".equals(busRelay.getLineBadgeNum()), "bus badge num=101: " + busRelay.getLineBadgeNum());
        check("体育中心站下车".equals(busRelay.getTitle()), "bus title: " + busRelay.getTitle());
        check("还有 2 站".equals(busRelay.getSubtitle()), "bus subtitle: " + busRelay.getSubtitle());
        check(busRelay.getHasNext() && "步行 220 米".equals(busRelay.getNextText()) &&
            "walk".equals(busRelay.getNextIconKey()),
            "bus next relay previews final walk: " + busRelay.getNextText() + "/" + busRelay.getNextIconKey());
        check("2站下车".equals(busRelay.getAndroidChip()) && "2站下车".equals(busRelay.getXiaomiChip()),
            "bus chips stay 2站下车 when next leg is walk");

        // 4. Urgent 0-stop exiting switches to exit icon & suppresses line number
        NavigationCardData.RelayPresentation exitRelay = NavigationCardData.toRelayPresentation(alight);
        check(exitRelay.getLineBadgeNum().isEmpty() && "exit".equals(exitRelay.getIconKey()),
            "0-stop exiting uses exit icon without line badge");
        check("请在本站下车".equals(exitRelay.getTitle()), "0-stop title: " + exitRelay.getTitle());
        check("请下车".equals(exitRelay.getAndroidChip()) && "请下车".equals(exitRelay.getXiaomiChip()),
            "0-stop urgent chips: " + exitRelay.getAndroidChip() + "/" + exitRelay.getXiaomiChip());

        // 5. Driving with followingTurn -> Relay previews next maneuver ("再左转")
        NavigationTelemetryHub.resetForTest();
        NavigationTelemetry drvFollow = NavigationTelemetryHub.updateDriving(
            AMAP, "右转", "right", "300米", "东长安街", "4.5公里", "12分钟", "", "右转车道", 45, 1000L, "左转");
        NavigationState drvFollowState = state(AMAP, NavMode.DRIVING, "300米后右转", "right");
        NavigationCardData drvFollowCard = card(drvFollow, drvFollowState);
        NavigationCardData.RelayPresentation drvRelay =
            NavigationCardData.toRelayPresentation(drvFollowCard, drvFollowState, drvFollow);
        NavigationCardData.RelayPresentation drvRelayCardOnly =
            NavigationCardData.toRelayPresentation(drvFollowCard);
        check("驾车导航".equals(drvRelay.getHeader()) && drvRelay.getLineBadgeNum().isEmpty() &&
            !drvRelay.isTransit() && !drvRelay.isArrived(),
            "driving relay metadata: " + drvRelay.getHeader());
        check("300 米后右转".equals(drvRelay.getTitle()) && drvRelay.getSubtitle().contains("东长安街"),
            "driving relay title/subtitle: " + drvRelay.getTitle() + " / " + drvRelay.getSubtitle());
        check(drvRelay.getHasNext() && "再左转".equals(drvRelay.getNextText()) &&
            "left".equals(drvRelay.getNextIconKey()),
            "driving relay previews followingTurn: " + drvRelay.getNextText() + "/" + drvRelay.getNextIconKey());
        check(drvRelayCardOnly.getHasNext() && "再左转".equals(drvRelayCardOnly.getNextText()) &&
            "left".equals(drvRelayCardOnly.getNextIconKey()),
            "driving relay recovers followingTurn from card.detail alone");
        check("300m右转".equals(drvRelay.getAndroidChip()) &&
            drvRelay.getAndroidChip().codePointCount(0, drvRelay.getAndroidChip().length()) <= 6,
            "driving androidChip <= 6: " + drvRelay.getAndroidChip());

        // 6. Sparse driving data (no followingTurn, no next leg) -> never fabricates nextText or boilerplate
        NavigationCardData.RelayPresentation sparseRelay = NavigationCardData.toRelayPresentation(car);
        check(!sparseRelay.getHasNext() && sparseRelay.getNextText().isEmpty() &&
            sparseRelay.getNextIconKey().isEmpty() && sparseRelay.getLineBadgeNum().isEmpty(),
            "sparse driving has hasNext=false and empty next fields");
        check("64 米后右转".equals(sparseRelay.getTitle()) &&
            !sparseRelay.getTitle().contains("正在为您导航") &&
            !sparseRelay.getSubtitle().contains("正在为您导航"),
            "sparse driving omits boilerplate: " + sparseRelay.getTitle() + " / " + sparseRelay.getSubtitle());

        // 7. Arrival state -> clean 行程结束 / 已到达 with hasNext=false
        NavigationCardData arrivedCard = new NavigationCardData(
            "高德地图", "到达", "", "", "已到达目的地", "上海火车站", "", "arrive",
            Collections.emptyList(), -1, "已到达", TransitStage.ARRIVED, 100, NavMode.DRIVING);
        NavigationCardData.RelayPresentation arrRelay = NavigationCardData.toRelayPresentation(arrivedCard);
        check(arrRelay.isArrived() && !arrRelay.getHasNext() && arrRelay.getNextText().isEmpty() &&
            arrRelay.getLineBadgeNum().isEmpty() && "pin".equals(arrRelay.getIconKey()),
            "arrival relay flags & pin icon");
        check("行程结束".equals(arrRelay.getHeader()) && "已到达".equals(arrRelay.getTitle()) &&
            "上海火车站".equals(arrRelay.getSubtitle()),
            "arrival header/title/subtitle: " + arrRelay.getHeader() + "/" + arrRelay.getTitle() + "/" + arrRelay.getSubtitle());
        check("已到达".equals(arrRelay.getAndroidChip()) && "已到达".equals(arrRelay.getXiaomiChip()),
            "arrival chips == 已到达");

        // 8. writeToNotificationExtras persists and clamps nk.island.card.style
        Bundle styleExtras = new Bundle();
        NavigationCardData.writeToNotificationExtras(styleExtras, metro, LiveActivityConfig.STYLE_RELAY);
        check(styleExtras.getInt(NavigationCardData.K_STYLE, -1) == LiveActivityConfig.STYLE_RELAY,
            "writeToNotificationExtras persists STYLE_RELAY");
        NavigationCardData.writeToNotificationExtras(styleExtras, metro, LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE);
        check(styleExtras.getInt(NavigationCardData.K_STYLE, -1) == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE,
            "writeToNotificationExtras persists STYLE_MIDNIGHT_TIMELINE");
        NavigationCardData.writeToNotificationExtras(styleExtras, metro, LiveActivityConfig.STYLE_PROGRESS);
        check(styleExtras.getInt(NavigationCardData.K_STYLE, -1) == LiveActivityConfig.STYLE_PROGRESS,
            "writeToNotificationExtras persists STYLE_PROGRESS");
        NavigationCardData.writeToNotificationExtras(styleExtras, metro, 99);
        check(styleExtras.getInt(NavigationCardData.K_STYLE, -1) == LiveActivityConfig.STYLE_RELAY,
            "out-of-range islandStyle clamps to STYLE_RELAY");
        NavigationCardData.clearNotificationExtras(styleExtras);
        check(!styleExtras.containsKey(NavigationCardData.K_STYLE),
            "clearNotificationExtras removes nk.island.card.style");

        // 9. NavigationArtwork.relayMark & relayNextIcon: visual distinctness + LRU identity reuse
        NavigationArtwork.clearCache();
        Bitmap markMetro1 = NavigationArtwork.relayMark(metro, metroRelay, 192);
        Bitmap markMetro2 = NavigationArtwork.relayMark(metro, metroRelay, 192);
        Bitmap markTurn = NavigationArtwork.relayMark(car, sparseRelay, 192);
        Bitmap markArr = NavigationArtwork.relayMark(arrivedCard, arrRelay, 192);
        check(markMetro1 != null && markMetro1.getWidth() == 192 && markMetro1.getHeight() == 192 &&
            hasNonTransparentPixel(markMetro1),
            "relayMark renders non-empty 192x192 bitmap");
        check(markMetro1 == markMetro2, "relayMark reuses LRU cached Bitmap instance");
        check(!markMetro1.sameAs(markTurn) && !markTurn.sameAs(markArr) && !markMetro1.sameAs(markArr),
            "metro badge, turn arrow, and arrival pin relayMarks are visually distinct");

        Bitmap nextBus1 = NavigationArtwork.relayNextIcon("bus", 72);
        Bitmap nextBus2 = NavigationArtwork.relayNextIcon("bus", 72);
        Bitmap nextLeft = NavigationArtwork.relayNextIcon("left", 72);
        check(nextBus1 != null && nextBus1.getWidth() == 72 && nextBus1.getHeight() == 72 &&
            hasNonTransparentPixel(nextBus1),
            "relayNextIcon renders non-empty 72x72 bitmap");
        check(nextBus1 == nextBus2, "relayNextIcon reuses LRU cached Bitmap instance");
        check(!nextBus1.sameAs(nextLeft), "bus and left relayNextIcon bitmaps are visually distinct");
    }

    private static boolean hasNonTransparentPixel(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                if ((bmp.getPixel(x, y) >>> 24) != 0) return true;
            }
        }
        return false;
    }

    private static NavigationState summaryState() {
        return state(AMAP, NavMode.DRIVING, "正在为您导航", "drive");
    }
}
