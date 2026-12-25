package me.weishu.kernelsu.ui.webui

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import me.weishu.kernelsu.data.theme.ThemeRepository
import me.weishu.kernelsu.data.theme.ThemeResolver
import me.weishu.kernelsu.ui.design.token.XcTheme
import me.weishu.kernelsu.ui.theme.KernelSUTheme
import me.weishu.kernelsu.ui.theme.ThemeController
import me.weishu.kernelsu.ui.theme.isInDarkTheme
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator

@SuppressLint("SetJavaScriptEnabled")
open class WebUIActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(me.weishu.kernelsu.ui.util.AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {

        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        super.onCreate(savedInstanceState)

        setContent {
            val context = LocalContext.current
            val prefs = context.getSharedPreferences("settings", MODE_PRIVATE)
            var appSettings by remember { mutableStateOf(ThemeController.getAppSettings()) }
            // 主题也要跟过来：模块 WebUI 是这个 App 的一部分，只包深浅色会导致
            // 从模块页点进 WebUI 时配色突然变回默认皮肤。
            var theme by remember { mutableStateOf(ThemeResolver.active(context)) }

            DisposableEffect(prefs) {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key in listOf("color_mode", "key_color", "color_style", "color_spec")) {
                        appSettings = ThemeController.getAppSettings()
                    }
                    if (key == ThemeRepository.KEY_ACTIVE) {
                        theme = ThemeResolver.active(context)
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }

            // WebUI 跑在独立 Activity 里，令牌层要自己再包一遍——否则这边取到的
            // Xc.colors 会一直是默认深色，跟主界面的深浅色对不上。
            val dark = isInDarkTheme()
            val dynamicAccent = remember(appSettings.keyColor, appSettings.colorMode, dark) {
                when {
                    appSettings.keyColor != 0 -> Color(appSettings.keyColor)
                    appSettings.colorMode.isMonet && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S -> if (dark) {
                        dynamicDarkColorScheme(context).primary
                    } else {
                        dynamicLightColorScheme(context).primary
                    }
                    else -> null
                }
            }
            XcTheme(
                isDark = dark,
                isAmoled = appSettings.colorMode.isAmoled,
                theme = theme,
                accentOverride = dynamicAccent,
            ) {
                KernelSUTheme(appSettings = appSettings) {
                    MainContent(activity = this, onFinish = { finish() })
                }
            }
        }
    }
}

@Composable
private fun MainContent(activity: ComponentActivity, onFinish: () -> Unit) {
    val moduleId = remember { activity.intent.data?.getQueryParameter("id") }
    val webUIState = remember { WebUIState() }

    LaunchedEffect(moduleId) {
        if (moduleId == null) {
            onFinish()
            return@LaunchedEffect
        }
        prepareWebView(activity, moduleId, webUIState)
    }

    DisposableEffect(Unit) {
        onDispose { webUIState.dispose(activity) }
    }

    when (val event = webUIState.uiEvent) {
        is WebUIEvent.Error -> {
            LaunchedEffect(event) {
                Toast.makeText(activity, event.message, Toast.LENGTH_SHORT).show()
                onFinish()
            }
        }

        is WebUIEvent.Close -> {
            LaunchedEffect(event) { onFinish() }
        }

        else -> {}
    }
    val isLoading = webUIState.uiEvent is WebUIEvent.Loading

    Crossfade(targetState = isLoading, animationSpec = tween(300)) { loading ->
        if (loading) {
            LoadingContent()
        } else {
            WebUIScreen(webUIState = webUIState)
        }
    }
}

@Composable
private fun LoadingContent() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        InfiniteProgressIndicator()
    }
}
