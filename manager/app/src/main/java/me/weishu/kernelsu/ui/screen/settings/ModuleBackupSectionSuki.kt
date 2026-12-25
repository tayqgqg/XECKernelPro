package me.weishu.kernelsu.ui.screen.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.weishu.kernelsu.ui.component.dialog.ConfirmResult
import me.weishu.kernelsu.ui.design.sukisu.SukiCard
import me.weishu.kernelsu.ui.design.sukisu.SukiRow
import me.weishu.kernelsu.ui.design.sukisu.SukiSpace
import me.weishu.kernelsu.ui.design.sukisu.SukiWarning
import me.weishu.kernelsu.ui.design.sukisu.rememberSukiConfirmDialog
import me.weishu.kernelsu.ui.util.awaitRootShell

/** What the picked archive is. File-private like the first layer's own copy. */
private enum class SukiBackupKind { Modules, Allowlist }

/**
 * Module / allowlist backup and restore, second UI layer.
 *
 * Same four actions, same launchers, same toasts and same confirm flows as
 * [ModuleBackupSection]; only the widgets change (SukiCard + SukiRow, Suki confirm dialog).
 *
 * Two semantics the user must not miss, so the dialogs repeat them:
 *  - Module restore unpacks into `modules_update`, and ksud only renames it into `modules`
 *    on the next boot. "No reboot = not restored" is literally true, and a restore is
 *    additive: existing modules missing from the backup are not removed.
 *  - The kernel reads `/data/adb/ksu/.allowlist` only at boot and has no reload, and any
 *    grant change before the reboot makes the kernel write its in-memory table back over
 *    the restored file. So it has to be "write, then reboot".
 *
 * [kind] is rememberSaveable: picking a file leaves for the system picker and the Activity
 * may be recreated. A plain remember would fall back to Modules in the callback and unpack
 * the allowlist tar as a module archive (or the other way round).
 */
@Composable
fun ModuleBackupSectionSuki(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val confirm = rememberSukiConfirmDialog()
    var kind by rememberSaveable { mutableStateOf(SukiBackupKind.Modules) }
    var busy by remember { mutableStateOf(false) }

    // Not wrapped in KsuIsValid: backup / restore only needs a root shell, which still works
    // when the kernel does not recognize this app as the manager, and the old guarded form
    // made the whole section silently disappear. Root is probed here; without it the four
    // rows are disabled and the reason is shown.
    var rootGranted by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        while (rootGranted != true) {
            rootGranted = runCatching { awaitRootShell(timeoutMs = 4_000L).isRoot }.getOrDefault(false)
            if (rootGranted != true) delay(5_000L)
        }
    }
    val rootReady = rootGranted != false

    fun say(text: String) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }

    /**
     * Every long-running action enters here: **busy is always reset in finally**, any
     * exception becomes one readable line, and cancellation is rethrown as is (otherwise a
     * cancelled coroutine would be swallowed as "operation failed" and leave the page
     * spinning forever).
     */
    fun launchBusy(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                say("Operation failed: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                busy = false
            }
        }
    }
    val createLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-tar"),
    ) { uri ->
        if (uri != null) {
            val which = kind
            launchBusy {
                val message = if (which == SukiBackupKind.Modules) {
                    ModuleBackupOps.backupModules(context, uri).fold(
                        onSuccess = { "Backed up ${it.modules.size} modules (${it.bytes / 1024} KB): ${it.modules.joinToString("、")}" },
                        onFailure = { "Backup failed: ${it.message}" },
                    )
                } else {
                    ModuleBackupOps.backupAllowlist(context, uri).fold(
                        onSuccess = { "Superuser grants backed up (${it / 1024} KB)" },
                        onFailure = { "Backup failed: ${it.message}" },
                    )
                }
                say(message)
            }
        }
    }

    val openLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val which = kind
            launchBusy {
                if (which == SukiBackupKind.Modules) {
                    val result = ModuleBackupOps.restoreModules(context, uri)
                    result.onSuccess { done ->
                        val count = done.installed.size
                        val skippedNote = if (done.skipped.isEmpty()) {
                            ""
                        } else {
                            "\n\n⚠️ ${done.skipped.size} not restored:" +
                                done.skipped.joinToString("\n") { "· ${it.id} —— ${it.reason}" }
                        }
                        val answer = confirm.awaitConfirm(
                            title = "$count modules staged",
                            content = "They were unpacked to `modules_update` and ksud merges them only **after a reboot**; " +
                                "without a reboot nothing is restored.\n\n" +
                                "Restored modules: ${done.installed.joinToString("、")}\n\n" +
                                "Note: restore is **additive**. Existing modules that are not in the backup are kept, " +
                                "modules with the same name are overwritten, and modules marked `disable` in the backup stay disabled." +
                                "Modules with `initrc/` or `preinit/` reach modules.rc only on the **boot after that**." +
                                skippedNote + "\n\n" +
                                "Reboot now, or later? (The modules are queued and **take effect on the next boot**; " +
                                "\"Later\" only postpones the reboot, it does not undo anything.)",
                            markdown = true,
                            confirm = "Reboot now",
                            dismiss = "Later",
                        )
                        if (answer == ConfirmResult.Confirmed) {
                            ModuleBackupOps.reboot()
                        }
                    }.onFailure { say("Restore failed: ${it.message}") }
                } else {
                    val result = ModuleBackupOps.restoreAllowlist(context, uri)
                    result.onSuccess {
                        val answer = confirm.awaitConfirm(
                            title = "Superuser grants written",
                            content = "The kernel reads `/data/adb/ksu/.allowlist` **only at boot** " +
                                "and cannot reload it while running, so it **takes effect after a reboot**.\n\n" +
                                "⚠️ Do **not change any grant** before rebooting, or the kernel writes its old in-memory table " +
                                "back over the restored one.\n\n" +
                                "If this backup does not include this manager, the manager loses root after the reboot and " +
                                "only reflashing the kernel recovers it. A copy of the old table is kept as `.allowlist.bak-*`.",
                            markdown = true,
                            confirm = "Reboot now",
                            dismiss = "Later",
                        )
                        if (answer == ConfirmResult.Confirmed) {
                            ModuleBackupOps.reboot()
                        }
                    }.onFailure { say("Restore failed: ${it.message}") }
                }
            }
        }
    }

    // No extra top padding: the page already spaces its items by SukiSpace.cardGap.
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(SukiSpace.cardGap),
    ) {
        SukiCard {
            SukiRow(
                title = "Back up modules",
                leading = Icons.Rounded.Archive,
                divider = false,
                enabled = !busy && rootReady,
                onClick = {
                    kind = SukiBackupKind.Modules
                    createLauncher.launch("xec-modules.tar")
                },
            )
            SukiRow(
                title = "Restore modules",
                leading = Icons.Rounded.Unarchive,
                enabled = !busy && rootReady,
                onClick = {
                    kind = SukiBackupKind.Modules
                    openLauncher.launch(arrayOf("application/x-tar", "application/octet-stream", "*/*"))
                },
            )
            SukiRow(
                title = "Back up superuser grants",
                leading = Icons.Rounded.Security,
                enabled = !busy && rootReady,
                onClick = {
                    kind = SukiBackupKind.Allowlist
                    createLauncher.launch("xec-allowlist.tar")
                },
            )
            SukiRow(
                title = "Restore superuser grants",
                leading = Icons.Rounded.Security,
                enabled = !busy && rootReady,
                onClick = {
                    kind = SukiBackupKind.Allowlist
                    openLauncher.launch(arrayOf("application/x-tar", "application/octet-stream", "*/*"))
                },
            )
        }
        if (rootGranted == false) {
            // Outside the card on purpose: a card holds rows only, and the reason why the
            // four rows are greyed out reads better as its own block below them.
            SukiWarning(
                text = "No root shell, so all four actions are unavailable. Check in Superuser that this manager has " +
                    "root, or flash the kernel matching this package (if the kernel does not recognize the manager, " +
                    "settings such as module update checks also disappear).",
            )
        }
    }
}
