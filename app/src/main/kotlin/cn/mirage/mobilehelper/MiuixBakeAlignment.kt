package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import cn.mirage.scene.WallpaperBakeConfig
import cn.mirage.scene.WallpaperBakePreviewView
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

@SuppressLint("ViewConstructor")
internal class MiuixBakeAlignment(
    private val activity: ComponentActivity,
) : MiuixView(activity) {
    private data class LiveSourceKey(
        val type: String,
        val path: String,
        val offset: Long,
        val length: Long,
        val id: String,
    )

    private var sourceAspect by mutableFloatStateOf(0f)
    private var outputWidth by mutableIntStateOf(1080)
    private var outputHeight by mutableIntStateOf(1920)
    private var previewBmp by mutableStateOf<Bitmap?>(null)
    private var liveType by mutableStateOf("")
    private var liveSourcePath by mutableStateOf("")
    private var liveSourceOffset by mutableLongStateOf(0L)
    private var liveSourceLength by mutableLongStateOf(0L)
    private var liveSourceId by mutableStateOf("")
    private var previewActiveState by mutableStateOf(true)
    private var liveFirstFrame by mutableStateOf(false)
    private var liveFailed by mutableStateOf(false)
    private var liveErrorReason by mutableStateOf<String?>(null)
    private var activePreviewView: WallpaperBakePreviewView? = null
    private var loadedPreviewKey: LiveSourceKey? = null
    private var alignState by mutableFloatStateOf(WallpaperBakeConfig.DEFAULT_POSITION)
    private var cropAlignState by mutableStateOf(false)
    private var cropAlignLockedState by mutableStateOf(false)
    private var previewMaxHeightDpState by mutableIntStateOf(148)

    var onCropAlignChanged: Consumer<Boolean>? = null
    var onContentAspectChanged: Consumer<Float>? = null

    @MainThread
    fun setPreviewMaxHeightDp(maxHeightDp: Int) {
        previewMaxHeightDpState = maxHeightDp.coerceIn(120, 320)
    }

    var align: Float
        get() = alignState
        set(value) {
            alignState = WallpaperBakeConfig.clampPosition(value)
        }

    var cropAlignEnabled: Boolean
        get() = cropAlignState
        set(value) {
            val effective = if (cropAlignLockedState) true else value
            if (cropAlignState == effective) return
            cropAlignState = effective
            onCropAlignChanged?.accept(effective)
        }

    var cropAlignLocked: Boolean
        get() = cropAlignLockedState
        set(value) {
            if (cropAlignLockedState == value) return
            cropAlignLockedState = value
            if (value && !cropAlignState) {
                cropAlignState = true
                onCropAlignChanged?.accept(true)
            }
        }

    fun configure(
        sourceAspect: Float,
        outputWidth: Int,
        outputHeight: Int,
        initialAlign: Float,
        initialCropAlign: Boolean,
    ) {
        this.sourceAspect = if (sourceAspect.isFinite() && sourceAspect > 0f) sourceAspect else 0f
        this.outputWidth = outputWidth
        this.outputHeight = outputHeight
        this.align = initialAlign
        this.cropAlignState = cropAlignLockedState || initialCropAlign
    }

    fun configureLiveSource(type: String?, sourcePath: String?, sourceId: String?) {
        configureLiveSource(type, sourcePath, 0L, 0L, sourceId)
    }

    fun configureLiveSource(
        type: String?,
        sourcePath: String?,
        sourceOffset: Long,
        sourceLength: Long,
        sourceId: String?,
    ) {
        val nextType = type?.trim().orEmpty()
        val nextPath = sourcePath?.trim().orEmpty()
        val nextOffset = sourceOffset.coerceAtLeast(0L)
        val nextLength = sourceLength.coerceAtLeast(0L)
        val nextId = sourceId?.trim().orEmpty()
        if (liveType == nextType
            && liveSourcePath == nextPath
            && liveSourceOffset == nextOffset
            && liveSourceLength == nextLength
            && liveSourceId == nextId
        ) {
            return
        }
        liveType = nextType
        liveSourcePath = nextPath
        liveSourceOffset = nextOffset
        liveSourceLength = nextLength
        liveSourceId = nextId
        liveFirstFrame = false
        liveFailed = false
        liveErrorReason = null
    }

    fun setPreviewActive(active: Boolean) {
        if (previewActiveState == active) return
        previewActiveState = active
        if (!active) {
            liveFirstFrame = false
            activePreviewView?.release()
            activePreviewView = null
            loadedPreviewKey = null
        } else {
            liveFailed = false
            liveErrorReason = null
        }
    }

    fun releasePreview() {
        previewActiveState = false
        liveFirstFrame = false
        activePreviewView?.release()
        activePreviewView = null
        loadedPreviewKey = null
    }

    fun setOutputSize(width: Int, height: Int) {
        this.outputWidth = width
        this.outputHeight = height
    }

    fun setPreviewBitmap(bitmap: Bitmap?) {
        this.previewBmp = bitmap
        val bmp = bitmap?.takeUnless { it.isRecycled || it.width <= 0 || it.height <= 0 }
        if (bmp != null && (!sourceAspect.isFinite() || sourceAspect <= 0.05f)) {
            onContentAspectChanged?.accept(bmp.width.toFloat() / bmp.height.toFloat())
        }
    }

    fun effectiveContentAspect(): Float {
        if (sourceAspect.isFinite() && sourceAspect in 0.05f..20f) {
            return sourceAspect
        }
        val hasLiveSource = liveType.isNotEmpty() && liveSourcePath.isNotEmpty()
        if (!hasLiveSource) {
            val bmp = previewBmp?.takeUnless { it.isRecycled || it.width <= 0 || it.height <= 0 }
            if (bmp != null) {
                return bmp.width.toFloat() / bmp.height.toFloat()
            }
        }
        return BakeAlignmentMath.DEFAULT_SOURCE_ASPECT
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        activePreviewView?.release()
        activePreviewView = null
        loadedPreviewKey = null
        liveFirstFrame = false
    }

    private fun currentGeometry(): BakeAlignmentMath.Geometry {
        val hasLiveSource = liveType.isNotEmpty() && liveSourcePath.isNotEmpty()
        val bmp = if (hasLiveSource) {
            null
        } else {
            previewBmp?.takeUnless { it.isRecycled || it.width <= 0 || it.height <= 0 }
        }
        val bmpAspect = bmp?.let { it.width.toFloat() / it.height.toFloat() } ?: 0f
        return BakeAlignmentMath.compute(sourceAspect, bmpAspect, outputWidth, outputHeight, alignState)
    }

    fun currentPositionX(): Float =
        if (cropAlignState) currentGeometry().positionX() else WallpaperBakeConfig.DEFAULT_POSITION

    fun currentPositionY(): Float =
        if (cropAlignState) currentGeometry().positionY() else WallpaperBakeConfig.DEFAULT_POSITION

    @Composable
    override fun MiuixContent() {
        DisposableEffect(activity) {
            val observer = object : DefaultLifecycleObserver {
                override fun onPause(owner: LifecycleOwner) {
                    activePreviewView?.setPaused(true)
                }

                override fun onResume(owner: LifecycleOwner) {
                    if (previewActiveState) {
                        activePreviewView?.setPaused(false)
                    }
                }

                override fun onDestroy(owner: LifecycleOwner) {
                    releasePreview()
                }
            }
            activity.lifecycle.addObserver(observer)
            onDispose {
                activity.lifecycle.removeObserver(observer)
                activePreviewView?.release()
                activePreviewView = null
                loadedPreviewKey = null
            }
        }

        val hasLiveSource = liveType.isNotEmpty() && liveSourcePath.isNotEmpty()
        val bmp = if (hasLiveSource) {
            null
        } else {
            previewBmp?.takeUnless { it.isRecycled || it.width <= 0 || it.height <= 0 }
        }
        val imageBitmap = remember(bmp) { bmp?.asImageBitmap() }
        val bmpAspect = bmp?.let { it.width.toFloat() / it.height.toFloat() } ?: 0f
        val geometry = BakeAlignmentMath.compute(
            sourceAspect,
            bmpAspect,
            outputWidth,
            outputHeight,
            alignState,
        )
        val axis = geometry.axis()
        val cropActive = cropAlignState && axis != BakeAlignmentMath.Axis.NONE
        val interactive = composeEnabled && cropActive
        val statusText = formatAlignmentStatus(cropAlignState, axis, alignState)
        val showReset = interactive && abs(alignState - 0.5f) >= 0.005f

        Column(
            Modifier.fillMaxWidth().padding(horizontal = MirageSpace.M.dp, vertical = MirageSpace.S.dp),
        ) {
            BakePreviewFrame(
                geometry = geometry,
                hasLiveSource = hasLiveSource,
                imageBitmap = imageBitmap,
                cropActive = cropActive,
                interactive = interactive,
                statusText = statusText,
            )
            BakeAlignmentControls(
                statusText = statusText,
                showReset = showReset,
                interactive = interactive,
            )
        }
    }

    @Composable
    private fun BakePreviewFrame(
        geometry: BakeAlignmentMath.Geometry,
        hasLiveSource: Boolean,
        imageBitmap: ImageBitmap?,
        cropActive: Boolean,
        interactive: Boolean,
        statusText: String,
    ) {
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current
        val axis = geometry.axis()
        val previewShape = SmoothRoundedCornerShape(MirageSpace.S.dp)

        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            val maxPreviewHeight = previewMaxHeightDpState.dp
            val previewWidth = (maxPreviewHeight * geometry.previewAspect()).coerceAtMost(maxWidth)
            val previewHeight = (previewWidth / geometry.previewAspect()).coerceIn(72.dp, maxPreviewHeight)
            val cropFrac = if (axis == BakeAlignmentMath.Axis.VERTICAL) {
                geometry.cropHeightFrac()
            } else {
                geometry.cropWidthFrac()
            }
            Box(
                modifier = Modifier
                    .width(previewWidth)
                    .height(previewHeight)
                    .clip(previewShape)
                    .background(semantic.previewMatte)
                    .border(1.5.dp, colors.primary, previewShape)
                    .semantics {
                        contentDescription = if (cropAlignState) {
                            AppLocale.trf("裁切对齐预览 · %s", "Crop alignment preview · %s", statusText)
                        } else {
                            AppLocale.tr("完整画面预览 · 不裁切", "Full frame preview · Uncropped")
                        }
                    }
                    .pointerInput(interactive) {
                        if (!interactive) return@pointerInput
                        detectTapGestures(onDoubleTap = { align = WallpaperBakeConfig.DEFAULT_POSITION })
                    }
                    .pointerInput(interactive, axis, cropFrac) {
                        if (!interactive) return@pointerInput
                        val movableFrac = (1f - cropFrac).coerceAtLeast(0.01f)
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val spanPx = if (axis == BakeAlignmentMath.Axis.VERTICAL) {
                                (size.height * movableFrac).coerceAtLeast(1f)
                            } else {
                                (size.width * movableFrac).coerceAtLeast(1f)
                            }
                            this@MiuixBakeAlignment.parent?.requestDisallowInterceptTouchEvent(true)
                            try {
                                while (true) {
                                    val change = awaitPointerEvent().changes
                                        .firstOrNull { it.id == down.id }
                                    if (change == null || !change.pressed) break
                                    val d = change.positionChange()
                                    val delta = if (axis == BakeAlignmentMath.Axis.VERTICAL) d.y else d.x
                                    if (delta != 0f) {
                                        align += delta / spanPx
                                        change.consume()
                                    }
                                }
                            } finally {
                                this@MiuixBakeAlignment.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                BakePreviewContent(
                    hasLiveSource = hasLiveSource,
                    imageBitmap = imageBitmap,
                    cropActive = cropActive,
                )
                if (cropActive) {
                    BakeCropOverlay(geometry = geometry, maskColor = semantic.previewCropMask)
                }
            }
        }
    }

    @Composable
    private fun BakePreviewContent(
        hasLiveSource: Boolean,
        imageBitmap: ImageBitmap?,
        cropActive: Boolean,
    ) {
        when {
            hasLiveSource && previewActiveState && !liveFailed -> {
                val sourceKey = LiveSourceKey(
                    liveType, liveSourcePath, liveSourceOffset, liveSourceLength, liveSourceId,
                )
                AndroidView(
                    factory = { ctx ->
                        WallpaperBakePreviewView(ctx).apply {
                            outlineProvider = object : ViewOutlineProvider() {
                                override fun getOutline(view: View, outline: Outline) {
                                    val radiusPx = MirageSpace.S * view.resources.displayMetrics.density
                                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                                }
                            }
                            clipToOutline = true
                            setPreviewListener(object : WallpaperBakePreviewView.PreviewListener {
                                override fun onFirstFrame() {
                                    liveFirstFrame = true
                                }

                                override fun onContentAspect(aspect: Float) {
                                    if (aspect.isFinite()
                                        && aspect in 0.05f..20f
                                        && abs(aspect - sourceAspect) > 0.03f
                                    ) {
                                        sourceAspect = aspect
                                        onContentAspectChanged?.accept(aspect)
                                    }
                                }

                                override fun onPreviewError(reason: String?) {
                                    liveErrorReason = reason?.takeIf { it.isNotBlank() }
                                    liveFailed = true
                                }
                            })
                            activePreviewView = this
                            loadedPreviewKey = sourceKey
                            load(sourceKey.type, sourceKey.path, sourceKey.offset, sourceKey.length, sourceKey.id)
                        }
                    },
                    update = { view ->
                        activePreviewView = view
                        if (loadedPreviewKey != sourceKey) {
                            loadedPreviewKey = sourceKey
                            view.load(sourceKey.type, sourceKey.path, sourceKey.offset, sourceKey.length, sourceKey.id)
                        }
                    },
                    onRelease = { view ->
                        if (activePreviewView === view) {
                            activePreviewView = null
                            loadedPreviewKey = null
                        }
                        view.release()
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                if (!liveFirstFrame) {
                    Text(
                        text = AppLocale.tr("正在渲染实时预览…", "Rendering live preview…"),
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = MirageType.CAPTION.sp,
                    )
                }
            }
            hasLiveSource && liveFailed -> {
                Text(
                    text = liveErrorReason ?: AppLocale.tr("实时预览不可用", "Live preview unavailable"),
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = MirageType.CAPTION.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = MirageSpace.M.dp),
                )
            }
            !hasLiveSource && imageBitmap != null -> {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            else -> {
                Text(
                    text = if (!cropActive) {
                        AppLocale.tr("完整画面", "Full frame")
                    } else {
                        AppLocale.tr("拖动调整裁切范围", "Drag to adjust crop area")
                    },
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = MirageType.CAPTION.sp,
                )
            }
        }
    }

    @Composable
    private fun BakeAlignmentControls(
        statusText: String,
        showReset: Boolean,
        interactive: Boolean,
    ) {
        val colors = MiuixTheme.colorScheme
        val toggleEnabled = composeEnabled && !cropAlignLockedState
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .toggleable(
                        value = cropAlignState,
                        enabled = toggleEnabled,
                        role = Role.Checkbox,
                        onValueChange = { cropAlignEnabled = it },
                    )
                    .padding(vertical = MirageSpace.XS.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Checkbox(checked = cropAlignState, onCheckedChange = null, enabled = toggleEnabled)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = AppLocale.tr("裁切对齐", "Crop alignment"),
                        color = colors.onSurface,
                        fontSize = MirageType.BODY.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = when {
                            cropAlignLockedState -> AppLocale.tr(
                                "本机分辨率自动点对点裁切，可拖动滑块或画面调整",
                                "Native resolution auto-crops to screen; drag slider or frame",
                            )
                            cropAlignState -> AppLocale.tr(
                                "按目标比例裁切，可拖动滑块或画面调整",
                                "Crop to target aspect; drag slider or frame",
                            )
                            else -> AppLocale.tr(
                                "不勾选则完整烘焙原画面，不裁切",
                                "Unchecked to bake full frame without cropping",
                            )
                        },
                        color = colors.onSurfaceSecondary,
                        fontSize = MirageType.CAPTION.sp,
                    )
                }
            }
            if (cropAlignState) {
                Text(
                    text = statusText,
                    color = colors.onSurfaceSecondary,
                    fontSize = MirageType.FOOTNOTE.sp,
                )
                if (showReset) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) {
                                align = WallpaperBakeConfig.DEFAULT_POSITION
                            }
                            .padding(horizontal = MirageSpace.S.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = AppLocale.tr("重置", "Reset"),
                            color = colors.primary,
                            fontSize = MirageType.FOOTNOTE.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        if (cropAlignState) {
            MiuixScrubSlider(
                progress = alignState,
                enabled = interactive,
                label = AppLocale.tr("对齐", "Alignment"),
                keyStep = 0.05f,
                touchHeight = 40.dp,
                trackHeight = 10.dp,
                requireUnconsumedDown = false,
                onScrubStart = { this@MiuixBakeAlignment.parent?.requestDisallowInterceptTouchEvent(true) },
                onProgressPreview = { align = it },
                onProgressCommit = {
                    align = it
                    this@MiuixBakeAlignment.parent?.requestDisallowInterceptTouchEvent(false)
                },
                onScrubCancel = { this@MiuixBakeAlignment.parent?.requestDisallowInterceptTouchEvent(false) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun BakeCropOverlay(
    geometry: BakeAlignmentMath.Geometry,
    maskColor: Color,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tintColor = colors.primary.copy(alpha = 0.34f)
    val guideColor = colors.primary
    val axis = geometry.axis()
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val strokePx = 1.5.dp.toPx()
        when (axis) {
            BakeAlignmentMath.Axis.HORIZONTAL -> {
                val leftPx = (geometry.cropLeftFrac() * w).coerceIn(0f, w)
                val rightPx = ((geometry.cropLeftFrac() + geometry.cropWidthFrac()) * w).coerceIn(leftPx, w)
                if (leftPx > 0.5f) {
                    drawRect(maskColor, Offset.Zero, Size(leftPx, h))
                    drawRect(tintColor, Offset.Zero, Size(leftPx, h))
                    drawLine(guideColor, Offset(leftPx, 0f), Offset(leftPx, h), strokeWidth = strokePx)
                }
                if (w - rightPx > 0.5f) {
                    drawRect(maskColor, Offset(rightPx, 0f), Size(w - rightPx, h))
                    drawRect(tintColor, Offset(rightPx, 0f), Size(w - rightPx, h))
                    drawLine(guideColor, Offset(rightPx, 0f), Offset(rightPx, h), strokeWidth = strokePx)
                }
            }
            BakeAlignmentMath.Axis.VERTICAL -> {
                val topPx = (geometry.cropTopFrac() * h).coerceIn(0f, h)
                val bottomPx = ((geometry.cropTopFrac() + geometry.cropHeightFrac()) * h).coerceIn(topPx, h)
                if (topPx > 0.5f) {
                    drawRect(maskColor, Offset.Zero, Size(w, topPx))
                    drawRect(tintColor, Offset.Zero, Size(w, topPx))
                    drawLine(guideColor, Offset(0f, topPx), Offset(w, topPx), strokeWidth = strokePx)
                }
                if (h - bottomPx > 0.5f) {
                    drawRect(maskColor, Offset(0f, bottomPx), Size(w, h - bottomPx))
                    drawRect(tintColor, Offset(0f, bottomPx), Size(w, h - bottomPx))
                    drawLine(guideColor, Offset(0f, bottomPx), Offset(w, bottomPx), strokeWidth = strokePx)
                }
            }
            BakeAlignmentMath.Axis.NONE -> Unit
        }
    }
}

private fun formatAlignmentStatus(
    cropAlignState: Boolean,
    axis: BakeAlignmentMath.Axis,
    alignState: Float,
): String {
    val pct = (alignState * 100f).roundToInt().coerceIn(0, 100)
    return when {
        !cropAlignState -> AppLocale.tr("不裁切", "Uncropped")
        axis == BakeAlignmentMath.Axis.NONE -> AppLocale.tr("比例一致", "Matching ratio")
        abs(alignState - 0.5f) < 0.005f -> AppLocale.tr("居中 · 50%", "Center · 50%")
        axis == BakeAlignmentMath.Axis.HORIZONTAL ->
            if (alignState < 0.5f) {
                AppLocale.trf("左 %d%%", "Left %d%%", pct)
            } else {
                AppLocale.trf("右 %d%%", "Right %d%%", pct)
            }
        else ->
            if (alignState < 0.5f) {
                AppLocale.trf("上 %d%%", "Top %d%%", pct)
            } else {
                AppLocale.trf("下 %d%%", "Bottom %d%%", pct)
            }
    }
}
