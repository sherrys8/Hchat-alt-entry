package h.Hchat.hooks.items.floatingchatfooter

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import h.Hchat.hooks.core.MethodHook
import io.github.libxposed.api.XposedInterface.HookHandle
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Port of WCS `FloatingChatFooter`'s panel-above-input machinery.
 *
 * WCS moves `ChatFooterBottom` from the input column to the top of the ChatFooter root and
 * rewrites the margins WeChat computes for the old (panel-below) layout. Because WeChat drives
 * panel opening through a handful of private methods, the same hooks are installed here by
 * locating the methods through their log-string anchors (`DexKit`), exactly like WCS does.
 *
 * All hooks are no-ops unless a footer controller currently runs in WCS card mode with
 * "panel above" active, so the legacy capsule style is untouched.
 */
internal object WcsFooterHooks {
    const val PANEL_STATE_NONE = 0
    const val PANEL_STATE_SMILEY = 2
    const val PANEL_STATE_APP = 3

    private const val CHAT_FOOTER_CLASS = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
    private const val APP_PANEL_CLASS = "com.tencent.mm.pluginsdk.ui.chat.AppPanel"
    private const val PANEL_RESERVE_DP = 120
    private const val MIN_PANEL_DP = 160

    private val controllers = WeakHashMap<View, FloatingChatFooterController>()
    private val naturalPanelHeights = WeakHashMap<View, Int>()
    private val appPanelBodies = WeakHashMap<View, View>()
    val keyboardScrolls = WeakHashMap<View, Int>()
    val dragExtents = WeakHashMap<View, Int>()
    val savedPanelTranslations = WeakHashMap<View, Float>()

    @Volatile
    private var resizingAppPanel = false

    @Volatile
    private var hooksInstalled = false

    @Volatile
    private var installInFlight = false

    @Volatile
    private var featureContext: FeatureContext? = null

    @Volatile
    private var logger: ((String, Throwable?) -> Unit)? = null

    @Volatile
    private var switchPanelMethod: Method? = null

    @Volatile
    private var configPanelMethod: Method? = null

    private val attachedUnhooks = ArrayList<HookHandle>()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HchatWcsFooterHooks").apply { isDaemon = true }
    }

    fun attach(context: FeatureContext, log: (String, Throwable?) -> Unit) {
        featureContext = context
        logger = log
        scheduleInstall()
    }

    fun isHooksInstalled(): Boolean = hooksInstalled

    fun register(footer: View, controller: FloatingChatFooterController) {
        synchronized(controllers) { controllers[footer] = controller }
    }

    fun unregister(footer: View) {
        synchronized(controllers) { controllers.remove(footer) }
    }

    fun controllerFor(footer: View?): FloatingChatFooterController? {
        if (footer == null) return null
        return synchronized(controllers) { controllers[footer] }
    }

    fun hasPanelAboveActive(): Boolean {
        synchronized(controllers) {
            if (controllers.isEmpty()) return false
            return controllers.values.any { it.isWcsPanelAboveActive() }
        }
    }

    fun isResizingAppPanel(): Boolean = resizingAppPanel

    fun recordNaturalPanelHeight(appPanel: View, px: Int) {
        if (px > 0) naturalPanelHeights[appPanel] = px
    }

    fun naturalPanelHeight(appPanel: View): Int? = naturalPanelHeights[appPanel]

    fun release() {
        featureContext = null
        hooksInstalled = false
        installInFlight = false
        synchronized(controllers) { controllers.clear() }
        naturalPanelHeights.clear()
        appPanelBodies.clear()
        keyboardScrolls.clear()
        dragExtents.clear()
        savedPanelTranslations.clear()
        synchronized(attachedUnhooks) {
            attachedUnhooks.forEach { runCatching { HookRegistry.get().unhook(it) } }
            attachedUnhooks.clear()
        }
    }

    private fun scheduleInstall() {
        if (hooksInstalled || installInFlight) return
        if (featureContext == null) return
        installInFlight = true
        worker.execute {
            runCatching { installBlocking() }
                .onFailure { logger?.invoke("WCS 悬浮底栏 Hook 安装异常", it) }
            installInFlight = false
        }
    }

    private fun installBlocking() {
        val ctx = featureContext ?: return
        val classLoader = ctx.hostClassLoader()
        val footerClass = KavaReflector.loadClass(CHAT_FOOTER_CLASS, classLoader) ?: run {
            logger?.invoke("WCS 悬浮底栏: 未找到 ChatFooter 类", null)
            return
        }

        val newUnhooks = ArrayList<HookHandle>()

        // switchPanel(int state, boolean, int) — 面板状态机
        val switchPanel = findMethod(
            ctx,
            listOf("MicroMsg.ChatFooter", "switchPanel: %s, %s"),
            "ChatFooter"
        ) { m ->
            m.returnType == Void.TYPE &&
                m.parameterTypes.size == 3 &&
                (m.parameterTypes[0] == Integer.TYPE || m.parameterTypes[0] == Integer::class.java) &&
                (m.parameterTypes[1] == java.lang.Boolean.TYPE || m.parameterTypes[1] == Boolean::class.java) &&
                (m.parameterTypes[2] == Integer.TYPE || m.parameterTypes[2] == Integer::class.java)
        }
        val configPanel = findMethod(
            ctx,
            listOf("MicroMsg.ChatFooter", "configPanel: %s, %s, %s, %s, %s"),
            "ChatFooter"
        ) { m ->
            m.returnType == Void.TYPE &&
                m.parameterTypes.size == 3 &&
                (m.parameterTypes[0] == Integer.TYPE || m.parameterTypes[0] == Integer::class.java)
        }

        if (switchPanel != null && configPanel != null) {
            switchPanelMethod = switchPanel
            configPanelMethod = configPanel
            newUnhooks.add(
                HookRegistry.get().hook(
                    switchPanel,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            val state = param.args.getOrNull(0) as? Int ?: return
                            controllerFor(footer)?.onWcsSwitchPanel(state, after = false)
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            val state = param.args.getOrNull(0) as? Int ?: return
                            controllerFor(footer)?.onWcsSwitchPanel(state, after = true)
                        }
                    }
                )
            )
            newUnhooks.add(
                HookRegistry.get().hook(
                    configPanel,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            val state = param.args.getOrNull(0) as? Int ?: return
                            val flag = param.args.getOrNull(1) as? Boolean ?: true
                            val extra = param.args.getOrNull(2) as? Int ?: -1
                            val controller = controllerFor(footer) ?: return
                            if (controller.handleWcsConfigPanel(state, flag, extra)) {
                                param.result = null
                            }
                        }
                    }
                )
            )
        } else {
            logger?.invoke("WCS 悬浮底栏: 未定位到 switchPanel / configPanel", null)
        }

        // refreshBottomHeight — 微信在这里写 bottomMargin = -面板高
        val refreshBottomHeight = findMethod(
            ctx,
            listOf("MicroMsg.ChatFooter", "[refreshBottomHeight] keyborPx:%d"),
            "ChatFooter"
        ) { m -> m.returnType == Void.TYPE }
        if (refreshBottomHeight != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    refreshBottomHeight,
                    object : MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            controllerFor(footer)?.onWcsRefreshBottomHeight()
                        }
                    }
                )
            )
        } else {
            logger?.invoke("WCS 悬浮底栏: 未定位到 refreshBottomHeight", null)
        }

        // scrollContentTo(int y, boolean, int, int) — 微信靠 translationY 上移 footer 展示面板
        val scrollContentTo = findMethod(
            ctx,
            listOf(
                "MicroMsg.ChattingScrollLayout",
                "scrollContentTo: y:%s, targetScroll:%s, alwaysScroll:%s"
            ),
            "ChattingScrollLayout"
        ) { m ->
            m.returnType == Void.TYPE &&
                m.parameterTypes.size >= 1 &&
                (m.parameterTypes[0] == Integer.TYPE || m.parameterTypes[0] == Integer::class.java)
        }
        if (scrollContentTo != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    scrollContentTo,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val scroll = param.thisObject as? View ?: return
                            val y = param.args.getOrNull(0) as? Int ?: return
                            val footer = findFooterChild(scroll) ?: return
                            val controller = controllerFor(footer) ?: return
                            val override = controller.wcsScrollContentY(scroll, y) ?: return
                            param.args[0] = override
                        }
                    }
                )
            )
        } else {
            logger?.invoke("WCS 悬浮底栏: 未定位到 scrollContentTo", null)
        }

        // enterKeyboardState — 面板已展开时再点表情 / + 键会顺手弹键盘
        val enterKeyboard = findMethod(
            ctx,
            listOf("MicroMsg.ChatFooter", "isScrolling!! pass this event!"),
            "ChatFooter"
        ) { m -> m.returnType == Void.TYPE && m.parameterTypes.isEmpty() }
        if (enterKeyboard != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    enterKeyboard,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            if (controllerFor(footer)?.handleWcsEnterKeyboardState() == true) {
                                param.result = null
                            }
                        }
                    }
                )
            )
        } else {
            logger?.invoke("WCS 悬浮底栏: 未定位到 enterKeyboardState", null)
        }

        // FullScreenEditHelper.updateFullScreenEdtLayoutHeight() — 用面板屏幕位置当编辑器下边界
        val fullScreenEditHeight = findMethod(
            ctx,
            listOf("updateFullScreenEdtLayoutHeight:"),
            null
        ) { m -> m.returnType == Void.TYPE && m.parameterTypes.isEmpty() }
        if (fullScreenEditHeight != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    fullScreenEditHeight,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val owner = param.thisObject ?: return
                            val footer = findOwnerFooter(owner, footerClass) ?: return
                            controllerFor(footer)?.onWcsFullScreenEdit(before = true)
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val owner = param.thisObject ?: return
                            val footer = findOwnerFooter(owner, footerClass) ?: return
                            controllerFor(footer)?.onWcsFullScreenEdit(before = false)
                        }
                    }
                )
            )
        }

        // EmojiPanelDragIndicator.determineExtent(...) — 把可拖出高度压成 0 让把手失效
        val determineExtent = findMethod(
            ctx,
            listOf("MicroMsg.EmojiPanelDragIndicator", "determineExtent: parentHeight="),
            null
        ) { m -> m.parameterTypes.isNotEmpty() }
        if (determineExtent != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    determineExtent,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!hasPanelAboveActive()) return
                            param.args[0] = 0
                        }
                    }
                )
            )
        }

        // AppPanel.setPortHeighPx(int) — 记录面板自然高度
        val appPanelClass = KavaReflector.loadClass(APP_PANEL_CLASS, classLoader)
        val setPortHeight = appPanelClass?.let {
            KavaReflector.findMethodRecursive(it, "setPortHeighPx", Integer.TYPE)
                ?: KavaReflector.findMethodRecursive(it, "setPortHeighPx", Int::class.javaPrimitiveType!!)
        }
        if (setPortHeight != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    setPortHeight,
                    object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (resizingAppPanel) return
                            val px = param.args.getOrNull(0) as? Int ?: return
                            val target = param.thisObject as? View ?: return
                            recordNaturalPanelHeight(target, px)
                        }
                    }
                )
            )
        }

        // ChatFooter.getYFromBottom() — 面板改到上方后修正 popup 的基准偏移
        val getYFromBottom = KavaReflector.findMethodRecursive(footerClass, "getYFromBottom")
        if (getYFromBottom != null) {
            newUnhooks.add(
                HookRegistry.get().hook(
                    getYFromBottom,
                    object : MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            val controller = controllerFor(footer) ?: return
                            val original = param.result as? Int ?: return
                            val adjusted = controller.adjustWcsYFromBottom(original) ?: return
                            param.result = adjusted
                        }
                    }
                )
            )
        }

        synchronized(attachedUnhooks) {
            attachedUnhooks.forEach { runCatching { HookRegistry.get().unhook(it) } }
            attachedUnhooks.clear()
            attachedUnhooks.addAll(newUnhooks)
        }
        hooksInstalled = switchPanel != null && configPanel != null &&
            refreshBottomHeight != null && scrollContentTo != null
        if (hooksInstalled) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val snapshot = synchronized(controllers) { controllers.values.toList() }
                snapshot.forEach { controller ->
                    runCatching { controller.onWcsHooksReady() }
                }
            }
        }
        logger?.invoke(
            "WCS 悬浮底栏 Hook 安装完成: switch=${switchPanel != null} config=${configPanel != null} " +
                "refresh=${refreshBottomHeight != null} scroll=${scrollContentTo != null} " +
                "enterKeyboard=${enterKeyboard != null} fullEdit=${fullScreenEditHeight != null} " +
                "extent=${determineExtent != null} appPanel=${setPortHeight != null}",
            null
        )
    }

    private fun findMethod(
        ctx: FeatureContext,
        anchors: List<String>,
        declaredClassContains: String?,
        predicate: (Method) -> Boolean
    ): Method? {
        val found = runCatching {
            ctx.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(
                        MethodMatcher().apply {
                            usingStrings(anchors)
                            if (!declaredClassContains.isNullOrBlank()) {
                                declaredClass(
                                    "com.tencent.mm.pluginsdk.ui",
                                    StringMatchType.Contains,
                                    false
                                )
                            }
                        }
                    )
                }
            ).mapNotNull { data ->
                runCatching { data.getMethodInstance(ctx.hostClassLoader()) }.getOrNull()
            }
        }.getOrElse {
            logger?.invoke("WCS 悬浮底栏: DexKit 查找失败 ${anchors.firstOrNull()}", it)
            emptyList()
        }
        return found.firstOrNull { m ->
            (declaredClassContains == null || m.declaringClass.name.contains(declaredClassContains)) &&
                predicate(m)
        }
    }

    fun invokeSwitchPanel(footer: View, state: Int, flag: Boolean, extra: Int): Boolean {
        val method = switchPanelMethod ?: return false
        return runCatching {
            method.invoke(footer, state, flag, extra)
            true
        }.getOrElse {
            logger?.invoke("WCS 悬浮底栏: 调用 switchPanel 失败", it)
            false
        }
    }

    fun invokeConfigPanel(footer: View, state: Int, flag: Boolean, extra: Int): Boolean {
        val method = configPanelMethod ?: return false
        return runCatching {
            method.invoke(footer, state, flag, extra)
            true
        }.getOrElse {
            logger?.invoke("WCS 悬浮底栏: 调用 configPanel 失败", it)
            false
        }
    }

    fun findFooterChild(scroll: View): View? {
        if (scroll !is ViewGroup) return null
        for (i in 0 until scroll.childCount) {
            val child = scroll.getChildAt(i)
            if (child is View && synchronized(controllers) { controllers.containsKey(child) }) return child
        }
        // fallback: class name match (controller may not be registered yet)
        for (i in 0 until scroll.childCount) {
            val child = scroll.getChildAt(i)
            if (child.javaClass.name == CHAT_FOOTER_CLASS) return child
        }
        return null
    }

    private fun findOwnerFooter(owner: Any, footerClass: Class<*>): View? {
        var clazz: Class<*>? = owner.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (field.type == footerClass) {
                    runCatching {
                        field.isAccessible = true
                        return field.get(owner) as? View
                    }
                }
            }
            clazz = clazz.superclass
        }
        return null
    }

    fun findAppPanel(footer: View): View? {
        val target = APP_PANEL_CLASS
        fun walk(v: View): View? {
            if (v.javaClass.name == target) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        return walk(footer)
    }

    fun readKeyboardHeightPx(footer: View): Int? {
        val clazz = footer.javaClass
        for (name in listOf("getKeyBordHeightPX", "getKeyBoardHeightPX", "keyBordHeightPX")) {
            runCatching {
                val m = KavaReflector.findMethodRecursive(clazz, name)
                if (m != null && m.parameterTypes.isEmpty()) {
                    val value = m.invoke(footer) as? Int
                    if (value != null) return value
                }
            }
        }
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (field in c.declaredFields) {
                if (field.name == "keyBordHeightPX" || field.name == "keyBoardHeightPX") {
                    runCatching {
                        field.isAccessible = true
                        val value = field.get(footer) as? Int
                        if (value != null) return value
                    }
                }
            }
            c = c.superclass
        }
        return null
    }

    fun resizeAppPanelBody(appPanel: View, natural: Int, target: Int) {
        resizingAppPanel = true
        try {
            val setter = KavaReflector.findMethodRecursive(
                appPanel.javaClass,
                "setPortHeighPx",
                Integer.TYPE
            )
            setter?.invoke(appPanel, target)
        } catch (_: Throwable) {
        } finally {
            resizingAppPanel = false
        }
        val body = appPanelBodies.getOrPut(appPanel) {
            var found: View? = null
            fun walk(v: View) {
                if (found != null) return
                if (v !== appPanel && v.layoutParams?.height == natural) {
                    found = v
                    return
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(appPanel)
            found ?: return
        }
        val blp = body.layoutParams ?: return
        if (blp.height == target) return
        blp.height = target
        body.layoutParams = blp
    }

    fun imeHeight(view: View): Int {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            view.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
        } else {
            0
        }
    }

    fun findActivity(ctx: Context): Activity? {
        var current: Context? = ctx
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    fun panelReservePx(density: Float): Int = (PANEL_RESERVE_DP * density).toInt()
    fun minPanelPx(density: Float): Int = (MIN_PANEL_DP * density).toInt()
}
