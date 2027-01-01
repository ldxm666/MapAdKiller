package org.navkit.geoassist;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/** Check the actual release classes, including builds upgraded from old preferences. */
public final class AmapAccountBoundaryTest {
    public static void main(String[] args) throws Exception {
        ClassLoader loader = Config.class.getClassLoader();
        Class.forName("org.navkit.geoassist.AmapHooks", false, loader);
        try {
            Class.forName("org.navkit.geoassist.AmapFakeLogin", false, loader);
            throw new AssertionError("Retired account code is still packaged");
        } catch (ClassNotFoundException expected) {
            // This feature must be absent even if an old preference was left enabled.
        }
        int keys = 0;
        for (Field field : Config.class.getFields()) {
            if (field.getType() != String.class || !Modifier.isStatic(field.getModifiers())) continue;
            if ("amap_fake_login".equals(field.get(null))) throw new AssertionError(field.getName());
            keys++;
        }
        if (keys == 0) throw new AssertionError("Expected Amap settings");
    }
}
