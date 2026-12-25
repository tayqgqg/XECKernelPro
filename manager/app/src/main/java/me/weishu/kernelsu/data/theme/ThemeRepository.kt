package me.weishu.kernelsu.data.theme

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.data.theme.ThemeCodec.Spec
import java.io.File

/**
 * 本地主题仓库：主题包落盘、当前主题、导入导出。
 *
 * 布局（全部在 app 私有目录里，不需要任何存储权限）：
 *
 * ```
 * filesDir/themes/<id>/theme.json     解析后的 spec（真源，改它 = 改主题）
 * filesDir/themes/<id>/background-dark.jpg
 * filesDir/themes/<id>/background-light.jpg
 * filesDir/themes/<id>/preview.jpg
 * ```
 *
 * 当前主题记住 SharedPreferences 的 `theme_id`（复用 `settings` 这份，跟其它外观设置在一起），
 * **空串 = 恢复默认**。MainActivityViewModel 监听这个键，所以切换主题会让整棵 UI 重组一次。
 *
 * 背景图不另造机制：应用主题时把图交给 [me.weishu.kernelsu.ui.util.WallpaperStore]，
 * 并写 `wallpaper_light` / `wallpaper_dark`；应用前先把用户原来的那两个值存进
 * `theme_prev_wallpaper_*`，这样「恢复默认」能把用户自己选的背景还回去（绝不能调
 * WallpaperStore.clearAll()，那会把用户手选的背景一起删掉）。
 */
object ThemeRepository {

    const val PREFS = "settings"
    const val KEY_ACTIVE = "theme_id"
    const val KEY_REVISION = "theme_revision"
    internal val mutationMutex = Mutex()
    const val KEY_PREV_WALLPAPER_LIGHT = "theme_prev_wallpaper_light"
    const val KEY_PREV_WALLPAPER_DARK = "theme_prev_wallpaper_dark"
    const val KEY_PREV_WALLPAPER_SAVED = "theme_prev_wallpaper_saved"

    enum class Origin { LOCAL, STORE, IMPORTED }

    data class Entry(
        val spec: Spec,
        val dir: File,
        val origin: Origin,
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun themesDir(context: Context): File = File(context.filesDir, "themes")

    fun themeDir(context: Context, id: String): File = File(themesDir(context), id)

    /** 当前生效的主题 id；null = 默认外观。 */
    fun activeId(context: Context): String? =
        prefs(context).getString(KEY_ACTIVE, "")?.takeIf { it.isNotEmpty() }

    internal fun publishSelection(
        context: Context,
        id: String?,
        wallpapers: Pair<String, String>,
        baseline: Pair<String, String>?,
    ) {
        val p = prefs(context)
        ThemeResolver.invalidate()
        ThemeTextRuntime.select(context, id)
        // One preference transaction: every observer reads a complete selection.
        p.edit {
            putString("wallpaper_light", wallpapers.first)
            putString("wallpaper_dark", wallpapers.second)
            putString(KEY_ACTIVE, id.orEmpty())
            putLong(KEY_REVISION, p.getLong(KEY_REVISION, 0) + 1)
            putBoolean(KEY_PREV_WALLPAPER_SAVED, baseline != null)
            if (baseline != null) {
                putString(KEY_PREV_WALLPAPER_LIGHT, baseline.first)
                putString(KEY_PREV_WALLPAPER_DARK, baseline.second)
            } else {
                remove(KEY_PREV_WALLPAPER_LIGHT)
                remove(KEY_PREV_WALLPAPER_DARK)
            }
        }
    }

    fun revision(context: Context): Long = prefs(context).getLong(KEY_REVISION, 0)

    /** 扫描本地主题（跳过坏包：一个坏目录不该让整个列表打不开）。 */
    fun list(context: Context): List<Entry> {
        val dir = themesDir(context)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles().orEmpty()
            // 点开头的一律不算主题：install() 的暂存目录是 `.staging-<id>`，异常退出可能留下半包，
            // 那种目录里也有 theme.json，不排掉就会在列表里冒充一个同 id 的主题。
            // 这里只**跳过**不删：install() 正在写自己的暂存目录时 list() 可能并发跑，
            // 删掉等于把正在安装的主题拆了。
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .mapNotNull { runCatching { load(it) }.getOrNull() }
            .sortedBy { it.spec.name.lowercase() }
    }

    fun find(context: Context, id: String): Entry? = runCatching { load(themeDir(context, id)) }.getOrNull()

    private fun load(dir: File): Entry {
        val manifest = File(dir, ThemeCodec.MANIFEST)
        if (!manifest.isFile) throw ThemeCodec.InvalidTheme("${dir.name} has no ${ThemeCodec.MANIFEST}")
        val spec = ThemeCodec.parseSpec(manifest.readText(Charsets.UTF_8))
        val origin = when {
            File(dir, ".store").isFile -> Origin.STORE
            File(dir, ".imported").isFile -> Origin.IMPORTED
            else -> Origin.LOCAL
        }
        return Entry(spec, dir, origin)
    }

    /** 把一个 `.xectheme` 装进本地仓库；返回落地后的条目。 */
    suspend fun install(context: Context, bytes: ByteArray, origin: Origin): Entry {
        val pkg = ThemeCodec.read(bytes)
        return install(context, pkg.spec, pkg.assets, origin)
    }

    suspend fun install(
        context: Context,
        spec: Spec,
        assets: ThemeCodec.Assets = ThemeCodec.Assets(),
        origin: Origin = Origin.LOCAL,
    ): Entry = withContext(Dispatchers.IO) { mutationMutex.withLock {
        ThemeCodec.parseSpec(ThemeCodec.toJson(spec))
        ThemeText.validate(context, spec.textOverrides)
        val dir = themeDir(context, spec.id)
        // 先写临时目录再整体替换：中途失败不会留下半个主题（旧的那份还在）。
        val staging = File(themesDir(context), ".staging-${spec.id}")
        val backup = File(themesDir(context), ".backup-${spec.id}-${java.util.UUID.randomUUID()}")
        var replaced = false
        var savedOld = false
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw ThemeCodec.InvalidTheme("Cannot create ${staging.absolutePath}")
        try {
            File(staging, ThemeCodec.MANIFEST).writeText(ThemeCodec.toJson(spec), Charsets.UTF_8)
            val darkName = writeAsset(staging, "background-dark.jpg", assets.byName(spec.backgroundDark))
            val lightName = writeAsset(staging, "background-light.jpg", assets.byName(spec.backgroundLight))
            // 区块图：写进去的名字**由区块 id 派生**（`ThemeCodec.blockAssetName`），
            // 而不是沿用包里声明的那个名字 —— 派生名是渲染侧查文件的唯一依据，
            // 声明名只用来在包里找图。找不到图（或图过大）时把 image 清掉：
            // 留着一条指向不存在文件的配置，渲染侧每次都要多判一次"文件在不在"。
            val blockNames = LinkedHashMap<String, String>()
            spec.blocks.forEach { (id, block) ->
                val name = ThemeCodec.blockAssetName(id)
                if (writeAsset(staging, name, assets.byBlock(id, block.image)) != null) {
                    blockNames[id] = name
                }
            }
            writeAsset(staging, "preview.jpg", assets.preview())
            val badgeImage = writeAsset(staging, "mode-badge-image", assets.byName(spec.modeBadge?.image))
            val badgeFont = assets.byName(spec.modeBadge?.font)?.let { bytes ->
                // 与全局字体同一校验标准，不能只按扩展名信任导入文件。
                ThemeFont.validateHeader(bytes)
                writeAsset(staging, "mode-badge-font", bytes)
            }
            val globalFont = spec.globalFont?.let { name ->
                val bytes = assets.byName(name) ?: throw ThemeCodec.InvalidTheme("Missing global font: $name")
                ThemeFont.validateHeader(bytes)
                writeAsset(staging, ThemeFont.ASSET, bytes)!!.also { ThemeFont.validateFile(File(staging, it)) }
            }
            val normalized = spec.copy(
                globalFont = globalFont,
                modeBadge = spec.modeBadge?.copy(image = badgeImage, font = badgeFont),
                backgroundDark = darkName ?: spec.backgroundDark?.takeIf { assets.byName(it) != null },
                backgroundLight = lightName ?: spec.backgroundLight?.takeIf { assets.byName(it) != null },
                // 三种情况：这次带了图（派生名）/这次没带但包里找得到（保留声明名）/
                // 这次没带、包里也找不到（比如"以已装主题为底稿"再装时那张图已经不在了）
                // ⇒ 清成 null。最后那种必须清：留着一个指向不存在文件的文件名，
                // 渲染侧每次都要白读一次盘才知道它不在。
                blocks = spec.blocks.mapValues { (id, block) ->
                    val image = blockNames[id]
                        ?: block.image?.takeIf { assets.byName(it) != null }
                    block.copy(image = image)
                },
            )
            File(staging, ThemeCodec.MANIFEST).writeText(ThemeCodec.toJson(normalized), Charsets.UTF_8)
            when (origin) {
                Origin.STORE -> File(staging, ".store").writeText("1")
                Origin.IMPORTED -> File(staging, ".imported").writeText("1")
                Origin.LOCAL -> Unit
            }
            if (dir.exists() && !dir.renameTo(backup)) {
                throw ThemeCodec.InvalidTheme("Cannot replace the existing theme directory ${dir.absolutePath}")
            }
            savedOld = backup.exists()
            if (!staging.renameTo(dir)) {
                throw ThemeCodec.InvalidTheme("Cannot install theme ${spec.id}")
            }
            replaced = true
            val entry = load(dir)
            if (activeId(context) == spec.id) ThemeApplier.applyLocked(context, entry)
            backup.deleteRecursively()
            entry
        } catch (e: Throwable) {
            if (replaced) dir.deleteRecursively()
            if (savedOld) check(backup.renameTo(dir)) { "Cannot restore theme ${spec.id}, backup kept at $backup" }
            throw e
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    } }

    private fun writeAsset(dir: File, name: String, data: ByteArray?): String? {
        if (data == null || data.isEmpty()) return null
        if (data.size > ThemeCodec.MAX_ASSET_BYTES) return null
        File(dir, name).writeBytes(data)
        return name
    }

    suspend fun remove(context: Context, id: String): Boolean = withContext(Dispatchers.IO) { mutationMutex.withLock {
        val wasActive = activeId(context) == id
        if (wasActive) {
            ThemeApplier.restoreDefaultLocked(context)
        }
        val dir = themeDir(context, id)
        if (!dir.exists()) return@withLock false
        // 只删自己的目录，绝不碰 WallpaperStore（用户可能把主题背景设成了当前壁纸 —— 那一份
        // 已经在 wallpapers/ 里复制过，删主题不该顺手把壁纸删掉）。
        dir.deleteRecursively()
    } }

    /** 导出成 `.xectheme`（含背景图、区块图、模式牌资产与预览图）。 */
    fun export(context: Context, id: String): ByteArray {
        val entry = find(context, id) ?: throw ThemeCodec.InvalidTheme("Theme $id is not available locally")
        val backgrounds = LinkedHashMap<String, ByteArray>()
        val spec = entry.spec
        spec.backgroundDark?.let { name ->
            File(entry.dir, name).takeIf { it.isFile }?.let { backgrounds[name] = it.readBytes() }
        }
        spec.backgroundLight?.let { name ->
            File(entry.dir, name).takeIf { it.isFile }?.let { backgrounds[name] = it.readBytes() }
        }
        // 区块图直接按 spec 里记的名字读：`install()` 已经把名字归一成派生名了。
        spec.blocks.forEach { (_, block) ->
            val name = block.image ?: return@forEach
            File(entry.dir, name).takeIf { it.isFile }?.let { backgrounds[name] = it.readBytes() }
        }
        // 模式牌资产（schema 2）：底图与字体按声明名一起带走，导出的包必须能独立安装。
        spec.modeBadge?.image?.let { name ->
            File(entry.dir, name).takeIf { it.isFile }?.let { backgrounds[name] = it.readBytes() }
        }
        spec.modeBadge?.font?.let { name ->
            File(entry.dir, name).takeIf { it.isFile }?.let { backgrounds[name] = it.readBytes() }
        }
        spec.globalFont?.let { name ->
            val font = File(entry.dir, name)
            if (!font.isFile) throw ThemeCodec.InvalidTheme("Missing global font: $name")
            backgrounds[name] = font.readBytes()
        }
        val preview = File(entry.dir, "preview.jpg").takeIf { it.isFile }?.readBytes()
            ?: createPreview(context, entry)
        return ThemeCodec.write(spec, backgrounds, preview)
    }

    /** The store requires a JPEG preview, including themes containing only fonts/text. */
    private fun createPreview(context: Context, entry: Entry): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(720, 405, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(ThemeCodec.parseColor(entry.spec.dark["backdrop"]) ?: android.graphics.Color.rgb(20, 24, 30))
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = ThemeCodec.parseColor(entry.spec.dark["text"]) ?: android.graphics.Color.WHITE
                textSize = 40f
                typeface = entry.spec.globalFont?.let { ThemeFont.validateFile(File(entry.dir, it)) }
                    ?: android.graphics.Typeface.DEFAULT
            }
            val defaults = ThemeText.originalResources(context.resources)
            canvas.drawText(entry.spec.name.take(24), 40f, 90f, paint)
            paint.textSize = 28f
            canvas.drawText((entry.spec.textOverrides["home_brand_title"]
                ?: defaults.getString(me.weishu.kernelsu.R.string.home_brand_title)).take(32), 40f, 170f, paint)
            canvas.drawText("Aa 123", 40f, 230f, paint)
            paint.color = ThemeCodec.parseColor(entry.spec.dark["accent"]) ?: android.graphics.Color.rgb(107, 132, 255)
            canvas.drawRoundRect(40f, 280f, 360f, 355f, 18f, 18f, paint)
            paint.color = android.graphics.Color.BLACK
            canvas.drawText((entry.spec.textOverrides["confirm"]
                ?: defaults.getString(me.weishu.kernelsu.R.string.confirm)).take(16), 64f, 330f, paint)
            return java.io.ByteArrayOutputStream().use { output ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    fun backgroundDark(context: Context, id: String): File? =
        find(context, id)?.let { entry -> entry.spec.backgroundDark?.let { File(entry.dir, it) } }

    fun backgroundLight(context: Context, id: String): File? =
        find(context, id)?.let { entry -> entry.spec.backgroundLight?.let { File(entry.dir, it) } }

    fun previewFile(context: Context, id: String): File? =
        find(context, id)?.let { File(it.dir, "preview.jpg").takeIf { f -> f.isFile } }

    // ------------------------------------------------------------ 背景图接力

    /** Switching themes reads the original wallpaper without consuming it. */
    fun rememberedUserWallpaper(context: Context): Pair<String, String>? {
        val p = prefs(context)
        if (!p.getBoolean(KEY_PREV_WALLPAPER_SAVED, false)) return null
        val light = p.getString(KEY_PREV_WALLPAPER_LIGHT, "").orEmpty()
        val dark = p.getString(KEY_PREV_WALLPAPER_DARK, "").orEmpty()
        return light to dark
    }
}
