package org.navkit.geoassist;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java/Android unit tests for Amap 17.06.0 frequent-operation risk-control
 * neutralization (R3) while preserving silent WUA/RETRY (#83).
 */
public final class AmapFakeLoginFcTest {

    private static int assertions;

    private static void check(boolean ok, String msg) {
        assertions++;
        if (!ok) throw new AssertionError(msg);
    }

    private static final class FakeContainerActivity extends Activity {
        final Intent fakeIntent;
        final List<String> events = new ArrayList<>();
        boolean finished;
        int animEnter = -1;
        int animExit = -1;

        FakeContainerActivity(Intent intent) {
            this.fakeIntent = intent;
        }

        @Override
        public Intent getIntent() {
            return fakeIntent;
        }

        @Override
        public boolean isFinishing() {
            return finished;
        }

        @Override
        public void finish() {
            events.add("finish");
            finished = true;
        }

        @Override
        public void overridePendingTransition(int enterAnim, int exitAnim) {
            events.add("transition:" + enterAnim + "," + exitAnim);
            this.animEnter = enterAnim;
            this.animExit = exitAnim;
        }
    }

    private static final class FakeOnCreateChain implements XposedInterface.Chain {
        final FakeContainerActivity activity;
        final Object[] args;

        FakeOnCreateChain(FakeContainerActivity activity, Bundle savedState) {
            this.activity = activity;
            this.args = new Object[] { savedState };
        }

        @Override public Executable getExecutable() { return null; }
        @Override public Object getThisObject() { return activity; }
        @Override public List<Object> getArgs() { return Arrays.asList(args); }
        @Override public Object getArg(int index) { return args[index]; }

        @Override
        public Object proceed() {
            activity.events.add("proceed");
            return null;
        }

        @Override public Object proceed(Object[] next) { return proceed(); }
        @Override public Object proceedWith(Object next) { return proceed(); }
        @Override public Object proceedWith(Object next, Object[] values) { return proceed(); }
    }

    private static Intent activityIntent(String className, long sessionId) {
        Intent intent = new Intent();
        intent.setComponent(new ComponentName("com.autonavi.minimap", className));
        if (sessionId != 0L) intent.putExtra("sessionId", sessionId);
        return intent;
    }

    public static void main(String[] args) {
        if (Looper.myLooper() == null) {
            Looper.prepare();
        }
        AmapFakeLogin.clearFcSessionsForTest();

        // 1. Config defaults split: K_AMAP_FC_BYPASS stays false (#83), K_AMAP_FC_FREQ_BYPASS defaults true (R3)
        check(!Config.defaultVisible(Config.K_AMAP_FC_BYPASS),
                "K_AMAP_FC_BYPASS must stay default false (#83)");
        check(Config.defaultVisible(Config.K_AMAP_FC_FREQ_BYPASS),
                "K_AMAP_FC_FREQ_BYPASS must default true (R3)");

        // 2. Bitmask routing invariants
        check(AmapFakeLogin.evaluateFcAction("RETRY", AmapFakeLogin.FC_SUB_WUA, true, true)
                == AmapFakeLogin.FcRouteAction.PASSTHROUGH,
                "WUA(1L) + RETRY must always pass through untouched (#83)");
        check(AmapFakeLogin.evaluateFcAction("SUCCESS", AmapFakeLogin.FC_SUB_WUA, true, true)
                == AmapFakeLogin.FcRouteAction.PASSTHROUGH,
                "WUA(1L) + SUCCESS passes through");
        check(AmapFakeLogin.evaluateFcAction("RETRY", AmapFakeLogin.FC_SUB_WUA | AmapFakeLogin.FC_SUB_FL, true, true)
                == AmapFakeLogin.FcRouteAction.PASSTHROUGH,
                "mixed WUA|FL + RETRY preserves RETRY (#83)");

        check(AmapFakeLogin.evaluateFcAction("FAIL", AmapFakeLogin.FC_SUB_FL, true, false)
                == AmapFakeLogin.FcRouteAction.CANCEL,
                "FL(4L) rewritten to CANCEL when freqBypass=true");
        check(AmapFakeLogin.evaluateFcAction("FAIL", AmapFakeLogin.FC_SUB_NC, true, false)
                == AmapFakeLogin.FcRouteAction.CANCEL,
                "NC(2L) rewritten to CANCEL when freqBypass=true");
        check(AmapFakeLogin.evaluateFcAction("FAIL", AmapFakeLogin.FC_SUB_DENY, true, false)
                == AmapFakeLogin.FcRouteAction.CANCEL,
                "DENY(16L) rewritten to CANCEL when freqBypass=true");
        check(AmapFakeLogin.evaluateFcAction("FAIL", AmapFakeLogin.FC_SUB_FL, false, false)
                == AmapFakeLogin.FcRouteAction.PASSTHROUGH,
                "FL(4L) passes through when freqBypass=false");

        check(AmapFakeLogin.evaluateFcAction("FAIL", AmapFakeLogin.FC_SUB_LOGIN, true, false)
                == AmapFakeLogin.FcRouteAction.PASSTHROUGH,
                "LOGIN(8L) gated on K_AMAP_FC_BYPASS=false");
        check(AmapFakeLogin.evaluateFcAction("FAIL", AmapFakeLogin.FC_SUB_LOGIN, true, true)
                == AmapFakeLogin.FcRouteAction.CANCEL,
                "LOGIN(8L) cancelled when K_AMAP_FC_BYPASS=true");

        // 3. Baxia FC Activity detection & Intent session extraction
        check(AmapFakeLogin.isFcUiActivityClassName("com.alibaba.wireless.security.open.middletier.fc.ui.ContainerActivity"),
                "detect ContainerActivity");
        check(AmapFakeLogin.isFcUiActivityClassName("com.alibaba.wireless.security.open.middletier.fc.ui.ExtContainerActivity"),
                "detect ExtContainerActivity");
        check(AmapFakeLogin.isFcUiActivityClassName("com.alibaba.wireless.security.open.middletier.fc.ui.Ext2ContainerActivity"),
                "detect Ext2ContainerActivity");
        check(!AmapFakeLogin.isFcUiActivityClassName("com.autonavi.map.activity.NewMapActivity"),
                "do not match NewMapActivity");
        check(AmapFakeLogin.extractFcSessionId(activityIntent(
                "com.alibaba.wireless.security.open.middletier.fc.ui.ContainerActivity", 4242L)) == 4242L,
                "extract sessionId extra");

        // 4. Concurrent WUA + FL session isolation & pre-launch suppression
        final AtomicInteger flCancelled = new AtomicInteger();
        final AtomicInteger wuaCancelled = new AtomicInteger();
        AmapFakeLogin.registerFcSessionForTest(1001L, true, AmapFakeLogin.FC_SUB_FL, flCancelled::incrementAndGet);
        AmapFakeLogin.registerFcSessionForTest(1002L, false, AmapFakeLogin.FC_SUB_WUA, wuaCancelled::incrementAndGet);

        Intent flLaunch = activityIntent(
                "com.alibaba.wireless.security.open.middletier.fc.ui.ContainerActivity", 1001L);
        check(!AmapFakeLogin.suppressFcActivityLaunch(flLaunch, false),
                "pre-launch suppression disabled when freqBypass=false");
        check(flCancelled.get() == 0, "FL session not cancelled when freqBypass=false");

        check(AmapFakeLogin.suppressFcActivityLaunch(flLaunch, true),
                "pre-launch suppresses ContainerActivity when freqBypass=true");
        check(flCancelled.get() == 1, "FL session mutex/callback cancelled once");
        check(wuaCancelled.get() == 0, "concurrent WUA session untouched by FL suppression");

        check(AmapFakeLogin.handleFcAction(1001L, "FAIL", AmapFakeLogin.FC_SUB_FL, null)
                == AmapFakeLogin.FcRouteAction.DROP_DUPLICATE,
                "late callback for suppressed FL session dropped cleanly");
        check(AmapFakeLogin.handleFcAction(1002L, "RETRY", AmapFakeLogin.FC_SUB_WUA, null)
                == AmapFakeLogin.FcRouteAction.PASSTHROUGH,
                "concurrent WUA session RETRY still passes through (#83)");

        Intent normalLaunch = activityIntent("com.autonavi.map.activity.NewMapActivity", 1002L);
        check(!AmapFakeLogin.suppressFcActivityLaunch(normalLaunch, true),
                "normal map activity never suppressed");

        // Pure WUA session defensive guard
        AmapFakeLogin.registerFcSessionForTest(1003L, false, AmapFakeLogin.FC_SUB_WUA, wuaCancelled::incrementAndGet);
        Intent pureWuaEdge = activityIntent(
                "com.alibaba.wireless.security.open.middletier.fc.ui.ExtContainerActivity", 1003L);
        check(!AmapFakeLogin.suppressFcActivityLaunch(pureWuaEdge, true),
                "pure WUA session is never suppressed even defensively");
        check(wuaCancelled.get() == 0, "pure WUA callback never cancelled");

        // 5. Post-super.onCreate fallback: proceed() ALWAYS runs before finish()
        AmapFakeLogin.clearFcSessionsForTest();
        final AtomicInteger extCancelled = new AtomicInteger();
        AmapFakeLogin.registerFcSessionForTest(2002L, true, AmapFakeLogin.FC_SUB_DENY, extCancelled::incrementAndGet);
        FakeContainerActivity fakeActivity = new FakeContainerActivity(activityIntent(
                "com.alibaba.wireless.security.open.middletier.fc.ui.Ext2ContainerActivity", 2002L));
        FakeOnCreateChain onCreateChain = new FakeOnCreateChain(fakeActivity, new Bundle());
        AmapFakeLogin.neutralizeFcActivityOnCreate(onCreateChain, true);
        check(fakeActivity.events.size() == 3, "onCreate ran proceed + finish + overridePendingTransition");
        check("proceed".equals(fakeActivity.events.get(0)),
                "chain.proceed() MUST execute first (no SuperNotCalledException)");
        check("finish".equals(fakeActivity.events.get(1)), "finish() executes after proceed()");
        check("transition:0,0".equals(fakeActivity.events.get(2)), "zero transition after finish()");
        check(fakeActivity.finished && fakeActivity.animEnter == 0 && fakeActivity.animExit == 0,
                "activity finished cleanly");
        check(extCancelled.get() == 1, "post-super.onCreate also releases correlated FC session");

        // Disabled post-super.onCreate keeps activity open
        FakeContainerActivity unblockedActivity = new FakeContainerActivity(activityIntent(
                "com.alibaba.wireless.security.open.middletier.fc.ui.ContainerActivity", 2003L));
        AmapFakeLogin.neutralizeFcActivityOnCreate(new FakeOnCreateChain(unblockedActivity, null), false);
        check(unblockedActivity.events.size() == 1 && "proceed".equals(unblockedActivity.events.get(0)),
                "when freqBypass=false only proceed() runs");
        check(!unblockedActivity.finished, "activity stays open when freqBypass=false");

        // 6. Bounded session map eviction
        AmapFakeLogin.clearFcSessionsForTest();
        for (long id = 1; id <= 100; id++) {
            AmapFakeLogin.registerFcSessionForTest(id, true, AmapFakeLogin.FC_SUB_FL, null);
        }
        check(AmapFakeLogin.activeFcSessionCount() <= 64,
                "active FC session cache stays bounded");
        AmapFakeLogin.clearFcSessionsForTest();

        System.out.println("PASS " + assertions + " Amap FC risk-control assertions");
    }
}
