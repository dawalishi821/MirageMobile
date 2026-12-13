package cn.mirage.mobilehelper

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiPolishAndGuideTest {
    @Test
    fun paginationJumpRowStaysStableAcrossPagesInPhonePortrait() {
        val portraitWidths = listOf(344.dp, 376.dp, 396.dp, 414.dp)
        for (maxWidth in portraitWidths) {
            val wide = maxWidth >= 386.dp
            val gap = 4.dp
            val innerPadding = 8.dp
            val arrowWidth = if (wide) 48.dp else 40.dp
            val chipWidth = if (wide) 44.dp else 42.dp
            val ellipsisWidth = 18.dp
            val available = maxWidth - (arrowWidth + innerPadding) * 2 - gap
            val jumpWidth = 105.dp

            val initialLoad = PaginationLayout.compute(
                pages = PageWindow.of(1, 1),
                hasInput = true,
                available = available,
                jumpWidth = jumpWidth,
                chipWidth = chipWidth,
                ellipsisWidth = ellipsisWidth,
                gap = gap,
            )
            assertTrue("Portrait maxWidth=$maxWidth should start on 2 rows", initialLoad.jumpOnNewRow)

            for (page in listOf(1, 2, 3, 4, 5, 50, 98, 99, 100)) {
                val res = PaginationLayout.compute(
                    pages = PageWindow.of(page, 100),
                    hasInput = true,
                    available = available,
                    jumpWidth = jumpWidth,
                    chipWidth = chipWidth,
                    ellipsisWidth = ellipsisWidth,
                    gap = gap,
                )
                assertEquals(
                    "jumpOnNewRow must remain invariant across pages on maxWidth=$maxWidth (page=$page)",
                    initialLoad.jumpOnNewRow,
                    res.jumpOnNewRow,
                )
            }
        }
    }

    @Test
    fun paginationUsesSingleRowOnWideScreensAndWithoutInput() {
        val wideAvailable = 540.dp
        val wideLayout = PaginationLayout.compute(
            pages = PageWindow.of(4, 1000),
            hasInput = true,
            available = wideAvailable,
            jumpWidth = 115.dp,
            chipWidth = 44.dp,
            ellipsisWidth = 18.dp,
            gap = 4.dp,
        )
        assertFalse(wideLayout.jumpOnNewRow)

        val noInputLayout = PaginationLayout.compute(
            pages = PageWindow.of(1, 10),
            hasInput = false,
            available = 220.dp,
            jumpWidth = 115.dp,
            chipWidth = 38.dp,
            ellipsisWidth = 18.dp,
            gap = 4.dp,
        )
        assertFalse(noInputLayout.jumpOnNewRow)
    }

    @Test
    fun adaptiveTextShrinksBeforeWrapping() {
        // Synthetic monospace measure: each char = fontSizeSp pixels wide.
        val label = "不同意，仅用本地功能" // 10 chars
        val measure: (Float) -> Float = { sp -> label.length * sp }

        val plentyRoom = AdaptiveButtonTextMath.resolveFit(200f, maxFontSp = 16f, measureWidthPx = measure)
        assertEquals(16f, plentyRoom.fontSizeSp, 0.01f)
        assertFalse(plentyRoom.wrap)

        val tightPortrait = AdaptiveButtonTextMath.resolveFit(132f, maxFontSp = 16f, measureWidthPx = measure)
        assertEquals(13f, tightPortrait.fontSizeSp, 0.01f)
        assertFalse("Should shrink instead of wrapping when >= 11sp fits", tightPortrait.wrap)

        val extremelyNarrow = AdaptiveButtonTextMath.resolveFit(
            maxWidthPx = 90f,
            maxFontSp = 16f,
            minFontSp = 11f,
            measureWidthPx = measure,
        )
        assertEquals(11f, extremelyNarrow.fontSizeSp, 0.01f)
        assertTrue("Should only wrap once minFontSp still overflows", extremelyNarrow.wrap)
    }

    @Test
    fun dialogRowKeepsEqualWeightsWhenShortLabelsFit() {
        val measure: (String, Float) -> Float = { text, sp -> text.length * sp }
        val alloc = AdaptiveButtonTextMath.allocateRow(
            labels = listOf("取消", "确定"),
            totalRowWidthPx = 284f,
            gapPx = 8f,
            horizontalPaddingPerButtonPx = 12f,
            maxFontSp = 16f,
            measureWidthPx = measure,
        )
        assertEquals(listOf(1f, 1f), alloc.weights)
        assertEquals(16f, alloc.sharedFontSizeSp, 0.01f)
    }

    @Test
    fun dialogRowRedistributesWidthForConsentAndUpdaterDialogs() {
        val measure: (String, Float) -> Float = { text, sp -> text.length * sp }

        // First-launch consent dialog on 360dp phone (~284dp inner row width)
        val consent = AdaptiveButtonTextMath.allocateRow(
            labels = listOf("不同意，仅用本地功能", "同意并启用"),
            totalRowWidthPx = 284f,
            gapPx = 8f,
            horizontalPaddingPerButtonPx = 12f,
            maxFontSp = 16f,
            measureWidthPx = measure,
        )
        assertEquals(2, consent.weights.size)
        assertTrue("Longer negative button should receive more weight", consent.weights[0] > consent.weights[1])
        assertTrue("Shorter positive button must keep clickable floor", consent.weights[1] >= 0.34f)
        assertTrue("Should keep comfortable single-line font size", consent.sharedFontSizeSp >= 14f)

        // 3-button update dialog on 360dp phone
        val updater = AdaptiveButtonTextMath.allocateRow(
            labels = listOf("浏览器下载", "稍后", "下载并安装"),
            totalRowWidthPx = 284f,
            gapPx = 8f,
            horizontalPaddingPerButtonPx = 12f,
            maxFontSp = 16f,
            measureWidthPx = measure,
        )
        assertEquals(3, updater.weights.size)
        assertTrue(
            "Longer side buttons should get more width than 2-char middle button",
            updater.weights[0] > updater.weights[1],
        )
        assertTrue(updater.weights[2] > updater.weights[1])
        assertTrue("Middle button must keep minimum clickable floor", updater.weights[1] >= 0.24f)
        assertEquals(16f, updater.sharedFontSizeSp, 0.01f)
    }

    @Test
    fun batteryOptimizationLaunchPromptEligibility() {
        assertFalse(BatteryOptimizationGuide.shouldPromptOnLaunch(false, false, false))
        assertTrue(BatteryOptimizationGuide.shouldPromptOnLaunch(true, false, false))
        assertFalse(BatteryOptimizationGuide.shouldPromptOnLaunch(true, true, false))
        assertFalse(BatteryOptimizationGuide.shouldPromptOnLaunch(true, false, true))
    }

    @Test
    fun magicOsBlurGuideDetectionAndState() {
        assertTrue(MagicOsBlurGuide.isMagicOsDevice("HONOR", "HONOR"))
        assertTrue(MagicOsBlurGuide.isMagicOsDevice("huawei", "honor"))
        assertFalse(MagicOsBlurGuide.isMagicOsDevice("vivo", "iQOO"))
        assertFalse(MagicOsBlurGuide.isMagicOsDevice("Xiaomi", "Redmi"))
        assertFalse(MagicOsBlurGuide.isMagicOsDevice(null, null))

        assertEquals(MagicOsBlurGuide.State.UNSUPPORTED, MagicOsBlurGuide.resolveState(false, 2, 0))
        assertEquals(MagicOsBlurGuide.State.UNSUPPORTED, MagicOsBlurGuide.resolveState(true, 0, 0))
        assertEquals(MagicOsBlurGuide.State.UNSUPPORTED, MagicOsBlurGuide.resolveState(true, 1, 1))
        assertEquals(MagicOsBlurGuide.State.DISABLED, MagicOsBlurGuide.resolveState(true, 2, 0))
        assertEquals(MagicOsBlurGuide.State.DISABLED, MagicOsBlurGuide.resolveState(true, 2, -1))
        assertEquals(MagicOsBlurGuide.State.ENABLED, MagicOsBlurGuide.resolveState(true, 2, 1))
        assertEquals(MagicOsBlurGuide.State.DISABLED, MagicOsBlurGuide.resolveState(true, -1, 0))
        assertEquals(MagicOsBlurGuide.State.ENABLED, MagicOsBlurGuide.resolveState(true, -1, 1))
        assertEquals(MagicOsBlurGuide.State.UNSUPPORTED, MagicOsBlurGuide.resolveState(true, -1, -1))

        assertFalse(MagicOsBlurGuide.shouldPromptOnLaunch(false, MagicOsBlurGuide.State.DISABLED, false))
        assertFalse(MagicOsBlurGuide.shouldPromptOnLaunch(true, MagicOsBlurGuide.State.UNSUPPORTED, false))
        assertFalse(MagicOsBlurGuide.shouldPromptOnLaunch(true, MagicOsBlurGuide.State.ENABLED, false))
        assertFalse(MagicOsBlurGuide.shouldPromptOnLaunch(true, MagicOsBlurGuide.State.DISABLED, true))
        assertTrue(MagicOsBlurGuide.shouldPromptOnLaunch(true, MagicOsBlurGuide.State.DISABLED, false))
    }

    @Test
    fun originOsBlurGuideLaunchPromptEligibility() {
        assertFalse(OriginOsBlurGuide.shouldPromptOnLaunch(false, true, false, false))
        assertFalse(OriginOsBlurGuide.shouldPromptOnLaunch(true, false, false, false))
        assertFalse(OriginOsBlurGuide.shouldPromptOnLaunch(true, true, true, false))
        assertFalse(OriginOsBlurGuide.shouldPromptOnLaunch(true, true, false, true))
        assertTrue(OriginOsBlurGuide.shouldPromptOnLaunch(true, true, false, false))
    }
}
