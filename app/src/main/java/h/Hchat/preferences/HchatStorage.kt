package h.Hchat.preferences

import android.content.Context
import android.content.SharedPreferences
import com.tencent.mmkv.MMKV
import com.tencent.mmkv.MMKVHandler
import com.tencent.mmkv.MMKVLogLevel
import com.tencent.mmkv.MMKVRecoverStrategic
import h.Hchat.loader.utils.NativeLibraryLoader
import h.Hchat.utils.HLog
import io.fastkv.FastKV
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 配置存储统一入口。
 *
 * 主后端与 WCS 一致改成腾讯 MMKV（MMKV.MULTI_PROCESS_MODE）：
 * - 每个配置名对应 Hchat/mmkv/<name> 与 <name>.crc，增量追加写 + CRC 校验 + 跨进程锁；
 * - 微信进程重启、被强杀、小程序进程并发读写时，不会再像 FastKV 那样在 A/B 双文件
 *   校验失败后静默 clearData 重建空文件。
 *
 * 升级 / 重装兼容：
 * - 旧版 FastKV 遗留的 Hchat/<name>.kva(.kvb/.kvc) 会在首次打开该配置时自动读取并写入
 *   MMKV（已有键不覆盖），随后把旧文件归档到 Hchat/fastkv_legacy/；
 * - 模块主进程启动时 [migrateLegacyFastKv] 会扫一遍所有 .kva，确保旧配置全部迁走。
 *
 * MMKV 初始化失败时自动回退旧 FastKV 后端，保证模块仍然可用。
 */
object HchatStorage {
    private const val TAG = "[Hchat:Storage]"
    private const val DIR_NAME = "Hchat"
    private const val MMKV_DIR_NAME = "mmkv"
    private const val LEGACY_ARCHIVE_DIR_NAME = "fastkv_legacy"
    private const val LEGACY_TMP_DIR_NAME = ".fastkv_migrate"
    private val LEGACY_SUFFIXES = arrayOf(".kva", ".kvb", ".kvc")

    private enum class Backend { NONE, MMKV, FASTKV }

    private val cache = ConcurrentHashMap<String, SharedPreferences>()
    @Volatile private var backend = Backend.NONE
    @Volatile private var retired = false

    /**
     * 热重载：MMKV 在 closeForHotReload() 中逐个 close；新类加载器重新 initialize 时，
     * NativeLibraryLoader 会给 libmmkv.so 解出带加载器标记的新副本再加载。
     */
    fun enableHotReload(): Boolean = !retired

    fun closeForHotReload(): Boolean {
        retired = true
        val entries = synchronized(cache) {
            val values = cache.values.toList()
            cache.clear()
            values
        }
        for (prefs in entries) {
            when (val raw = rawPrefs(prefs)) {
                is MMKV -> runCatching { raw.close() }
                    .onFailure { HLog.e("$TAG 热重载关闭 MMKV 失败: ${it.message}", it) }
                is FastKV -> runCatching { raw.close() }
                    .onFailure { HLog.e("$TAG 热重载关闭 FastKV 失败: ${it.message}", it) }
            }
        }
        return true
    }

    private fun rawPrefs(prefs: SharedPreferences): Any =
        if (prefs is ListenablePrefs) prefs.delegate else prefs

    @JvmStatic
    fun preferences(context: Context, name: String): SharedPreferences {
        if (retired) return RETIRED_PREFS
        val appContext = context.applicationContext ?: context
        val cacheKey = cacheKey(appContext, name)
        cache[cacheKey]?.let { return it }
        synchronized(cache) {
            cache[cacheKey]?.let { return it }
            if (retired) return RETIRED_PREFS
            val created = create(appContext, name)
            cache[cacheKey] = created
            return created
        }
    }

    private object RETIRED_PREFS : SharedPreferences {
        private val noopEditor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = this
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = this
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = this
            override fun remove(key: String?) = this
            override fun clear() = this
            override fun commit() = false
            override fun apply() {}
        }
        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getString(key: String?, defValue: String?) = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun contains(key: String?) = false
        override fun edit(): SharedPreferences.Editor = noopEditor
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    /**
     * MMKV / FastKV 的 SharedPreferences 实现都不支持变更监听（MMKV 会直接抛
     * UnsupportedOperationException("Intentionally Not implement in MMKV")），
     * 而许多功能在安装时注册监听来热应用配置。这里用一层薄包装维护本地监听器，
     * 并在 commit()/apply() 后按变更的键回调。
     */
    private class ListenablePrefs(val delegate: SharedPreferences) : SharedPreferences {
        private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = delegate.all
        override fun getString(key: String?, defValue: String?): String? = delegate.getString(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            delegate.getStringSet(key, defValues)

        override fun getInt(key: String?, defValue: Int): Int = delegate.getInt(key, defValue)
        override fun getLong(key: String?, defValue: Long): Long = delegate.getLong(key, defValue)
        override fun getFloat(key: String?, defValue: Float): Float = delegate.getFloat(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = delegate.getBoolean(key, defValue)
        override fun contains(key: String?): Boolean = delegate.contains(key)
        override fun edit(): SharedPreferences.Editor = ListenableEditor(delegate.edit())

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }

        private inner class ListenableEditor(private val editor: SharedPreferences.Editor) : SharedPreferences.Editor {
            private val changedKeys = LinkedHashSet<String?>()

            private fun record(key: String?, op: () -> Unit): SharedPreferences.Editor {
                synchronized(changedKeys) { changedKeys.add(key) }
                op()
                return this
            }

            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                record(key) { editor.putString(key, value) }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                record(key) { editor.putStringSet(key, values) }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                record(key) { editor.putInt(key, value) }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                record(key) { editor.putLong(key, value) }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                record(key) { editor.putFloat(key, value) }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                record(key) { editor.putBoolean(key, value) }

            override fun remove(key: String?): SharedPreferences.Editor =
                record(key) { editor.remove(key) }

            override fun clear(): SharedPreferences.Editor {
                runCatching {
                    val oldKeys = delegate.all.keys
                    synchronized(changedKeys) { changedKeys.addAll(oldKeys) }
                }
                editor.clear()
                return this
            }

            override fun commit(): Boolean {
                val ok = editor.commit()
                if (ok) notifyChanged()
                return ok
            }

            override fun apply() {
                editor.apply()
                notifyChanged()
            }

            private fun notifyChanged() {
                val keys = synchronized(changedKeys) {
                    if (changedKeys.isEmpty()) return
                    val copy = changedKeys.toList()
                    changedKeys.clear()
                    copy
                }
                for (listener in listeners) {
                    for (key in keys) {
                        runCatching { listener.onSharedPreferenceChanged(this@ListenablePrefs, key) }
                    }
                }
            }
        }
    }

    @JvmStatic
    fun reopenIfFilesMissing(context: Context, name: String): SharedPreferences {
        if (retired) return RETIRED_PREFS
        val appContext = context.applicationContext ?: context
        if (ensureBackend(appContext) == Backend.MMKV && !mmkvFile(appContext, name).isFile) {
            synchronized(cache) {
                if (retired) return RETIRED_PREFS
                cache.remove(cacheKey(appContext, name))
                runCatching { MMKV.removeStorage(name) }
                    .onFailure { HLog.e("$TAG 清理缺失的 MMKV 实例失败: $name ${it.message}", it) }
            }
        }
        return preferences(appContext, name)
    }

    /**
     * 升级 / 重装后的旧 FastKV 一次性迁移：扫描 Hchat 根目录下的 *.kva，
     * 逐个打开对应配置触发迁移，完成后旧文件归档到 Hchat/fastkv_legacy/。
     */
    @JvmStatic
    fun migrateLegacyFastKv(context: Context) {
        if (retired) return
        val appContext = context.applicationContext ?: context
        val dir = storageDir(appContext)
        val names = dir.listFiles { file ->
            file.isFile && file.name.endsWith(".kva")
        }?.map { it.name.substring(0, it.name.length - 4) }?.filter { it.isNotEmpty() }.orEmpty()
        if (names.isEmpty()) return
        HLog.i("$TAG 检测到旧 FastKV 配置 ${names.size} 项，开始迁移到 MMKV")
        var failed = 0
        for (name in names) {
            try {
                preferences(appContext, name)
            } catch (e: Throwable) {
                failed++
                HLog.e("$TAG 旧配置迁移失败: $name ${e.message}", e)
            }
        }
        HLog.i("$TAG 旧 FastKV 配置迁移结束: total=${names.size} failed=$failed")
    }

    private fun create(context: Context, name: String): SharedPreferences {
        if (ensureBackend(context) == Backend.MMKV) {
            val mmkv = runCatching { MMKV.mmkvWithID(name, MMKV.MULTI_PROCESS_MODE) }.getOrNull()
            if (mmkv != null) {
                migrateLegacyIfNeeded(context, name, mmkv)
                return ListenablePrefs(mmkv)
            }
            HLog.e("$TAG 打开 MMKV 失败，临时回退 FastKV: $name")
        }
        return ListenablePrefs(FastKV.Builder(storageDir(context).absolutePath, name).build())
    }

    private fun ensureBackend(context: Context): Backend {
        backend.takeIf { it != Backend.NONE }?.let { return it }
        synchronized(this) {
            if (backend != Backend.NONE) return backend
            backend = if (initMmkv(context)) {
                Backend.MMKV
            } else {
                HLog.e("$TAG MMKV 初始化失败，临时回退旧 FastKV 后端")
                Backend.FASTKV
            }
            return backend
        }
    }

    private fun initMmkv(context: Context): Boolean {
        return try {
            val dir = mmkvDir(context)
            if (!dir.isDirectory && !dir.mkdirs()) {
                HLog.e("$TAG 创建 MMKV 目录失败: ${dir.absolutePath}")
                return false
            }
            val loader = MMKV.LibLoader { library ->
                NativeLibraryLoader.loadMmkvLibrary(context, HchatStorage::class.java.classLoader, library)
            }
            val handler = object : MMKVHandler {
                override fun onMMKVCRCCheckFail(mmapID: String?): MMKVRecoverStrategic {
                    HLog.e("$TAG MMKV CRC 校验失败: $mmapID")
                    return MMKVRecoverStrategic.OnErrorDiscard
                }

                override fun onMMKVFileLengthError(mmapID: String?): MMKVRecoverStrategic {
                    HLog.e("$TAG MMKV 文件长度异常: $mmapID")
                    return MMKVRecoverStrategic.OnErrorDiscard
                }

                override fun wantLogRedirecting(): Boolean = true

                override fun mmkvLog(
                    level: MMKVLogLevel?,
                    file: String?,
                    line: Int,
                    function: String?,
                    message: String?
                ) {
                    val text = "$TAG[mmkv] ${file ?: "?"}:$line ${function.orEmpty()} ${message.orEmpty()}"
                    if (level == MMKVLogLevel.LevelError || level == MMKVLogLevel.LevelWarning) {
                        HLog.e(text)
                    } else {
                        HLog.i(text)
                    }
                }
            }
            val root = MMKV.initialize(
                context,
                dir.absolutePath,
                loader,
                MMKVLogLevel.LevelInfo,
                handler
            )
            HLog.i("$TAG MMKV 初始化完成: root=$root version=${MMKV.version()}")
            true
        } catch (e: Throwable) {
            HLog.e("$TAG MMKV 初始化失败: ${e.message}", e)
            false
        }
    }

    /**
     * 把旧版 FastKV 文件复制到临时目录后读取，避免 FastKV 在遇到损坏文件时把原文件清掉。
     * 只补写 MMKV 里还不存在的键，已有新值不覆盖；读取成功后旧文件归档。
     */
    private fun migrateLegacyIfNeeded(context: Context, name: String, mmkv: MMKV) {
        val dir = storageDir(context)
        val legacyFiles = LEGACY_SUFFIXES.map { File(dir, name + it) }.filter { it.isFile }
        if (legacyFiles.isEmpty()) return

        val tempRoot = File(dir, LEGACY_TMP_DIR_NAME)
        val tempDir = File(tempRoot, "$name-${System.nanoTime()}")
        var readOk = false
        try {
            if (!tempDir.isDirectory && !tempDir.mkdirs()) {
                HLog.e("$TAG 创建迁移临时目录失败: ${tempDir.absolutePath}")
                return
            }
            for (file in legacyFiles) {
                file.copyTo(File(tempDir, file.name), overwrite = true)
            }
            val legacyPrefs = FastKV.Builder(tempDir.absolutePath, name).build()
            val values: Map<String, *> = try {
                legacyPrefs.all
            } finally {
                runCatching { legacyPrefs.close() }
            }
            readOk = true
            var imported = 0
            var kept = 0
            val editor = mmkv.edit()
            for ((key, value) in values) {
                if (mmkv.contains(key)) {
                    kept++
                    continue
                }
                when (value) {
                    null -> continue
                    is Boolean -> {
                        editor.putBoolean(key, value)
                        imported++
                    }
                    is Int -> {
                        editor.putInt(key, value)
                        imported++
                    }
                    is Long -> {
                        editor.putLong(key, value)
                        imported++
                    }
                    is Float -> {
                        editor.putFloat(key, value)
                        imported++
                    }
                    is String -> {
                        editor.putString(key, value)
                        imported++
                    }
                    is Set<*> -> {
                        editor.putStringSet(key, value.mapNotNull { it as? String }.toSet())
                        imported++
                    }
                    is ByteArray -> {
                        if (mmkv.encode(key, value)) imported++ else kept++
                    }
                    else -> {
                        kept++
                        HLog.e("$TAG 跳过不支持的旧配置类型: $name/$key ${value.javaClass.name}")
                    }
                }
            }
            if (imported > 0) editor.apply()
            HLog.i("$TAG FastKV → MMKV 迁移完成: $name imported=$imported kept=$kept legacy=${values.size}")
        } catch (e: Throwable) {
            HLog.e("$TAG FastKV 迁移失败，保留旧文件待下次重试: $name ${e.message}", e)
        } finally {
            runCatching { tempDir.deleteRecursively() }
            runCatching { tempRoot.delete() }
        }
        if (readOk) archiveLegacyFiles(context, name)
    }

    private fun archiveLegacyFiles(context: Context, name: String) {
        val dir = storageDir(context)
        val archiveDir = File(dir, LEGACY_ARCHIVE_DIR_NAME)
        if (!archiveDir.isDirectory && !archiveDir.mkdirs()) {
            HLog.e("$TAG 创建旧配置归档目录失败: ${archiveDir.absolutePath}")
            return
        }
        for (suffix in LEGACY_SUFFIXES) {
            val source = File(dir, name + suffix)
            if (!source.isFile) continue
            val target = File(archiveDir, source.name)
            runCatching {
                if (target.exists()) target.delete()
                if (!source.renameTo(target)) {
                    source.copyTo(target, overwrite = true)
                    source.delete()
                }
            }.onFailure { HLog.e("$TAG 归档旧配置失败: ${source.name} ${it.message}", it) }
        }
    }

    private fun cacheKey(context: Context, name: String): String = "${context.packageName}:$name"

    @JvmStatic
    fun storageDir(context: Context): File {
        val base = try {
            context.dataDir
        } catch (_: Throwable) {
            context.filesDir
        }
        val dir = File(base, DIR_NAME)
        if (!dir.isDirectory && !dir.mkdirs()) {
            HLog.e("$TAG 创建目录失败: ${dir.absolutePath}")
        }
        return dir
    }

    private fun mmkvDir(context: Context): File = File(storageDir(context), MMKV_DIR_NAME)

    private fun mmkvFile(context: Context, name: String): File = File(mmkvDir(context), name)
}
