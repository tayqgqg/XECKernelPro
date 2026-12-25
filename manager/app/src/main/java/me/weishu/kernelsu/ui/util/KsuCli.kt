package me.weishu.kernelsu.ui.util

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.Os
import android.util.Log
import android.widget.Toast
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.weishu.kernelsu.BuildConfig
import me.weishu.kernelsu.Natives
import me.weishu.kernelsu.R
import me.weishu.kernelsu.deviceKmi
import me.weishu.kernelsu.core.tasks.BootKernelVersion
import me.weishu.kernelsu.core.tasks.ExtractImage
import me.weishu.kernelsu.core.tasks.ProbeResult
import me.weishu.kernelsu.core.utils.DataSourceChannel
import me.weishu.kernelsu.ksuApp
import okhttp3.OkHttpClient
import org.json.JSONArray
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.ZipFile

/**
 * @author weishu
 * @date 2023/1/1.
 */
private const val TAG = "KsuCli"

internal fun getKsuDaemonPath(): String {
    return ksuApp.applicationInfo.nativeLibraryDir + File.separator + "libxeccli.so"
}

data class FlashResult(val code: Int, val err: String, val showReboot: Boolean) {
    constructor(result: Shell.Result, showReboot: Boolean) : this(result.code, result.err.joinToString("\n"), showReboot)
    constructor(result: Shell.Result) : this(result, result.isSuccess)
}

// Actual own-driver capability, independent of the installation route and of
// legacy/external KSU identity. Manager crowning can also happen after startup.
private data class RootShellCapabilities(val ownXecAvailable: Boolean, val ownXecManager: Boolean)
private val rootProviderPolicy = RootProviderPolicy()
private data class RootShellCandidate(val shell: Shell, val provider: RootProvider)

private fun rootShellCapabilities(): RootShellCapabilities {
    val available = runCatching { Natives.version > 0 }.getOrDefault(false)
    rootProviderPolicy.observeOwnDriver(available)
    return RootShellCapabilities(available, available && runCatching { Natives.isManager }.getOrDefault(false))
}

private class RootShellSlot {
    @Volatile var candidate: RootShellCandidate? = null
    fun usableShell(): Shell? = candidate?.takeIf {
        rootProviderPolicy.accepts(it.provider) && it.shell.isAlive
    }?.shell
    @Volatile var capabilities: RootShellCapabilities? = null
    @Volatile var needsRefresh: Boolean = true
    @Volatile var retryAtElapsedMs: Long = 0

    /**
     * 连续失败次数，用于退避。0 = 上次探测成功。
     *
     * 为什么需要退避：晚加载（late-load）的内核模块在开机后一段时间才就绪，
     * 而管理器可能被开机广播先拉起来。固定 3s 重试在"模块 20s 才加载完"的机器上
     * 会一直撞空档，表现就是"这次开机 root 掉了"，直到重启才恢复。
     */
    var retryCount: Int = 0

    /** 一次只允许一个后台补探，避免主线程每次访问都点一把线程。 */
    @Volatile
    var refreshScheduled: Boolean = false

    /**
     * 同一个槽位一次只允许一个探测跑在路上。
     *
     * 探测（`createRootShell`）是慢操作，**绝不能在持有 shellLock 时执行** —— 主线程
     * 每一次取 shell 都要拿这把锁，持锁探测会把 ANR 隐患原样搬回来。所以探测在锁外跑，
     * 这个标记只用来防止多个线程同时探。
     */
    @Volatile
    var probing: Boolean = false
}

object KsuCli {
    private const val NON_ROOT_RETRY_MS = 3_000L

    /** 退避上限：晚加载的机器最多每分钟重试两次，够用且不会打满。 */
    private const val NON_ROOT_RETRY_MAX_MS = 30_000L

    /**
     * 首帧先把一条 `sh` 交给调用方之后，第一次补探只等这么久。
     *
     * 3s 是"别反复打 su"的冷却，不是首探延迟：驱动本来就加载好的机器上，
     * 让"获取 Root 失败"在屏幕上停 3 秒纯属自找。
     */
    private const val FIRST_PROBE_DELAY_MS = 500L

    /**
     * 监管线程最多探多少轮（0.5→3→6→12→24→30×3 ≈ 2.6 分钟）后收工，
     * 下一次访问会重新拉起它。留个上限是为了没装 root 的机器上不养一个常驻线程。
     */
    private const val SUPERVISOR_MAX_ATTEMPTS = 8

    /**
     * 单条 CLI 的上限。libsu 的阻塞 exec 不可取消：root shell 卡死时调用线程会
     * 永久停在 ShellImpl 的 job 锁上，于是 superuser 详情 / SUSFS 页“点不动”。
     * 用 Future 兜底超时并丢弃缓存 shell，下一次调用重建，页面才能恢复。
     */
    private const val EXEC_TIMEOUT_MS = 20_000L

    private val commandExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "xec-cli").apply { isDaemon = true }
    }

    /** 丢弃缓存里的 root shell 候选。只在 shell 被判定卡死/超时后调用。 */
    fun invalidateRootShell(globalMnt: Boolean = false) {
        synchronized(shellLock) {
            val slot = if (globalMnt) globalMountSlot else normalSlot
            slot.candidate = null
            slot.needsRefresh = true
            slot.retryAtElapsedMs = 0
            slot.probing = false
        }
    }

    /** 在线程池里跑一次阻塞 CLI；超时就丢弃 root shell 并返回 false。 */
    fun runCli(globalMnt: Boolean, block: () -> Boolean): Boolean {
        val future = commandExecutor.submit<Boolean> { runCatching(block).getOrDefault(false) }
        return try {
            future.get(EXEC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            Log.w(TAG, "xudc command timed out, dropping root shell")
            future.cancel(true)
            invalidateRootShell(globalMnt)
            false
        } catch (e: Exception) {
            Log.w(TAG, "xudc command failed", e)
            false
        }
    }

    /** 在线程池里跑一次阻塞 stdout 捕获；超时就丢弃 root shell 并返回空串。 */
    fun runCapture(globalMnt: Boolean, timeoutMs: Long, block: () -> String): String {
        val future = commandExecutor.submit<String> { runCatching(block).getOrDefault("") }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            Log.w(TAG, "xudc capture timed out, dropping root shell")
            future.cancel(true)
            invalidateRootShell(globalMnt)
            ""
        } catch (e: Exception) {
            Log.w(TAG, "xudc capture failed", e)
            ""
        }
    }

    private val shellLock = Any()
    private val normalSlot = RootShellSlot()
    private val globalMountSlot = RootShellSlot()

    /**
     * 后台补探拿到 root 之后要有人告诉 UI。
     *
     * 开机丢 root 的真正形态往往是"界面没重算"，而不是"root 真没了"：开机广播把
     * 管理器提前拉起来，首帧拿到的是非 root 兜底 shell，那时驱动还没就绪；几秒后
     * 后台补探成功了，可首页的状态只在 init 里算过一遍，于是用户一直看到"无 root"
     * —— 直到手动切页或杀进程重进。这里把探测结果发布成状态流，让首页在
     * false → true 时自己刷一次。
     *
     * 只在**状态翻转**时发值（StateFlow 自带去重），不会因为频繁访问 shell 而抖动。
     */
    private val _rootReady = MutableStateFlow(false)
    val rootReady: StateFlow<Boolean> = _rootReady.asStateFlow()

    /**
     * 是否已经**至少完成过一次**探测。
     *
     * 开机首帧只能先发一条非 root 的兜底 shell（探测不能跑主线程），那一刻
     * `rootAvailable()` 必然是 false —— 那是"还没问到"，不是"拿不到"。告警必须
     * 等这个翻 true 之后再判，否则每次冷启动都会闪一条红色的「获取 Root 失败！」。
     */
    private val _probeSettled = MutableStateFlow(false)
    val probeSettled: StateFlow<Boolean> = _probeSettled.asStateFlow()

    /** 探测日志只在状态翻转时写一行，不记录每次访问。 */
    @Volatile
    private var lastProbeNote: String? = null

    /**
     * 一条**不需要 root** 的普通 shell，给 `boot-info` 这类纯用户态子命令用。
     *
     * 和 [SHELL] 完全分开：这条 shell 不碰 KSU 驱动，所以在还没装 root 的机器上
     * 也一定起得来；正因为如此，安装页读 KMI 才不会因为"没 root"而拿到空结果。
     */
    private val plainShellLock = Any()

    @Volatile
    private var plainShellCache: Shell? = null

    fun plainShell(): Shell = synchronized(plainShellLock) {
        val live = plainShellCache?.takeIf { it.isAlive }
        if (live != null) {
            live
        } else {
            Shell.Builder.create().build("sh").also { plainShellCache = it }
        }
    }

    /**
     * Lazily resolved so constructing this object never probes root before the
     * app needs it - the manager can be started by a broadcast before the root
     * provider is ready.
     */
    val SHELL: Shell
        get() = getOrRetryShell(globalMnt = false)

    val GLOBAL_MNT_SHELL: Shell
        get() = getOrRetryShell(globalMnt = true)

    /**
     * libsu 6's builder checks `isRoot()` on the shell it just started: when `su`
     * runs but has no root yet it discards that candidate and returns a plain
     * `sh` instead of throwing. So a single early build can hand back a live
     * non-root shell, and caching it forever means the manager keeps reporting
     * "no root" even after the provider finishes loading.
     *
     * Reuse a live root shell; reuse a non-root one only until the cooldown
     * expires, then probe again. A replacement is installed only once a root
     * shell is actually obtained. Old shells are never closed here - an in-flight
     * job may still be using one.
     *
     * The probe itself is slow (libsu retries `su`, and a stuck provider can push
     * a shell build into the tens of seconds), and callers include Compose
     * composition and the home screen's root probe. So a *retry* never runs on the
     * main thread: hand back the live fallback and let a worker thread probe.
     */
    private fun getOrRetryShell(globalMnt: Boolean): Shell {
        val slot = if (globalMnt) globalMountSlot else normalSlot
        val capabilities = rootShellCapabilities()
        synchronized(shellLock) {
            if (slot.capabilities != capabilities) {
                slot.capabilities = capabilities
                slot.needsRefresh = true
                slot.retryAtElapsedMs = 0
                slot.retryCount = 0
            }
        }

        // A retired external shell may finish existing jobs, but must never be
        // handed to new jobs after our driver has appeared.
        val cached = slot.usableShell()
        if (cached != null && cached.isAlive && cached.isRoot) {
            if (slot === normalSlot) {
                _probeSettled.value = true
                _rootReady.value = true
            }
            if (slot.needsRefresh) scheduleRefresh(slot, globalMnt)
            return cached
        }
        if (slot === normalSlot) _rootReady.value = false

        val cooling = cached != null && cached.isAlive &&
            SystemClock.elapsedRealtime() < slot.retryAtElapsedMs
        // 有活壳但不是 root：主线程、冷却期两种情况都只把壳交出去，探测交给监管线程。
        if (cached != null && cached.isAlive && (cooling || onMainThread())) {
            scheduleRefresh(slot, globalMnt)
            return cached
        }

        if (onMainThread()) {
            // 2026-11-09：**主线程一律不跑 `su`**。旧实现在"还没有缓存 shell"时会直接
            // 同步探测（libsu 自己还会重试），开机早期驱动没就绪时能把主线程卡上几秒。
            // 现在只做一个**极轻**的 `sh` 兜底，然后交给监管线程补探。
            synchronized(shellLock) {
                val again = slot.usableShell()
                if (again != null && again.isAlive) return again
                val light = runCatching { Shell.Builder.create().build("sh") }.getOrNull()
                if (light != null) {
                    slot.candidate = RootShellCandidate(light, RootProvider.NONE)
                    slot.retryAtElapsedMs = SystemClock.elapsedRealtime() + FIRST_PROBE_DELAY_MS
                    scheduleRefresh(slot, globalMnt)
                    return light
                }
            }
            // 连 sh 都起不来：只能退回同步探测（真没别的选择）。
        }

        val result = probeOnce(slot, globalMnt)
            ?: (slot.usableShell() ?: Shell.Builder.create().build("sh"))
        if (!result.isAlive || !result.isRoot || slot.needsRefresh) {
            scheduleRefresh(slot, globalMnt)
        }
        return result
    }

    /**
     * 真探一次。慢操作（`createRootShell`）在**锁外**跑，绝不让主线程为它排队。
     */
    // Null means contention or a stale capability snapshot, not a failed attempt.
    private fun probeOnce(slot: RootShellSlot, globalMnt: Boolean): Shell? {
        val capabilities = rootShellCapabilities()
        val alreadyRunning = synchronized(shellLock) {
            if (slot.probing) {
                true
            } else {
                slot.probing = true
                false
            }
        }
        if (alreadyRunning) return null

        val candidate = runCatching { createRootShellCandidate(globalMnt) }.getOrNull()
        val currentCapabilities = rootShellCapabilities()
        return synchronized(shellLock) {
            slot.probing = false
            if (capabilities != currentCapabilities) {
                // Do not publish an old probe after late load/crowning. This
                // shell has never escaped to callers, so closing it is safe.
                candidate?.let { runCatching { it.shell.close() } }
                slot.capabilities = currentCapabilities
                slot.needsRefresh = true
                slot.retryAtElapsedMs = 0
                slot.retryCount = 0
                return@synchronized null
            }
            slot.capabilities = capabilities
            applyProbeLocked(slot, candidate)
        }
    }

    /** Caller holds [shellLock]. 只做记账，不做任何慢操作。 */
    private fun applyProbeLocked(slot: RootShellSlot, candidate: RootShellCandidate?): Shell {
        if (slot === normalSlot) _probeSettled.value = true
        val cached = slot.usableShell()
        val shell = candidate?.shell
        if (candidate != null && shell != null && shell.isAlive && shell.isRoot &&
            rootProviderPolicy.accepts(candidate.provider)) {
            val reuseExternal = candidate.provider == RootProvider.EXTERNAL &&
                slot.candidate?.provider == RootProvider.EXTERNAL && cached?.isRoot == true
            if (reuseExternal) {
                // Periodic promotion probes must not leave another external su
                // process behind on every retry. This candidate was never shared.
                runCatching { shell.close() }
            } else {
                slot.candidate = candidate
            }
            // External root remains available for installation/migration, but
            // must periodically retry our daemon, even without a JNI state change.
            slot.needsRefresh = candidate.provider == RootProvider.EXTERNAL
            slot.retryAtElapsedMs = if (slot.needsRefresh) {
                SystemClock.elapsedRealtime() + NON_ROOT_RETRY_MAX_MS
            } else 0
            slot.retryCount = 0
            if (slot === normalSlot) _rootReady.value = true
            noteProbe("root-ok provider=${candidate.provider} own=${slot.capabilities}")
            return if (reuseExternal) cached else shell
        }
        slot.needsRefresh = true
        // 退避：3s → 6s → 12s → 24s，封顶 30s。晚加载的机器迟早能等到；
        // 每轮只多一次进程探测，不会打满 CPU。
        val delay = (NON_ROOT_RETRY_MS shl slot.retryCount.coerceAtMost(4))
            .coerceAtMost(NON_ROOT_RETRY_MAX_MS)
        slot.retryCount = (slot.retryCount + 1).coerceAtMost(8)
        // 冷却从**探测结束**开始算：探测本身耗掉的时间不该吃掉窗口。
        slot.retryAtElapsedMs = SystemClock.elapsedRealtime() + delay
        if (slot === normalSlot) _rootReady.value = cached?.isRoot == true
        noteProbe("probe-fail provider=${candidate?.provider} own=${slot.capabilities} retry=${slot.retryCount} delay=${delay}ms")
        if (cached != null) {
            shell?.let { runCatching { it.close() } }
            return cached
        }
        val fallback = if (candidate?.provider == RootProvider.NONE && shell?.isAlive == true) {
            candidate
        } else {
            shell?.let { runCatching { it.close() } }
            RootShellCandidate(Shell.Builder.create().build("sh"), RootProvider.NONE)
        }
        slot.candidate = fallback
        return fallback.shell
    }

    /**
     * 开机丢 root 是**间歇性**故障，没有证据只能靠猜。这里把每次探测结果记一行到
     * `filesDir/xec-root-probe.log`（只记状态翻转，最多 32 KB，超了就滚一份 .1）。
     * 全程 runCatching：日志写失败绝不影响取 shell。
     */
    private fun noteProbe(note: String) {
        if (lastProbeNote == note) return
        lastProbeNote = note
        runCatching {
            val dir = ksuApp.filesDir ?: return@runCatching
            val file = File(dir, "xec-root-probe.log")
            if (file.length() > 32 * 1024) {
                val old = File(dir, "xec-root-probe.log.1")
                old.delete()
                file.renameTo(old)
            }
            val line = "%d %s %s%n".format(
                System.currentTimeMillis(),
                Thread.currentThread().name,
                note,
            )
            file.appendText(line, Charsets.UTF_8)
        }
    }

    private fun onMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    /**
     * 后台监管线程：**循环**探到拿到 root 为止。
     *
     * 这里必须循环。旧实现只是"探一次就走"，而主线程路径刚刚设过冷却：监管线程
     * 一启动就撞进冷却窗口，什么也没做就退出，此后没有任何东西会再重试 ——
     * 表现就是首帧一直显示「获取 Root 失败 / 守护组件缺失」，切一次页（下一次访问
     * 才会越过冷却）才恢复正常。v31413 真机实测就是这个现象。
     */
    private fun scheduleRefresh(slot: RootShellSlot, globalMnt: Boolean) {
        synchronized(shellLock) {
            if (slot.refreshScheduled) return
            slot.refreshScheduled = true
        }
        Thread({
            try {
                var attempt = 0
                while (attempt < SUPERVISOR_MAX_ATTEMPTS) {
                    // 睡过冷却再探：冷却的本意是"别在锁里等"，不是"别再试"。
                    val wait = slot.retryAtElapsedMs - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait.coerceAtMost(NON_ROOT_RETRY_MAX_MS))
                    val shell = probeOnce(slot, globalMnt)
                    // A concurrent probe or a stale capability snapshot is not a
                    // failure: wait briefly and re-check instead of counting it.
                    if (shell == null) {
                        Thread.sleep(150)
                        attempt++
                        continue
                    }
                    if (shell.isAlive && shell.isRoot && !slot.needsRefresh) return@Thread
                    attempt++
                }
            } catch (_: Throwable) {
                // 探测失败不能杀进程；下一次访问会把监管重新拉起来。
            } finally {
                slot.refreshScheduled = false
            }
        }, "xecpro-root-shell-probe").apply { isDaemon = true }.start()
    }
}

/**
 * Partition names are interpolated into a root shell command, and the download
 * flow derives them from a remote package's metadata -- i.e. from untrusted
 * input. Only [A-Za-z0-9_.-] is accepted; anything else aborts the flash rather
 * than being quietly dropped, so a crafted package cannot smuggle shell syntax
 * into `boot-patch --partition`.
 */
private fun sanitizedPartition(partition: String): String? =
    partition.takeIf { it.matches(Regex("^[A-Za-z0-9_.-]{1,32}$")) }

/**
 * KMI strings reach the same root shell as partition names. Every producer
 * today is charset-constrained (our own `boot-info supported-kmis` output, or a
 * `(\d+\.\d+)...(android\d+)` regex capture), so this is defense in depth
 * rather than a live fix -- but it keeps both sinks uniform, and a future
 * unconstrained producer now fails loudly instead of silently.
 */
private fun sanitizedKmi(kmi: String): String? =
    kmi.takeIf { it.matches(Regex("^[A-Za-z0-9_.-]{1,32}$")) }

fun getRootShell(globalMnt: Boolean = false): Shell {
    return if (globalMnt) KsuCli.GLOBAL_MNT_SHELL else {
        KsuCli.SHELL
    }
}

/**
 * 等一条**真的 root** shell，超时再退回当前能拿到的。
 *
 * 给"本身已经是异步、但必须用 root 才能完成"的调用用 —— 典型是绑定 RootService：
 * 绑定任务要在一个 root shell 里 exec，而主线程上取到的往往是还没探到 root 时的
 * 轻量兜底 `sh`。用那条壳去 exec，服务永远连不上，`getPackages()` 也就拿不到包，
 * 表现出来就是超级用户列表一条应用都刷不出来。
 *
 * 这里不阻塞主线程：整段在 IO 上轮询，冷却一过 `getOrRetryShell` 就会在工作线程上
 * 真正探一次；[timeoutMs] 到了还没拿到 root 就把现状交出去，由调用方自己失败。
 */
suspend fun awaitRootShell(
    globalMnt: Boolean = false,
    timeoutMs: Long = 10_000L,
): Shell = withContext(Dispatchers.IO) {
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    var shell = getRootShell(globalMnt)
    while (!shell.isRoot && SystemClock.elapsedRealtime() < deadline) {
        delay(150)
        shell = getRootShell(globalMnt)
    }
    shell
}

inline fun <T> withNewRootShell(
    globalMnt: Boolean = false,
    block: Shell.() -> T
): T {
    return createRootShell(globalMnt).use(block)
}

fun Uri.getFileName(context: Context): String? {
    var fileName: String? = null
    val contentResolver: ContentResolver = context.contentResolver
    val cursor: Cursor? = contentResolver.query(this, null, null, null, null)
    cursor?.use {
        if (it.moveToFirst()) {
            fileName = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
    }
    return fileName
}

fun createRootShell(globalMnt: Boolean = false): Shell = createRootShellCandidate(globalMnt).shell

private fun createRootShellCandidate(globalMnt: Boolean): RootShellCandidate {
    Shell.enableVerboseLogging = BuildConfig.DEBUG
    rootShellCapabilities()
    // Verify the effective UID of each candidate, including an external su
    // provider. Exit status alone cannot establish root; stdout must be captured.
    val candidates = buildList {
        add(RootProvider.OWN_XEC to listOf(getKsuDaemonPath(), "debug", "su").let { if (globalMnt) it + "-g" else it })
        add(RootProvider.EXTERNAL to if (globalMnt) listOf("su", "-mm") else listOf("su"))
    }
    for ((provider, argv) in candidates) {
        rootShellCapabilities()
        if (!rootProviderPolicy.accepts(provider)) continue
        val shell = runCatching { Shell.Builder.create().build(*argv.toTypedArray()) }.getOrNull()
            ?: continue
        // newJob() discards output unless collectors are explicitly attached.
        // Without to(), a successful `id -u` has an empty Result.out and a valid
        // root shell is rejected, including shells granted by another provider.
        val stdout = ArrayList<String>()
        val stderr = ArrayList<String>()
        val probe = runCatching {
            shell.newJob().add("id -u").to(stdout, stderr).exec()
        }.getOrNull()
        val uid = stdout.singleOrNull()?.trim()
        rootShellCapabilities()
        if (probe != null && probe.code == 0 && uid == "0" && shell.isAlive && shell.isRoot) {
            rootProviderPolicy.observeOwnDriver(provider == RootProvider.OWN_XEC)
            if (rootProviderPolicy.accepts(provider)) {
                Log.i(TAG, "root shell verified: $provider (uid=0)")
                return RootShellCandidate(shell, provider)
            }
        }
        Log.w(TAG, "root shell candidate failed: ${argv.first()} (code=${probe?.code}, uid=$uid)")
        runCatching { shell.close() }
    }
    Log.e(TAG, "no usable root shell; falling back to a non-root sh")
    return RootShellCandidate(Shell.Builder.create().build("sh"), RootProvider.NONE)
}
fun execKsud(args: String, newShell: Boolean = false, globalMnt: Boolean = false): Boolean {
    return KsuCli.runCli(globalMnt) {
        if (newShell) {
            withNewRootShell(globalMnt = globalMnt) {
                ShellUtils.fastCmdResult(this, "${getKsuDaemonPath()} $args")
            }
        } else {
            ShellUtils.fastCmdResult(getRootShell(globalMnt), "${getKsuDaemonPath()} $args")
        }
    }
}

/** 与 [execKsud] 同源的 stdout 捕获（带超时）。超时/失败返回空串。 */
fun captureKsud(args: String, globalMnt: Boolean = false, timeoutMs: Long = 20_000L): String =
    KsuCli.runCapture(globalMnt, timeoutMs) {
        getRootShell(globalMnt).newJob()
            .add("${getKsuDaemonPath()} $args")
            .to(ArrayList<String>(), null)
            .exec()
            .out
            .joinToString("\n")
            .trim()
    }

suspend fun getFeatureStatus(feature: String): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val out = shell.newJob()
        .add("${getKsuDaemonPath()} feature check $feature").to(ArrayList<String>(), null).exec().out
    out.firstOrNull()?.trim().orEmpty()
}

suspend fun getFeaturePersistValue(feature: String): Long? = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val out = shell.newJob()
        .add("${getKsuDaemonPath()} feature get --config $feature").to(ArrayList<String>(), null).exec().out
    val valueLine = out.firstOrNull { it.trim().startsWith("Value:") } ?: return@withContext null
    valueLine.substringAfter("Value:").trim().toLongOrNull()
}

fun install() {
    val start = SystemClock.elapsedRealtime()
    val libadbroot = File(ksuApp.applicationInfo.nativeLibraryDir, "libadbroot.so").absolutePath
    val result = execKsud("install --libadbroot $libadbroot --data-path ${ksuApp.applicationInfo.deviceProtectedDataDir}", true)
    Log.w(TAG, "install result: $result, cost: ${SystemClock.elapsedRealtime() - start}ms")
}

fun listModules(): String {
    val out = runCatching {
        withNewRootShell {
            newJob().add("${getKsuDaemonPath()} module list").to(ArrayList<String>(), null).exec().out
        }
    }.getOrDefault(emptyList())
    return out.joinToString("\n").ifBlank { "[]" }
}

fun getSuperuserCount(): Int {
    return Natives.getSuperuserCount()
}

fun toggleModule(id: String, enable: Boolean): Boolean {
    val cmd = if (enable) {
        "module enable $id"
    } else {
        "module disable $id"
    }
    val result = execKsud(cmd, true)
    Log.i(TAG, "$cmd result: $result")
    return result
}

fun undoUninstallModule(id: String): Boolean {
    val cmd = "module undo-uninstall $id"
    val result = execKsud(cmd, true)
    Log.i(TAG, "undo uninstall module $id result: $result")
    return result
}

fun uninstallModule(id: String): Boolean {
    val cmd = "module uninstall $id"
    val result = execKsud(cmd, true)
    Log.i(TAG, "uninstall module $id result: $result")
    return result
}

private fun flashWithIO(
    cmd: String,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): Shell.Result {

    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }

    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    return withNewRootShell {
        newJob().add(cmd).to(stdoutCallback, stderrCallback).exec()
    }
}

/**
 * 清掉 ksud 侧卡住的引导事务。刷写被 "a boot transaction is already pending"
 * 拒绝时，这是唯一的用户侧逃生门（等价于 `xudc boot-txn clear`）。
 */
fun clearStuckBootTxn(): Boolean = execKsud("boot-txn clear", true)

fun flashModule(
    uri: Uri,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): FlashResult {
    val resolver = ksuApp.contentResolver
    val input = resolver.openInputStream(uri)
        ?: return FlashResult(-1, "Cannot open the selected file (the content URI expired, select it again)", false)
    // 每次安装用唯一文件名：固定 cache/module.zip 会让并发/上次残留互相覆盖，
    // 进程重建后 ACTION_GET_CONTENT 的临时授权还可能已经失效。
    val file = File(ksuApp.cacheDir, "module_${System.currentTimeMillis()}.zip")
    return try {
        input.use { source -> file.outputStream().use { output -> source.copyTo(output) } }
        if (file.length() == 0L) {
            return FlashResult(-1, "The selected file is empty", false)
        }
        // 挂载态（<5.10，方案甲）：这台设备的 root / 模块挂载 / Zygisk 全是 Magisk 的，
        // 模块安装也必须走 Magisk 官方安装器 —— 模块的 customize.sh 用的是 Magisk 那套
        // ui_print / set_perm / replace 语义，交给内核态的 ksud 安装器会装出半成品。
        // 内核态一个字都不改：还是 ksud。
        val cmd = "${getKsuDaemonPath()} module install ${shQuote(file.absolutePath)}"
        val result = flashWithIO(cmd, onStdout, onStderr)
        Log.i("XECKernel Ultra", "install module $uri result: $result")
        FlashResult(result)
    } finally {
        file.delete()
    }
}

private const val AK3_UPDATER_ENTRY = "META-INF/com/google/android/update-binary"

/**
 * 从 AnyKernel3 压缩包中取出 `update-binary`（AK3 的入口脚本）。
 */
private fun extractAnyKernelUpdater(zip: File, dest: File): Boolean {
    return try {
        ZipFile(zip).use { zipFile ->
            var entry = zipFile.getEntry(AK3_UPDATER_ENTRY)
            if (entry == null) {
                val entries = zipFile.entries()
                while (entries.hasMoreElements()) {
                    val candidate = entries.nextElement()
                    val name = candidate.name
                    if (name.equals("update-binary", ignoreCase = true) ||
                        name.endsWith("/update-binary", ignoreCase = true)
                    ) {
                        entry = candidate
                        break
                    }
                }
            }
            if (entry == null) return false
            zipFile.getInputStream(entry).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        }
        dest.length() > 0L
    } catch (e: Throwable) {
        Log.e("XECKernel Ultra", "extract update-binary failed", e)
        false
    }
}

/**
 * 刷入第三方 AnyKernel3 包（例如第三方 GKI 内核）。
 *
 * 与 suk / KernelSU-Next 管理器一致：把 zip 拷进 app 私有目录，按 AK3 约定的
 * `update-binary <api> <outfd> <zipfile>` 调用它，并把 `AKHOME` / `POSTINSTALL`
 * 指向私有目录，让 AK3 在应用内完成刷写（脚本检测到 BOOTMODE 后会跳过
 * `setup_env` / `restore_env`，不会破坏当前挂载）。
 */
fun flashAnyKernel(
    uri: Uri,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): FlashResult {
    val resolver = ksuApp.contentResolver
    val workDir = File(ksuApp.cacheDir, "anykernel3_${System.currentTimeMillis()}")
    if (!workDir.mkdirs() && !workDir.isDirectory) {
        return FlashResult(1, "Failed to create a temporary directory.", false)
    }

    val zipFile = File(workDir, "anykernel3.zip")
    return try {
        val input = resolver.openInputStream(uri)
            ?: return FlashResult(1, "Failed to open the selected file.", false)
        input.use { source ->
            zipFile.outputStream().use { output -> source.copyTo(output) }
        }
        if (zipFile.length() == 0L) {
            return FlashResult(1, "The selected file is empty.", false)
        }

        val updater = File(workDir, "update-binary")
        if (!extractAnyKernelUpdater(zipFile, updater)) {
            return FlashResult(1, "Not a valid AnyKernel3 package: update-binary not found.", false)
        }

        // AK3 脚本在解压阶段依赖 PATH 中的 unzip（Android 自带 shell 没有），
        // 所以先把内核自带的 busybox 软链成 unzip 并前置到 PATH。
        val workDirPath = workDir.absolutePath
        val zipPath = zipFile.absolutePath
        val cmd = "BB='/data/adb/ksu/bin/busybox'; " +
            "[ -f \"\$BB\" ] || BB='/data/adb/magisk/busybox'; " +
            "[ -f \"\$BB\" ] || BB='/system/bin/busybox'; " +
            "[ -f \"\$BB\" ] || BB='/system/xbin/busybox'; " +
            "[ -f \"\$BB\" ] || { echo 'busybox not found, cannot install AnyKernel3 package' >&2; exit 1; }; " +
            "W='$workDirPath'; " +
            "rm -rf \"\$W/tmp\"; mkdir -p \"\$W/tmp/bin\" \"\$W/bin\"; " +
            "ln -sf \"\$BB\" \"\$W/bin/unzip\"; " +
            "export POSTINSTALL=\"\$W\"; " +
            "export AKHOME=\"\$W/tmp\"; " +
            "export PATH=\"\$W/bin:/system/bin:/system/xbin:\$PATH\"; " +
            "\"\$BB\" ash \"\$W/update-binary\" 3 1 '$zipPath'"
        val result = flashWithIO(cmd, onStdout, onStderr)
        Log.i("XECKernel Ultra", "flash anykernel3 $uri result: $result")
        if (result.isSuccess) {
            // AK3 的 update-binary 是第三方脚本，自己 dd 写 boot 分区，完全绕过 ksud 的
            // 引导事务（boot_txn 只在 `boot-patch --flash` 里 prepare/arm）。
            //
            // 上一次「直接安装」如果还没重启确认，事务里记的是那个旧镜像的哈希；
            // AK3 刚写进去的内核与它对不上，下次开机的 post-fs-data 会判成
            // 「刷写没生效」并把旧备份写回去 —— 用户看到的就是「刷了新内核，重启却
            // 回到原厂/上一个内核」。刷写成功之后立刻解除事务：分区已经由第三方脚本
            // 接管，旧事务的凭证不再成立，留着只会误伤。
            //
            // 只在成功之后解除：AK3 中途失败时旧事务仍是唯一的回滚凭证，必须保留。
            if (!execKsud("boot-txn clear", true)) {
                onStderr("- warning: could not clear the pending boot transaction;")
                onStderr("  reboot may restore the kernel that was installed before this flash")
                Log.w("XECKernel Ultra", "flash anykernel3: boot-txn clear failed")
            }
        }
        FlashResult(result)
    } finally {
        workDir.deleteRecursively()
    }
}

fun runModuleAction(
    moduleId: String, onStdout: (String) -> Unit, onStderr: (String) -> Unit
): Boolean {
    if (!Regex("^[a-zA-Z][a-zA-Z0-9._-]+$").matches(moduleId)) {
        Log.e(TAG, "runModuleAction: rejecting invalid module id: $moduleId")
        return false
    }
    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }

    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    val result = withNewRootShell(true) {
        newJob().add("${getKsuDaemonPath()} module action ${shQuote(moduleId)}")
            .to(stdoutCallback, stderrCallback).exec()
    }

    Log.i("XECKernel Ultra", "Module runAction result: $result")

    return result.isSuccess
}

fun restoreBoot(
    onStdout: (String) -> Unit, onStderr: (String) -> Unit
): FlashResult {
    val result = flashWithIO("${getKsuDaemonPath()} boot-restore -f", onStdout, onStderr)
    return FlashResult(result)
}

fun uninstallPermanently(
    onStdout: (String) -> Unit, onStderr: (String) -> Unit
): FlashResult {
    val result = flashWithIO("${getKsuDaemonPath()} uninstall --package-name ${BuildConfig.APPLICATION_ID}", onStdout, onStderr)
    return FlashResult(result)
}

@Parcelize
sealed class LkmSelection : Parcelable {
    @Parcelize
    data class LkmUri(val uri: Uri) : LkmSelection()

    @Parcelize
    data class KmiString(val value: String) : LkmSelection()

    @Parcelize
    data object KmiNone : LkmSelection()
}

private fun writeLkmFile(lkm: LkmSelection): File? {
    if (lkm !is LkmSelection.LkmUri) return null
    val file = File(ksuApp.cacheDir, "kernelsu-tmp-lkm.ko")
    ksuApp.contentResolver.openInputStream(lkm.uri)?.use { input ->
        file.outputStream().use { output -> input.copyTo(output) }
    }
    return file
}

private fun bootPatchFlags(
    allowShell: Boolean,
    enableAdb: Boolean,
    forceBackup: Boolean,
    forceFlash: Boolean = false,
): String = buildString {
    if (allowShell) append(" --allow-shell")
    if (enableAdb) append(" --enable-adbd")
    if (forceBackup) append(" --backup")
    // 直接安装一律强制：上一次刷写如果 arm 了事务却没重启确认，ksud 会拒绝之后所有
    // 刷写（"a boot transaction is already pending"）——连着刷两次、或者刷完没重启，
    // 用户就此卡死。--force 只丢掉那条陈旧事务（备份文件留在磁盘上不删），随后按当前
    // 状态重建一份新事务，所以这次写的镜像照样有回滚网。
    // OTA 与"只下载不刷写"不传：前者要保留上一次刷写的回滚凭证，后者根本不写分区。
    if (forceFlash) append(" --force")
}

fun installBoot(
    bootUri: Uri?,
    lkm: LkmSelection,
    ota: Boolean,
    partition: String?,
    allowShell: Boolean,
    enableAdb: Boolean,
    forceBackup: Boolean,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit,
): FlashResult {
    val resolver = ksuApp.contentResolver

    val bootFile = bootUri?.let { uri ->
        with(resolver.openInputStream(uri)) {
            val bootFile = File(ksuApp.cacheDir, "boot.img")
            bootFile.outputStream().use { output ->
                this?.copyTo(output)
            }

            bootFile
        }
    }

    var cmd = "boot-patch"

    cmd += if (bootFile == null) {
        // no boot.img, use -f to flash
        " -f"
    } else {
        " -b ${bootFile.absolutePath}"
    }
    // 直接安装（写当前槽）强制；OTA 换槽刷写保留 fail-closed，理由见 bootPatchFlags。
    cmd += bootPatchFlags(allowShell, enableAdb, forceBackup, forceFlash = !ota)

    if (ota) {
        cmd += " -u"
    }

    val lkmFile = writeLkmFile(lkm)
    if (lkmFile != null) {
        cmd += " -m ${lkmFile.absolutePath}"
    } else if (lkm is LkmSelection.KmiString) {
        val safeKmi = sanitizedKmi(lkm.value)
            ?: return FlashResult(-1, "refusing unsafe KMI name: ${lkm.value}", false)
        cmd += " --kmi $safeKmi"
    }

    if (bootFile != null) {
        val downloadsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        cmd += " -o $downloadsDir"
    }

    partition?.let { part ->
        val safe = sanitizedPartition(part)
            ?: return FlashResult(-1, "refusing unsafe partition name: $part", false)
        cmd += " --partition $safe"
    }

    val result = flashWithIO("${getKsuDaemonPath()} $cmd", onStdout, onStderr)
    Log.i("XECKernel Ultra", "install boot result: ${result.isSuccess}")

    bootFile?.delete()
    lkmFile?.delete()

    // if boot uri is empty, it is direct install, when success, we should show reboot button
    val showReboot = bootUri == null && result.isSuccess // we create a temporary val here, to avoid calc showReboot double
    if (showReboot) { // because we decide do not update ksud when startActivity
        install() // install ksud here
    }
    if (result.isSuccess) {
        // 刷入成功后：从云端拉一份当前有效的 Google 链箱子，过真实 boot gate + HTTPS 源策略再写入。
        // 不再本地自签（自签链过不了 Play Integrity STRONG，方案已废弃）。
        // R-06/R-07：这里的自动签发走 KeyboxCloudIssue（真实 `.boot_gate` + boot_id，失败关闭），
        // 被 gate/策略拦下只记录 Skipped，绝不绕过闸门写箱子；附加动作失败不影响刷机结论。
        runCatching {
            kotlinx.coroutines.runBlocking {
                when (val issue = KeyboxCloudIssue.issueLatest(me.weishu.kernelsu.ksuApp, manual = false)) {
                    is KeyboxCloudIssue.Result.Skipped ->
                        Log.i("XECKernel Ultra", "post-flash keybox issue skipped by boot gate: ${issue.skip.name}")
                    is KeyboxCloudIssue.Result.FeedBlocked ->
                        Log.i("XECKernel Ultra", "post-flash keybox issue skipped by feed policy: ${issue.reason.name}")
                    is KeyboxCloudIssue.Result.Failed ->
                        Log.w("XECKernel Ultra", "post-flash keybox issue failed: ${issue.reason}")
                    else -> Unit
                }
            }
        }
    }
    return FlashResult(result, showReboot)
}

fun downloadBoot(
    url: String,
    partition: String,
    lkm: LkmSelection,
    allowShell: Boolean,
    enableAdb: Boolean,
    forceBackup: Boolean,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit,
): FlashResult {
    val bootFile = File(ksuApp.cacheDir, "download-boot.img")
    var probedKmi: String? = null
    try {
        onStdout("- Downloading and extracting boot image")
        val channel = DataSourceChannel(newDownloadClient(), url)
        val magic = readMagic(channel)
        val image = ExtractImage(bootFile, onStdout)
        // Extract the KMI here while the payload is open. ZipFile closes the
        // channel it is built on, so probe on a separate channel.
        val probeChannel = DataSourceChannel(newDownloadClient(), url)
        probedKmi = try {
            if (magic == "CrAU") {
                ExtractImage.probePayload(
                    probeChannel,
                    withKmi = lkm is LkmSelection.KmiNone,
                    onProgress = onStdout,
                ).kmi
            } else {
                ExtractImage.probe(
                    probeChannel,
                    withKmi = lkm is LkmSelection.KmiNone,
                    onProgress = onStdout,
                ).kmi
            }
        } finally {
            probeChannel.close()
        }
        if (magic == "CrAU") {
            image.consumePayload(channel, partition)
        } else {
            image.consume(channel, partition)
        }
    } catch (e: Exception) {
        bootFile.delete()
        return FlashResult(-1, e.message ?: "Download failed", false)
    }

    // init_boot/vendor_boot carry no kernel, so their KMI comes from the
    // payload's boot probe and must be passed explicitly. A remote download
    // is unrelated to this device, so ksud must not use the local kernel.
    val autoKmi = if (lkm is LkmSelection.KmiNone) {
        (probedKmi ?: BootKernelVersion.parseKmiFromBoot(bootFile))?.also {
            onStdout("- Auto detected KMI: $it")
        }
    } else {
        null
    }
    if (autoKmi == null && lkm is LkmSelection.KmiNone) {
        bootFile.delete()
        return FlashResult(-1, "Failed to determine KMI from the package", false)
    }

    var cmd = "${getKsuDaemonPath()} boot-patch -b ${bootFile.absolutePath}"
    cmd += bootPatchFlags(allowShell, enableAdb, forceBackup)

    val lkmFile = writeLkmFile(lkm)
    if (lkmFile != null) {
        cmd += " -m ${lkmFile.absolutePath}"
    } else if (lkm is LkmSelection.KmiString) {
        val safeKmi = sanitizedKmi(lkm.value)
            ?: return FlashResult(-1, "refusing unsafe KMI name: ${lkm.value}", false)
        cmd += " --kmi $safeKmi"
    }
    if (autoKmi != null) {
        val safeAutoKmi = sanitizedKmi(autoKmi)
            ?: return FlashResult(-1, "refusing unsafe KMI name: $autoKmi", false)
        cmd += " --kmi $safeAutoKmi"
    }
    val safePartition = sanitizedPartition(partition)
        ?: return FlashResult(-1, "refusing unsafe partition name: $partition", false)
    cmd += " --partition $safePartition"
    // ksud defaults to cwd, which is read-only in the su session; use Downloads.
    val downloadsDir =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    cmd += " -o $downloadsDir"

    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }
    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    // 2026-11-11 审计 P0：这里原来是 `Shell.getShell()` —— 那是 libsu 的**默认主壳**，
    // 而全仓没有 `Shell.setDefaultBuilder`，所以它是一条普通 `sh`（非 root）。
    // 用非 root shell 跑 `xudc boot-patch ... --partition` 必然 EACCES，而失败点
    // 看起来像"写分区失败"，排查时会被引到错的方向。刷写必须走 root 壳。
    val result = withNewRootShell {
        newJob().add(cmd).to(stdoutCallback, stderrCallback).exec()
    }
    lkmFile?.delete()
    bootFile.delete()
    return FlashResult(result, false)
}

suspend fun probeRemoteBootPartitions(url: String): ProbeResult = withContext(Dispatchers.IO) {
    Log.d(TAG, "probe start: $url")
    val channel = DataSourceChannel(newDownloadClient(), url)
    Log.d(TAG, "probe connected, size=${channel.size()}")
    val magic = readMagic(channel)
    Log.d(TAG, "probe magic: $magic")
    // Only list the partitions here; the KMI is extracted later when the
    // payload is downloaded for patching.
    val result = if (magic == "CrAU") {
        ExtractImage.probePayload(channel, withKmi = false)
    } else {
        ExtractImage.probe(channel, withKmi = false)
    }
    Log.d(TAG, "probe partitions: ${result.partitions}")
    result
}

private fun newDownloadClient(): OkHttpClient {
    return OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
}

private fun readMagic(channel: DataSourceChannel): String {
    val buffer = ByteBuffer.allocate(4)
    channel.read(buffer)
    channel.position(0)
    return String(buffer.array(), StandardCharsets.ISO_8859_1)
}

fun reboot(reason: String = "") {
    if (reason == "soft_reboot") {
        // 挂载态（<5.10，方案甲 = Magisk 路线）内核里没有 KSU 驱动：`ksud soft-reboot` 的
        // UAPI 校验一定过不去（soft_reboot.rs 现在会真的报错、退出码非 0），软重启在这条
        // 路线上根本不存在。不能"叫了就当成功"—— 用户勾了"用软重启代替重启"、装完模块，
        // 结果什么都没发生。挂载态直接退回**真重启**：reason 传空串，别让 init 收到
        // "soft_reboot" 这种它不认识的 reason（内核态行为一个字不改）。
        Thread({
            val ok = runCatching { execKsud("soft-reboot", true, true) }.getOrDefault(false)
            Log.i(TAG, "ksud soft-reboot result: $ok")
            if (!ok) {
                // 2026-11-13 (audit F14): this comment promised a fallback but the code
                // just returned, so on a build without the driver or with a mismatched
                // UAPI the user saw "soft reboot" and the device stayed up.
                Log.i(TAG, "soft-reboot unavailable, falling back to a real reboot")
                if (!rebootVerified("")) toastRebootFailed()
            }
        }, "xecpro-soft-reboot").apply { isDaemon = true }.start()
        return
    }
    Thread({ if (!rebootVerified(reason)) toastRebootFailed() }, "xecpro-reboot")
        .apply { isDaemon = true }.start()
}

/**
 * [reboot] 的真重启尾巴。调用方必须在工作线程上。
 *
 * 2026-11-17 真机反馈「重启按钮不生效」的两条根因都在这里收掉：
 *  1. 旧实现直接 `getRootShell()`：点击回调在主线程，而主线程只拿得到**非 root 的兜底
 *     sh**（探测被刻意挡在主线程外），于是 `svc power reboot` 被拒，设备毫无反应；
 *  2. 失败完全静默。现在改为**新建**一条经 `id -u == 0` 验证的 root shell（不吃缓存），
 *     按 svc → reboot → sys.powerctl 三级兜底，全失败就弹一次 Toast，不再"点了没动静"。
 */
private fun rebootVerified(reason: String): Boolean {
    val safeReason = reason.takeIf { it.matches(Regex("^[a-z0-9_]{0,16}$")) }.orEmpty()
    val shell = runCatching { createRootShell(globalMnt = false) }.getOrNull()
    if (shell == null) {
        Log.w(TAG, "reboot: no verified root shell available")
        return false
    }
    if (safeReason == "recovery") {
        // KEYCODE_POWER = 26, hide incorrect "Factory data reset" message
        runCatching { ShellUtils.fastCmd(shell, "/system/bin/input keyevent 26") }
    }
    val printedReason = if (safeReason.isEmpty()) "" else " $safeReason"
    val cmd = "/system/bin/svc power reboot$printedReason" +
        " || /system/bin/reboot$printedReason" +
        " || /system/bin/setprop sys.powerctl reboot"
    val ok = runCatching { ShellUtils.fastCmdResult(shell, cmd) }.getOrDefault(false)
    Log.i(TAG, "reboot(reason='$safeReason') verified-shell result=$ok")
    if (ok) return true
    runCatching { shell.close() }
    return false
}

private fun toastRebootFailed() {
    runCatching {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(ksuApp, R.string.settings_reboot_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
}

fun rootAvailable(): Boolean {
    val shell = getRootShell()
    return shell.isRoot
}

/**
 * 不需要 root 的 ksud 子命令。
 *
 * `boot-info current-kmi` 只是解析本机 uname（失败再退到 /proc/modules），
 * `boot-info supported-kmis` 列出的是编进 ksud 自己的 .ko 资产 —— 两条都是纯用户态
 * 计算，一个字都不碰 KSU 驱动。可是旧实现一律走 `getRootShell()`，而安装页最常是在
 * **还没有 root** 的时候打开的：于是 KMI 列表为空、设备 KMI 显示 Unknown、「确认」
 * 永久禁用 —— 用户被卡在一个"必须先有 root 才能回答"的问题上。
 *
 * 这里直接用本进程能执行的 `libxeccli.so`（应用自己的 nativeLibraryDir，libsu 建
 * root shell 用的也是这条路径），再退一步才用内核串自己拼。
 */
private fun runKsudNoRoot(args: String): List<String> = runCatching {
    val shell = KsuCli.plainShell()
    shell.newJob()
        .add("${getKsuDaemonPath()} $args")
        .to(ArrayList(), null)
        .exec()
        .out
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}.getOrDefault(emptyList())

suspend fun getCurrentKmi(): String = withContext(Dispatchers.IO) {
    runKsudNoRoot("boot-info current-kmi").firstOrNull()
        ?: deviceKmi().takeIf { it.isNotBlank() }
        ?: ""
}

suspend fun getSupportedKmis(): List<String> = withContext(Dispatchers.IO) {
    runKsudNoRoot("boot-info supported-kmis")
}

suspend fun isAbDevice(): Boolean = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = "boot-info is-ab-device"
    ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim().toBoolean()
}

suspend fun getDefaultPartition(): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    if (shell.isRoot) {
        val cmd = "boot-info default-partition"
        ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim()
    } else {
        if (!Os.uname().release.contains("android12-")) "init_boot" else "boot"
    }
}

suspend fun getSlotSuffix(ota: Boolean): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = if (ota) {
        "boot-info slot-suffix --ota"
    } else {
        "boot-info slot-suffix"
    }
    ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim()
}

suspend fun getAvailablePartitions(): List<String> = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = "boot-info available-partitions"
    val out = shell.newJob().add("${getKsuDaemonPath()} $cmd").to(ArrayList(), null).exec().out
    out.filter { it.isNotBlank() }.map { it.trim() }
}

fun isSepolicyValid(rules: String?): Boolean {
    if (rules == null) {
        return true
    }
    val shell = getRootShell()
    val result =
        shell.newJob().add("${getKsuDaemonPath()} sepolicy check ${shQuote(rules)}").to(ArrayList(), null)
            .exec()
    return result.isSuccess
}

fun getSepolicy(pkg: String): String {
    val shell = getRootShell()
    val result =
        shell.newJob().add("${getKsuDaemonPath()} profile get-sepolicy ${shQuote(pkg)}").to(ArrayList(), null)
            .exec()
    Log.i(TAG, "code: ${result.code}, out: ${result.out}, err: ${result.err}")
    return result.out.joinToString("\n")
}

/**
 * POSIX 单引号转义：整段包进 `'...'`，内部的 `'` 变成 `'\''`。
 *
 * 这些命令是**以 root 执行**的字符串拼接，而模板 id、sepolicy 规则、包名都来自
 * 用户可编辑的数据。之前它们直接插进单引号里（甚至不包引号），一个 `'` 就能提前
 * 结束参数、把后面的内容当成新的 root 命令执行。
 */
fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

fun setSepolicy(pkg: String, rules: String): Boolean {
    val shell = getRootShell()
    val result = shell.newJob()
        .add("${getKsuDaemonPath()} profile set-sepolicy ${shQuote(pkg)} ${shQuote(rules)}")
        .to(ArrayList(), null).exec()
    Log.i(TAG, "set sepolicy result: ${result.code}")
    return result.isSuccess
}

fun listAppProfileTemplates(): List<String> {
    val shell = getRootShell()
    return shell.newJob().add("${getKsuDaemonPath()} profile list-templates").to(ArrayList(), null)
        .exec().out
}

fun getAppProfileTemplate(id: String): String {
    val shell = getRootShell()
    return shell.newJob().add("${getKsuDaemonPath()} profile get-template ${shQuote(id)}")
        .to(ArrayList(), null).exec().out.joinToString("\n")
}

fun setAppProfileTemplate(id: String, template: String): Boolean {
    val shell = getRootShell()
    val cmd = "${getKsuDaemonPath()} profile set-template ${shQuote(id)} ${shQuote(template)}"
    return shell.newJob().add(cmd)
        .to(ArrayList(), null).exec().isSuccess
}

fun deleteAppProfileTemplate(id: String): Boolean {
    val shell = getRootShell()
    return shell.newJob().add("${getKsuDaemonPath()} profile delete-template ${shQuote(id)}")
        .to(ArrayList(), null).exec().isSuccess
}

fun forceStopApp(packageName: String, userId: Int? = null) {
    val shell = getRootShell()
    val userArg = userId?.let { " --user $it" } ?: ""
    val result = shell.newJob().add("am force-stop$userArg ${shQuote(packageName)}").exec()
    Log.i(TAG, "force stop $packageName result: $result")
}

fun launchApp(packageName: String, userId: Int? = null) {
    val shell = getRootShell()
    val userArg = userId?.let { " --user $it" } ?: ""
    val result =
        shell.newJob()
            .add("cmd package resolve-activity --brief$userArg ${shQuote(packageName)} | tail -n 1 | xargs cmd activity start-activity$userArg -n")
            .exec()
    Log.i(TAG, "launch $packageName result: $result")
}

fun restartApp(packageName: String, userId: Int? = null) {
    forceStopApp(packageName, userId)
    launchApp(packageName, userId)
}

/**
 * 内置 TEE/TS 引擎的开关（`xudc builtin tee [on|off]`）。
 *
 * 引擎是纯用户态注入（tricky_store 的 daemon + TA_enhanced 的阶段脚本），**不是**内核模块，
 * 所以关掉它不影响 root：LKM 照常加载，su / 模块 / 隐藏全部照常，只是 keystore2 里那条
 * 伪造的证明链不再出现。
 *
 * 查询失败时按"开着"处理 —— 默认行为必须是不改变现状。
 */
fun teeEngineEnabled(): Boolean {
    val result = runCatching {
        getRootShell().newJob().add("${getKsuDaemonPath()} builtin tee")
            .to(ArrayList(), null).exec()
    }.getOrNull() ?: return true
    return result.out.joinToString(" ").trim() != "off"
}

fun applyTeeEngineSwitch(enabled: Boolean): Boolean = runCatching {
    getRootShell().newJob()
        .add("${getKsuDaemonPath()} builtin tee ${if (enabled) "on" else "off"}")
        .to(ArrayList(), null).exec().isSuccess
}.getOrDefault(false)

/** 开关只在开机路径上读，改完必须重启才生效。 */
suspend fun rebootDevice(reason: String = ""): Boolean = withContext(Dispatchers.IO) {
    rebootVerified(reason)
}
