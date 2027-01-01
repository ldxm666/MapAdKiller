package org.navkit.core;

import java.io.File;
import java.lang.reflect.InvocationTargetException;

/** app_process normally logs uncaught exceptions only to logcat. Keep failures in the test report. */
public final class RegressionHarness {
    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler((thread,error)->fail(error));
        try {
            if (args.length != 1 && args.length != 2)
                throw new IllegalArgumentException("Expected test class and optional signed payload APK");
            // app_process has no Application binding to initialize lazy system fonts.
            // Prepare the real font map before exercising Paint and Canvas in bitmap tests.
            if ((args[0].endsWith(".NavigationCardDataTest") || args[0].endsWith(".IslandRefactorTest")
                    || args[0].endsWith(".LiveActivityTest")) && android.graphics.Typeface.DEFAULT == null) {
                android.graphics.Typeface.class.getMethod("loadPreinstalledSystemFontMap").invoke(null);
                if (android.graphics.Typeface.DEFAULT == null) throw new IllegalStateException("No default font");
            }
            ClassLoader loader = RegressionHarness.class.getClassLoader();
            if (args.length == 2) loader = payloadTestLoader(new File(args[1]), loader);
            Class<?> test = Class.forName(args[0], true, loader);
            if (args.length == 2 && test.getClassLoader() != loader)
                throw new IllegalStateException("Test did not load alongside the payload");
            test.getMethod("main",String[].class).invoke(null,(Object)new String[0]);
            System.out.println("REGRESSION_OK "+args[0]);
        }catch(InvocationTargetException error){fail(error.getCause());}
        catch(Throwable error){fail(error);}
    }
    // Exercise the production shell's loader. Tests live alongside the updated classes so their
    // references resolve to the payload, while the bootstrap bridge and Kotlin stay in the shell.
    private static ClassLoader payloadTestLoader(File apk, ClassLoader shell) throws Exception {
        if (!PayloadSignatureVerifier.verifyApk(apk).getOk() ||
                !PayloadSignatureVerifier.verifyPayloadDexSanity(apk).getOk())
            throw new IllegalArgumentException("Payload rejected by shell verifier");
        String tests = System.getenv("CLASSPATH").split(File.pathSeparator, 2)[0];
        ClassLoader child = new ChildFirstPayloadClassLoader(tests + File.pathSeparator + apk, shell);
        for (String name : new String[]{"PayloadRuntimeEntry", "LiveActivityPlatform", "LiveActivityPublisher"}) {
            if (child.loadClass("org.navkit.core." + name).getClassLoader() != child)
                throw new IllegalStateException("Unexpected shell fallback for " + name);
        }
        if (child.loadClass("org.navkit.core.PayloadHostBridge") != PayloadHostBridge.class)
            throw new IllegalStateException("Payload duplicated the bootstrap bridge");
        System.setProperty("nk.test.payload", apk.getAbsolutePath());
        return child;
    }
    private static void fail(Throwable error){error.printStackTrace(System.err);System.exit(1);}
}
