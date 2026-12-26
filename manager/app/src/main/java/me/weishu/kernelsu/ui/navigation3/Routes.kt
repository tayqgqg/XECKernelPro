package me.weishu.kernelsu.ui.navigation3

import android.os.Parcelable
import androidx.navigation3.runtime.NavKey
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import me.weishu.kernelsu.ui.screen.flash.FlashIt
import me.weishu.kernelsu.ui.screen.modulerepo.RepoModuleArg
import me.weishu.kernelsu.ui.util.FlashItSerializer
import me.weishu.kernelsu.ui.util.RepoModuleArgSerializer
import me.weishu.kernelsu.ui.util.TemplateInfoSerializer
import me.weishu.kernelsu.ui.viewmodel.TemplateViewModel

/**
 * Type-safe navigation keys for Navigation3.
 * Each destination is a NavKey (data object/data class) and can be saved/restored in the back stack.
 */
sealed interface Route : NavKey, Parcelable {
    @Parcelize
    @Serializable
    data object Main : Route

    @Parcelize
    @Serializable
    data object Home : Route

    @Parcelize
    @Serializable
    data object SuperUser : Route

    @Parcelize
    @Serializable
    data object Module : Route

    @Parcelize
    @Serializable
    data object Settings : Route

    /**
     * XEC SCORE / 检测：二级页面，不再作为主 pager 的一页。
     *
     * 主 pager 从 5 页收回 4 页（设备 / 超级用户 / 模块 / 设置）。检测页只在
     * 工具箱的评分卡进入；这样底栏从“设备”直达“设置”时不会扫过检测页内容。
     */
    @Parcelize
    @Serializable
    data object Detect : Route

    @Parcelize
    @Serializable
    data object About : Route

    @Parcelize
    @Serializable
    data object Sulog : Route

    @Parcelize
    @Serializable
    data object ColorPalette : Route

    @Parcelize
    @Serializable
    data object HomeCanvasEditor : Route

    /**
     * 自定义背景：本机私有目录里的浅/深两档壁纸。
     *
     * 单独一条路由而不是塞进调色屏，是因为这两件事的"生效面"不同——主题改的是玻璃令牌，
     * 背景改的是全应用玻璃的折射源，且要跑相册选图 + 重编码，塞在一起会让调色屏
     * 背一个它不需要的 ActivityResult 生命周期。
     */
    @Parcelize
    @Serializable
    data object Wallpaper : Route

    /**
     * 主题：商城 / 我的主题 / 编辑器三合一。
     *
     * 用 `data object` 而不是带参数的 route：导航参数会被 marshall 成 ByteArray 走
     * `rememberSaveable`（进程死亡时进 Binder，约 1MB 上限），而主题包可以有背景图。
     * 屏内按 id 读 [me.weishu.kernelsu.data.theme.ThemeRepository] 即可，参数只带一个
     * "进来先看哪个 Tab"这种小东西也没必要 —— Tab 状态是可丢弃的 UI 状态。
     */
    @Parcelize
    @Serializable
    data object Themes : Route

    @Parcelize
    @Serializable
    data object AppProfileTemplate : Route

    @Parcelize
    @Serializable
    data class TemplateEditor(
        @Serializable(with = TemplateInfoSerializer::class) val template: TemplateViewModel.TemplateInfo,
        val readOnly: Boolean
    ) : Route

    @Parcelize
    @Serializable
    data class AppProfile(val uid: Int) : Route

    @Parcelize
    @Serializable
    data object Install : Route

    @Parcelize
    @Serializable
    data class ModuleRepoDetail(@Serializable(with = RepoModuleArgSerializer::class) val module: RepoModuleArg) : Route

    @Parcelize
    @Serializable
    data object ModuleRepo : Route

    @Parcelize
    @Serializable
    data class Flash(@Serializable(with = FlashItSerializer::class) val flashIt: FlashIt) : Route

    @Parcelize
    @Serializable
    data class ExecuteModuleAction(val moduleId: String, val fromShortcut: Boolean = false) : Route

    @Parcelize
    @Serializable
    data object RemoteAssistant : Route

    /**
     * 工具箱：评分 / 收集密钥池 / 引擎 WebUI / 隐身入口 / 指纹自检
     * （从设置页进入；终端、安全锁、扩展模块、提权已在 Ultra 精简中下线）。
     */
    @Parcelize
    @Serializable
    data object Tools : Route

    @Parcelize
    @Serializable
    data object HmaOss : Route

    /** SUSFS 管理：与 SukiSU Nova 同款的内核级隐藏/伪装开关页（从设置页进入）。 */
    @Parcelize
    @Serializable
    data object Susfs : Route

}
