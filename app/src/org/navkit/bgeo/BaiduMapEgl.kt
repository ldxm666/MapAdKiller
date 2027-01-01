package org.navkit.bgeo

import android.opengl.EGL14
import io.github.libxposed.api.XposedInterface
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay

/** Only retry a rejected map window config. Keep the host choice on supported drivers. */
object BaiduMapEgl : XposedInterface.Hooker {
    fun install(cl: ClassLoader) {
        val chooser = H.cls(cl, "com.baidu.platform.comapi.map.GLRenderControl\$BaseConfigChooser") ?: return
        val method = try {
            chooser.getDeclaredMethod("chooseConfig", EGL10::class.java, EGLDisplay::class.java)
        } catch (_: NoSuchMethodException) {
            return
        }
        if (method.returnType == EGLConfig::class.java) H.hook(method, "baidu_map_egl", this)
    }

    override fun intercept(chain: XposedInterface.Chain): Any? {
        try {
            return chain.proceed()
        } catch (error: IllegalArgumentException) {
            if (error.message != "No configs match configSpec") throw error
            val egl = chain.getArg(0) as? EGL10 ?: throw error
            val display = chain.getArg(1) as? EGLDisplay ?: throw error
            val config = compatibleWindow(egl, display) ?: throw error
            H.log("event=map_egl_fallback")
            return config
        }
    }

    // Require a real EGL window, RGB888, a depth buffer and GLES2. Prefer stencil
    // and alpha, but don't require multisampling or a specific depth precision.
    private fun compatibleWindow(egl: EGL10, display: EGLDisplay): EGLConfig? {
        val out = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        for (extra in intArrayOf(8, 0)) {
            val attributes = intArrayOf(
                EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
                EGL10.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, extra, EGL10.EGL_STENCIL_SIZE, extra,
                EGL10.EGL_DEPTH_SIZE, 16, EGL10.EGL_NONE
            )
            if (egl.eglChooseConfig(display, attributes, out, 1, count) && count[0] > 0 && out[0] != null)
                return out[0]
        }
        return null
    }
}
