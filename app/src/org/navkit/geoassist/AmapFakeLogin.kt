package org.navkit.geoassist

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.HashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 高德「伪登录态」与强制登录/风控处置旁路。
 *
 * <h3>要解决的问题</h3>
 * 高德 17.06 在未登录 / 登录态不稳定 / 高频操作时有三层风控与登录链路：
 * <ol>
 *   <li><b>本地登录门控</b>：`MapHomeService.startMinePage`、首页 Tab、Collections/钱包/分享等入口
 *       直接读 [IAccountService.isLogin] / [getUserInfo]；未登录时进「登录引导页」或弹登录面板。</li>
 *   <li><b>服务端强制登录与 DSPC 处置</b>：阿里安全 FC（[com.amap.bundle.network.fcp.FCProcessor]）在
 *       `FCSubAction.LOGIN (8L)` 时拉起登录面板（`AccountProvider.login`）；App Integrity DSPC 在
 *       `x-amap-dspc` / HTTP 461 时触发身份验证处置。</li>
 *   <li><b>高频操作交互式风控弹窗</b>：SecurityGuard `IFCComponent.processFCContent` 在下发
 *       `FL (4L)` / `NC (2L)` / `DENY (16L)` 时锁住 `FCProcessor.d` 并拉起 Baxia 全屏页面
 *       （`ContainerActivity` / `ExtContainerActivity` / `Ext2ContainerActivity`，提示「你的操作过于频繁，请稍后再试」）。</li>
 * </ol>
 *
 * <h3>做法</h3>
 * <ol>
 *   <li><b>伪登录态</b>（开关 [Config.K_AMAP_FAKE_LOGIN]，默认关闭，面板可开）：只在「真实未登录」时生效。
 *       在账号 SDK 引擎 → SDK → Bundle 三层做兜底，真实已登录时原样透传，不动真账号与真实 `uid`。</li>
 *   <li><b>高频操作风控旁路</b>（开关 [Config.K_AMAP_FC_FREQ_BYPASS]，默认开启，面板可关）：
 *       <b>绝不</b>整条拦截 `FCProcessor.processResponse`，严格保留 `FCSubAction.WUA (1L)` 与
 *       `FCMainAction.RETRY` 静默刷新 `x5sec` / WUA Cookie（#83）；仅针对 `FL (4L)` / `NC (2L)` /
 *       `DENY (16L)` 与 Baxia 容器页做两层拦截（会话关联回调改写为 `FCMainAction.CANCEL` +
 *       `Instrumentation.execStartActivity` 预启动拦截 + `onCreate` 先 `chain.proceed()` 后安全收尾），
 *       立即释放 `FCProcessor.d` 锁并避免 30s 卡死与 `SuperNotCalledException`。</li>
 *   <li><b>强制登录/DSPC 处置旁路</b>（开关 [Config.K_AMAP_FC_BYPASS]，默认关闭，面板可开）：
 *       拦截 `FCSubAction.LOGIN (8L)` / `AccountProvider.login`（直接 `onComplete(false)`）
 *       与 `DisposalDSPCInterceptor.onDSPCResponseIntercepted`（返回 false）。</li>
 * </ol>
 *
 * <p>调试属性（仅验证用，普通用户不需要）：
 * `adb shell setprop debug.nk.fake_login_force 1` —— 即使真实已登录也强制返回伪身份；
 * 置 0 或删除即恢复正常透传。</p>
 */
object AmapFakeLogin {

    private const val TAG = MainHook.TAG

    private const val PROP_FORCE = "debug.nk.fake_login_force"

    const val FC_SUB_WUA = 1L
    const val FC_SUB_NC = 2L
    const val FC_SUB_FL = 4L
    const val FC_SUB_LOGIN = 8L
    const val FC_SUB_DENY = 16L

    private const val MAX_ACTIVE_FC_SESSIONS = 64
    private const val MAX_PENDING_FC_SESSIONS = 32
    private const val PENDING_FC_TTL_MS = 30_000L
    private const val BX_INTENT_RESULT_ACTION = "com.alibaba.wireless.security.open.middletier.fc.ui.BXIntentResult4323"
    private const val BX_EXTRA_SESSION = "BXExtraInfoSession4323"
    private const val BX_EXTRA_RESULT = "BXExtraInfoUIResult4323"
    private const val BX_EXTRA_IS_SAMPLE = "BXExtraInfoUIIsSample4323"
    private const val BX_UI_RESULT_CANCEL = 4

    private const val CLS_ENGINE = "com.autonavi.minimap.account.sdk.jni.AccountServiceEngineWrapper"
    private const val CLS_SDK = "com.autonavi.minimap.account.sdk.AccountService"
    private const val CLS_BUNDLE = "com.autonavi.bundle.account.model.AccountService"
    private const val CLS_SDK_USER = "com.autonavi.minimap.account.sdk.models.UserInfo"
    private const val CLS_ENTITY_USER = "com.autonavi.bundle.account.entity.UserInfo"
    private const val CLS_BOOT = "com.autonavi.bundle.amaphome.impl.BootBizDataPreloaderImpl"
    private const val CLS_PRELOGIN = "com.autonavi.minimap.inteceptor.PreLoginInterceptor"
    private const val CLS_PAGE_BUNDLE = "com.autonavi.common.PageBundle"
    private const val CLS_PAGE_REQUEST = "com.amap.pages.framework.PageRequest"
    private const val CLS_FCP_ACTION_CB = "com.amap.bundle.network.fcp.a"
    private const val CLS_FC_PROCESSOR = "com.amap.bundle.network.fcp.FCProcessor"
    private const val CLS_SG_MANAGER = "com.alibaba.wireless.security.open.SecurityGuardManager"
    private const val CLS_IFC_COMPONENT = "com.alibaba.wireless.security.open.middletier.fc.IFCComponent"
    private const val CLS_IFC_ACTION_CB = "com.alibaba.wireless.security.open.middletier.fc.IFCActionCallback"
    private const val CLS_FC_RESPONSE_HEADER_TYPE = "com.alibaba.wireless.security.open.middletier.fc.IFCComponent\$ResponseHeaderType"
    private const val CLS_FC_MAIN_ACTION = "com.alibaba.wireless.security.open.middletier.fc.FCAction\$FCMainAction"
    private const val CLS_FC_CONTAINER = "com.alibaba.wireless.security.open.middletier.fc.ui.ContainerActivity"
    private const val CLS_FC_EXT_CONTAINER = "com.alibaba.wireless.security.open.middletier.fc.ui.ExtContainerActivity"
    private const val CLS_FC_EXT2_CONTAINER = "com.alibaba.wireless.security.open.middletier.fc.ui.Ext2ContainerActivity"
    private const val CLS_FC_LOCAL_BROADCAST = "com.alibaba.wireless.security.open.middletier.fc.ui.LocalBroadcastManager"
    private const val CLS_HTTP_RESPONSE = "com.autonavi.core.network.inter.response.HttpResponse"
    private const val CLS_DSPC = "com.amap.bundle.appintegrity.disposal.DisposalDSPCInterceptor"
    private const val CLS_ACCOUNT_PROVIDER = "com.autonavi.minimap.app.network.context.AccountProvider"
    private const val CLS_FC_LOGIN_LISTENER = "com.amap.bundle.network.fcp.IFCLoginListener"
    private const val CLS_MINE_TAB = "com.autonavi.bundle.amaphome.model.HomeTabInitConfigMineV2"
    private const val CLS_NETWORK_CONTEXT = "com.autonavi.minimap.app.network.context.NetworkContextImpl"

    private val FC_UI_ACTIVITIES: Set<String> = setOf(
        CLS_FC_CONTAINER,
        CLS_FC_EXT_CONTAINER,
        CLS_FC_EXT2_CONTAINER
    )

    enum class FcRouteAction {
        PASSTHROUGH,
        CANCEL,
        DROP_DUPLICATE
    }

    class ActiveFcSession(
        @JvmField val sessionId: Long,
        @JvmField @Volatile var hasUI: Boolean,
        @JvmField @Volatile var subAction: Long,
        @JvmField val createdAtMs: Long,
        @JvmField val completed: AtomicBoolean = AtomicBoolean(false),
        @JvmField var fcProcessorRef: WeakReference<Any>? = null,
        @JvmField var originalCallback: Any? = null,
        @JvmField var cancelRunner: Runnable? = null
    )

    /** 伪身份展示名：刻意写成「游客」，不给用户造成「已登录真实账号」的误解。 */
    private const val NICK = "游客"

    private val fakeFlag = Config.flag(Config.K_AMAP_FAKE_LOGIN)
    private val bypassFlag = Config.flag(Config.K_AMAP_FC_BYPASS)
    private val freqBypassFlag = Config.flag(Config.K_AMAP_FC_FREQ_BYPASS)

    @Volatile private var installed = false
    @Volatile private var forceFake = false
    @Volatile private var hostClassLoader: ClassLoader? = null
    @Volatile private var lastFcProcessorRef: WeakReference<Any>? = null
    /** 原生引擎最近一次 isLogin 的真实结果；用于区分「真实已登录」与「退出后残留的半截账号数据」。 */
    @Volatile private var realEngineLogin: Boolean? = null

    @Volatile private var uidCache: String? = null
    @Volatile private var sessionCache: String? = null
    @Volatile private var jsonCache: String? = null
    @Volatile private var sdkUserCache: Any? = null
    @Volatile private var entityUserCache: Any? = null

    private val once = ConcurrentHashMap.newKeySet<String>()
    private val hookedFcImplClasses = ConcurrentHashMap.newKeySet<String>()
    private val activeFcSessions = ConcurrentHashMap<Long, ActiveFcSession>()
    private val pendingFcSessions = ConcurrentLinkedDeque<ActiveFcSession>()

    @JvmStatic
    fun install(cl: ClassLoader) {
        if (installed) return
        installed = true
        hostClassLoader = cl
        forceFake = truthy(prop(PROP_FORCE))
        H.log("event=fake_login_install force=" + forceFake)
        installEngineHooks(cl)
        installSdkHooks(cl)
        installBundleHooks(cl)
        installBootHook(cl)
        installMineTabTitleHook(cl)
        installNetworkUidGuardHook(cl)
        installLoginUiHooks(cl)
        installPreLoginHook(cl)
        installRiskControlHooks(cl)
    }

    // ── 开关判定 ─────────────────────────────────────────────────────────────

    /** 伪登录态是否生效。真实已登录时各 hook 会先走真实结果，不在这里区分。 */
    private fun fakeOn(): Boolean {
        if (forceFake) return true
        return try { fakeFlag.on() } catch (t: Throwable) { false }
    }

    /** 强制登录 / DSPC 处置旁路是否生效。 */
    private fun bypassOn(): Boolean {
        return try { bypassFlag.on() } catch (t: Throwable) { false }
    }

    /** 高频操作交互式风控弹窗旁路是否生效。 */
    private fun freqBypassOn(): Boolean {
        return try { freqBypassFlag.on() } catch (t: Throwable) { true }
    }

    // ── 账号层 hook（引擎 → SDK → Bundle）──────────────────────────────────────

    private fun installEngineHooks(cl: ClassLoader) {
        val c = H.cls(cl, CLS_ENGINE)
        if (c == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_ENGINE)
            return
        }
        H.hookSig(c, "isLogin", "fake_login_engine_islogin", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed() as? Boolean ?: false
                realEngineLogin = real
                if (forceFake) {
                    note("engine_islogin", "fake_login_engaged hook=engine.isLogin forced=true")
                    return true
                }
                if (real) return true
                if (!fakeOn()) return false
                note("engine_islogin", "fake_login_engaged hook=engine.isLogin real=false")
                return true
            }
        })
        H.hookSig(c, "getUid", "fake_login_engine_uid", textFake { fakeUid() })
        H.hookSig(c, "getSessionId", "fake_login_engine_session", textFake { fakeSession() })
        H.hookSig(c, "getUserInfo", "fake_login_engine_userinfo", textFake { fakeUserJson() })
    }

    private fun installSdkHooks(cl: ClassLoader) {
        val c = H.cls(cl, CLS_SDK)
        if (c == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_SDK)
            return
        }
        H.hookSig(c, "isLogin", "fake_login_sdk_islogin", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed() as? Boolean ?: false
                // 只允许正向自愈：sdk/bundle/boot 的 true 可以纠正陈旧的 false，
                // 反之不行（false 只由账号引擎 engine.isLogin 作为权威源写入）。
                if (real) realEngineLogin = true
                if (forceFake) return true
                if (real) return true
                if (!fakeOn()) return false
                note("sdk_islogin", "fake_login_engaged hook=sdk.isLogin real=false")
                return true
            }
        })
        H.hookSig(c, "getUid", "fake_login_sdk_uid", textFake { fakeUid() })
        H.hookSig(c, "getSessionId", "fake_login_sdk_session", textFake { fakeSession() })
        H.hookSig(c, "getUserInfoJson", "fake_login_sdk_userjson", textFake { fakeUserJson() })
        H.hookSig(c, "getUserInfo", "fake_login_sdk_userinfo", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed()
                if (forceFake) return fakeSdkUser(cl) ?: real
                if (fakeOn() && realEngineLogin == false) {
                    note("sdk_userinfo", "fake_login_engaged hook=sdk.getUserInfo real=false")
                    return fakeSdkUser(cl) ?: real
                }
                if (real != null) return real
                if (!fakeOn()) return null
                note("sdk_userinfo", "fake_login_engaged hook=sdk.getUserInfo")
                return fakeSdkUser(cl)
            }
        })
    }

    private fun installBundleHooks(cl: ClassLoader) {
        val c = H.cls(cl, CLS_BUNDLE)
        if (c == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_BUNDLE)
            return
        }
        H.hookSig(c, "isLogin", "fake_login_bundle_islogin", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed() as? Boolean ?: false
                if (real) realEngineLogin = true
                if (forceFake) return true
                if (real) return true
                if (!fakeOn()) return false
                note("bundle_islogin", "fake_login_engaged hook=bundle.isLogin real=false")
                return true
            }
        })
        H.hookSig(c, "getUID", "fake_login_bundle_uid", textFake { fakeUid() })
        H.hookSig(c, "getUserInfo", "fake_login_bundle_userinfo", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed()
                if (forceFake) return fakeEntityUser(cl) ?: real
                if (fakeOn() && realEngineLogin == false) {
                    note("bundle_userinfo", "fake_login_engaged hook=bundle.getUserInfo real=false")
                    return fakeEntityUser(cl) ?: real
                }
                if (real != null) return real
                if (!fakeOn()) return null
                note("bundle_userinfo", "fake_login_engaged hook=bundle.getUserInfo")
                return fakeEntityUser(cl)
            }
        })
    }

    private fun installBootHook(cl: ClassLoader) {
        val c = H.cls(cl, CLS_BOOT)
        if (c == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_BOOT)
            return
        }
        H.hookSig(c, "isLogin", "fake_login_boot_islogin", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed() as? Boolean ?: false
                if (real) realEngineLogin = true
                if (forceFake) return true
                if (real) return true
                if (!fakeOn()) return false
                note("boot_islogin", "fake_login_engaged hook=boot.isLogin real=false")
                return true
            }
        })
    }

    /**
     * 首页底栏「我的 / 未登录」文案：`HomeTabInitConfigMineV2.a(Z)I` 在伪登录态开启时固定返回
     * 字符串资源 `0x7f110699`（「我的」），避免运行中退出登录后 Tab 配置缓存仍显示「未登录」。
     */
    private fun installMineTabTitleHook(cl: ClassLoader) {
        val c = H.cls(cl, CLS_MINE_TAB)
        if (c == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_MINE_TAB)
            return
        }
        H.hookSig(c, "a", "fake_login_mine_tab_title", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (forceFake || fakeOn()) {
                    note("mine_tab_title", "fake_login_mine_tab_title applied")
                    return 0x7f110699
                }
                return chain.proceed()
            }
        }, java.lang.Boolean.TYPE)
    }

    /**
     * 伪 UID 不能进入 AOS 请求公共参数：`NetworkParam` 通过 `NetworkContextImpl` 的
     * ICommonParamsProvider（混淆类 `Lks`）取 `getUid()`，再落到 `IAccountService.getUID()`。
     * 服务端收到不存在的伪 uid 会让部分接口（如地图选点的 `ws/mapapi/geo/reversecode/`
     * 逆地理编码）返回失败，表现为「地点详情/位置信息 网络好像开小差了」。
     * 在「真实未登录 + 伪登录态开启」时返回 null，让公共参数省略 uid（与真实未登录一致）；
     * 真实已登录时照常透传真实 uid。
     */
    private fun installNetworkUidGuardHook(cl: ClassLoader) {
        try {
            var target: Class<*>? = null
            val contextCls = H.cls(cl, CLS_NETWORK_CONTEXT)
            if (contextCls != null) {
                for (f in contextCls.declaredFields) {
                    val t = f.type
                    if (t == contextCls || t.isPrimitive) continue
                    val m = try { t.getDeclaredMethod("getUid") } catch (ignored: Throwable) { null }
                    if (m != null && m.returnType == String::class.java) {
                        target = t
                        break
                    }
                }
            }
            if (target == null) target = H.cls(cl, "ks")
            if (target == null) {
                H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=network_uid_provider")
                return
            }
            H.hookSig(target, "getUid", "fake_login_network_uid", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // 只剔除「伪 UID」本身：绝不因为 realEngineLogin 缓存陈旧就清掉真实账号的 uid
                    // （否则云同步/收藏/家单位会以匿名请求发送，真实登录也不同步）。
                    val uid = chain.proceed() as? String
                    if (forceFake || (fakeOn() && uid != null && uid == fakeUid())) {
                        note("net_uid", "fake_login_network_uid_cleared")
                        return null
                    }
                    return uid
                }
            })
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fake_login_network_uid_fail", t)
        }
    }

    private fun textFake(fake: () -> String): XposedInterface.Hooker {
        return object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val real = chain.proceed() as? String
                if (forceFake) return fake()
                // 真实已退出登录时，原生层可能仍残留上一次账号的 uid/session/半截 userinfo；
                // 伪登录开启就必须整份替换，否则「我的」页昵称/资料会空白或错乱。
                if (fakeOn() && realEngineLogin == false) return fake()
                if (real != null && real.isNotEmpty()) return real
                if (!fakeOn()) return real
                return fake()
            }
        }
    }

    // ── 登录页入口抑制 ────────────────────────────────────────────────────────

    /**
     * `AccountService` 上所有「打开登录/绑定页」的 void 方法在伪登录态下直接空实现，
     * 防止任何残留路径把用户带进登录面板（高德 17.06 的 `openLoginHomePage*` 共 20+ 个重载，
     * 这里按方法名前缀一次性全部覆盖，避免版本间重载变化漏网）。
     */
    private fun installLoginUiHooks(cl: ClassLoader) {
        val c = H.cls(cl, CLS_BUNDLE) ?: return
        val prefixes = arrayOf(
                "openLogin", "openQuickLogin", "openThirdPartyBind",
                "openBindHomePage", "openAlipayBindPage")
        var n = 0
        try {
            for (m in c.declaredMethods) {
                if (Modifier.isStatic(m.modifiers)) continue
                if (m.returnType != Void.TYPE) continue
                var match = false
                for (p in prefixes) {
                    if (m.name.startsWith(p)) {
                        match = true
                        break
                    }
                }
                if (!match) continue
                n++
                val label = m.name
                H.hookSig(c, m.name, "fake_login_ui_" + label + "_" + n, object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (forceFake || fakeOn()) {
                            note("ui_" + label, "fake_login_login_ui_blocked method=" + label)
                            return null
                        }
                        return chain.proceed()
                    }
                }, *m.parameterTypes)
            }
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fake_login_ui_hook_fail", t)
        }
        if (n == 0) H.log(Log.WARN, TAG, "event=fake_login_ui_anchor_miss")
    }

    private fun installPreLoginHook(cl: ClassLoader) {
        val c = H.cls(cl, CLS_PRELOGIN)
        if (c == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_PRELOGIN)
            return
        }
        val bundle = H.cls(cl, CLS_PAGE_BUNDLE)
        val request = H.cls(cl, CLS_PAGE_REQUEST)
        if (bundle == null || request == null) {
            H.log(Log.WARN, TAG, "event=fake_login_anchor_miss cls=" + CLS_PAGE_BUNDLE + "|" + CLS_PAGE_REQUEST)
            return
        }
        H.hookSig(c, "onInterceptStartPage", "fake_login_prelogin_skip",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (forceFake || fakeOn()) {
                            note("prelogin", "fake_login_prelogin_skipped")
                            return false
                        }
                        return chain.proceed()
                    }
                },
                Class::class.java, bundle, request)
    }

    // ── 风控 / 强制登录处置旁路 ────────────────────────────────────────────────

    private fun installRiskControlHooks(cl: ClassLoader) {
        val response = H.cls(cl, CLS_HTTP_RESPONSE)

        // ★ #83 修复：绝不整条拦截 FCProcessor.processResponse。
        //   直接返回 0 会阻断阿里安全 SecurityGuard 静默刷新 x5sec / WUA 并触发 FCMainAction.RETRY，
        //   导致 /ws/shield/search/poi/detail 拿到未重试的挑战包而提示「咿…网络好像开小差了」。
        //   下面在 IFCComponent.processFCContent + Baxia UI 入口做精细化按位旁路。
        val sgMgr = H.cls(cl, CLS_SG_MANAGER)
        if (sgMgr != null) {
            H.hookSig(sgMgr, "getInterface", "fc_sg_get_interface",
                    object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val res = chain.proceed()
                            if (res != null) {
                                val reqCls = try { chain.getArg(0) as? Class<*> } catch (_: Throwable) { null }
                                if (reqCls?.name == CLS_IFC_COMPONENT || implementsInterface(res.javaClass, CLS_IFC_COMPONENT)) {
                                    hookFcComponentImpl(cl, res.javaClass)
                                }
                            }
                            return res
                        }
                    }, Class::class.java)
        } else {
            H.log(Log.WARN, TAG, "event=fc_bypass_anchor_miss cls=" + CLS_SG_MANAGER)
        }

        val fcProc = H.cls(cl, CLS_FC_PROCESSOR)
        if (fcProc != null && response != null) {
            H.hookSig(fcProc, "c", "fc_processor_c_observe",
                    object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val proc = chain.getThisObject()
                            if (proc != null) {
                                lastFcProcessorRef = WeakReference(proc)
                                val comp = H.getObjectField(proc, "b")
                                if (comp != null) hookFcComponentImpl(cl, comp.javaClass)
                            }
                            return chain.proceed()
                        }
                    }, response)
        }

        val fcpAction = H.cls(cl, CLS_FCP_ACTION_CB)
        val fcMainAction = H.cls(cl, CLS_FC_MAIN_ACTION)
        if (fcpAction != null && fcMainAction != null) {
            H.hookSig(fcpAction, "onAction", "fc_action_observe",
                    object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            if (Config.debugLog()) {
                                val main = try { chain.getArg(1)?.toString() } catch (_: Throwable) { "?" }
                                val sub = try { chain.getArg(2)?.toString() } catch (_: Throwable) { "?" }
                                H.log("event=fc_action_passthrough main=" + main + " sub=" + sub)
                            }
                            return chain.proceed()
                        }
                    }, java.lang.Long.TYPE, fcMainAction, java.lang.Long.TYPE, java.util.HashMap::class.java)
        }

        installFcUiNeutralization(cl)

        val dspc = H.cls(cl, CLS_DSPC)
        if (dspc != null && response != null) {
            H.hookSig(dspc, "onDSPCResponseIntercepted", "fc_bypass_dspc",
                    object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            if (bypassOn()) {
                                note("dspc", "dspc_bypass_hit method=onDSPCResponseIntercepted")
                                return false
                            }
                            return chain.proceed()
                        }
                    }, response)
        } else {
            H.log(Log.WARN, TAG, "event=fc_bypass_anchor_miss cls=" + CLS_DSPC)
        }

        val ap = H.cls(cl, CLS_ACCOUNT_PROVIDER)
        val listenerCls = H.cls(cl, CLS_FC_LOGIN_LISTENER)
        if (ap != null && listenerCls != null) {
            H.hookSig(ap, "login", "fc_bypass_account_login",
                    object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            if (!bypassOn()) return chain.proceed()
                            val listener = try { chain.getArg(0) } catch (t: Throwable) { null }
                            note("account_login", "fc_bypass_login_ui_blocked")
                            if (listener != null) {
                                postMain(Runnable { complete(listener, false) })
                            }
                            return null
                        }
                    }, listenerCls)
        } else {
            H.log(Log.WARN, TAG, "event=fc_bypass_anchor_miss cls=" + CLS_ACCOUNT_PROVIDER)
        }
    }

    private fun implementsInterface(cls: Class<*>?, ifaceName: String): Boolean {
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (iface in c.interfaces) {
                if (iface.name == ifaceName || implementsInterface(iface, ifaceName)) return true
            }
            c = c.superclass
        }
        return false
    }

    private fun hookFcComponentImpl(cl: ClassLoader, implCls: Class<*>) {
        if (!hookedFcImplClasses.add(implCls.name)) return
        val cbCls = H.cls(cl, CLS_IFC_ACTION_CB)
        val headerTypeCls = H.cls(cl, CLS_FC_RESPONSE_HEADER_TYPE)
        var hooked = 0
        if (cbCls != null && headerTypeCls != null) {
            H.hookSig(implCls, "processFCContent", "fc_process_content",
                    fcContentHooker(cl, cbCls, 2),
                    Integer.TYPE, HashMap::class.java, cbCls, headerTypeCls)
            hooked++
            H.hookSig(implCls, "processFCContentV2", "fc_process_content_v2",
                    fcContentHooker(cl, cbCls, 1),
                    String::class.java, cbCls)
            hooked++
        } else {
            // Fallback: match by method name + IFCActionCallback parameter
            for (m in implCls.declaredMethods) {
                if (m.name != "processFCContent" && m.name != "processFCContentV2") continue
                val params = m.parameterTypes
                val cbIdx = params.indexOfFirst { it.name == CLS_IFC_ACTION_CB }
                if (cbIdx < 0) continue
                val resolvedCb = params[cbIdx]
                H.hookSig(implCls, m.name, "fc_process_content_" + m.name,
                        fcContentHooker(cl, resolvedCb, cbIdx), *params)
                hooked++
            }
        }
        H.log("event=fc_component_hooked cls=" + implCls.name + " hooks=" + hooked)
    }

    private fun fcContentHooker(cl: ClassLoader, cbCls: Class<*>, cbIndex: Int): XposedInterface.Hooker {
        return object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val args = chain.getArgs().toTypedArray()
                if (cbIndex < args.size) {
                    val origCb = args[cbIndex]
                    if (origCb != null && !Proxy.isProxyClass(origCb.javaClass)) {
                        val fcProc = resolveFcProcessorFromCallback(origCb) ?: lastFcProcessorRef?.get()
                        val pending = beginFcProcess(origCb, fcProc)
                        val proxy = wrapFcCallback(cl, cbCls, origCb, pending)
                        if (proxy != null) {
                            args[cbIndex] = proxy
                            return chain.proceed(args)
                        }
                    }
                }
                return chain.proceed()
            }
        }
    }

    private fun resolveFcProcessorFromCallback(cb: Any): Any? {
        if (cb.javaClass.name == CLS_FCP_ACTION_CB) {
            val proc = H.getObjectField(cb, "b")
            if (proc != null) return proc
        }
        return null
    }

    private fun wrapFcCallback(
        cl: ClassLoader,
        cbCls: Class<*>,
        origCb: Any,
        pending: ActiveFcSession
    ): Any? {
        return try {
            val loader = cbCls.classLoader ?: cl
            Proxy.newProxyInstance(loader, arrayOf(cbCls), object : InvocationHandler {
                override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                    if (method.declaringClass == Any::class.java) {
                        return when (method.name) {
                            "equals" -> args != null && args.size == 1 && proxy === args[0]
                            "hashCode" -> System.identityHashCode(proxy)
                            "toString" -> "NKFcActionCallbackProxy(" + origCb.javaClass.simpleName + ")"
                            else -> null
                        }
                    }
                    if ("onPreAction" == method.name && args != null && args.size >= 2) {
                        val sessionId = (args[0] as? Number)?.toLong() ?: 0L
                        val hasUI = args[1] as? Boolean ?: false
                        val active = handleFcPreAction(sessionId, hasUI, pending)
                        if (active.completed.get()) return null
                        return invokeOriginal(method, origCb, args)
                    }
                    if ("onAction" == method.name && args != null && args.size >= 4) {
                        val sessionId = (args[0] as? Number)?.toLong() ?: 0L
                        val mainAction = args[1]
                        val subAction = (args[2] as? Number)?.toLong() ?: 0L
                        val extra = args[3]
                        val decision = handleFcAction(sessionId, mainAction?.toString(), subAction, pending)
                        when (decision) {
                            FcRouteAction.DROP_DUPLICATE -> return null
                            FcRouteAction.PASSTHROUGH -> {
                                return invokeOriginal(method, origCb, args)
                            }
                            FcRouteAction.CANCEL -> {
                                val cancelAction = resolveCancelMainAction(mainAction?.javaClass, cl) ?: mainAction
                                note("fc_cancel_" + subAction, "amap_fc_action_cancelled sessionId=" + sessionId
                                        + " subAction=" + subAction + " origMain=" + (mainAction?.toString() ?: "null"))
                                val rewritten = arrayOf<Any?>(
                                    sessionId,
                                    cancelAction,
                                    subAction,
                                    extra ?: HashMap<Any?, Any?>()
                                )
                                val result = invokeOriginal(method, origCb, rewritten)
                                val session = activeFcSessions[sessionId] ?: pending
                                val proc = session.fcProcessorRef?.get()
                                if (proc != null) releaseFcProcessor(proc)
                                return result
                            }
                        }
                    }
                    return invokeOriginal(method, origCb, args ?: emptyArray())
                }
            })
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fc_cb_proxy_fail err=" + t)
            null
        }
    }

    private fun invokeOriginal(method: Method, target: Any, args: Array<Any?>): Any? {
        return try {
            method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    private fun resolveCancelMainAction(mainCls: Class<*>?, cl: ClassLoader): Any? {
        val c = mainCls ?: H.cls(cl, CLS_FC_MAIN_ACTION) ?: return null
        val constants = c.enumConstants ?: return null
        for (item in constants) {
            if (item?.toString() == "CANCEL") return item
        }
        return null
    }

    private fun releaseFcProcessor(proc: Any) {
        try {
            val m = proc.javaClass.getDeclaredMethod("d")
            m.isAccessible = true
            m.invoke(proc)
        } catch (_: Throwable) {
        }
    }

    private fun installFcUiNeutralization(cl: ClassLoader) {
        H.hookAll(Instrumentation::class.java, "execStartActivity", "fc_ui_pre_launch",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val intent = findIntentArg(chain.getArgs())
                        if (intent != null && suppressFcActivityLaunch(intent, freqBypassOn())) {
                            return null
                        }
                        return chain.proceed()
                    }
                })

        for (actClsName in FC_UI_ACTIVITIES) {
            val actCls = H.cls(cl, actClsName) ?: continue
            H.hookSig(actCls, "onCreate", "fc_ui_oncreate_" + actCls.simpleName,
                    object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            return neutralizeFcActivityOnCreate(chain, freqBypassOn())
                        }
                    }, Bundle::class.java)
        }
    }

    private fun findIntentArg(args: List<Any?>): Intent? {
        for (a in args) {
            if (a is Intent) return a
        }
        return null
    }

    // ── FC 会话关联与决策（同时供单元测试直接校验）──────────────────────────────

    @JvmStatic
    fun isFcUiActivityClassName(className: String?): Boolean {
        return className != null && FC_UI_ACTIVITIES.contains(className)
    }

    @JvmStatic
    fun extractFcSessionId(intent: Intent?): Long {
        if (intent == null) return 0L
        val a = try { intent.getLongExtra("sessionId", 0L) } catch (_: Throwable) { 0L }
        if (a != 0L) return a
        return try { intent.getLongExtra("bx_session_id", 0L) } catch (_: Throwable) { 0L }
    }

    @JvmStatic
    fun evaluateFcAction(
        mainActionName: String?,
        subAction: Long,
        freqBypass: Boolean,
        fcBypass: Boolean
    ): FcRouteAction {
        // #83 不变量：绝不拦截 WUA (1L) 与 RETRY 静默令牌刷新通路
        if ((subAction and FC_SUB_WUA) != 0L) {
            if ("RETRY" == mainActionName || (subAction and (FC_SUB_FL or FC_SUB_NC or FC_SUB_DENY or FC_SUB_LOGIN)) == 0L) {
                return FcRouteAction.PASSTHROUGH
            }
        }
        if (freqBypass && (subAction and (FC_SUB_FL or FC_SUB_NC or FC_SUB_DENY)) != 0L) {
            return if ("SUCCESS" == mainActionName) FcRouteAction.PASSTHROUGH else FcRouteAction.CANCEL
        }
        if (fcBypass && (subAction and FC_SUB_LOGIN) != 0L) {
            return if ("SUCCESS" == mainActionName) FcRouteAction.PASSTHROUGH else FcRouteAction.CANCEL
        }
        return FcRouteAction.PASSTHROUGH
    }

    @JvmStatic
    fun beginFcProcess(originalCallback: Any?, fcProcessor: Any?): ActiveFcSession {
        val now = SystemClock.uptimeMillis()
        pruneFcSessions(now)
        val session = ActiveFcSession(
            sessionId = 0L,
            hasUI = false,
            subAction = 0L,
            createdAtMs = now,
            fcProcessorRef = if (fcProcessor != null) WeakReference(fcProcessor) else null,
            originalCallback = originalCallback
        )
        pendingFcSessions.addLast(session)
        while (pendingFcSessions.size > MAX_PENDING_FC_SESSIONS) {
            pendingFcSessions.pollFirst()
        }
        return session
    }

    @JvmStatic
    fun registerFcSessionForTest(
        sessionId: Long,
        hasUI: Boolean,
        subAction: Long,
        cancelRunner: Runnable?
    ): ActiveFcSession {
        val now = SystemClock.uptimeMillis()
        pruneFcSessions(now)
        val s = ActiveFcSession(
            sessionId = sessionId,
            hasUI = hasUI,
            subAction = subAction,
            createdAtMs = now,
            cancelRunner = cancelRunner
        )
        if (sessionId != 0L) {
            activeFcSessions[sessionId] = s
        } else {
            pendingFcSessions.addLast(s)
        }
        return s
    }

    @JvmStatic
    fun handleFcPreAction(sessionId: Long, hasUI: Boolean, fallbackPending: ActiveFcSession? = null): ActiveFcSession {
        val now = SystemClock.uptimeMillis()
        pruneFcSessions(now)
        if (fallbackPending != null) {
            pendingFcSessions.remove(fallbackPending)
        }
        val existing = if (sessionId != 0L) activeFcSessions[sessionId] else null
        if (existing != null) {
            existing.hasUI = hasUI
            return existing
        }
        val promoted = ActiveFcSession(
            sessionId = sessionId,
            hasUI = hasUI,
            subAction = fallbackPending?.subAction ?: 0L,
            createdAtMs = fallbackPending?.createdAtMs ?: now,
            completed = fallbackPending?.completed ?: AtomicBoolean(false),
            fcProcessorRef = fallbackPending?.fcProcessorRef,
            originalCallback = fallbackPending?.originalCallback,
            cancelRunner = fallbackPending?.cancelRunner
        )
        if (sessionId != 0L) {
            activeFcSessions[sessionId] = promoted
        }
        return promoted
    }

    @JvmStatic
    fun handleFcAction(
        sessionId: Long,
        mainActionName: String?,
        subAction: Long,
        fallbackPending: ActiveFcSession? = null
    ): FcRouteAction {
        if (fallbackPending != null) {
            pendingFcSessions.remove(fallbackPending)
        }
        val session = (if (sessionId != 0L) activeFcSessions[sessionId] else null) ?: fallbackPending
        if (session != null) {
            session.subAction = subAction
        }
        // #83 保护：WUA/RETRY 绝不因其他会话或重入状态被误丢弃
        if ((subAction and FC_SUB_WUA) != 0L && "RETRY" == mainActionName) {
            session?.completed?.set(true)
            return FcRouteAction.PASSTHROUGH
        }
        if (session != null && !session.completed.compareAndSet(false, true)) {
            return FcRouteAction.DROP_DUPLICATE
        }
        return evaluateFcAction(mainActionName, subAction, freqBypassOn(), bypassOn())
    }

    @JvmStatic
    fun suppressFcActivityLaunch(intent: Intent?, freqBypass: Boolean): Boolean {
        val clsName = intent?.component?.className
        if (!isFcUiActivityClassName(clsName)) return false
        if (!freqBypass) return false
        val sessionId = extractFcSessionId(intent)
        val session = correlateFcSession(sessionId)
        // 纯 WUA 会话绝不抑制（防御性兜底）
        if (session != null && (session.subAction and FC_SUB_WUA) != 0L &&
            (session.subAction and (FC_SUB_FL or FC_SUB_NC or FC_SUB_DENY or FC_SUB_LOGIN)) == 0L
        ) {
            return false
        }
        cancelCorrelatedFcSession(sessionId, session, intent)
        val simpleName = clsName!!.substringAfterLast('.')
        val sub = session?.subAction ?: FC_SUB_FL
        note("fc_ui_" + simpleName, "amap_fc_ui_suppressed activity=" + simpleName
                + " stage=pre_launch sessionId=" + sessionId + " subAction=" + sub)
        return true
    }

    @JvmStatic
    fun neutralizeFcActivityOnCreate(chain: XposedInterface.Chain, freqBypass: Boolean): Any? {
        // 铁律：永远先调用 chain.proceed()（super.onCreate 必跑），绝不触发 SuperNotCalledException！
        val ret = chain.proceed()
        if (!freqBypass) return ret
        val activity = chain.getThisObject() as? Activity ?: return ret
        val intent = try { activity.intent } catch (_: Throwable) { null }
        val sessionId = extractFcSessionId(intent)
        val session = correlateFcSession(sessionId)
        if (session != null && (session.subAction and FC_SUB_WUA) != 0L &&
            (session.subAction and (FC_SUB_FL or FC_SUB_NC or FC_SUB_DENY or FC_SUB_LOGIN)) == 0L
        ) {
            return ret
        }
        cancelCorrelatedFcSession(sessionId, session, intent)
        if (!activity.isFinishing) {
            try { activity.finish() } catch (_: Throwable) {}
            try { @Suppress("DEPRECATION") activity.overridePendingTransition(0, 0) } catch (_: Throwable) {}
        }
        val simpleName = activity.javaClass.simpleName
        val sub = session?.subAction ?: FC_SUB_FL
        note("fc_ui_oncreate_" + simpleName, "amap_fc_ui_suppressed activity=" + simpleName
                + " stage=on_create sessionId=" + sessionId + " subAction=" + sub)
        return ret
    }

    @JvmStatic
    fun activeFcSessionCount(): Int = activeFcSessions.size

    @JvmStatic
    fun clearFcSessionsForTest() {
        activeFcSessions.clear()
        pendingFcSessions.clear()
        once.clear()
    }

    private fun correlateFcSession(sessionId: Long): ActiveFcSession? {
        if (sessionId != 0L) {
            val hit = activeFcSessions[sessionId]
            if (hit != null) return hit
        }
        val now = SystemClock.uptimeMillis()
        val it = pendingFcSessions.descendingIterator()
        while (it.hasNext()) {
            val s = it.next()
            if (now - s.createdAtMs > PENDING_FC_TTL_MS) continue
            if (!s.completed.get()) return s
        }
        return null
    }

    private fun cancelCorrelatedFcSession(sessionId: Long, session: ActiveFcSession?, intent: Intent?) {
        val resolvedId = if (sessionId != 0L) sessionId else (session?.sessionId ?: 0L)
        if (session != null) {
            pendingFcSessions.remove(session)
            if (!session.completed.compareAndSet(false, true)) {
                return
            }
            if (resolvedId != 0L) {
                activeFcSessions.putIfAbsent(resolvedId, session)
            }
            val sub = if (session.subAction != 0L) session.subAction else FC_SUB_FL
            val origCb = session.originalCallback
            if (origCb != null) {
                invokeOriginalCancel(origCb, resolvedId, sub)
            }
            try {
                session.cancelRunner?.run()
            } catch (_: Throwable) {
            }
            val proc = session.fcProcessorRef?.get()
            if (proc != null) {
                releaseFcProcessor(proc)
            }
        } else if (resolvedId != 0L) {
            // No tracked session yet: record a completed placeholder so any late SecurityGuard
            // callback for this suppressed UI session is still deduplicated.
            val placeholder = ActiveFcSession(
                sessionId = resolvedId,
                hasUI = true,
                subAction = FC_SUB_FL,
                createdAtMs = SystemClock.uptimeMillis(),
                completed = AtomicBoolean(true)
            )
            activeFcSessions.putIfAbsent(resolvedId, placeholder)
        }
        sendBxUiCancelBroadcast(resolvedId, intent)
    }

    private fun invokeOriginalCancel(origCb: Any, sessionId: Long, subAction: Long) {
        try {
            val cl = origCb.javaClass.classLoader ?: hostClassLoader ?: return
            val mainCls = H.cls(cl, CLS_FC_MAIN_ACTION) ?: return
            val cancelEnum = resolveCancelMainAction(mainCls, cl) ?: return
            val m = origCb.javaClass.getMethod(
                "onAction",
                java.lang.Long.TYPE,
                mainCls,
                java.lang.Long.TYPE,
                HashMap::class.java
            )
            m.isAccessible = true
            m.invoke(origCb, sessionId, cancelEnum, subAction, HashMap<Any?, Any?>())
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fc_cancel_cb_fail err=" + t)
        }
    }

    private fun sendBxUiCancelBroadcast(sessionId: Long, intent: Intent?) {
        if (sessionId == 0L) return
        try {
            val ctx = Config.hostCtx() ?: return
            val cl = hostClassLoader ?: ctx.classLoader ?: return
            val lbmCls = H.cls(cl, CLS_FC_LOCAL_BROADCAST) ?: return
            val lbm = lbmCls.getMethod("getInstance", Context::class.java).invoke(null, ctx) ?: return
            val resultIntent = Intent(BX_INTENT_RESULT_ACTION)
            resultIntent.setPackage(ctx.packageName)
            resultIntent.putExtra(BX_EXTRA_SESSION, sessionId)
            resultIntent.putExtra(BX_EXTRA_RESULT, BX_UI_RESULT_CANCEL)
            val isSample = try { intent?.getBooleanExtra("isSample", false) ?: false } catch (_: Throwable) { false }
            resultIntent.putExtra(BX_EXTRA_IS_SAMPLE, isSample)
            lbmCls.getMethod("sendBroadcast", Intent::class.java).invoke(lbm, resultIntent)
        } catch (_: Throwable) {
        }
    }

    private fun pruneFcSessions(now: Long) {
        if (activeFcSessions.size > MAX_ACTIVE_FC_SESSIONS) {
            val it = activeFcSessions.entries.iterator()
            while (it.hasNext() && activeFcSessions.size > MAX_ACTIVE_FC_SESSIONS / 2) {
                val e = it.next()
                if (e.value.completed.get() || now - e.value.createdAtMs > PENDING_FC_TTL_MS) {
                    it.remove()
                }
            }
            if (activeFcSessions.size > MAX_ACTIVE_FC_SESSIONS) {
                activeFcSessions.clear()
            }
        }
        while (true) {
            val first = pendingFcSessions.peekFirst() ?: break
            if (first.completed.get() || now - first.createdAtMs > PENDING_FC_TTL_MS) {
                pendingFcSessions.pollFirst()
            } else {
                break
            }
        }
    }

    private fun complete(listener: Any, value: Boolean) {
        try {
            val m = listener.javaClass.getMethod("onComplete", Boolean::class.javaPrimitiveType)
            m.invoke(listener, java.lang.Boolean.valueOf(value))
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fc_bypass_complete_fail err=" + t)
        }
    }

    private fun postMain(r: Runnable) {
        try {
            val main = Looper.getMainLooper()
            if (main == null || Looper.myLooper() === main) {
                try { r.run() } catch (ignored: Throwable) { }
                return
            }
            Handler(main).post(r)
        } catch (t: Throwable) {
            try { r.run() } catch (ignored: Throwable) { }
        }
    }

    // ── 伪身份数据 ─────────────────────────────────────────────────────────────

    @JvmStatic
    fun fakeUid(): String {
        val hit = uidCache
        if (hit != null) return hit
        synchronized(this) {
            val again = uidCache
            if (again != null) return again
            val uid = deriveUid(identitySeed())
            uidCache = uid
            return uid
        }
    }

    /**
     * 由设备侧稳定量推导 10 位纯数字 uid：同一台设备/同一进程内稳定，不写盘、不依赖登录。
     * 纯数字是为了兼容任何会把 uid 当数字解析的宿主代码。
     */
    @JvmStatic
    fun deriveUid(seed: String): String {
        try {
            val d = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (d[i].toLong() and 0xffL)
            v = v and Long.MAX_VALUE
            val n = v % 9000000000L + 1000000000L
            return n.toString()
        } catch (t: Throwable) {
            return "1000000000"
        }
    }

    private fun identitySeed(): String {
        try {
            var aid: String? = null
            try {
                val ctx = Config.hostCtx()
                if (ctx != null) {
                    aid = android.provider.Settings.Secure.getString(
                            ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
                }
            } catch (ignored: Throwable) {
            }
            return (aid ?: "") + "|" + android.os.Build.FINGERPRINT + "|" +
                    android.os.Build.BOARD + "|" + android.os.Build.BRAND + "|" +
                    android.os.Build.MODEL
        } catch (t: Throwable) {
            return "navkit-fake-login"
        }
    }

    private fun fakeSession(): String {
        val hit = sessionCache
        if (hit != null) return hit
        val s = "nk_" + fakeUid() + "_s"
        sessionCache = s
        return s
    }

    private fun fakeUserJson(): String {
        val hit = jsonCache
        if (hit != null) return hit
        val uid = fakeUid()
        val o = JSONObject()
        o.put("uid", uid)
        o.put("sessionid", fakeSession())
        o.put("hid", uid)
        o.put("avatar", "")
        o.put("userName", "guest_" + uid)
        o.put("nick", NICK)
        o.put("mobile", "")
        o.put("area_code", "86")
        val origin = JSONObject()
        origin.put("uid", uid)
        origin.put("nick", NICK)
        o.put("originUserInfo", origin)
        val s = o.toString()
        jsonCache = s
        return s
    }

    private fun fakeSdkUser(cl: ClassLoader): Any? {
        val hit = sdkUserCache
        if (hit != null) return hit
        try {
            val k = H.cls(cl, CLS_SDK_USER) ?: return null
            val o = k.getDeclaredConstructor().newInstance()
            val uid = fakeUid()
            setField(o, "a", uid)
            setField(o, "b", uid)
            setField(o, "c", "")
            setField(o, "d", "guest_" + uid)
            setField(o, "f", NICK)
            setField(o, "j", "")
            setField(o, "G", "86")
            try {
                val origin = JSONObject()
                origin.put("uid", uid)
                origin.put("nick", NICK)
                setField(o, "J", origin)
            } catch (ignored: Throwable) {
            }
            sdkUserCache = o
            return o
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fake_login_user_build_fail kind=sdk", t)
            return null
        }
    }

    private fun fakeEntityUser(cl: ClassLoader): Any? {
        val hit = entityUserCache
        if (hit != null) return hit
        try {
            val k = H.cls(cl, CLS_ENTITY_USER) ?: return null
            val o = k.getDeclaredConstructor().newInstance()
            val uid = fakeUid()
            setField(o, "uid", uid)
            setField(o, "hid", uid)
            setField(o, "avatar", "")
            setField(o, "userName", "guest_" + uid)
            setField(o, "nick", NICK)
            setField(o, "mobile", "")
            setField(o, "areaCode", "86")
            try {
                val origin = JSONObject()
                origin.put("uid", uid)
                origin.put("nick", NICK)
                setField(o, "originUserInfo", origin)
            } catch (ignored: Throwable) {
            }
            entityUserCache = o
            return o
        } catch (t: Throwable) {
            H.log(Log.WARN, TAG, "event=fake_login_user_build_fail kind=entity", t)
            return null
        }
    }

    private fun setField(obj: Any, name: String, value: Any?) {
        var k: Class<*>? = obj.javaClass
        while (k != null) {
            try {
                val f = k.getDeclaredField(name)
                f.isAccessible = true
                f.set(obj, value)
                return
            } catch (e: NoSuchFieldException) {
                k = k.superclass
            }
        }
    }

    // ── 小工具 ────────────────────────────────────────────────────────────────

    private fun note(key: String, message: String) {
        try {
            if (once.add(key)) H.log("event=" + message)
        } catch (ignored: Throwable) {
        }
    }

    private fun truthy(value: String?): Boolean {
        if (value == null) return false
        val v = value.trim().lowercase(Locale.US)
        if (v.isEmpty()) return false
        return !(v == "0" || v == "false" || v == "off" || v == "no")
    }

    private fun prop(key: String): String? {
        try {
            val sp = Class.forName("android.os.SystemProperties")
            return sp.getMethod("get", String::class.java).invoke(null, key) as? String
        } catch (t: Throwable) {
            return null
        }
    }
}
