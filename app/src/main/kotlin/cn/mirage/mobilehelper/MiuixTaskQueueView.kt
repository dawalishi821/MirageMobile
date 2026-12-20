package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import java.util.function.BiConsumer
import java.util.function.Consumer
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

internal enum class QueueTab {
    ALL,
    TRANSFER,
    DOWNLOAD,
    CONVERSION,
    BAKE,
}

internal enum class QueueLane {
    TRANSFER,
    DOWNLOAD,
    CONVERSION,
    BAKE,
}

internal enum class QueueItemStatus {
    ACTIVE,
    PAUSED,
    QUEUED,
    FAILED,
}

internal enum class TransferDirection {
    NONE,
    OUTBOUND,
    INBOUND,
}

@Immutable
internal data class QueueAction(
    val id: String,
    val label: String,
    val prominent: Boolean,
    val destructive: Boolean,
    val enabled: Boolean,
)

@Immutable
internal data class QueueCardItem(
    val key: String,
    val lane: QueueLane,
    val status: QueueItemStatus,
    val direction: TransferDirection,
    val title: String,
    val badgeLabel: String,
    val subtitle: String,
    val progressFraction: Float,
    val percentLabel: String,
    val indeterminate: Boolean,
    val metricsLeft: String,
    val metricsRight: String,
    val queuePosition: Int,
    val highlighted: Boolean,
    val actions: List<QueueAction>,
    val reorderGroup: String = "",
)

@Immutable
internal data class QueueScreenState(
    val selectedTab: QueueTab,
    val allCount: Int,
    val transferCount: Int,
    val downloadCount: Int,
    val conversionCount: Int,
    val bakeCount: Int,
    val activeItems: List<QueueCardItem>,
    val queuedItems: List<QueueCardItem>,
    val failedItems: List<QueueCardItem>,
    val canClearQueuedTransfers: Boolean,
    val canClearFailed: Boolean,
    val clearingFailed: Boolean,
)

@SuppressLint("ViewConstructor")
internal class MiuixTaskQueueView(
    activity: ComponentActivity,
    private val onTabSelected: Consumer<QueueTab>,
    private val onItemAction: BiConsumer<String, String>,
    private val onReorderQueued: BiConsumer<String, String>,
    private val onClearFailed: Runnable,
    private val onClearQueuedTransfers: Runnable,
) : MiuixView(activity) {
    private var uiState by mutableStateOf(
        QueueScreenState(
            selectedTab = QueueTab.ALL,
            allCount = 0,
            transferCount = 0,
            downloadCount = 0,
            conversionCount = 0,
            bakeCount = 0,
            activeItems = emptyList(),
            queuedItems = emptyList(),
            failedItems = emptyList(),
            canClearQueuedTransfers = false,
            canClearFailed = false,
            clearingFailed = false,
        ),
    )

    @MainThread
    fun render(state: QueueScreenState) {
        uiState = state
    }

    @Composable
    override fun MiuixContent() {
        val state = uiState
        val pageBg = colorResource(R.color.mirage_settings)
        val reduceMotion = MirageMotion.rememberReduceMotion()
        val fadeSpec = MirageMotion.fadeTween<Float>(reduceMotion, 180)
        val placementSpec = MirageMotion.silkySpring<IntOffset>(reduceMotion)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(pageBg),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            QueueCategoryBar(
                state = state,
                reduceMotion = reduceMotion,
                onSelect = { onTabSelected.accept(it) },
            )
            HorizontalDivider()

            val isEmpty = state.activeItems.isEmpty()
                && state.queuedItems.isEmpty()
                && state.failedItems.isEmpty()

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .widthIn(max = WindowLayout.SETTINGS_MAX_WIDTH_DP.dp)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = MirageSpace.PAGE_MARGIN.dp,
                    end = MirageSpace.PAGE_MARGIN.dp,
                    top = MirageSpace.M.dp,
                    bottom = MirageSpace.XL.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(MirageSpace.M.dp),
            ) {
                if (isEmpty) {
                    item(key = "empty") {
                        Box(
                            Modifier.animateItem(
                                fadeInSpec = fadeSpec,
                                placementSpec = placementSpec,
                                fadeOutSpec = fadeSpec,
                            ),
                        ) {
                            QueueEmptyCard(tab = state.selectedTab)
                        }
                    }
                } else {
                    if (state.activeItems.isNotEmpty()) {
                        item(key = "header_active") {
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = fadeSpec,
                                    placementSpec = placementSpec,
                                    fadeOutSpec = fadeSpec,
                                ),
                            ) {
                                QueueSectionHeader(
                                    title = AppLocale.trf(
                                        "进行中 (%d)",
                                        "Active (%d)",
                                        state.activeItems.size,
                                    ),
                                    actionLabel = null,
                                    actionEnabled = false,
                                    onAction = null,
                                )
                            }
                        }
                        items(
                            items = state.activeItems,
                            key = { "active:${it.key}" },
                        ) { item ->
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = fadeSpec,
                                    placementSpec = placementSpec,
                                    fadeOutSpec = fadeSpec,
                                ),
                            ) {
                                ActiveTaskCard(
                                    item = item,
                                    reduceMotion = reduceMotion,
                                    onAction = { actionId -> onItemAction.accept(item.key, actionId) },
                                )
                            }
                        }
                    }

                    if (state.queuedItems.isNotEmpty()) {
                        item(key = "header_queued") {
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = fadeSpec,
                                    placementSpec = placementSpec,
                                    fadeOutSpec = fadeSpec,
                                ),
                            ) {
                                QueueSectionHeader(
                                    title = AppLocale.trf(
                                        "等待排队 (%d)",
                                        "Queued (%d)",
                                        state.queuedItems.size,
                                    ),
                                    actionLabel = if (state.canClearQueuedTransfers) {
                                        AppLocale.tr("清空传输排队", "Clear Transfer Queue")
                                    } else {
                                        null
                                    },
                                    actionEnabled = state.canClearQueuedTransfers,
                                    onAction = onClearQueuedTransfers::run,
                                )
                            }
                        }
                        item(key = "group_queued") {
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = fadeSpec,
                                    placementSpec = placementSpec,
                                    fadeOutSpec = fadeSpec,
                                ),
                            ) {
                                GroupedQueueCard(
                                    items = state.queuedItems,
                                    reduceMotion = reduceMotion,
                                    onAction = { itemKey, actionId -> onItemAction.accept(itemKey, actionId) },
                                    onReorder = { fromKey, toKey -> onReorderQueued.accept(fromKey, toKey) },
                                )
                            }
                        }
                    }

                    if (state.failedItems.isNotEmpty()) {
                        item(key = "header_failed") {
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = fadeSpec,
                                    placementSpec = placementSpec,
                                    fadeOutSpec = fadeSpec,
                                ),
                            ) {
                                QueueSectionHeader(
                                    title = AppLocale.trf(
                                        "失败记录 (%d)",
                                        "Failed (%d)",
                                        state.failedItems.size,
                                    ),
                                    actionLabel = if (state.canClearFailed) {
                                        AppLocale.tr("清空失败", "Clear Failed")
                                    } else {
                                        null
                                    },
                                    actionEnabled = state.canClearFailed && !state.clearingFailed,
                                    onAction = onClearFailed::run,
                                )
                            }
                        }
                        item(key = "group_failed") {
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = fadeSpec,
                                    placementSpec = placementSpec,
                                    fadeOutSpec = fadeSpec,
                                ),
                            ) {
                                GroupedFailedCard(
                                    items = state.failedItems,
                                    reduceMotion = reduceMotion,
                                    onAction = { itemKey, actionId -> onItemAction.accept(itemKey, actionId) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun QueueCategoryBar(
        state: QueueScreenState,
        reduceMotion: Boolean,
        onSelect: (QueueTab) -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val tabs = listOf(
            Triple(QueueTab.ALL, AppLocale.tr("全部", "All"), state.allCount),
            Triple(QueueTab.TRANSFER, AppLocale.tr("传输", "Transfer"), state.transferCount),
            Triple(QueueTab.DOWNLOAD, AppLocale.tr("下载", "Download"), state.downloadCount),
            Triple(QueueTab.CONVERSION, AppLocale.tr("转换", "Convert"), state.conversionCount),
            Triple(QueueTab.BAKE, AppLocale.tr("烘焙", "Bake"), state.bakeCount),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MirageSpace.PAGE_MARGIN.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = WindowLayout.SETTINGS_MAX_WIDTH_DP.dp)
                    .fillMaxWidth(),
                shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_TILE.dp),
                color = colors.surface,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(MirageSpace.XS.dp)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(MirageSpace.XS.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for ((tab, label, count) in tabs) {
                        val active = tab == state.selectedTab
                        val shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_SMALL.dp)
                        val interactionSource = remember(tab) { MutableInteractionSource() }
                        val tabBg by animateColorAsState(
                            targetValue = if (active) colors.primary else Color.Transparent,
                            animationSpec = MirageMotion.colorTween(reduceMotion),
                            label = "queueTabBg",
                        )
                        val textColor by animateColorAsState(
                            targetValue = if (active) colors.onPrimary else colors.onSurfaceSecondary,
                            animationSpec = MirageMotion.colorTween(reduceMotion),
                            label = "queueTabText",
                        )
                        val countBg by animateColorAsState(
                            targetValue = if (active) {
                                colors.onPrimary.copy(alpha = 0.22f)
                            } else {
                                colors.secondaryVariant
                            },
                            animationSpec = MirageMotion.colorTween(reduceMotion),
                            label = "queueTabCountBg",
                        )
                        Row(
                            modifier = Modifier
                                .miragePressScale(interactionSource, pressedScale = 0.93f)
                                .clip(shape)
                                .background(tabBg)
                                .selectable(
                                    selected = active,
                                    interactionSource = interactionSource,
                                    indication = null,
                                    role = Role.Tab,
                                    onClick = { onSelect(tab) },
                                )
                                .heightIn(min = 38.dp)
                                .padding(horizontal = MirageSpace.M.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = label,
                                color = textColor,
                                fontSize = MirageType.FOOTNOTE.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                            if (count > 0) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(countBg)
                                        .padding(horizontal = 6.dp, vertical = 1.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = count.toString(),
                                        color = textColor,
                                        fontSize = MirageType.CAPTION.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun QueueSectionHeader(
        title: String,
        actionLabel: String?,
        actionEnabled: Boolean,
        onAction: (() -> Unit)?,
    ) {
        val colors = MiuixTheme.colorScheme
        val accent = colorResource(R.color.mirage_accent)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MirageSpace.XS.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                color = colors.onSurfaceSecondary,
                fontSize = MirageType.FOOTNOTE.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            if (!actionLabel.isNullOrEmpty() && onAction != null) {
                Text(
                    text = actionLabel,
                    color = if (actionEnabled) accent else colors.onSurfaceSecondary.copy(alpha = 0.5f),
                    fontSize = MirageType.FOOTNOTE.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(SmoothRoundedCornerShape(MirageSpace.S.dp))
                        .clickable(enabled = actionEnabled, role = Role.Button, onClick = onAction)
                        .padding(horizontal = MirageSpace.S.dp, vertical = MirageSpace.XS.dp),
                )
            }
        }
    }

    @Composable
    private fun ActiveTaskCard(
        item: QueueCardItem,
        reduceMotion: Boolean,
        onAction: (String) -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current
        val (tileBg, tintColor) = laneColors(item.lane, item.status, semantic)
        val barColor by animateColorAsState(
            targetValue = tintColor,
            animationSpec = tween(durationMillis = if (reduceMotion) 0 else 220),
            label = "queueBarColor",
        )
        val borderColor = if (item.highlighted) {
            colors.primary.copy(alpha = 0.55f)
        } else {
            colors.dividerLine.copy(alpha = 0.7f)
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp),
            color = colors.surface,
            border = BorderStroke(if (item.highlighted) 1.4.dp else 0.8.dp, borderColor),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MirageSpace.M.dp),
                ) {
                    QueueStatusIconTile(
                        lane = item.lane,
                        status = item.status,
                        direction = item.direction,
                        reduceMotion = reduceMotion,
                        tileBackground = tileBg,
                        tintColor = tintColor,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(MirageSpace.XS.dp),
                    ) {
                        Text(
                            text = item.title,
                            color = colors.onSurface,
                            fontSize = MirageType.BODY.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            LaneBadgePill(
                                label = item.badgeLabel,
                                background = tileBg,
                                foreground = tintColor,
                            )
                            if (item.subtitle.isNotEmpty()) {
                                Text(
                                    text = item.subtitle,
                                    color = colors.onSurfaceSecondary,
                                    fontSize = MirageType.CAPTION.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                        }
                    }
                    if (item.percentLabel.isNotEmpty()) {
                        Text(
                            text = item.percentLabel,
                            color = tintColor,
                            fontSize = MirageType.HEADLINE.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                key(item.key) {
                    QueueCapsuleProgressBar(
                        progress = item.progressFraction,
                        indeterminate = item.indeterminate,
                        reduceMotion = reduceMotion,
                        fillColor = barColor,
                    )
                }

                if (item.metricsLeft.isNotEmpty() || item.metricsRight.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = item.metricsLeft,
                            color = colors.onSurfaceSecondary,
                            fontSize = MirageType.CAPTION.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.metricsRight.isNotEmpty()) {
                            Spacer(Modifier.width(MirageSpace.S.dp))
                            Text(
                                text = item.metricsRight,
                                color = colors.onSurfaceSecondary,
                                fontSize = MirageType.CAPTION.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                if (item.actions.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (action in item.actions) {
                            ActionPillButton(
                                action = action,
                                modifier = Modifier.weight(1f),
                                onClick = { onAction(action.id) },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun GroupedQueueCard(
        items: List<QueueCardItem>,
        reduceMotion: Boolean,
        onAction: (String, String) -> Unit,
        onReorder: (String, String) -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val haptic = LocalHapticFeedback.current
        val density = LocalDensity.current
        val latestItems by rememberUpdatedState(items)
        val latestOnReorder by rememberUpdatedState(onReorder)

        var orderedItems by remember { mutableStateOf(items) }
        var preDragItems by remember { mutableStateOf(items) }
        var draggingKey by remember { mutableStateOf<String?>(null) }
        var dragOffsetY by remember { mutableFloatStateOf(0f) }
        var dragCurrentIndex by remember { mutableIntStateOf(-1) }
        var dragOriginIndex by remember { mutableIntStateOf(-1) }
        val pendingCommitToken = remember { mutableIntStateOf(0) }
        val rowHeights = remember { HashMap<String, Int>() }

        LaunchedEffect(items) {
            pendingCommitToken.intValue = 0
            if (draggingKey == null) {
                orderedItems = items
            }
            val validKeys = items.mapTo(HashSet(items.size)) { it.key }
            rowHeights.keys.retainAll(validKeys)
        }

        LaunchedEffect(pendingCommitToken.intValue) {
            if (pendingCommitToken.intValue == 0) {
                return@LaunchedEffect
            }
            delay(350L)
            if (draggingKey == null) {
                pendingCommitToken.intValue = 0
                orderedItems = latestItems
            }
        }

        val groupCounts = remember(orderedItems) {
            val counts = HashMap<String, Int>()
            for (entry in orderedItems) {
                if (entry.reorderGroup.isNotEmpty()) {
                    counts[entry.reorderGroup] = (counts[entry.reorderGroup] ?: 0) + 1
                }
            }
            counts
        }
        val latestGroupCounts by rememberUpdatedState(groupCounts)
        val anyDraggable = groupCounts.values.any { it >= 2 }

        fun startDrag(itemKey: String) {
            val currentList = orderedItems
            val idx = currentList.indexOfFirst { it.key == itemKey }
            if (idx < 0) return
            val group = currentList[idx].reorderGroup
            if (group.isEmpty() || (latestGroupCounts[group] ?: 0) < 2) return
            preDragItems = currentList
            draggingKey = itemKey
            dragOriginIndex = idx
            dragCurrentIndex = idx
            dragOffsetY = 0f
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }

        fun updateDrag(deltaY: Float) {
            val activeKey = draggingKey ?: return
            val list = orderedItems
            var idx = dragCurrentIndex
            if (idx < 0 || idx >= list.size || list[idx].key != activeKey) {
                idx = list.indexOfFirst { it.key == activeKey }
                if (idx < 0) return
                dragCurrentIndex = idx
            }
            val group = list[idx].reorderGroup
            var offset = dragOffsetY + deltaY
            var working: MutableList<QueueCardItem>? = null

            while (idx + 1 < list.size) {
                val cur = working ?: list
                if (cur[idx + 1].reorderGroup != group) break
                val nextH = (rowHeights[cur[idx + 1].key] ?: 140).toFloat()
                if (offset > nextH * 0.5f) {
                    val mutable = working ?: list.toMutableList().also { working = it }
                    val moved = mutable.removeAt(idx)
                    mutable.add(idx + 1, moved)
                    offset -= nextH
                    idx += 1
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                } else {
                    break
                }
            }
            while (idx - 1 >= 0) {
                val cur = working ?: list
                if (cur[idx - 1].reorderGroup != group) break
                val prevH = (rowHeights[cur[idx - 1].key] ?: 140).toFloat()
                if (offset < -prevH * 0.5f) {
                    val mutable = working ?: list.toMutableList().also { working = it }
                    val moved = mutable.removeAt(idx)
                    mutable.add(idx - 1, moved)
                    offset += prevH
                    idx -= 1
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                } else {
                    break
                }
            }

            val finalList = working ?: list
            val atGroupTop = idx == 0 || finalList[idx - 1].reorderGroup != group
            val atGroupBottom = idx == finalList.lastIndex || finalList[idx + 1].reorderGroup != group
            val maxRubber = with(density) { 14.dp.toPx() }
            if (atGroupTop && offset < -maxRubber) offset = -maxRubber
            if (atGroupBottom && offset > maxRubber) offset = maxRubber

            if (working != null) {
                orderedItems = finalList
                dragCurrentIndex = idx
            }
            dragOffsetY = offset
        }

        fun finishDrag(cancelled: Boolean) {
            val activeKey = draggingKey ?: return
            val origin = dragOriginIndex
            val dest = dragCurrentIndex
            val snapshotBefore = preDragItems
            draggingKey = null
            dragOffsetY = 0f
            dragCurrentIndex = -1
            if (cancelled) {
                orderedItems = latestItems
                return
            }
            if (origin >= 0 && dest >= 0 && origin != dest && dest < snapshotBefore.size) {
                val targetKey = snapshotBefore[dest].key
                if (targetKey != activeKey) {
                    pendingCommitToken.intValue += 1
                    latestOnReorder(activeKey, targetKey)
                    return
                }
            }
            pendingCommitToken.intValue = 0
            orderedItems = latestItems
        }

        // Compute live 1-based position within each reorder group during drag.
        val livePositions = remember(orderedItems) {
            val positions = HashMap<String, Int>(orderedItems.size)
            val perGroupCounter = HashMap<String, Int>()
            for (entry in orderedItems) {
                val g = entry.reorderGroup
                if (g.isNotEmpty()) {
                    val next = (perGroupCounter[g] ?: 0) + 1
                    perGroupCounter[g] = next
                    positions[entry.key] = next
                } else {
                    positions[entry.key] = entry.queuePosition
                }
            }
            positions
        }

        Column(verticalArrangement = Arrangement.spacedBy(MirageSpace.XS.dp)) {
            if (anyDraggable) {
                Text(
                    text = AppLocale.tr(
                        "拖动左侧 ≡ 或长按条目可调整同类型任务顺序",
                        "Drag ≡ or long-press a row to reorder items in the same queue",
                    ),
                    color = colors.onSurfaceSecondary,
                    fontSize = MirageType.CAPTION.sp,
                    modifier = Modifier.padding(horizontal = MirageSpace.XS.dp),
                )
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = MirageMotion.silkySpring<IntSize>(reduceMotion)),
                shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp),
                color = colors.surface,
                border = BorderStroke(0.8.dp, colors.dividerLine.copy(alpha = 0.65f)),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    orderedItems.forEachIndexed { index, item ->
                        key(item.key) {
                            val isDragged = item.key == draggingKey
                            val canDrag = item.reorderGroup.isNotEmpty()
                                && (groupCounts[item.reorderGroup] ?: 0) >= 2
                            val dragScale by animateFloatAsState(
                                targetValue = if (isDragged) 1.02f else 1f,
                                animationSpec = MirageMotion.bouncySpring(reduceMotion, visibilityThreshold = 0.001f),
                                label = "queueRowDragScale",
                            )
                            val dragShadowPx = with(density) { if (isDragged) 8.dp.toPx() else 0f }
                            val rowBg by animateColorAsState(
                                targetValue = if (isDragged) colors.surfaceVariant else Color.Transparent,
                                animationSpec = MirageMotion.colorTween(reduceMotion),
                                label = "queueRowDragBg",
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .zIndex(if (isDragged) 1f else 0f)
                                    .onSizeChanged { rowHeights[item.key] = it.height }
                                    .graphicsLayer {
                                        translationY = if (isDragged) dragOffsetY else 0f
                                        scaleX = dragScale
                                        scaleY = dragScale
                                        shadowElevation = dragShadowPx
                                    }
                                    .background(rowBg)
                                    .then(
                                        if (canDrag) {
                                            Modifier.pointerInput(item.key) {
                                                detectDragGesturesAfterLongPress(
                                                    onDragStart = { startDrag(item.key) },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        updateDrag(dragAmount.y)
                                                    },
                                                    onDragEnd = { finishDrag(false) },
                                                    onDragCancel = { finishDrag(true) },
                                                )
                                            }
                                        } else {
                                            Modifier
                                        },
                                    ),
                            ) {
                                QueuedTaskRow(
                                    item = item,
                                    displayPosition = livePositions[item.key] ?: item.queuePosition,
                                    draggable = canDrag,
                                    dragging = isDragged,
                                    onDragStart = { startDrag(item.key) },
                                    onDragDelta = ::updateDrag,
                                    onDragEnd = { finishDrag(false) },
                                    onDragCancel = { finishDrag(true) },
                                    onAction = { actionId -> onAction(item.key, actionId) },
                                )
                            }
                            if (index + 1 < orderedItems.size) {
                                HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun QueuedTaskRow(
        item: QueueCardItem,
        displayPosition: Int,
        draggable: Boolean,
        dragging: Boolean,
        onDragStart: () -> Unit,
        onDragDelta: (Float) -> Unit,
        onDragEnd: () -> Unit,
        onDragCancel: () -> Unit,
        onAction: (String) -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current
        val (tileBg, tintColor) = laneColors(item.lane, QueueItemStatus.QUEUED, semantic)
        val currentOnDragStart by rememberUpdatedState(onDragStart)
        val currentOnDragDelta by rememberUpdatedState(onDragDelta)
        val currentOnDragEnd by rememberUpdatedState(onDragEnd)
        val currentOnDragCancel by rememberUpdatedState(onDragCancel)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (draggable) 6.dp else 14.dp,
                    end = 14.dp,
                    top = MirageSpace.M.dp,
                    bottom = MirageSpace.M.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (draggable) {
                val handleDesc = AppLocale.tr("拖动调整顺序", "Drag to reorder")
                val handleColor = if (dragging) colors.primary else colors.onSurfaceSecondary.copy(alpha = 0.55f)
                Box(
                    modifier = Modifier
                        .size(width = 30.dp, height = 40.dp)
                        .pointerInput(item.key) {
                            detectDragGestures(
                                onDragStart = { currentOnDragStart() },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    currentOnDragDelta(dragAmount.y)
                                },
                                onDragEnd = { currentOnDragEnd() },
                                onDragCancel = { currentOnDragCancel() },
                            )
                        }
                        .semantics { contentDescription = handleDesc },
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(width = 14.dp, height = 12.dp)) {
                        val stroke = 1.8.dp.toPx()
                        val pad = stroke / 2f
                        val ys = floatArrayOf(pad, size.height / 2f, size.height - pad)
                        for (y in ys) {
                            drawLine(
                                color = handleColor,
                                start = Offset(pad, y),
                                end = Offset(size.width - pad, y),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_SMALL.dp))
                    .background(tileBg),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (displayPosition > 0) "#$displayPosition" else "•",
                    color = tintColor,
                    fontSize = MirageType.CAPTION.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.onSurface,
                    fontSize = MirageType.SUBHEAD.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LaneBadgePill(
                        label = item.badgeLabel,
                        background = tileBg,
                        foreground = tintColor,
                    )
                    if (item.subtitle.isNotEmpty()) {
                        Text(
                            text = item.subtitle,
                            color = colors.onSurfaceSecondary,
                            fontSize = MirageType.CAPTION.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (action in item.actions) {
                    if (action.destructive) {
                        CompactCloseChip(
                            label = action.label,
                            enabled = action.enabled,
                            onClick = { onAction(action.id) },
                        )
                    } else {
                        CompactActionChip(
                            action = action,
                            onClick = { onAction(action.id) },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun GroupedFailedCard(
        items: List<QueueCardItem>,
        reduceMotion: Boolean,
        onAction: (String, String) -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val errorColor = colorResource(R.color.mirage_error)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = MirageMotion.silkySpring<IntSize>(reduceMotion)),
            shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp),
            color = colors.surface,
            border = BorderStroke(0.8.dp, errorColor.copy(alpha = 0.28f)),
        ) {
            Column(Modifier.fillMaxWidth()) {
                items.forEachIndexed { index, item ->
                    key(item.key) {
                        FailedTaskRow(
                            item = item,
                            onAction = { actionId -> onAction(item.key, actionId) },
                        )
                        if (index + 1 < items.size) {
                            HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun FailedTaskRow(
        item: QueueCardItem,
        onAction: (String) -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current
        val errorColor = colorResource(R.color.mirage_error)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = MirageSpace.M.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_SMALL.dp))
                    .background(semantic.transferFailedTile),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(18.dp)) {
                    val c = Offset(size.width / 2f, size.height / 2f)
                    val stroke = 2.dp.toPx()
                    drawLine(
                        color = semantic.transferErrorBadge,
                        start = Offset(c.x, size.height * 0.16f),
                        end = Offset(c.x, size.height * 0.56f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawCircle(
                        color = semantic.transferErrorBadge,
                        radius = stroke * 0.6f,
                        center = Offset(c.x, size.height * 0.80f),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.onSurface,
                    fontSize = MirageType.SUBHEAD.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LaneBadgePill(
                        label = item.badgeLabel,
                        background = semantic.transferFailedTile,
                        foreground = errorColor,
                    )
                    if (item.subtitle.isNotEmpty()) {
                        Text(
                            text = item.subtitle,
                            color = errorColor,
                            fontSize = MirageType.CAPTION.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (action in item.actions) {
                    if (action.destructive) {
                        CompactCloseChip(
                            label = action.label,
                            enabled = action.enabled,
                            onClick = { onAction(action.id) },
                        )
                    } else {
                        CompactActionChip(
                            action = action,
                            onClick = { onAction(action.id) },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun QueueEmptyCard(tab: QueueTab) {
        val colors = MiuixTheme.colorScheme
        val title = when (tab) {
            QueueTab.ALL -> AppLocale.tr("当前没有进行中的任务", "No Active Tasks")
            QueueTab.TRANSFER -> AppLocale.tr("暂无传输任务", "No Transfers")
            QueueTab.DOWNLOAD -> AppLocale.tr("暂无下载任务", "No Downloads")
            QueueTab.CONVERSION -> AppLocale.tr("暂无转换任务", "No Conversions")
            QueueTab.BAKE -> AppLocale.tr("暂无烘焙任务", "No Bake Tasks")
        }
        val subtitle = when (tab) {
            QueueTab.TRANSFER -> AppLocale.tr(
                "在「已下载」中选择壁纸点击发送，可自动加入传输队列顺序发送。",
                "Send wallpapers from Downloads to queue transfers automatically.",
            )
            QueueTab.DOWNLOAD -> AppLocale.tr(
                "在创意工坊中下载的壁纸会在此显示实时进度与排队顺序。",
                "Workshop wallpaper downloads and queued items appear here.",
            )
            QueueTab.CONVERSION -> AppLocale.tr(
                "转换为 MPKG 的任务会在此显示进度与排队情况。",
                "MPKG conversion tasks and their queue status appear here.",
            )
            QueueTab.BAKE -> AppLocale.tr(
                "将场景、网页或视频壁纸烘焙为视频时，进度会显示在这里。",
                "Video baking progress and queued jobs appear here.",
            )
            QueueTab.ALL -> AppLocale.tr(
                "传输、下载、转换与烘焙任务都会统一汇总在此管理。",
                "Transfers, downloads, conversions, and bake tasks are managed here.",
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp),
            color = colors.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MirageSpace.XL.dp, vertical = 44.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(SmoothRoundedCornerShape(MirageSpace.L.dp))
                        .background(colors.secondaryVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    val checkPath = remember { Path() }
                    val glyphColor = colors.onSurfaceSecondary
                    Canvas(Modifier.size(26.dp)) {
                        val stroke = 2.3.dp.toPx()
                        checkPath.reset()
                        checkPath.moveTo(size.width * 0.20f, size.height * 0.52f)
                        checkPath.lineTo(size.width * 0.42f, size.height * 0.74f)
                        checkPath.lineTo(size.width * 0.80f, size.height * 0.30f)
                        drawPath(
                            path = checkPath,
                            color = glyphColor,
                            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
                Text(
                    text = title,
                    color = colors.onSurface,
                    fontSize = MirageType.HEADLINE.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = subtitle,
                    color = colors.onSurfaceSecondary,
                    fontSize = MirageType.FOOTNOTE.sp,
                    textAlign = TextAlign.Center,
                    lineHeight = (MirageType.FOOTNOTE + 6f).sp,
                )
            }
        }
    }

    @Composable
    private fun LaneBadgePill(
        label: String,
        background: Color,
        foreground: Color,
    ) {
        if (label.isEmpty()) {
            return
        }
        Box(
            modifier = Modifier
                .clip(SmoothRoundedCornerShape(6.dp))
                .background(background)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = foreground,
                fontSize = MirageType.CAPTION.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }

    @Composable
    private fun ActionPillButton(
        action: QueueAction,
        modifier: Modifier = Modifier,
        onClick: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current
        val errorColor = colorResource(R.color.mirage_error)
        val bg = when {
            action.destructive -> semantic.queueDestructiveFill
            action.prominent -> colors.primary
            else -> colors.secondaryVariant
        }
        val fg = when {
            action.destructive -> errorColor
            action.prominent -> colors.onPrimary
            else -> colors.onSecondaryVariant
        }
        val interactionSource = remember(action.id) { MutableInteractionSource() }
        Box(
            modifier = modifier
                .heightIn(min = 38.dp)
                .miragePressScale(interactionSource, enabled = action.enabled, pressedScale = 0.94f)
                .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_SMALL.dp))
                .background(bg)
                .alpha(if (action.enabled) 1f else 0.45f)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = action.enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 10.dp, vertical = MirageSpace.S.dp),
            contentAlignment = Alignment.Center,
        ) {
            AutoFitButtonText(
                text = action.label,
                color = fg,
                maxFontSize = MirageType.FOOTNOTE.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
        }
    }

    @Composable
    private fun CompactActionChip(
        action: QueueAction,
        onClick: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val bg = if (action.prominent) colors.primaryContainer else colors.secondaryVariant
        val fg = if (action.prominent) colors.onPrimaryContainer else colors.onSecondaryVariant
        val interactionSource = remember(action.id) { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .heightIn(min = 34.dp)
                .miragePressScale(interactionSource, enabled = action.enabled, pressedScale = 0.92f)
                .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_SMALL.dp))
                .background(bg)
                .alpha(if (action.enabled) 1f else 0.45f)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = action.enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = action.label,
                color = fg,
                fontSize = MirageType.CAPTION.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }

    @Composable
    private fun CompactCloseChip(
        label: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val interactionSource = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .size(34.dp)
                .miragePressScale(interactionSource, enabled = enabled, pressedScale = 0.88f)
                .clip(CircleShape)
                .background(colors.secondaryVariant)
                .alpha(if (enabled) 1f else 0.45f)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            val iconColor = colors.onSurfaceSecondary
            Canvas(Modifier.size(11.dp)) {
                val stroke = 1.7.dp.toPx()
                val pad = stroke / 2f
                drawLine(
                    color = iconColor,
                    start = Offset(pad, pad),
                    end = Offset(size.width - pad, size.height - pad),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = iconColor,
                    start = Offset(size.width - pad, pad),
                    end = Offset(pad, size.height - pad),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }

    private fun laneColors(
        lane: QueueLane,
        status: QueueItemStatus,
        semantic: MirageSemanticColors,
    ): Pair<Color, Color> = when {
        status == QueueItemStatus.FAILED -> semantic.transferFailedTile to semantic.transferErrorBadge
        status == QueueItemStatus.PAUSED -> semantic.queuePausedTile to semantic.queuePausedTint
        lane == QueueLane.CONVERSION -> semantic.queueConvertTile to semantic.queueConvertTint
        lane == QueueLane.BAKE -> semantic.queueBakeTile to semantic.queueBakeTint
        else -> semantic.transferActiveTile to semantic.transferSending
    }

    @Composable
    private fun QueueStatusIconTile(
        lane: QueueLane,
        status: QueueItemStatus,
        direction: TransferDirection,
        reduceMotion: Boolean,
        tileBackground: Color,
        tintColor: Color,
    ) {
        val isSpinning = !reduceMotion && status == QueueItemStatus.ACTIVE
        val spinAngleState: State<Float> = if (isSpinning) {
            val transition = rememberInfiniteTransition(label = "queueIconSpin")
            transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "queueIconAngle",
            )
        } else {
            remember { mutableFloatStateOf(0f) }
        }
        val glyphPath = remember { Path() }

        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_TILE.dp))
                .background(tileBackground),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(32.dp)) {
                val c = Offset(size.width / 2f, size.height / 2f)
                if (status == QueueItemStatus.ACTIVE) {
                    val ringInset = 1.6.dp.toPx()
                    drawArc(
                        color = tintColor.copy(alpha = 0.22f),
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(ringInset, ringInset),
                        size = Size(size.width - ringInset * 2f, size.height - ringInset * 2f),
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = tintColor,
                        startAngle = spinAngleState.value,
                        sweepAngle = 115f,
                        useCenter = false,
                        topLeft = Offset(ringInset, ringInset),
                        size = Size(size.width - ringInset * 2f, size.height - ringInset * 2f),
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                val r = size.minDimension * 0.34f
                drawCircle(color = tintColor, radius = r, center = c)
                val glyphColor = if (tintColor.luminance() > 0.4f) Color.Black else Color.White
                val stroke = 2.dp.toPx()

                if (status == QueueItemStatus.PAUSED) {
                    drawLine(
                        color = glyphColor,
                        start = Offset(c.x - r * 0.25f, c.y - r * 0.36f),
                        end = Offset(c.x - r * 0.25f, c.y + r * 0.36f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = glyphColor,
                        start = Offset(c.x + r * 0.25f, c.y - r * 0.36f),
                        end = Offset(c.x + r * 0.25f, c.y + r * 0.36f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                } else {
                    when (lane) {
                        QueueLane.TRANSFER -> {
                            val dir = if (direction == TransferDirection.INBOUND) 1f else -1f
                            drawLine(
                                color = glyphColor,
                                start = Offset(c.x, c.y - dir * r * 0.40f),
                                end = Offset(c.x, c.y + dir * r * 0.36f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                            glyphPath.reset()
                            glyphPath.moveTo(c.x - r * 0.34f, c.y + dir * r * 0.04f)
                            glyphPath.lineTo(c.x, c.y + dir * r * 0.40f)
                            glyphPath.lineTo(c.x + r * 0.34f, c.y + dir * r * 0.04f)
                            drawPath(
                                path = glyphPath,
                                color = glyphColor,
                                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                        QueueLane.DOWNLOAD -> {
                            drawLine(
                                color = glyphColor,
                                start = Offset(c.x, c.y - r * 0.40f),
                                end = Offset(c.x, c.y + r * 0.32f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                            glyphPath.reset()
                            glyphPath.moveTo(c.x - r * 0.34f, c.y + r * 0.02f)
                            glyphPath.lineTo(c.x, c.y + r * 0.38f)
                            glyphPath.lineTo(c.x + r * 0.34f, c.y + r * 0.02f)
                            drawPath(
                                path = glyphPath,
                                color = glyphColor,
                                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                        QueueLane.CONVERSION -> {
                            drawLine(
                                color = glyphColor,
                                start = Offset(c.x - r * 0.36f, c.y - r * 0.16f),
                                end = Offset(c.x + r * 0.36f, c.y - r * 0.16f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                            drawLine(
                                color = glyphColor,
                                start = Offset(c.x - r * 0.36f, c.y + r * 0.18f),
                                end = Offset(c.x + r * 0.36f, c.y + r * 0.18f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                            glyphPath.reset()
                            glyphPath.moveTo(c.x + r * 0.14f, c.y - r * 0.36f)
                            glyphPath.lineTo(c.x + r * 0.38f, c.y - r * 0.16f)
                            glyphPath.lineTo(c.x + r * 0.14f, c.y + r * 0.04f)
                            drawPath(
                                path = glyphPath,
                                color = glyphColor,
                                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                        QueueLane.BAKE -> {
                            glyphPath.reset()
                            glyphPath.moveTo(c.x - r * 0.24f, c.y - r * 0.36f)
                            glyphPath.lineTo(c.x + r * 0.42f, c.y)
                            glyphPath.lineTo(c.x - r * 0.24f, c.y + r * 0.36f)
                            glyphPath.close()
                            drawPath(path = glyphPath, color = glyphColor)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun QueueCapsuleProgressBar(
        progress: Float,
        indeterminate: Boolean,
        reduceMotion: Boolean,
        fillColor: Color,
    ) {
        val animatedProgressState = animateFloatAsState(
            targetValue = progress.coerceIn(0f, 1f),
            animationSpec = tween(durationMillis = if (reduceMotion) 0 else 180),
            label = "queueBarProgress",
        )
        val slideOffsetState: State<Float> = if (indeterminate && !reduceMotion) {
            val transition = rememberInfiniteTransition(label = "queueBarIndeterminate")
            transition.animateFloat(
                initialValue = -0.36f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1100, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "queueBarSlide",
            )
        } else {
            remember { mutableFloatStateOf(0.32f) }
        }

        val semantic = LocalMirageColors.current
        val trackColor = semantic.transferTrack
        val trackStroke = semantic.transferTrackStroke
        val clipPath = remember { Path() }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp),
        ) {
            val radius = size.height / 2f
            val corner = CornerRadius(radius, radius)
            clipPath.reset()
            clipPath.addRoundRect(RoundRect(0f, 0f, size.width, size.height, corner))
            drawRoundRect(color = trackColor, cornerRadius = corner)
            clipPath(clipPath) {
                if (indeterminate) {
                    val segWidth = size.width * 0.36f
                    val startX = slideOffsetState.value * size.width
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(startX, 0f),
                        size = Size(segWidth, size.height),
                        cornerRadius = corner,
                    )
                } else {
                    val currentProgress = animatedProgressState.value
                    if (currentProgress > 0f) {
                        val fillWidth = (size.width * currentProgress).coerceIn(size.height, size.width)
                        drawRoundRect(
                            color = fillColor,
                            topLeft = Offset.Zero,
                            size = Size(fillWidth, size.height),
                            cornerRadius = corner,
                        )
                    }
                }
            }
            drawRoundRect(
                color = trackStroke,
                cornerRadius = corner,
                style = Stroke(width = 0.6.dp.toPx()),
            )
        }
    }
}
