package h.Hchat.hooks.core

import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker

/** 连续抛错的回调暂时直通，原方法异常不计入。 */
internal class HookMonitor(private val callback: MethodHook) : Hooker, Runnable {
    private var burst = 0
    private var window = 0L
    @Volatile private var resumeAt = 0L

    @Synchronized
    override fun run() {
        val now = System.nanoTime()
        if (burst == 0 || now - window >= 10_000_000_000L) {
            window = now
            burst = 0
        }
        if (++burst >= 5) {
            resumeAt = now + 30_000_000_000L
            burst = 0
        }
    }

    override fun intercept(chain: Chain): Any? {
        val until = resumeAt
        if (until != 0L && System.nanoTime() - until < 0) return chain.proceed()
        return callback.invoke(chain, this)
    }
}
