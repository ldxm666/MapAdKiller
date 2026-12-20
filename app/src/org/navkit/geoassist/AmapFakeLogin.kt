package org.navkit.geoassist

import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 高德「伪登录态」与强制登录/风控处置屏蔽（v2.4.0.2 新增：伪登录态与防风控均默认开启，可在面板关闭）。
 *
 * <h3>要解决的问题</h3>
 * 高德 17.06 在未登录 / 登录态不稳定时有两层强制登录与风控链路：
 * <ol>
 *   <li><b>本地登录门控</b>：`MapHomeService.startMinePage`、首页 Tab、Collections/钱包/分享等入口
 *       直接读 [IAccountService.isLogin] / [getUserInfo]；未登录时进「登录引导页」或弹登录面板。</li>
 *   <li><b>服务端风控动作</b>：阿里安全 FC（[com.amap.bundle.network.fcp.FCProcessor]）在 HTTP 响应里
 *       下发 `LOGIN` / `DENY` / `WUA` 等动作 —— `LOGIN` 会直接拉登录面板（`AccountProvider.login`），
 *       同时整条响应被拦截（返回 3001）；App Integrity DSPC 在响应带 `x-amap-dspc` 或 HTTP 461 时
 *       进入处置流程（身份验证等）。</li>
 * </ol>
 *
 * <h3>做法</h3>
 * <ol>
 *   <li><b>伪登录态</b>（开关 [Config.K_AMAP_FAKE_LOGIN]，默认关闭，面板可开）：只在「真实未登录」时生效。
 *       在账号 SDK 引擎（`AccountServiceEngineWrapper`）→ SDK（`AccountService`）→ Bundle
 *       （`com.autonavi.bundle.account.model.AccountService`）三层都做兜底：`isLogin()` 返回 true，
 *       空 uid / 空 sessionid / 空 userinfo 用稳定的本地伪身份补齐。真实登录时原样透传，不动真账号。</li>
 *   <li><b>登录入口抑制</b>（仅伪登录态开启时）：`openLoginHomePage*` / `openQuickLoginPage` 等登录页入口直接空实现；
 *       `PreLoginInterceptor.onInterceptStartPage` 不再拦截服务端下发的「预登录」页面。</li>
 *   <li><b>风控/强制登录处置旁路</b>（开关 [Config.K_AMAP_FC_BYPASS]，默认关闭，面板可开）：
 *       保留阿里安全 FC（`FCProcessor.processResponse`）的静默 Cookie / WUA 刷新与 `RETRY`
 *       通路，避免地点详情 `/ws/shield/search/poi/detail` 报「网络好像开小差了」（#83）；
 *       开启后拦截强制登录面板（`AccountProvider.login` 直接 `onComplete(false)`，释放 `FCProcessor` 锁）
 *       与 App Integrity DSPC 处置弹窗（`DisposalDSPCInterceptor.onDSPCResponseIntercepted` 返回 false）。</li>
 * </ol>
 *
 * <p>调试属性（仅验证用，普通用户不需要）：
 * `adb shell setprop debug.nk.fake_login_force 1` —— 即使真实已登录也强制返回伪身份；
 * 置 0 或删除即恢复正常透传。</p>
 */
object AmapFakeLogin {

    private const val TAG = MainHook.TAG

    private const val PROP_FORCE = "debug.nk.fake_login_force"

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
    private const val CLS_FC_MAIN_ACTION = "com.alibaba.wireless.security.open.middletier.fc.FCAction\$FCMainAction"
    private const val CLS_HTTP_RESPONSE = "com.autonavi.core.network.inter.response.HttpResponse"
    private const val CLS_DSPC = "com.amap.bundle.appintegrity.disposal.DisposalDSPCInterceptor"
    private const val CLS_ACCOUNT_PROVIDER = "com.autonavi.minimap.app.network.context.AccountProvider"
    private const val CLS_FC_LOGIN_LISTENER = "com.amap.bundle.network.fcp.IFCLoginListener"
    private const val CLS_MINE_TAB = "com.autonavi.bundle.amaphome.model.HomeTabInitConfigMineV2"
    private const val CLS_NETWORK_CONTEXT = "com.autonavi.minimap.app.network.context.NetworkContextImpl"

    /** 伪身份展示名：刻意写成「游客」，不给用户造成「已登录真实账号」的误解。 */
    private const val NICK = "游客"

    private val fakeFlag = Config.flag(Config.K_AMAP_FAKE_LOGIN)
    private val bypassFlag = Config.flag(Config.K_AMAP_FC_BYPASS)

    @Volatile private var installed = false
    @Volatile private var forceFake = false
    /** 原生引擎最近一次 isLogin 的真实结果；用于区分「真实已登录」与「退出后残留的半截账号数据」。 */
    @Volatile private var realEngineLogin: Boolean? = null

    @Volatile private var uidCache: String? = null
    @Volatile private var sessionCache: String? = null
    @Volatile private var jsonCache: String? = null
    @Volatile private var sdkUserCache: Any? = null
    @Volatile private var entityUserCache: Any? = null

    private val once = ConcurrentHashMap.newKeySet<String>()

    @JvmStatic
    fun install(cl: ClassLoader) {
        if (installed) return
        installed = true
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

    /** 风控/强制登录处置旁路是否生效。 */
    private fun bypassOn(): Boolean {
        return try { bypassFlag.on() } catch (t: Throwable) { false }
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

        // ★ #83 修复：不再拦截 FCProcessor.processResponse。
        //   直接返回 0 会阻断阿里安全 SecurityGuard 静默刷新 x5sec / WUA 并触发 FCMainAction.RETRY，
        //   导致 /ws/shield/search/poi/detail 拿到未重试的挑战包而提示「咿…网络好像开小差了」。
        //   放行静默风控刷新，只拦截下面的强制登录入口（AccountProvider.login）和 DSPC 弹窗。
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
