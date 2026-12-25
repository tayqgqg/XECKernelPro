package me.weishu.kernelsu.ui.screen.settings

import android.content.Context
import android.net.Uri
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.ui.util.awaitRootShell
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 厂商 RKP 重签：把 keybox 真正写回 TEE。仅 KmInstallKeybox 在位的机型可用。 */
object RkpRepair {

    /** 厂商工具候选路径。真修复只有这一条入口。 */
    private val TOOL_PATHS = listOf(
        "/vendor/bin/KmInstallKeybox",
        "/vendor/bin/km_install_keybox",
        "/system_ext/bin/KmInstallKeybox",
    )

    private const val LIVE_KEYBOX = "/data/adb/tricky_store/keybox.xml"
    private const val ENGINE_DIRS = "/data/adb/modules/tricky_store /data/adb/modules/.tricky_store /data/adb/ksu/builtin/tricky_store"
    private const val TIMEOUT_SECS = 120

    class Refused(message: String) : IllegalStateException(message)

    data class Tool(
        val path: String,
        val owner: String,
        val mode: String,
        val usable: Boolean,
        val reason: String?,
    )

    /** 找厂商工具并核对属主/权限。没有就返回 null（UI 不显示入口）。 */
    suspend fun probeTool(): Tool? = withContext(Dispatchers.IO) {
        val shell = awaitRootShell()
        if (!shell.isRoot) return@withContext null
        for (path in TOOL_PATHS) {
            val out = runCatching {
                shell.newJob()
                    .add("if [ -x '$path' ]; then stat -c '%U %a' '$path'; fi")
                    .exec().out.joinToString(" ").trim()
            }.getOrNull().orEmpty()
            if (out.isEmpty()) continue
            val parts = out.split(Regex("\\s+"))
            val owner = parts.getOrNull(0).orEmpty()
            val mode = parts.getOrNull(1).orEmpty()
            val usable = owner == "root" && mode.isNotEmpty() && !mode.takeLast(2).any { it in '2'..'7' }
            return@withContext Tool(
                path = path,
                owner = owner,
                mode = mode,
                usable = usable,
                reason = when {
                    owner != "root" -> "Tool owner is $owner, not root"
                    !usable -> "Tool mode $mode is writable by group/others, refusing to run it as root"
                    else -> null
                },
            )
        }
        null
    }

    /** 从设备上一个路径重签。 */
    suspend fun installFromPath(context: Context, path: String): Result<String> =
        withContext(Dispatchers.IO) {
            val local = File(context.cacheDir, "rkp_${System.currentTimeMillis()}.xml")
            val shell = awaitRootShell()
            if (!shell.isRoot) return@withContext Result.failure(Refused("No root"))
            val copied = shell.newJob()
                .add("cp -f '$path' '${local.absolutePath}' 2>/dev/null || cat '$path' > '${local.absolutePath}'")
                .exec()
            try {
                if (!copied.isSuccess || !local.isFile || local.length() == 0L) {
                    return@withContext Result.failure(Refused("Cannot read $path"))
                }
                install(context, local, sourceName = path)
            } finally {
                local.delete()
            }
        }

    /** 从用户选的文件重签。 */
    suspend fun installFromUri(context: Context, uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        val local = File(context.cacheDir, "rkp_${System.currentTimeMillis()}.xml")
        val ok = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                local.outputStream().use { input.copyTo(it) }
            } != null && local.length() > 0L
        }.getOrDefault(false)
        try {
            if (!ok) return@withContext Result.failure(Refused("Failed to read the selected file"))
            install(context, local, sourceName = uri.lastPathSegment ?: "Selected file")
        } finally {
            local.delete()
        }
    }

    /** 用当前在用的 keybox 重签（最常见：换了一张箱子，想真正写进 TEE）。 */
    suspend fun installLive(): Result<String> = withContext(Dispatchers.IO) {
        val shell = awaitRootShell()
        if (!shell.isRoot) return@withContext Result.failure(Refused("No root"))
        if (!shell.newJob().add("test -f '$LIVE_KEYBOX'").exec().isSuccess) {
            return@withContext Result.failure(Refused("$LIVE_KEYBOX does not exist"))
        }
        runInstall(shell, LIVE_KEYBOX)
    }

    // ------------------------------------------------------------------ 主流程

    private suspend fun install(context: Context, jsonFile: File, sourceName: String): Result<String> {
        val shell = awaitRootShell()
        if (!shell.isRoot) return Result.failure(Refused("No root"))
        val text = runCatching { jsonFile.readText().take(8192) }
            .getOrElse { return Result.failure(Refused("Failed to read the file")) }
        if (!text.contains("<Keybox") && !text.contains("<AndroidAttestation")) {
            return Result.failure(Refused("This does not look like a keybox XML (no <Keybox> element)"))
        }
        val staged = "/data/adb/.xudc_secure/rkp_install.xml"
        val put = shell.newJob().add(
            "mkdir -p /data/adb/.xudc_secure && cp -f '${jsonFile.absolutePath}' '$staged' && " +
                "chmod 600 '$staged'",
        ).exec()
        if (!put.isSuccess) return Result.failure(Refused("Failed to put the keybox into /data/adb"))
        return runInstall(shell, staged, sourceName)
    }

    private suspend fun runInstall(shell: Shell, keyboxPath: String, sourceName: String? = null): Result<String> {
        val tool = probeTool()
            ?: return Result.failure(Refused("This device has no vendor re-signing tool (KmInstallKeybox), only software spoofing"))
        if (!tool.usable) {
            return Result.failure(Refused("Vendor tool unavailable: ${tool.reason}"))
        }
        val deviceId = shell.newJob()
            .add("sed -n 's/.*DeviceID=\"\\([^\"]*\\)\".*/\\1/p' '$keyboxPath' 2>/dev/null | head -n1")
            .exec().out.firstOrNull()?.trim().orEmpty()
        if (deviceId.isEmpty()) {
            return Result.failure(Refused("No DeviceID in the keybox, the vendor tool requires it"))
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backup = "$LIVE_KEYBOX.bak-$stamp"
        shell.newJob().add("if [ -f '$LIVE_KEYBOX' ]; then cp -f '$LIVE_KEYBOX' '$backup'; fi").exec()

        // 厂商工具的调用约定（与 OhMyKeymint 的 rkp_repair 相同）：
        //   KmInstallKeybox <keybox_file> <device_id> <is_stock=true> <rkp>
        // 带超时：工具卡住时不能让管理器的 root shell 一直挂着。
        val timeout = if (shell.newJob().add("command -v timeout >/dev/null 2>&1").exec().isSuccess) {
            "timeout $TIMEOUT_SECS "
        } else {
            ""
        }
        val run = shell.newJob().add(
            "${timeout}'${tool.path}' '$keyboxPath' '$deviceId' true rkp 2>&1; echo \"XEC_EXIT=\$?\"",
        ).exec()
        val output = run.out.joinToString("\n").trim()
        val exit = Regex("XEC_EXIT=(\\d+)").find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (exit != 0) {
            return Result.failure(
                Refused(
                    "Vendor tool returned ${exit ?: "?"}: " +
                        output.replace(Regex("XEC_EXIT=\\d+"), "").trim().take(240).ifEmpty { "no output" },
                ),
            )
        }
        // 写回后拉起引擎（引擎要在开机后重新接管 keystore）
        val restart = TeeDiagnostics.restartEngine(probeEngineDir(shell))
        val note = if (restart.isSuccess) ", engine restarted" else ", but the engine failed to restart (it starts on next boot)"
        return Result.success(
            "Wrote the keybox back to TEE with ${tool.path} (DeviceID=$deviceId" +
                (sourceName?.let { ", source $it" } ?: "") + ")$note; old keybox backed up at $backup",
        )
    }

    private fun probeEngineDir(shell: Shell): String? =
        ENGINE_DIRS.split(' ').firstOrNull { dir ->
            runCatching { shell.newJob().add("test -d '$dir'").exec().isSuccess }.getOrDefault(false)
        }
}
