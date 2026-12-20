package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.IntConsumer
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

@SuppressLint("ViewConstructor")
internal class MiuixPagination(
    activity: ComponentActivity,
    private val onPrevious: Runnable,
    private val onNext: Runnable,
) : MiuixView(activity) {
    var pageInput by mutableStateOf<MiuixInputController?>(null)
    var onPage by mutableStateOf<IntConsumer?>(null)
    var summary by mutableStateOf("")
    private var pages by mutableStateOf(PageWindow.of(1, 1))
    private var previousEnabled by mutableStateOf(false)
    private var nextEnabled by mutableStateOf(false)

    private class DirectionTracker(var lastPage: Int, var direction: Int)

    @MainThread
    fun setPageRange(current: Int, total: Int) {
        pages = PageWindow.of(current, total)
    }

    @MainThread
    fun setAvailablePages(previous: Boolean, next: Boolean) {
        previousEnabled = previous
        nextEnabled = next
    }

    @Composable
    override fun MiuixContent() {
        val input = pageInput
        val colors = MiuixTheme.colorScheme
        val errorColor = colorResource(R.color.mirage_error)
        val reduceMotion = MirageMotion.rememberReduceMotion()
        val tracker = remember { DirectionTracker(pages.current, 1) }
        if (tracker.lastPage != pages.current) {
            tracker.direction = if (pages.current > tracker.lastPage) 1 else -1
            tracker.lastPage = pages.current
        }
        val pageDirection = tracker.direction

        BoxWithConstraints(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            val narrow = maxWidth < 270.dp
            val wide = maxWidth >= 386.dp
            val gap = if (narrow) 3.dp else 4.dp
            val innerPadding = if (narrow) 6.dp else 8.dp
            val arrowWidth = when {
                wide -> 48.dp
                narrow -> 34.dp
                else -> 40.dp
            }
            val totalLabel = stringResource(R.string.workshop_page_limit, pages.total)
            val textMeasurer = rememberTextMeasurer()
            val density = LocalDensity.current
            val (totalWidth, pageNumberWidth) = remember(
                input != null,
                totalLabel,
                pages.total,
                textMeasurer,
                density,
            ) {
                if (input == null) {
                    0.dp to 0.dp
                } else {
                    with(density) {
                        textMeasurer.measure(
                            totalLabel,
                            style = TextStyle(fontSize = MirageType.FOOTNOTE.sp),
                            maxLines = 1,
                        ).size.width.toDp() to
                            textMeasurer.measure(
                                pages.total.toString(),
                                style = TextStyle(fontSize = MirageType.SUBHEAD.sp, fontWeight = FontWeight.Bold),
                                maxLines = 1,
                            ).size.width.toDp()
                    }
                }
            }
            val inputWidth = maxOf(48.dp, pageNumberWidth + 13.dp)
            val baseChipWidth = when {
                wide -> 44.dp
                narrow -> 32.dp
                else -> 38.dp
            }
            val chipWidth = maxOf(
                baseChipWidth,
                pageNumberWidth + if (narrow) 2.dp else 6.dp,
            )
            val ellipsisWidth = if (narrow) 12.dp else 18.dp
            val available = (maxWidth - (arrowWidth + innerPadding) * 2 - gap).coerceAtLeast(0.dp)
            val jumpWidth = inputWidth + totalWidth + 13.dp + gap * 3
            val layout = remember(pages, input != null, available, jumpWidth, chipWidth, ellipsisWidth, gap) {
                PaginationLayout.compute(
                    pages = pages,
                    hasInput = input != null,
                    available = available,
                    jumpWidth = jumpWidth,
                    chipWidth = chipWidth,
                    ellipsisWidth = ellipsisWidth,
                    gap = gap,
                )
            }
            val preferred = layout.preferred
            val jumpOnNewRow = layout.jumpOnNewRow
            Surface(
                color = colors.surfaceVariant.copy(alpha = 0.96f),
                shape = SmoothRoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, colors.dividerLine),
            ) {
                Column(
                    Modifier.padding(horizontal = innerPadding, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Arrow(true, previousEnabled, reduceMotion, onPrevious::run, Modifier.width(arrowWidth))
                        if (input != null) {
                            AnimatedPageStrip(
                                entries = preferred,
                                currentPage = pages.current,
                                direction = pageDirection,
                                enabled = previousEnabled || nextEnabled,
                                chipWidth = chipWidth,
                                ellipsisWidth = ellipsisWidth,
                                gap = gap,
                                reduceMotion = reduceMotion,
                            )
                        } else {
                            Text(
                                summary,
                                Modifier.padding(horizontal = 8.dp),
                                color = colors.onSurface,
                                fontSize = MirageType.FOOTNOTE.sp,
                            )
                        }
                        Arrow(false, nextEnabled, reduceMotion, onNext::run, Modifier.width(arrowWidth))
                        if (input != null && !jumpOnNewRow) {
                            Box(
                                Modifier
                                    .padding(horizontal = 2.dp)
                                    .width(1.dp)
                                    .height(22.dp)
                                    .background(colors.dividerLine),
                            )
                            PageJump(input, totalLabel, errorColor, Modifier.width(inputWidth))
                        }
                    }
                    if (input != null && jumpOnNewRow) {
                        Row(
                            Modifier.padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PageJump(input, totalLabel, errorColor, Modifier.width(inputWidth))
                        }
                    }
                    input?.errorMessage?.let {
                        Text(
                            it,
                            Modifier.padding(vertical = 3.dp),
                            color = errorColor,
                            fontSize = MirageType.CAPTION.sp,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun AnimatedPageStrip(
        entries: List<Int?>,
        currentPage: Int,
        direction: Int,
        enabled: Boolean,
        chipWidth: Dp,
        ellipsisWidth: Dp,
        gap: Dp,
        reduceMotion: Boolean,
    ) {
        val colors = MiuixTheme.colorScheme
        val activeOffsetTarget = remember(entries, currentPage, chipWidth, ellipsisWidth, gap) {
            var x = 0.dp
            for (entry in entries) {
                if (entry == currentPage) {
                    break
                }
                x += (if (entry == null) ellipsisWidth else chipWidth) + gap
            }
            x
        }
        val activeOffsetX by animateDpAsState(
            targetValue = activeOffsetTarget,
            animationSpec = if (reduceMotion) {
                snap()
            } else {
                tween(durationMillis = STRIP_TRANSITION_MS, easing = FastOutSlowInEasing)
            },
            label = "activePagePillX",
        )

        Box(contentAlignment = Alignment.CenterStart) {
            // Sliding active primary pill behind the page strip.
            Box(
                modifier = Modifier
                    .offset { IntOffset(activeOffsetX.roundToPx(), 0) }
                    .width(chipWidth)
                    .height(44.dp)
                    .clip(SmoothRoundedCornerShape(10.dp))
                    .background(colors.primary),
            )

            if (entries.size <= 1) {
                val only = entries.firstOrNull()
                if (only != null) {
                    PageChip(
                        number = only,
                        current = only == currentPage,
                        enabled = enabled,
                        reduceMotion = reduceMotion,
                        modifier = Modifier.width(chipWidth),
                    )
                }
            } else {
                val firstPage = entries.first()
                val lastPage = entries.last()
                val middle = entries.subList(1, entries.size - 1)
                val hasLeftEllipsis = middle.isNotEmpty() && middle.first() == null
                val afterLeft = if (hasLeftEllipsis) middle.drop(1) else middle
                val hasRightEllipsis = afterLeft.isNotEmpty() && afterLeft.last() == null
                val centerNumbers = (if (hasRightEllipsis) afterLeft.dropLast(1) else afterLeft).filterNotNull()

                val sizeTween = if (reduceMotion) {
                    snap<IntSize>()
                } else {
                    tween(durationMillis = STRIP_TRANSITION_MS, easing = FastOutSlowInEasing)
                }
                val offsetTween = if (reduceMotion) {
                    snap<IntOffset>()
                } else {
                    tween(durationMillis = STRIP_TRANSITION_MS, easing = FastOutSlowInEasing)
                }

                val ellipsisEnter = expandHorizontally(
                    animationSpec = sizeTween,
                    expandFrom = Alignment.CenterHorizontally,
                ) + fadeIn(animationSpec = MirageMotion.fadeTween(reduceMotion, STRIP_TRANSITION_MS))
                val ellipsisExit = shrinkHorizontally(
                    animationSpec = sizeTween,
                    shrinkTowards = Alignment.CenterHorizontally,
                ) + fadeOut(animationSpec = MirageMotion.fadeTween(reduceMotion, 130))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (firstPage != null) {
                        PageChip(
                            number = firstPage,
                            current = firstPage == currentPage,
                            enabled = enabled,
                            reduceMotion = reduceMotion,
                            modifier = Modifier.width(chipWidth),
                        )
                    }

                    AnimatedVisibility(
                        visible = hasLeftEllipsis,
                        enter = ellipsisEnter,
                        exit = ellipsisExit,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(gap))
                            EllipsisMark(ellipsisWidth)
                        }
                    }

                    AnimatedVisibility(
                        visible = centerNumbers.isNotEmpty(),
                        enter = expandHorizontally(
                            animationSpec = sizeTween,
                            expandFrom = Alignment.CenterHorizontally,
                        ) + fadeIn(animationSpec = MirageMotion.fadeTween(reduceMotion, STRIP_TRANSITION_MS)),
                        exit = shrinkHorizontally(
                            animationSpec = sizeTween,
                            shrinkTowards = Alignment.CenterHorizontally,
                        ) + fadeOut(animationSpec = MirageMotion.fadeTween(reduceMotion, 130)),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(gap))
                            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                            AnimatedContent(
                                targetState = centerNumbers,
                                modifier = Modifier.clipToBounds(),
                                transitionSpec = {
                                    val slideSign = (if (direction >= 0) 1 else -1) * (if (rtl) -1 else 1)
                                    val enter = slideInHorizontally(
                                        animationSpec = offsetTween,
                                        initialOffsetX = { w -> slideSign * (w / 2).coerceAtLeast(14) },
                                    ) + fadeIn(
                                        animationSpec = MirageMotion.fadeTween(reduceMotion, STRIP_TRANSITION_MS),
                                    )
                                    val exit = slideOutHorizontally(
                                        animationSpec = offsetTween,
                                        targetOffsetX = { w -> -slideSign * (w / 2).coerceAtLeast(14) },
                                    ) + fadeOut(animationSpec = MirageMotion.fadeTween(reduceMotion, 120))
                                    (enter togetherWith exit).using(
                                        SizeTransform(clip = true) { _, _ -> sizeTween },
                                    )
                                },
                                label = "paginationCenterRoll",
                            ) { numbers ->
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(gap),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    for (number in numbers) {
                                        key(number) {
                                            PageChip(
                                                number = number,
                                                current = number == currentPage,
                                                enabled = enabled,
                                                reduceMotion = reduceMotion,
                                                modifier = Modifier.width(chipWidth),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = hasRightEllipsis,
                        enter = ellipsisEnter,
                        exit = ellipsisExit,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(gap))
                            EllipsisMark(ellipsisWidth)
                        }
                    }

                    if (lastPage != null) {
                        Spacer(Modifier.width(gap))
                        PageChip(
                            number = lastPage,
                            current = lastPage == currentPage,
                            enabled = enabled,
                            reduceMotion = reduceMotion,
                            modifier = Modifier.width(chipWidth),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun EllipsisMark(width: Dp) {
        val colors = MiuixTheme.colorScheme
        Text(
            text = "…",
            modifier = Modifier.width(width).clearAndSetSemantics {},
            color = colors.onSurfaceSecondary,
            fontSize = MirageType.SUBHEAD.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }

    @Composable
    private fun RowScope.PageJump(
        input: MiuixInputController,
        totalLabel: String,
        errorColor: Color,
        modifier: Modifier = Modifier,
    ) {
        val colors = MiuixTheme.colorScheme
        input.Field(
            modifier = modifier,
            backgroundColor = colors.secondaryVariant,
            errorColor = errorColor,
            validationBelow = false,
            verticalPadding = 9.dp,
        )
        Text(
            totalLabel,
            Modifier.padding(horizontal = 4.dp),
            color = colors.onSurfaceSecondary,
            fontSize = MirageType.FOOTNOTE.sp,
            maxLines = 1,
        )
    }

    @Composable
    private fun PageChip(
        number: Int,
        current: Boolean,
        enabled: Boolean,
        reduceMotion: Boolean,
        modifier: Modifier = Modifier,
    ) {
        val colors = MiuixTheme.colorScheme
        val interactionSource = remember { MutableInteractionSource() }
        val textColor by animateColorAsState(
            targetValue = if (current) {
                colors.onPrimary
            } else if (enabled) {
                colors.onSurface
            } else {
                colors.disabledOnSurface
            },
            animationSpec = MirageMotion.colorTween(reduceMotion),
            label = "pageChipText",
        )
        val activeScale by animateFloatAsState(
            targetValue = if (current) 1.04f else 1f,
            animationSpec = MirageMotion.silkySpring(reduceMotion, visibilityThreshold = 0.001f),
            label = "pageChipScale",
        )
        Box(
            modifier = modifier
                .height(44.dp)
                .miragePressScale(interactionSource, enabled = enabled && !current, pressedScale = 0.90f)
                .clip(SmoothRoundedCornerShape(10.dp))
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled && !current,
                    role = Role.Button,
                    onClick = { onPage?.accept(number) },
                )
                .semantics {
                    contentDescription = if (current) {
                        AppLocale.trf("当前页，第 %d 页", "Current page, page %d", number)
                    } else {
                        AppLocale.trf("第 %d 页", "Page %d", number)
                    }
                    selected = current
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                number.toString(),
                modifier = Modifier.graphicsLayer {
                    scaleX = activeScale
                    scaleY = activeScale
                },
                color = textColor,
                fontSize = MirageType.SUBHEAD.sp,
                fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
        }
    }

    @Composable
    private fun Arrow(
        previous: Boolean,
        enabled: Boolean,
        reduceMotion: Boolean,
        action: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val pointsLeft = previous == (LocalLayoutDirection.current == LayoutDirection.Ltr)
        val colors = MiuixTheme.colorScheme
        val interactionSource = remember { MutableInteractionSource() }
        val pressed by interactionSource.collectIsPressedAsState()
        val arrowColor by animateColorAsState(
            targetValue = if (enabled) colors.onSurface else colors.disabledOnSurface,
            animationSpec = MirageMotion.colorTween(reduceMotion),
            label = "arrowColor",
        )
        val nudgePx by animateFloatAsState(
            targetValue = if (enabled && pressed) (if (pointsLeft) -3f else 3f) else 0f,
            animationSpec = MirageMotion.bouncySpring(reduceMotion, visibilityThreshold = 0.05f),
            label = "arrowNudge",
        )
        Box(
            modifier = modifier
                .height(44.dp)
                .miragePressScale(interactionSource, enabled = enabled, pressedScale = 0.88f)
                .clip(SmoothRoundedCornerShape(10.dp))
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = action,
                )
                .semantics {
                    contentDescription = if (previous) {
                        AppLocale.tr("上一页", "Previous page")
                    } else {
                        AppLocale.tr("下一页", "Next page")
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                Modifier
                    .size(20.dp)
                    .graphicsLayer { translationX = nudgePx.dp.toPx() },
            ) {
                val tip = size.width * if (pointsLeft) 0.36f else 0.64f
                val tail = size.width - tip
                val center = size.height / 2
                val stroke = 2.dp.toPx()
                drawLine(arrowColor, Offset(tail, center * 0.46f), Offset(tip, center), stroke, StrokeCap.Round)
                drawLine(arrowColor, Offset(tip, center), Offset(tail, center * 1.54f), stroke, StrokeCap.Round)
            }
        }
    }

    private companion object {
        private const val STRIP_TRANSITION_MS = 180
    }
}

internal data class PaginationLayoutResult(
    val preferred: List<Int?>,
    val jumpOnNewRow: Boolean,
)

internal object PaginationLayout {
    /**
     * Computes the visible page entries and whether the page-jump input should sit on a second row.
     *
     * Row wrapping is determined against the widest page-strip layout for this total (using at least
     * a 5-page representative window so portrait screens do not bounce from 1 row to 2 rows while
     * initial totals load or while flipping between edge pages and middle pages).
     */
    fun compute(
        pages: PageWindow,
        hasInput: Boolean,
        available: Dp,
        jumpWidth: Dp,
        chipWidth: Dp,
        ellipsisWidth: Dp,
        gap: Dp,
    ): PaginationLayoutResult {
        fun entriesWidth(entries: List<Int?>): Dp = entries.fold(0.dp) { width, page ->
            width + (if (page == null) ellipsisWidth else chipWidth) + gap
        }

        fun pickPreferred(window: PageWindow): List<Int?> {
            val options = (window.localPageCount downTo 1).map(window::entries)
            return options.firstOrNull { entriesWidth(it) <= available } ?: options.last()
        }

        val preferred = pickPreferred(pages)
        if (!hasInput) {
            return PaginationLayoutResult(preferred = preferred, jumpOnNewRow = false)
        }
        val representativeTotal = maxOf(pages.total, 5)
        val edgePreferred = pickPreferred(PageWindow.of(1, representativeTotal))
        val middlePreferred = pickPreferred(PageWindow.of(4, representativeTotal))
        val worstCaseStripWidth = maxOf(
            entriesWidth(preferred),
            entriesWidth(edgePreferred),
            entriesWidth(middlePreferred),
        )
        return PaginationLayoutResult(
            preferred = preferred,
            jumpOnNewRow = worstCaseStripWidth + jumpWidth > available,
        )
    }
}
