package me.weishu.kernelsu.ui.screen.settings

import android.content.Context
import android.net.Uri
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.ui.util.awaitRootShell
import me.weishu.kernelsu.ui.util.getRootShell
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/** 模块 / 授权表备份恢复。恢复先解到暂存区，再由 ksud 在下次开机合并。 */
object ModuleBackupOps {

    private const val MODULES_DIR = "/data/adb/modules"
    private const val MODULES_UPDATE_DIR = "/data/adb/modules_update"
    private const val KSU_DIR = "/data/adb/ksu"
    private const val ALLOWLIST = ".allowlist"
    private const val BUSYBOX = "/data/adb/ksu/bin/busybox"

    /** 解包暂存区根目录 */
    private const val STAGE_ROOT = "/data/adb/xec/tmp"
    private const val ALLOW_STAGE_PREFIX = "$KSU_DIR/.xec_allow_stage"

    // kernel/policy/allowlist.c:29 `#define FILE_MAGIC 0x7f4b5355`；uapi app_profile.h 版本上限。
    private const val ALLOW_MAGIC = 0x7f4b5355L
    private const val ALLOW_VERSION_MIN = 2L
    private const val ALLOW_VERSION_MAX = 4L

    /** 单次恢复允许复制的最大字节数（2 GiB）。 */
    private const val MAX_ARCHIVE_BYTES = 2L * 1024 * 1024 * 1024

    /** 备份结果：模块 id 列表与归档大小（0 个模块时不会走到成功分支）。 */
    data class BackupResult(val modules: List<String>, val bytes: Long)

    /** 恢复结果：真正搬进 `modules_update` 的模块，以及被跳过的（附原因）。 */
    data class RestoreResult(val installed: List<String>, val skipped: List<Skipped>) {
        data class Skipped(val id: String, val reason: String)
    }

    /** 带人话的失败原因，UI 直接显示，不再显示英文异常类名。 */
    class Refused(message: String) : IllegalStateException(message)

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun exec(shell: Shell, cmd: String): Shell.Result =
        shell.newJob().add(cmd).to(ArrayList<String>(), ArrayList<String>()).exec()

    /** 把 root shell 的报错原样带出来（截断），不要只留一句"失败"。 */
    private fun detail(result: Shell.Result, what: String): String {
        val text = (result.err + result.out)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" / ")
        return if (text.isEmpty()) what else "$what：${text.take(240)}"
    }

    private fun firstNumber(text: String): Long? =
        Regex("(\\d+)").find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()

    /** 找一个能用的 tar。返回完整命令行前缀（含 busybox 调用形式）；都不行返回 null。 */
    private fun tarCmd(shell: Shell): String? {
        for (probe in listOf("toybox tar", "/system/bin/toybox tar", "tar", "$BUSYBOX tar")) {
            if (exec(shell, "$probe --help >/dev/null 2>&1 || $probe -h >/dev/null 2>&1").isSuccess) {
                return probe
            }
        }
        return null
    }

    private suspend fun rootShell(): Shell = awaitRootShell()

    /** 把用户选的 Uri 复制进应用私有目录，**带总字节上限** */
    private fun copyUriTo(context: Context, uri: Uri, dest: File, maxBytes: Long): Boolean = runCatching {
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { sink ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return@runCatching false
                    sink.write(buf, 0, n)
                }
            }
        } != null && dest.length() > 0L
    }.getOrDefault(false)

    /** 这次恢复最多允许多大：2 GiB，且不超过当前可用空间的一半（别把 /data 写满）。 */
    private fun archiveCap(context: Context): Long {
        val free = context.cacheDir.usableSpace
        val half = if (free > 0) free / 2 else MAX_ARCHIVE_BYTES
        return minOf(MAX_ARCHIVE_BYTES, maxOf(half, 1L * 1024 * 1024))
    }

    /**
     * Create the archive from the app process. A root shell can usually write an
     * existing app_data_file inode, but SELinux may deny it from creating a new
     * file in the app's private cache directory. Tar must therefore only open
     * this pre-created file with O_TRUNC.
     */
    private fun prepareArchive(file: File): Boolean = runCatching {
        file.parentFile?.mkdirs()
        file.createNewFile()
    }.getOrDefault(false)

    private suspend fun streamToUri(context: Context, file: File, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { sink ->
                    file.inputStream().use { it.copyTo(sink) }
                } != null
            }.getOrDefault(false).also { file.delete() }
        }

    /** `id1、id2、id3 等 N 个`，用于提示语。 */
    // ------------------------------------------------------------------ 备份

    /** 备份 `/data/adb/modules` 到 [uri]。 */
    suspend fun backupModules(context: Context, uri: Uri): Result<BackupResult> =
        withContext(Dispatchers.IO) {
            val shell = rootShell()
            if (!shell.isRoot) {
                return@withContext Result.failure(Refused("No root (elevation failed), cannot read the module directory"))
            }
            val tar = tarCmd(shell)
                ?: return@withContext Result.failure(Refused("No usable tar on this system (neither toybox nor busybox)"))
            if (!exec(shell, "test -d '$MODULES_DIR'").isSuccess) {
                return@withContext Result.failure(Refused("$MODULES_DIR does not exist: no module has been installed on this device"))
            }
            // 空间预检：模块目录动辄几百 MB，写满 /data 会把系统拖垮。
            val needKb = exec(shell, "du -sk '$MODULES_DIR' 2>/dev/null").out
                .firstOrNull()?.let { firstNumber(it) }
            if (needKb != null && needKb > 0) {
                val freeKb = context.cacheDir.usableSpace / 1024L
                if (needKb > freeKb) {
                    return@withContext Result.failure(
                        Refused(
                            "$MODULES_DIR is about ${needKb / 1024} MB, more than the " +
                                "${freeKb / 1024} MB free for temporary files. Free some space before backing up",
                        ),
                    )
                }
            }
            // 临时归档必须在**任何**退出路径上清掉（包括 TarScan 抛 IOException、
            // streamToUri 之前被取消），所以从创建那一刻就进 try/finally。
            val out = File(context.cacheDir, "modules_${stamp()}_${System.nanoTime() % 100000}.tar")
            if (!prepareArchive(out)) {
                return@withContext Result.failure(Refused("The app temporary directory is not writable, cannot create the archive"))
            }
            try {
                val packed = exec(shell, "$tar -cf '${out.absolutePath}' -C '$MODULES_DIR' .")
                if (!packed.isSuccess || !out.isFile || out.length() == 0L) {
                    return@withContext Result.failure(Refused(detail(packed, "tar packing failed")))
                }
                ensureActive()
                // 以归档本身为准：能解析出模块 id 才算备份成功，"ls | wc -l" 不再参与判断。
                val entries = TarScan.readEntries(out, allowModuleLinks = true)
                    ?: return@withContext Result.failure(
                        Refused("The created tar cannot be read back (incompatible tar), backup discarded"),
                    )
                val ids = TarScan.moduleIds(entries)
                if (ids.isEmpty()) {
                    return@withContext Result.failure(
                        Refused("No module directory in $MODULES_DIR (only loose files or empty directories)"),
                    )
                }
                val bytes = out.length()
                if (!streamToUri(context, out, uri)) {
                    return@withContext Result.failure(Refused("Failed to write the selected file"))
                }
                Result.success(BackupResult(ids, bytes))
            } finally {
                out.delete()
            }
        }

    /** 备份超级用户授权表（`/data/adb/ksu/.allowlist`）。 */
    suspend fun backupAllowlist(context: Context, uri: Uri): Result<Long> =
        withContext(Dispatchers.IO) {
            val shell = rootShell()
            if (!shell.isRoot) {
                return@withContext Result.failure(Refused("No root, cannot read the grant table"))
            }
            val tar = tarCmd(shell) ?: return@withContext Result.failure(Refused("No usable tar"))
            if (!exec(shell, "test -f '$KSU_DIR/$ALLOWLIST'").isSuccess) {
                return@withContext Result.failure(Refused("$KSU_DIR/$ALLOWLIST does not exist: this device has no grant records yet"))
            }
            val out = File(context.cacheDir, "allowlist_${stamp()}_${System.nanoTime() % 100000}.tar")
            if (!prepareArchive(out)) {
                return@withContext Result.failure(Refused("The app temporary directory is not writable, cannot create the archive"))
            }
            try {
                val packed = exec(shell, "$tar -cf '${out.absolutePath}' -C '$KSU_DIR' '$ALLOWLIST'")
                if (!packed.isSuccess || !out.isFile || out.length() == 0L) {
                    return@withContext Result.failure(Refused(detail(packed, "Failed to pack the grant table")))
                }
                val bytes = out.length()
                if (!streamToUri(context, out, uri)) {
                    return@withContext Result.failure(Refused("Failed to write the selected file"))
                }
                Result.success(bytes)
            } finally {
                out.delete()
            }
        }

    // ------------------------------------------------------------------ 恢复

    /** 从 [uri] 恢复模块：先校验 tar 条目，再解到暂存区，最后把完整模块目录搬进 `modules_update`，开机时由 ksud 合并 */
    suspend fun restoreModules(context: Context, uri: Uri): Result<RestoreResult> =
        withContext(Dispatchers.IO) {
            val shell = rootShell()
            if (!shell.isRoot) {
                return@withContext Result.failure(Refused("No root, cannot write to $MODULES_UPDATE_DIR"))
            }
            val tar = tarCmd(shell) ?: return@withContext Result.failure(Refused("No usable tar"))
            val staged = File(context.cacheDir, "restore_${stamp()}_${System.nanoTime() % 100000}.tar")
            if (!copyUriTo(context, uri, staged, archiveCap(context))) {
                staged.delete()
                return@withContext Result.failure(Refused("Failed to read the selected file (it may not be local, or was moved)"))
            }
            try {
                val entries = TarScan.readEntries(staged, allowModuleLinks = true)
                    ?: return@withContext Result.failure(
                        Refused(
                            "Invalid or unsafe module tar (path traversal, link used as directory, illegal hard link or device node)",
                        ),
                    )
                val ids = TarScan.moduleIds(entries)
                if (ids.isEmpty()) {
                    return@withContext Result.failure(
                        Refused(
                            "No module directory in this tar. The top level must contain module folders (as in " +
                                "$MODULES_DIR), not loose files",
                        ),
                    )
                }
                // 每次恢复用**独立**暂存目录：固定路径会让两次恢复（或上一个任务被杀后
                var stageDir = ""
                var attempt = 0
                while (attempt < 4 && stageDir.isEmpty()) {
                    attempt++
                    val candidate = "$STAGE_ROOT/restore_${stamp()}_${Random.nextInt(100000, 999999)}"
                    val made = exec(
                        shell,
                        "mkdir -p '$STAGE_ROOT' && mkdir '$candidate' 2>/dev/null && mkdir -p '$MODULES_UPDATE_DIR'",
                    )
                    if (made.isSuccess && exec(shell, "test -d '$candidate'").isSuccess) {
                        stageDir = candidate
                    }
                }
                if (stageDir.isEmpty()) {
                    return@withContext Result.failure(Refused("Cannot create a temporary directory (is $STAGE_ROOT writable?)"))
                }
                val installed = ArrayList<String>()
                val skipped = ArrayList<RestoreResult.Skipped>()
                val linkFree = File(context.cacheDir, "restore_plain_${System.nanoTime()}.tar")
                try {
                    TarScan.copyWithoutLinks(staged, linkFree)
                    val unpack = exec(shell, "$tar -xf '${linkFree.absolutePath}' -C '$stageDir'")
                    if (!unpack.isSuccess) {
                        return@withContext Result.failure(Refused(detail(unpack, "Unpacking failed")))
                    }
                    ensureActive()
                    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
                    // No links exist while tar extracts. Hardlinks reference only
                    // validated regular files; symlinks are created last as leaves.
                    for (entry in entries.filter { it.type == '1' } + entries.filter { it.type == '2' }) {
                        ensureActive()
                        val destination = "$stageDir/${entry.name}"
                        val parent = destination.substringBeforeLast('/')
                        val target = if (entry.type == '1') "$stageDir/${entry.linkName}" else entry.linkName
                        val flag = if (entry.type == '2') "-s " else ""
                        val linked = exec(shell, "mkdir -p ${quote(parent)} && ln $flag-- ${quote(target)} ${quote(destination)}")
                        if (!linked.isSuccess) {
                            return@withContext Result.failure(Refused(detail(linked, "Failed to rebuild module links")))
                        }
                    }
                    for (id in ids) {
                        ensureActive()
                        // id 已经过 TarScan.MODULE_ID 白名单（只含 [A-Za-z0-9._-] 且字母开头），
                        // 拼命令安全；这里再判一次，纯粹是别让"以后有人放宽正则"变成命令注入。
                        if (!TarScan.MODULE_ID.matches(id)) {
                            skipped += RestoreResult.Skipped(id, "Folder name is not a valid module id")
                            continue
                        }
                        // 真解出来了才搬：否则 modules_update 里会出现一个 ksud 认不出的垃圾目录。
                        val hasProp = exec(shell, "test -d '$stageDir/$id' && test ! -L '$stageDir/$id' && test -f '$stageDir/$id/module.prop' && test ! -L '$stageDir/$id/module.prop'")
                        if (!hasProp.isSuccess) {
                            skipped += RestoreResult.Skipped(id, "Folder or module.prop missing after unpacking")
                            continue
                        }
                        // ksud 的 list 以 module.prop 的 id= 为准，而合并/脚本执行按**目录名**走
                        val propText = exec(shell, "cat '$stageDir/$id/module.prop' 2>/dev/null")
                            .out.joinToString("\n")
                        val propId = TarScan.modulePropId(propText)
                        if (propId.isNullOrEmpty()) {
                            skipped += RestoreResult.Skipped(id, "module.prop has no valid id= line")
                            continue
                        }
                        if (propId != id) {
                            skipped += RestoreResult.Skipped(id, "module.prop id=$propId does not match the folder name")
                            continue
                        }
                        // 安全替换：`modules_update/<id>` 里可能已经躺着一个待更新模块（用户刚刷过
                        val aside = "$STAGE_ROOT/prev_${id}_${Random.nextInt(100000, 999999)}"
                        val mv = exec(
                            shell,
                            "U='$MODULES_UPDATE_DIR/$id'; B='$aside'; S='$stageDir/$id'; " +
                                "if [ -e \"\$B\" ]; then echo XEC_FAIL; exit 0; fi; " +
                                "if [ -e \"\$U\" ]; then mv \"\$U\" \"\$B\" || { echo XEC_FAIL; exit 0; }; fi; " +
                                "if mv \"\$S\" \"\$U\"; then rm -rf \"\$B\"; " +
                                "  if [ -d \"\$U\" ] && [ ! -e \"\$B\" ]; then echo XEC_OK; else echo XEC_FAIL; fi; " +
                                "else [ -e \"\$B\" ] && mv \"\$B\" \"\$U\"; echo XEC_FAIL; fi",
                        )
                        if (mv.out.any { it.trim() == "XEC_OK" }) {
                            installed += id
                        } else {
                            skipped += RestoreResult.Skipped(id, "Failed to move into $MODULES_UPDATE_DIR (the previous pending update was put back)")
                        }
                    }
                } finally {
                    linkFree.delete()
                    exec(shell, "rm -rf '$stageDir'")
                }
                if (installed.isEmpty()) {
                    val why = skipped.joinToString("；") { "${it.id}（${it.reason}）" }
                    return@withContext Result.failure(
                        Refused(
                            "Unpacked, but no module could be moved into $MODULES_UPDATE_DIR" +
                                if (why.isEmpty()) "" else "：$why",
                        ),
                    )
                }
                Result.success(RestoreResult(installed, skipped))
            } finally {
                staged.delete()
            }
        }

    /** 从 [uri] 恢复授权表：校验 → 解到暂存目录 → 校验文件头 → 原子 rename 覆盖 */
    suspend fun restoreAllowlist(context: Context, uri: Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            val shell = rootShell()
            if (!shell.isRoot) {
                return@withContext Result.failure(Refused("No root, cannot write to $KSU_DIR"))
            }
            val tar = tarCmd(shell) ?: return@withContext Result.failure(Refused("No usable tar"))
            val staged = File(context.cacheDir, "restore_allow_${stamp()}_${System.nanoTime() % 100000}.tar")
            if (!copyUriTo(context, uri, staged, archiveCap(context))) {
                staged.delete()
                return@withContext Result.failure(Refused("Failed to read the selected file"))
            }
            try {
                val entries = TarScan.readEntries(staged)
                    ?: return@withContext Result.failure(Refused("Not a valid tar, import refused"))
                val hasAllowlist = entries.any {
                    it.name == ALLOWLIST || it.name.endsWith("/$ALLOWLIST")
                }
                if (!hasAllowlist) {
                    return@withContext Result.failure(Refused("No $ALLOWLIST in this tar"))
                }
                // 每次恢复用独立暂存目录，并且用**不带 -p 的 mkdir 原子占用**：固定路径或
                // "先 rm -rf 再 mkdir" 都可能把另一个任务正在用的目录删掉。
                var allowStage = ""
                var attempt = 0
                while (attempt < 4 && allowStage.isEmpty()) {
                    attempt++
                    val candidate = "${ALLOW_STAGE_PREFIX}_${Random.nextInt(100000, 999999)}"
                    if (exec(shell, "mkdir '$candidate' 2>/dev/null").isSuccess) {
                        allowStage = candidate
                    }
                }
                if (allowStage.isEmpty()) {
                    return@withContext Result.failure(Refused("Cannot create a staging directory (is $KSU_DIR writable?)"))
                }
                val unpack = exec(shell, "$tar -xf '${staged.absolutePath}' -C '$allowStage'")
                if (!unpack.isSuccess) {
                    exec(shell, "rm -rf '$allowStage'")
                    return@withContext Result.failure(Refused(detail(unpack, "Unpacking failed")))
                }
                val stagedAllow = "$allowStage/$ALLOWLIST"
                // 只认普通文件：tar 里把 .allowlist 做成软链接，`mv` 搬过去的就是链接本身，
                // 内核开机读到的会是链接目标（magic 一验不过，整表丢弃 = 全丢 root）。
                if (!exec(shell, "[ -f '$stagedAllow' ] && [ ! -L '$stagedAllow' ]").isSuccess) {
                    exec(shell, "rm -rf '$allowStage'")
                    return@withContext Result.failure(
                        Refused("$ALLOWLIST in the backup is not a regular file (link or directory), import refused"),
                    )
                }
                // 内核读文件时先看 magic 再看 version（allowlist.c:537/548）：
                // 任一项不对，整张表会被直接丢掉 —— 等于重启后所有 root 都没了。
                val head = exec(shell, "od -An -tu4 -N8 '$stagedAllow'").out
                    .joinToString(" ")
                    .trim()
                    .split(Regex("\\s+"))
                    .filter { it.isNotEmpty() }
                val magic = head.getOrNull(0)?.toLongOrNull()
                val version = head.getOrNull(1)?.toLongOrNull()
                if (magic != ALLOW_MAGIC) {
                    exec(shell, "rm -rf '$allowStage'")
                    return@withContext Result.failure(
                        Refused("Not a grant table for this kernel (magic mismatch); it would be discarded after reboot"),
                    )
                }
                if (version == null || version < ALLOW_VERSION_MIN || version > ALLOW_VERSION_MAX) {
                    exec(shell, "rm -rf '$allowStage'")
                    return@withContext Result.failure(
                        Refused("Grant table version $version is not supported (only $ALLOW_VERSION_MIN..$ALLOW_VERSION_MAX)"),
                    )
                }
                val backupName = "$KSU_DIR/$ALLOWLIST.bak-${stamp()}"
                val install = exec(
                    shell,
                    "chown root:root '$stagedAllow' 2>/dev/null; chmod 600 '$stagedAllow' && " +
                        "if [ -f '$KSU_DIR/$ALLOWLIST' ]; then cp -f '$KSU_DIR/$ALLOWLIST' '$backupName'; fi && " +
                        "mv -f '$stagedAllow' '$KSU_DIR/$ALLOWLIST'",
                )
                exec(shell, "rm -rf '$allowStage'")
                if (!install.isSuccess) {
                    return@withContext Result.failure(Refused("Failed to write the grant table (aborted, original file unchanged)"))
                }
                Result.success(Unit)
            } finally {
                staged.delete()
            }
        }

    /** 恢复/刷模块后重启，让 ksud 在开机时合并 modules_update */
    suspend fun reboot() = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        if (shell.isRoot) exec(shell, "svc power reboot || reboot")
        Unit
    }
}
