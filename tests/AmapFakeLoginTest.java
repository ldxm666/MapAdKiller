package org.navkit.geoassist;

/** Stable pure-Java checks for the 2.4.0.2 fake-login identity + config defaults. */
public final class AmapFakeLoginTest {

    private static int assertions;

    private static void check(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        String a = AmapFakeLogin.deriveUid("device-a");
        String b = AmapFakeLogin.deriveUid("device-a");
        String c = AmapFakeLogin.deriveUid("device-b");
        check(a != null && a.length() == 10, "fake uid is a 10-digit number");
        check(a.equals(b), "fake uid is deterministic for the same device seed");
        check(!a.equals(c), "fake uid differs across device seeds");
        boolean digits = true;
        for (int i = 0; i < a.length(); i++) {
            if (a.charAt(i) < '0' || a.charAt(i) > '9') digits = false;
        }
        check(digits, "fake uid stays numeric for host code that parses it");
        check(Config.K_AMAP_FAKE_LOGIN.equals("amap_fake_login"), "fake-login key name");
        check(Config.K_POI_FIRST_BUBBLE.equals("poi_first_bubble"), "poi-first-bubble key name");
        check(!Config.defaultVisible(Config.K_AMAP_FAKE_LOGIN), "fake-login defaults off (user opt-in)");
        check(!Config.defaultVisible(Config.K_TRACK_OFF), "track_off defaults off (avoid disrupting UT/SDK sync)");
        check(!Config.defaultVisible(Config.K_POI_FIRST_BUBBLE), "poi_first_bubble defaults off (strip bubble by default)");
        check(!Perf.enabled, "Perf timing probe defaults off in release");
        String uid = AmapFakeLogin.fakeUid();
        check(uid != null && uid.length() == 10, "runtime fake uid is available");
        check(uid.equals(AmapFakeLogin.fakeUid()), "runtime fake uid is stable inside one process");
        System.out.println("PASS " + assertions + " fake-login assertions");
    }
}
