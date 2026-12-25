package me.weishu.kernelsu.ui.screen.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.weishu.kernelsu.ui.design.panel.Xc8Note
import me.weishu.kernelsu.ui.design.panel.Xc8Panel
import me.weishu.kernelsu.ui.design.panel.Xc8Row
import me.weishu.kernelsu.ui.design.panel.Xc8Switch

/** 指纹伪装面板（工具箱）。 */
@Composable
fun PifSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<PifConfig.State?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    suspend fun reload() {
        state = PifConfig.state().getOrNull()
    }

    LaunchedEffect(Unit) { reload() }

    fun launchAction(action: suspend () -> Result<String>) {
        scope.launch {
            busy = true
            try {
                val result = action()
                note = result.fold(
                    onSuccess = { it },
                    onFailure = { "Failed: ${it.message}" },
                )
                toast(note.orEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                note = "Operation failed: ${t.message ?: t.javaClass.simpleName}"
                toast(note.orEmpty())
            } finally {
                busy = false
            }
            reload()
        }
    }

    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            launchAction { PifConfig.importFromUri(context, uri) }
        }
    }

    val current = state

    Xc8Panel(modifier = modifier) {
        Xc8Row(
            title = "Build fingerprint spoofing",
            subtitle = when {
                current == null -> if (busy) "Loading…" else "Not read yet"
                !current.enabled -> "Off (no build property is changed at boot)"
                current.propCount == 0 -> "On, but no fingerprint imported yet, so it has no effect"
                else -> "On · ${current.propCount} properties\n" +
                    "Current model ${current.model ?: "?"}\n" +
                    "Fingerprint ${current.fingerprint ?: "?"}"
            },
            leading = Icons.Rounded.Fingerprint,
            trailing = {
                current?.let { snapshot ->
                    Xc8Switch(
                        checked = snapshot.enabled,
                        enabled = !busy,
                        onCheckedChange = { on ->
                            scope.launch {
                                busy = true
                                PifConfig.setEnabled(on)
                                busy = false
                                note = if (on) {
                                    "On: applies on next boot, or tap \"Apply now\" below"
                                } else {
                                    "Off: the fingerprint will not be changed on next boot"
                                }
                                toast(note.orEmpty())
                                reload()
                            }
                        },
                    )
                }
            },
        )

        // 来源一：已装 PIF 类模块（最靠谱 —— 那是别人维护好的、Play 认的指纹）
        val source = current?.availableSources?.firstOrNull()
        Xc8Row(
            title = "Import from installed PIF module",
            subtitle = source?.let { "Read $it (model, fingerprint and patch level, best match for Play)" }
                ?: "pif.json not found (needs a module such as Play Integrity Fix)",
            leading = Icons.Rounded.SystemUpdateAlt,
            enabled = !busy && source != null,
            onClick = {
                if (source != null) {
                    launchAction { PifConfig.importFromPath(context, source) }
                }
            },
        )

        // 来源二：用户自己选的 JSON
        Xc8Row(
            title = "Import a JSON file",
            subtitle = "Pick a pif.json or fingerprint config; the manager parses it and only allowlisted properties are used",
            leading = Icons.Rounded.FileOpen,
            enabled = !busy,
            onClick = { openLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
        )

        // 来源三：内置兜底 profile
        for (profile in PifConfig.BUILTIN_PROFILES) {
            Xc8Row(
                title = "Built-in: ${profile.name}",
                subtitle = profile.fields["FINGERPRINT"],
                leading = Icons.Rounded.Edit,
                enabled = !busy,
                onClick = { launchAction { PifConfig.applyProfile(context, profile) } },
            )
        }

        Xc8Row(
            title = "Apply now",
            subtitle = "No reboot: runs the module script to write properties now (the boot script writes them again)",
            leading = Icons.Rounded.PlayArrow,
            enabled = !busy && current?.enabled == true && (current.propCount) > 0,
            onClick = { launchAction { PifConfig.applyNow() } },
        )

        Xc8Note(
            note ?: "Note: built-in profiles are only a starting point, Play may not accept them; " +
                "importing from an installed PIF module or using a newer fingerprint is more reliable. " +
                "The daemon refreshes the security patch every 2 hours (importing PIF sets its SECURITY_PATCH " +
                "as a custom date so both stay consistent). ",
        )
    }
}
