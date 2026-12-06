package cn.mirage.mobilehelper

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Shared accessible scrub slider supporting touch dragging, D-pad/keyboard stepping, and
 * talkback progress actions while delegating track visuals to Miuix [Slider].
 */
@Composable
internal fun MiuixScrubSlider(
    progress: Float,
    enabled: Boolean,
    label: String,
    keyStep: Float,
    onProgressPreview: (Float) -> Unit,
    modifier: Modifier = Modifier,
    touchHeight: Dp = 44.dp,
    trackHeight: Dp = 8.dp,
    requireUnconsumedDown: Boolean = true,
    onScrubStart: () -> Unit = {},
    onProgressCommit: (Float) -> Unit = onProgressPreview,
    onScrubCancel: () -> Unit = {},
) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = modifier
            .height(touchHeight)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                if (enabled) {
                    setProgress { target ->
                        onProgressCommit(target.coerceIn(0f, 1f))
                        true
                    }
                } else {
                    disabled()
                }
            }
            .onKeyEvent {
                val delta = when (it.key) {
                    Key.DirectionLeft -> -keyStep
                    Key.DirectionRight -> keyStep
                    else -> return@onKeyEvent false
                }
                if (!enabled) return@onKeyEvent false
                if (it.type == KeyEventType.KeyDown) {
                    onProgressCommit((progress + delta).coerceIn(0f, 1f))
                }
                true
            }
            .focusable(enabled)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = requireUnconsumedDown)
                    var target = (down.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    var released = false
                    down.consume()
                    onScrubStart()
                    try {
                        onProgressPreview(target)
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            if (change == null || (requireUnconsumedDown && change.isConsumed)) break
                            target = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            change.consume()
                            if (!change.pressed) {
                                released = true
                                break
                            }
                            onProgressPreview(target)
                        }
                    } finally {
                        if (released) onProgressCommit(target) else onScrubCancel()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Slider(
            progress = progress,
            onProgressChange = {},
            enabled = false,
            effect = true,
            height = trackHeight,
            colors = SliderDefaults.sliderColors(
                disabledForegroundColor = if (enabled) colors.primary else colors.disabledPrimarySlider,
            ),
        )
    }
}
