package h.Hchat.hooks.core

import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.HookHandle
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier

/**
 * 统一保存 Xposed hook 句柄，便于防御性卸载。
 */
class HookRegistry private constructor() {
    private val lock = Any()
    private val unhooks = IdentityHashMap<HookHandle, String>()
    private val owner = ThreadLocal<String>()
    private data class Slot(val target: Executable?, val id: String)
    private val named = HashMap<Slot, HookHandle>()
    private val previous = HashMap<Slot, HookHandle>()
    private lateinit var framework: XposedInterface
    private val installationLease = ThreadLocal<Long>()
    @Volatile private var generation = 0L
    @Volatile private var retired = false
    private var reloadEnabled = false
    private var activeCalls = 0
    private var reloadBlocker: String? = null

    internal fun currentOwner(): String? = owner.get()

    internal fun <T> withOwner(id: String, action: () -> T): T {
        val outer = owner.get()
        owner.set(id)
        return try { action() } finally {
            if (outer == null) owner.remove() else owner.set(outer)
        }
    }

    internal fun hasOwner(id: String): Boolean = synchronized(lock) { unhooks.values.any { it == id } }

    fun installForOwner(id: String, enabled: BooleanSupplier, install: BooleanSupplier): Boolean {
        try {
            if (!enabled.asBoolean || withOwner(id) { install.asBoolean }) return true
            HLog.e("[Hchat:Hook] 安装失败: $id")
        } catch (error: Throwable) {
            HLog.e("[Hchat:Hook] 安装失败: $id", error)
        }
        if (!unhookOwner(id)) preventHotReload("$id 未完全卸载")
        return false
    }

    internal fun unhookOwner(id: String): Boolean {
        val handles = synchronized(lock) {
            unhooks.entries.filter { it.value == id }.map { it.key }
        }
        var complete = true
        for (handle in handles) {
            try {
                unhook(handle)
            } catch (error: Throwable) {
                complete = false
                HLog.e("[Hchat:Hook] 解除失败: $id", error)
            }
        }
        return complete
    }

    fun installationGeneration(): Long = installationLease.get() ?: generation

    fun isInstallationGenerationActive(generation: Long): Boolean = !retired && this.generation == generation

    fun <T> withInstallationGeneration(generation: Long, action: () -> T): T {
        val previous = installationLease.get()
        if (!isInstallationGenerationActive(generation) || previous != null && previous != generation) {
            throw CancellationException("安装代次已失效")
        }
        installationLease.set(generation)
        try { return action() }
        finally {
            if (previous == null) installationLease.remove() else installationLease.set(previous)
        }
    }

    fun bind(framework: XposedInterface) = synchronized(lock) {
        this.framework = framework
    }

    fun deoptimize(method: Executable?): Boolean {
        if (method == null) return false
        val api = synchronized(lock) { if (::framework.isInitialized) framework else null } ?: return false
        return runCatching { api.deoptimize(method) }.getOrDefault(false)
    }

    fun deoptimizeAllMethods(owner: Class<*>, name: String): Int {
        var count = 0
        for (method in KavaReflector.declaredMethods(owner)) {
            if (method.name == name && !Modifier.isAbstract(method.modifiers) && deoptimize(method)) {
                count++
            }
        }
        return count
    }

    @Throws(Throwable::class)
    fun invokeOrigin(method: Method, thisObject: Any?, vararg args: Any?): Any? {
        val api = synchronized(lock) {
            check(::framework.isInitialized) { "XposedInterface 未绑定" }
            framework
        }
        return api.getInvoker(method)
            .setType(XposedInterface.Invoker.Type.ORIGIN)
            .invoke(thisObject, *args)
    }

    @Throws(Throwable::class)
    fun invokeSpecial(method: Method, thisObject: Any, vararg args: Any?): Any? {
        val api = synchronized(lock) {
            check(::framework.isInitialized) { "XposedInterface 未绑定" }
            framework
        }
        return api.getInvoker(method)
            .setType(XposedInterface.Invoker.Type.ORIGIN)
            .invokeSpecial(thisObject, *args)
    }

    @Throws(Throwable::class)
    fun <T> newInstanceOrigin(constructor: Constructor<T>, vararg args: Any?): T {
        val api = synchronized(lock) {
            check(::framework.isInitialized) { "XposedInterface 未绑定" }
            framework
        }
        return api.getInvoker(constructor)
            .setType(XposedInterface.Invoker.Type.ORIGIN)
            .newInstance(*args)
    }

    private var retiring = false

    fun enableHotReload() = synchronized(lock) {
        check(!reloadEnabled && !retired && unhooks.isEmpty())
        reloadEnabled = true
    }

    fun preventHotReload(reason: String) = synchronized(lock) {
        if (reloadEnabled && reloadBlocker == null) reloadBlocker = reason
    }

    fun retireForHotReload(release: BooleanSupplier): String? = retireForHotReload(release, false)

    fun retireForHotReload(
        release: BooleanSupplier,
        allowInFlight: Boolean
    ): String? = synchronized(lock) {
        if (!reloadEnabled) return "当前进程不支持热重载"
        if (retired) return "旧代已退出"
        reloadBlocker?.let { return it }
        retiring = true
        val deadline = System.nanoTime() + 300_000_000L
        while (activeCalls != 0) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) {
                if (!allowInFlight) {
                    retiring = false
                    return "Hook 回调正在执行"
                }
                break
            }
            runCatching { (lock as Object).wait(remainingMs.coerceAtMost(20L)) }
        }
        val released = try {
            release.asBoolean
        } catch (error: Throwable) {
            retiring = false
            throw error
        }
        if (!released) {
            retiring = false
            return "配置存储尚未空闲"
        }
        retired = true
        generation++
        unhooks.clear()
        named.clear()
        null
    }

    private fun wrap(callback: XposedInterface.Hooker): XposedInterface.Hooker {
        val hooker = if (callback is MethodHook) HookMonitor(callback) else callback
        return if (reloadEnabled) guarded(hooker) else hooker
    }

    private fun guarded(callback: XposedInterface.Hooker) = XposedInterface.Hooker { chain ->
        val entered = synchronized(lock) {
            if (!retired && !retiring) activeCalls++
            !retired && !retiring
        }
        if (!entered) return@Hooker chain.proceed()
        try {
            callback.intercept(chain)
        } finally {
            synchronized(lock) {
                activeCalls--
                if (retiring && activeCalls == 0) (lock as Object).notifyAll()
            }
        }
    }

    fun restoreHooks(handles: List<HookHandle>, prepare: Runnable, restore: BooleanSupplier): Boolean {
        try {
            prepare.run()
        } catch (error: Throwable) {
            runCatching { releaseOld(handles) }.onFailure(error::addSuppressed)
            throw error
        }
        val obsolete = ArrayList<HookHandle>()
        synchronized(lock) {
            check(reloadEnabled && !retired && unhooks.isEmpty() && previous.isEmpty())
            for (handle in handles) {
                val id = handle.id
                if (id != null && id.startsWith(CHAIN_ID)) {
                    previous.put(Slot(handle.executable, id), handle)?.let(obsolete::add)
                } else {
                    obsolete.add(handle)
                }
            }
        }
        try {
            releaseOld(obsolete)
            val restored = restore.asBoolean
            releaseOld(takePrevious())
            return restored
        } catch (error: Throwable) {
            preventHotReload("旧 Hook 交接失败")
            runCatching { releaseOld(takePrevious()) }.onFailure(error::addSuppressed)
            unhookAll()
            throw error
        }
    }

    private fun takePrevious() = synchronized(lock) {
        previous.values.toList().also { previous.clear() }
    }

    private fun releaseOld(handles: List<HookHandle>) {
        var failure: IllegalStateException? = null
        for (handle in handles) {
            try {
                handle.unhook()
            } catch (error: Throwable) {
                if (failure == null) failure = IllegalStateException("旧 Hook 未完全释放，请重启进程", error)
                else failure.addSuppressed(error)
            }
        }
        if (failure != null) throw failure
    }

    @JvmOverloads
    fun intercept(
        method: Executable,
        id: String,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        callback: XposedInterface.Hooker
    ): HookHandle = synchronized(lock) {
        require(id.isNotBlank())
        if (!isInstallationGenerationActive(installationGeneration())) {
            throw CancellationException("安装代次已失效")
        }
        val slot = Slot(method, "$CHAIN_ID$priority.$id")
        val hooker = wrap(callback)
        val active = named[slot]
        val existing = active ?: previous[slot]
        val handle = existing?.replaceHook(hooker) ?: framework.hook(method)
            .setId(slot.id)
            .setPriority(priority)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
        unhooks[handle] = owner.get() ?: id.substringBefore('.')
        if (active != null && active !== handle) unhooks.remove(active)
        previous.remove(slot)
        named[slot] = handle
        handle
    }

    @JvmOverloads
    fun interceptClassInitializer(
        clazz: Class<*>,
        id: String,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        callback: XposedInterface.Hooker
    ): HookHandle = synchronized(lock) {
        require(id.isNotBlank())
        if (!isInstallationGenerationActive(installationGeneration())) {
            throw CancellationException("安装代次已失效")
        }
        val slot = Slot(null, "$CHAIN_ID$priority.clinit.${clazz.name}.$id")
        val hooker = wrap(callback)
        val active = named[slot]
        val existing = active ?: previous[slot]
        val handle = existing?.replaceHook(hooker) ?: framework.hookClassInitializer(clazz)
            .setId(slot.id)
            .setPriority(priority)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
        unhooks[handle] = owner.get() ?: id.substringBefore('.')
        if (active != null && active !== handle) unhooks.remove(active)
        previous.remove(slot)
        named[slot] = handle
        handle
    }

    @JvmOverloads
    fun interceptAllMethods(
        owner: Class<*>,
        name: String,
        idPrefix: String,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        callback: XposedInterface.Hooker
    ): Set<HookHandle> = interceptAll(
        KavaReflector.declaredMethods(owner).filter { it.name == name && !Modifier.isAbstract(it.modifiers) },
        idPrefix,
        priority,
        callback
    )

    @JvmOverloads
    fun interceptAllConstructors(
        owner: Class<*>,
        idPrefix: String,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        callback: XposedInterface.Hooker
    ): Set<HookHandle> = interceptAll(
        KavaReflector.declaredConstructors(owner),
        idPrefix,
        priority,
        callback
    )

    private fun interceptAll(
        methods: List<Executable>,
        idPrefix: String,
        priority: Int,
        callback: XposedInterface.Hooker
    ): Set<HookHandle> = synchronized(lock) {
        val installed = linkedSetOf<HookHandle>()
        try {
            methods.mapTo(installed) { method ->
                val params = method.parameterTypes.joinToString(",") { it.simpleName }
                intercept(method, "$idPrefix.${method.name}($params)", priority, callback)
            }
        } catch (error: Throwable) {
            installed.forEach { handle -> runCatching { unhook(handle) } }
            throw error
        }
    }

    fun hook(method: Member, callback: MethodHook): HookHandle = synchronized(lock) {
        require(method is Executable) { "只能 Hook 方法或构造器: $method" }
        if (!isInstallationGenerationActive(installationGeneration())) {
            throw CancellationException("安装代次已失效")
        }
        val handle = framework.hook(method)
            .setPriority(callback.priority)
            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept(wrap(callback))
        unhooks[handle] = owner.get() ?: "shared"
        handle
    }

    fun hookAllMethods(owner: Class<*>, name: String, callback: MethodHook): Set<HookHandle> =
        hookAll(KavaReflector.declaredMethods(owner).filter { it.name == name && !Modifier.isAbstract(it.modifiers) }, callback)

    fun hookAllConstructors(owner: Class<*>, callback: MethodHook): Set<HookHandle> =
        hookAll(KavaReflector.declaredConstructors(owner), callback)

    private fun hookAll(methods: List<Executable>, callback: MethodHook): Set<HookHandle> = synchronized(lock) {
        val installed = linkedSetOf<HookHandle>()
        try {
            methods.mapTo(installed) { hook(it, callback) }
        } catch (error: Throwable) {
            installed.forEach { handle -> runCatching { unhook(handle) } }
            throw error
        }
    }

    fun size(): Int = synchronized(lock) { unhooks.size }

    fun unhook(unhook: HookHandle?) {
        if (unhook == null) return
        unhook.unhook()
        // Xposed 解除回调后，还必须释放模块注册表持有的句柄及脚本解释器。
        synchronized(lock) {
            unhooks.remove(unhook)
            named.values.removeAll { it === unhook }
        }
    }

    fun unhookAll() {
        val installed = synchronized(lock) {
            generation++
            named.clear()
            unhooks.keys.toList().also { unhooks.clear() }
        }
        for (unhook in installed) {
            try {
                unhook.unhook()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val CHAIN_ID = "hchat.chain.v1."
        private val INSTANCE = HookRegistry()

        @JvmStatic
        fun get(): HookRegistry = INSTANCE
    }
}
