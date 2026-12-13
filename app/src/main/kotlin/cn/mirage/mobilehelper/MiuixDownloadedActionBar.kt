package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

/**
 * Centered dialog content for a downloaded wallpaper:
 * 1) Rounded Hero preview card hosting WallpaperPreview with frosted status/preview pills
 * 2) Compact title + single-line author & metadata row directly below the Hero card
 * 3) Primary "Set as Wallpaper" button
 * 4) Fixed quick action row (Preview/Play, Playlist, Send, Export)
 * 5) Grouped management card (Bake to Video, Wallpaper Details & Comments, Delete Local Files)
 */
@SuppressLint("ViewConstructor")
internal class MiuixDownloadedActionBar private constructor(
    activity: ComponentActivity,
    private val config: Config,
) : MiuixView(activity) {
    internal class Builder(
        private val activity: ComponentActivity,
        private val previewView: View,
        private val onDelete: Runnable,
    ) {
        private var title: String? = null
        private var wallpaperId: String? = null
        private var onCopyWallpaperId: Runnable? = null
        private var authorView: View? = null
        private var localDescription: String? = null
        private var activeDesktop: Boolean = false
        private var originBadge: String? = null
        private var typeLabel: String = ""
        private var ratingAndSize: String = ""
        private var previewLabel: String? = null
        private var heroPreviewLabel: String? = null
        private var onApply: Runnable? = null
        private var onPreview: Runnable? = null
        private var onHeroClick: Runnable? = null
        private var onTogglePlaylist: Runnable? = null
        private var onSend: Runnable? = null
        private var onExport: Runnable? = null
        private var onBakeToVideo: Runnable? = null
        private var bakeVideoSource: Boolean = false
        private var onDetails: Runnable? = null

        fun title(value: String?) = apply { title = value }
        fun wallpaperId(value: String?) = apply { wallpaperId = value }
        fun onCopyWallpaperId(value: Runnable?) = apply { onCopyWallpaperId = value }
        fun authorView(value: View?) = apply { authorView = value }
        fun localDescription(value: String?) = apply { localDescription = value }
        fun activeDesktop(value: Boolean) = apply { activeDesktop = value }
        fun originBadge(value: String?) = apply { originBadge = value }
        fun typeLabel(value: String?) = apply { typeLabel = value.orEmpty() }
        fun ratingAndSize(value: String?) = apply { ratingAndSize = value.orEmpty() }
        fun previewLabel(value: String?) = apply { previewLabel = value }
        fun heroPreviewLabel(value: String?) = apply { heroPreviewLabel = value }
        fun onApply(value: Runnable?) = apply { onApply = value }
        fun onPreview(value: Runnable?) = apply { onPreview = value }
        fun onHeroClick(value: Runnable?) = apply { onHeroClick = value }
        fun onTogglePlaylist(value: Runnable?) = apply { onTogglePlaylist = value }
        fun onSend(value: Runnable?) = apply { onSend = value }
        fun onExport(value: Runnable?) = apply { onExport = value }
        fun onBakeToVideo(value: Runnable?) = apply { onBakeToVideo = value }
        fun bakeVideoSource(value: Boolean) = apply { bakeVideoSource = value }
        fun onDetails(value: Runnable?) = apply { onDetails = value }

        fun build(): MiuixDownloadedActionBar = MiuixDownloadedActionBar(
            activity = activity,
            config = Config(
                title = title,
                wallpaperId = wallpaperId,
                onCopyWallpaperId = onCopyWallpaperId,
                previewView = previewView,
                authorView = authorView,
                localDescription = localDescription,
                activeDesktop = activeDesktop,
                originBadge = originBadge,
                typeLabel = typeLabel,
                ratingAndSize = ratingAndSize,
                previewLabel = previewLabel,
                heroPreviewLabel = heroPreviewLabel,
                onApply = onApply,
                onPreview = onPreview,
                onHeroClick = onHeroClick,
                onTogglePlaylist = onTogglePlaylist,
                onSend = onSend,
                onExport = onExport,
                onBakeToVideo = onBakeToVideo,
                bakeVideoSource = bakeVideoSource,
                onDetails = onDetails,
                onDelete = onDelete,
            ),
        )
    }

    private data class Config(
        val title: String?,
        val wallpaperId: String?,
        val onCopyWallpaperId: Runnable?,
        val previewView: View,
        val authorView: View?,
        val localDescription: String?,
        val activeDesktop: Boolean,
        val originBadge: String?,
        val typeLabel: String,
        val ratingAndSize: String,
        val previewLabel: String?,
        val heroPreviewLabel: String?,
        val onApply: Runnable?,
        val onPreview: Runnable?,
        val onHeroClick: Runnable?,
        val onTogglePlaylist: Runnable?,
        val onSend: Runnable?,
        val onExport: Runnable?,
        val onBakeToVideo: Runnable?,
        val bakeVideoSource: Boolean,
        val onDetails: Runnable?,
        val onDelete: Runnable,
    )

    private var inPlaylist by mutableStateOf(false)
    private var playlistReady by mutableStateOf(false)

    @MainThread
    fun setPlaylistState(active: Boolean, ready: Boolean) {
        inPlaylist = active
        playlistReady = ready
    }

    @MainThread
    fun setPlaylistBusy() {
        playlistReady = false
    }

    private enum class TileIcon { PREVIEW, PLAYLIST, SEND, EXPORT }

    private data class QuickTile(
        val icon: TileIcon,
        val label: String,
        val highlighted: Boolean,
        val enabled: Boolean,
        val action: Runnable,
    )

    companion object {
        private val TWO_COLUMN_MIN_WIDTH = 560.dp
    }

    @Composable
    override fun MiuixContent() {
        val dark = LocalMirageDarkTheme.current
        val semantic = LocalMirageColors.current
        val groupSurface = semantic.sheetGroupSurface
        val heroMatte = semantic.heroMatte

        val tiles = buildQuickTiles()

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wideTwoColumn = maxWidth >= TWO_COLUMN_MIN_WIDTH
            if (wideTwoColumn) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(0.46f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HeroPreviewCard(dark = dark, heroMatte = heroMatte)
                        TitleMetadataSection()
                    }
                    Column(
                        modifier = Modifier.weight(0.54f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ActionControlsColumn(tiles = tiles, groupSurface = groupSurface)
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HeroPreviewCard(dark = dark, heroMatte = heroMatte)
                    TitleMetadataSection()
                    ActionControlsColumn(tiles = tiles, groupSurface = groupSurface)
                }
            }
        }
    }

    @Composable
    private fun ActionControlsColumn(
        tiles: List<QuickTile>,
        groupSurface: Color,
    ) {
        val colors = MiuixTheme.colorScheme
        config.onApply?.let { onApply ->
            Button(
                onClick = onApply::run,
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = MirageSpace.RADIUS_TILE.dp,
                minHeight = 46.dp,
                insideMargin = PaddingValues(horizontal = MirageSpace.L.dp, vertical = 9.dp),
                colors = ButtonDefaults.buttonColors(color = colors.primary),
            ) {
                Text(
                    text = AppLocale.tr("设为桌面壁纸", "Set as Wallpaper"),
                    color = colors.onPrimary,
                    style = MiuixTheme.textStyles.button,
                    fontSize = MirageType.BODY.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (tiles.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
            ) {
                for (tile in tiles) {
                    QuickActionTile(tile = tile, modifier = Modifier.weight(1f))
                }
            }
        }

        ManagementCard(groupSurface = groupSurface)
    }

    private fun buildQuickTiles(): List<QuickTile> = buildList {
        if (config.onPreview != null && config.previewLabel != null) {
            add(QuickTile(TileIcon.PREVIEW, config.previewLabel, false, true, config.onPreview))
        }
        if (config.onTogglePlaylist != null) {
            val label = if (inPlaylist) {
                AppLocale.tr("已在轮换", "In Playlist")
            } else {
                AppLocale.tr("轮换", "Playlist")
            }
            add(QuickTile(TileIcon.PLAYLIST, label, inPlaylist, playlistReady, config.onTogglePlaylist))
        }
        if (config.onSend != null) {
            add(QuickTile(TileIcon.SEND, AppLocale.tr("发送", "Send"), false, true, config.onSend))
        }
        if (config.onExport != null) {
            add(QuickTile(TileIcon.EXPORT, AppLocale.tr("导出", "Export"), false, true, config.onExport))
        }
    }

    @Composable
    private fun HeroPreviewCard(
        dark: Boolean,
        heroMatte: Color,
        modifier: Modifier = Modifier,
    ) {
        val colors = MiuixTheme.colorScheme
        val heroShape = SmoothRoundedCornerShape(16.dp)
        val playPath = remember { Path() }
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .clip(heroShape)
                .then(
                    if (config.onHeroClick != null) {
                        Modifier.clickable(role = Role.Button, onClick = config.onHeroClick::run)
                    } else {
                        Modifier
                    },
                ),
            shape = heroShape,
            color = heroMatte,
            border = BorderStroke(0.8.dp, colors.dividerLine.copy(alpha = if (dark) 0.45f else 0.35f)),
        ) {
            Box(Modifier.fillMaxWidth()) {
                AndroidView(
                    factory = {
                        config.previewView.apply {
                            (parent as? ViewGroup)?.removeView(this)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                val semantic = LocalMirageColors.current
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, semantic.heroScrimBottom),
                            ),
                        ),
                )
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 10.dp, bottom = 9.dp, end = 88.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (config.activeDesktop) {
                        HeroPill(
                            label = AppLocale.tr("当前壁纸", "Active"),
                            background = semantic.badgeSuccess,
                            foreground = Color.White,
                        )
                    }
                    if (!config.originBadge.isNullOrEmpty()) {
                        HeroPill(
                            label = config.originBadge,
                            background = semantic.badgeInfo,
                            foreground = Color.White,
                        )
                    }
                    if (config.typeLabel.isNotEmpty()) {
                        HeroPill(
                            label = config.typeLabel,
                            background = semantic.badgeNeutral,
                            foreground = Color.White,
                        )
                    }
                }
                if (config.onHeroClick != null && config.heroPreviewLabel != null) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 10.dp, bottom = 9.dp)
                            .clip(CircleShape)
                            .background(semantic.badgeDark)
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Canvas(Modifier.size(8.dp)) {
                            playPath.reset()
                            playPath.moveTo(size.width * 0.20f, size.height * 0.12f)
                            playPath.lineTo(size.width * 0.90f, size.height * 0.50f)
                            playPath.lineTo(size.width * 0.20f, size.height * 0.88f)
                            playPath.close()
                            drawPath(playPath, Color.White)
                        }
                        Text(
                            text = config.heroPreviewLabel,
                            color = Color.White,
                            fontSize = MirageType.CAPTION.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun TitleMetadataSection(modifier: Modifier = Modifier) {
        val colors = MiuixTheme.colorScheme
        val displayTitle = config.title.orEmpty().ifEmpty {
            AppLocale.tr("未命名壁纸", "Untitled Wallpaper")
        }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = displayTitle,
                color = colors.onSurface,
                fontSize = MirageType.HEADLINE.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 22.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val displayWallpaperId = config.wallpaperId?.trim().orEmpty()
            if (displayWallpaperId.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .clip(SmoothRoundedCornerShape(6.dp))
                        .then(
                            if (config.onCopyWallpaperId != null) {
                                Modifier.clickable(
                                    role = Role.Button,
                                    onClick = config.onCopyWallpaperId::run,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .padding(vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = AppLocale.trf("壁纸 ID：%s", "Wallpaper ID: %s", displayWallpaperId),
                        color = colors.onSurfaceSecondary,
                        fontSize = MirageType.CAPTION.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (config.onCopyWallpaperId != null) {
                        Text(
                            text = AppLocale.tr("复制", "Copy"),
                            color = colors.primary,
                            fontSize = MirageType.CAPTION.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
            ) {
                if (config.authorView != null) {
                    Box(Modifier.weight(1f, fill = false)) {
                        AndroidView(
                            factory = {
                                config.authorView.apply {
                                    (parent as? ViewGroup)?.removeView(this)
                                }
                            },
                        )
                    }
                    Text(
                        text = "·",
                        color = colors.onSurfaceSecondary.copy(alpha = 0.6f),
                        fontSize = MirageType.CAPTION.sp,
                    )
                } else if (!config.localDescription.isNullOrBlank()) {
                    Text(
                        text = config.localDescription,
                        modifier = Modifier.weight(1f, fill = false),
                        color = colors.onSurfaceSecondary,
                        fontSize = MirageType.CAPTION.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "·",
                        color = colors.onSurfaceSecondary.copy(alpha = 0.6f),
                        fontSize = MirageType.CAPTION.sp,
                    )
                }
                Text(
                    text = config.ratingAndSize,
                    color = colors.onSurfaceSecondary,
                    fontSize = MirageType.CAPTION.sp,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }

    @Composable
    private fun ManagementCard(
        groupSurface: Color,
        modifier: Modifier = Modifier,
    ) {
        val errorColor = colorResource(R.color.mirage_error)
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = SmoothRoundedCornerShape(16.dp),
            color = groupSurface,
        ) {
            Column(Modifier.fillMaxWidth()) {
                var needsDivider = false
                if (config.onBakeToVideo != null) {
                    SheetListRow(
                        title = if (config.bakeVideoSource) {
                            AppLocale.tr("视频裁切与烘焙", "Bake & Optimize Video")
                        } else {
                            AppLocale.tr("烘焙为视频", "Bake to Video")
                        },
                        trailing = if (config.bakeVideoSource) {
                            AppLocale.tr("裁切 / 压缩 / 转 SDR", "Crop · SDR MP4")
                        } else {
                            AppLocale.tr("离线生成 MP4", "Render MP4")
                        },
                        showChevron = true,
                        danger = false,
                        onClick = config.onBakeToVideo::run,
                    )
                    needsDivider = true
                }
                if (config.onDetails != null) {
                    if (needsDivider) {
                        HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                    }
                    SheetListRow(
                        title = AppLocale.tr("壁纸详情与评论", "Details & Comments"),
                        trailing = null,
                        showChevron = true,
                        danger = false,
                        onClick = config.onDetails::run,
                    )
                    needsDivider = true
                }
                if (needsDivider) {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                }
                SheetListRow(
                    title = AppLocale.tr("删除本机文件", "Delete Local Files"),
                    trailing = null,
                    showChevron = false,
                    danger = true,
                    dangerColor = errorColor,
                    onClick = config.onDelete::run,
                )
            }
        }
    }

    @Composable
    private fun HeroPill(
        label: String,
        background: Color,
        foreground: Color,
        modifier: Modifier = Modifier,
    ) {
        Box(
            modifier = modifier
                .clip(SmoothRoundedCornerShape(7.dp))
                .background(background)
                .padding(horizontal = 7.dp, vertical = 3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = foreground,
                fontSize = MirageType.CAPTION.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }

    @Composable
    private fun SheetListRow(
        title: String,
        trailing: String?,
        showChevron: Boolean,
        danger: Boolean,
        modifier: Modifier = Modifier,
        dangerColor: Color = colorResource(R.color.mirage_error),
        onClick: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val chevronPath = remember { Path() }
        Row(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = MirageSpace.L.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
        ) {
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                color = if (danger) dangerColor else colors.onSurface,
                fontSize = MirageType.SUBHEAD.sp,
                fontWeight = if (danger) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!trailing.isNullOrEmpty()) {
                Text(
                    text = trailing,
                    color = colors.onSurfaceSecondary,
                    fontSize = MirageType.CAPTION.sp,
                    maxLines = 1,
                )
            }
            if (showChevron) {
                Canvas(Modifier.size(14.dp)) {
                    val stroke = 1.7.dp.toPx()
                    chevronPath.reset()
                    chevronPath.moveTo(size.width * 0.34f, size.height * 0.20f)
                    chevronPath.lineTo(size.width * 0.68f, size.height * 0.50f)
                    chevronPath.lineTo(size.width * 0.34f, size.height * 0.80f)
                    drawPath(
                        path = chevronPath,
                        color = colors.onSurfaceSecondary.copy(alpha = 0.72f),
                        style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
            }
        }
    }

    @Composable
    private fun QuickActionTile(tile: QuickTile, modifier: Modifier = Modifier) {
        val colors = MiuixTheme.colorScheme
        val bg = if (tile.highlighted) colors.primaryContainer else colors.secondaryVariant
        val fg = if (tile.highlighted) colors.onPrimaryContainer else colors.onSecondaryVariant
        val shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_TILE.dp)

        Column(
            modifier = modifier
                .heightIn(min = 58.dp)
                .clip(shape)
                .background(bg)
                .alpha(if (tile.enabled) 1f else 0.45f)
                .clickable(enabled = tile.enabled, role = Role.Button, onClick = tile.action::run)
                .semantics {
                    if (tile.icon == TileIcon.PLAYLIST) {
                        selected = tile.highlighted
                    }
                }
                .padding(horizontal = MirageSpace.XS.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            ActionIcon(tile.icon, fg)
            Spacer(Modifier.height(MirageSpace.XS.dp))
            AutoFitButtonText(
                text = tile.label,
                color = fg,
                maxFontSize = MirageType.CAPTION.sp,
                minFontSize = 10.sp,
                fontWeight = if (tile.highlighted) FontWeight.SemiBold else FontWeight.Medium,
                textAlign = TextAlign.Center,
                fallbackMaxLines = 1,
            )
        }
    }

    @Composable
    private fun ActionIcon(kind: TileIcon, color: Color, modifier: Modifier = Modifier) {
        val path = remember { Path() }
        Canvas(modifier.size(19.dp)) {
            val w = size.width
            val h = size.height
            val stroke = 1.8.dp.toPx()
            val strokeStyle = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (kind) {
                TileIcon.PREVIEW -> {
                    path.reset()
                    path.moveTo(w * 0.30f, h * 0.20f)
                    path.lineTo(w * 0.80f, h * 0.50f)
                    path.lineTo(w * 0.30f, h * 0.80f)
                    path.close()
                    drawPath(path = path, color = color)
                }
                TileIcon.PLAYLIST -> {
                    path.reset()
                    path.moveTo(w * 0.18f, h * 0.46f)
                    path.lineTo(w * 0.18f, h * 0.36f)
                    path.quadraticTo(w * 0.18f, h * 0.28f, w * 0.28f, h * 0.28f)
                    path.lineTo(w * 0.78f, h * 0.28f)
                    drawPath(path = path, color = color, style = strokeStyle)

                    path.reset()
                    path.moveTo(w * 0.65f, h * 0.15f)
                    path.lineTo(w * 0.80f, h * 0.28f)
                    path.lineTo(w * 0.65f, h * 0.41f)
                    drawPath(path = path, color = color, style = strokeStyle)

                    path.reset()
                    path.moveTo(w * 0.82f, h * 0.54f)
                    path.lineTo(w * 0.82f, h * 0.64f)
                    path.quadraticTo(w * 0.82f, h * 0.72f, w * 0.72f, h * 0.72f)
                    path.lineTo(w * 0.22f, h * 0.72f)
                    drawPath(path = path, color = color, style = strokeStyle)

                    path.reset()
                    path.moveTo(w * 0.35f, h * 0.59f)
                    path.lineTo(w * 0.20f, h * 0.72f)
                    path.lineTo(w * 0.35f, h * 0.85f)
                    drawPath(path = path, color = color, style = strokeStyle)
                }
                TileIcon.SEND -> {
                    drawLine(
                        color = color,
                        start = Offset(w * 0.24f, h * 0.76f),
                        end = Offset(w * 0.76f, h * 0.24f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    path.reset()
                    path.moveTo(w * 0.38f, h * 0.24f)
                    path.lineTo(w * 0.76f, h * 0.24f)
                    path.lineTo(w * 0.76f, h * 0.62f)
                    drawPath(path = path, color = color, style = strokeStyle)
                }
                TileIcon.EXPORT -> {
                    drawLine(
                        color = color,
                        start = Offset(w * 0.50f, h * 0.16f),
                        end = Offset(w * 0.50f, h * 0.64f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    path.reset()
                    path.moveTo(w * 0.30f, h * 0.46f)
                    path.lineTo(w * 0.50f, h * 0.66f)
                    path.lineTo(w * 0.70f, h * 0.46f)
                    drawPath(path = path, color = color, style = strokeStyle)

                    path.reset()
                    path.moveTo(w * 0.18f, h * 0.64f)
                    path.lineTo(w * 0.18f, h * 0.82f)
                    path.lineTo(w * 0.82f, h * 0.82f)
                    path.lineTo(w * 0.82f, h * 0.64f)
                    drawPath(path = path, color = color, style = strokeStyle)
                }
            }
        }
    }
}
