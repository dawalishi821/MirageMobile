package cn.mirage.mobilehelper

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class AdaptiveTextFit(
    val fontSizeSp: Float,
    val wrap: Boolean,
)

internal data class ButtonRowAllocation(
    val weights: List<Float>,
    val sharedFontSizeSp: Float,
)

internal object AdaptiveButtonTextMath {
    const val DEFAULT_MIN_FONT_SP = 11f
    const val DEFAULT_STEP_SP = 0.5f

    /**
     * Finds the largest font size in `[minFontSp, maxFontSp]` (stepping by `stepSp`) whose
     * single-line width fits inside `maxWidthPx`. Only enables wrapping when even `minFontSp`
     * overflows.
     */
    fun resolveFit(
        maxWidthPx: Float,
        maxFontSp: Float,
        minFontSp: Float = DEFAULT_MIN_FONT_SP,
        stepSp: Float = DEFAULT_STEP_SP,
        measureWidthPx: (Float) -> Float,
    ): AdaptiveTextFit {
        val upper = maxFontSp.coerceAtLeast(1f)
        val lower = minFontSp.coerceIn(1f, upper)
        val step = stepSp.coerceAtLeast(0.25f)
        if (!maxWidthPx.isFinite() || maxWidthPx <= 0f) {
            return AdaptiveTextFit(fontSizeSp = upper, wrap = false)
        }
        if (measureWidthPx(upper) <= maxWidthPx) {
            return AdaptiveTextFit(fontSizeSp = upper, wrap = false)
        }
        if (measureWidthPx(lower) > maxWidthPx) {
            return AdaptiveTextFit(fontSizeSp = lower, wrap = true)
        }
        val steps = ((upper - lower) / step).toInt().coerceAtLeast(1)
        var lo = 0
        var hi = steps
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            val candidate = (lower + mid * step).coerceAtMost(upper)
            if (measureWidthPx(candidate) <= maxWidthPx) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return AdaptiveTextFit(
            fontSizeSp = (lower + lo * step).coerceIn(lower, upper),
            wrap = false,
        )
    }

    /**
     * Allocates horizontal weights and a shared target font size for a multi-button row.
     *
     * - If all buttons fit on a single line at `maxFontSp` with equal widths, keeps equal weights.
     * - Otherwise redistributes spare space from short buttons to longer ones (while guaranteeing a
     *   minimum clickable floor for every button) and computes a uniform single-line font size for
     *   all buttons that can stay on one line above `minFontSp`.
     */
    fun allocateRow(
        labels: List<String>,
        totalRowWidthPx: Float,
        gapPx: Float,
        horizontalPaddingPerButtonPx: Float,
        maxFontSp: Float,
        minFontSp: Float = DEFAULT_MIN_FONT_SP,
        stepSp: Float = DEFAULT_STEP_SP,
        safetyPx: Float = 2f,
        measureWidthPx: (String, Float) -> Float,
    ): ButtonRowAllocation {
        val count = labels.size
        if (count <= 0) {
            return ButtonRowAllocation(emptyList(), maxFontSp)
        }
        if (count == 1) {
            val singleTextWidth = (totalRowWidthPx - horizontalPaddingPerButtonPx).coerceAtLeast(1f)
            val fit = resolveFit(singleTextWidth, maxFontSp, minFontSp, stepSp) { sp ->
                measureWidthPx(labels[0], sp)
            }
            return ButtonRowAllocation(listOf(1f), fit.fontSizeSp)
        }

        val buttonsWidthPx = (totalRowWidthPx - gapPx * (count - 1)).coerceAtLeast(count.toFloat())
        val equalSlotPx = buttonsWidthPx / count
        val equalTextWidthPx = (equalSlotPx - horizontalPaddingPerButtonPx).coerceAtLeast(1f)
        val maxWidths = labels.map { measureWidthPx(it, maxFontSp) }

        if (maxWidths.all { it + safetyPx <= equalTextWidthPx }) {
            return ButtonRowAllocation(List(count) { 1f }, maxFontSp)
        }

        val minFraction = when (count) {
            2 -> 0.34f
            3 -> 0.24f
            else -> (0.80f / count).coerceAtLeast(0.15f)
        }
        val minSlotPx = (buttonsWidthPx * minFraction).coerceAtMost(equalSlotPx)
        val naturalSlots = maxWidths.map { it + horizontalPaddingPerButtonPx + safetyPx }
        val baseSlots = naturalSlots.map { maxOf(it, minSlotPx) }
        val baseSum = baseSlots.sum()

        val allocatedSlots = if (baseSum <= buttonsWidthPx) {
            val slackPerButton = (buttonsWidthPx - baseSum) / count
            baseSlots.map { it + slackPerButton }
        } else {
            val remainingPool = (buttonsWidthPx - minSlotPx * count).coerceAtLeast(0f)
            val excesses = naturalSlots.map { (it - minSlotPx).coerceAtLeast(0f) }
            val excessSum = excesses.sum()
            if (excessSum > 0f) {
                excesses.map { minSlotPx + remainingPool * (it / excessSum) }
            } else {
                List(count) { equalSlotPx }
            }
        }

        val fits = labels.mapIndexed { idx, label ->
            val availTextPx = (allocatedSlots[idx] - horizontalPaddingPerButtonPx - safetyPx).coerceAtLeast(1f)
            resolveFit(availTextPx, maxFontSp, minFontSp, stepSp) { sp ->
                measureWidthPx(label, sp)
            }
        }
        val singleLineFits = fits.filterNot { it.wrap }
        val sharedFontSizeSp = if (singleLineFits.isNotEmpty()) {
            singleLineFits.minOf { it.fontSizeSp }
        } else {
            minFontSp.coerceAtMost(maxFontSp)
        }

        return ButtonRowAllocation(
            weights = allocatedSlots.map { (it / buttonsWidthPx).coerceAtLeast(0.01f) },
            sharedFontSizeSp = sharedFontSizeSp,
        )
    }
}

@Composable
internal fun rememberButtonRowAllocation(
    labels: List<String>,
    rowWidthPx: Float,
    gap: Dp,
    horizontalPadding: Dp,
    maxFontSp: Float,
    minFontSp: Float = AdaptiveButtonTextMath.DEFAULT_MIN_FONT_SP,
    style: TextStyle = MiuixTheme.textStyles.button,
): ButtonRowAllocation {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val gapPx = with(density) { gap.toPx() }
    val padPerButtonPx = with(density) { (horizontalPadding * 2).toPx() }
    return remember(labels, rowWidthPx, gapPx, padPerButtonPx, maxFontSp, minFontSp, style, density, textMeasurer) {
        AdaptiveButtonTextMath.allocateRow(
            labels = labels,
            totalRowWidthPx = rowWidthPx,
            gapPx = gapPx,
            horizontalPaddingPerButtonPx = padPerButtonPx,
            maxFontSp = maxFontSp,
            minFontSp = minFontSp,
        ) { label, candidateSp ->
            textMeasurer.measure(
                text = label,
                style = style.copy(fontSize = candidateSp.sp),
                maxLines = 1,
                softWrap = false,
            ).size.width.toFloat()
        }
    }
}

/**
 * Single-pass auto-sizing button label. Shrinks smoothly down to [minFontSize] to avoid wrapping
 * awkwardly (such as a single trailing CJK character dropping to line 2), and only wraps up to
 * [fallbackMaxLines] when even [minFontSize] overflows.
 */
@Composable
internal fun AutoFitButtonText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    style: TextStyle = MiuixTheme.textStyles.button,
    maxFontSize: TextUnit = MirageType.BODY.sp,
    minFontSize: TextUnit = AdaptiveButtonTextMath.DEFAULT_MIN_FONT_SP.sp,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign = TextAlign.Center,
    fallbackMaxLines: Int = 2,
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val resolvedWeight = fontWeight ?: style.fontWeight
    val baseStyle = remember(style, resolvedWeight) {
        style.copy(fontWeight = resolvedWeight)
    }
    val maxSp = if (maxFontSize.isSp) maxFontSize.value else MirageType.BODY
    val defaultMinSp = AdaptiveButtonTextMath.DEFAULT_MIN_FONT_SP
    val minSp = (if (minFontSize.isSp) minFontSize.value else defaultMinSp)
        .coerceAtMost(maxSp)

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val availableWidthPx = if (constraints.hasBoundedWidth) {
            constraints.maxWidth.toFloat()
        } else {
            Float.POSITIVE_INFINITY
        }
        val fit = remember(text, availableWidthPx, maxSp, minSp, baseStyle, density, textMeasurer) {
            AdaptiveButtonTextMath.resolveFit(
                maxWidthPx = availableWidthPx,
                maxFontSp = maxSp,
                minFontSp = minSp,
            ) { candidateSp ->
                textMeasurer.measure(
                    text = text,
                    style = baseStyle.copy(fontSize = candidateSp.sp),
                    maxLines = 1,
                    softWrap = false,
                ).size.width.toFloat()
            }
        }
        val allowWrap = fit.wrap && fallbackMaxLines > 1
        Text(
            text = text,
            color = color,
            style = baseStyle,
            fontSize = fit.fontSizeSp.sp,
            lineHeight = if (allowWrap) (fit.fontSizeSp * 1.2f).sp else TextUnit.Unspecified,
            fontWeight = resolvedWeight,
            textAlign = textAlign,
            maxLines = if (allowWrap) fallbackMaxLines else 1,
            softWrap = allowWrap,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
