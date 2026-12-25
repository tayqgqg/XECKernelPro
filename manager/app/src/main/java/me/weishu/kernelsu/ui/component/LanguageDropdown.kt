package me.weishu.kernelsu.ui.component

import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.weishu.kernelsu.ui.design.panel.Xc8Dropdown
import me.weishu.kernelsu.ui.util.AppLocale

@Composable
fun LanguageDropdown() {
    val activity = LocalActivity.current ?: return
    val selected = AppLocale.options.indexOfFirst { it.first == AppLocale.current(activity) }.coerceAtLeast(0)
    Xc8Dropdown(
        title = "Language / Bahasa",
        items = AppLocale.options.map { it.second },
        selectedIndex = selected,
        onSelectedIndexChange = { index ->
            if (index != selected) {
                AppLocale.save(activity, AppLocale.options[index].first)
                // Restart the process so application-context strings change too.
                val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
                if (launch == null) {
                    activity.recreate()
                } else {
                    activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    Runtime.getRuntime().exit(0)
                }
            }
        },
        cancelText = stringResource(android.R.string.cancel),
    )
}
