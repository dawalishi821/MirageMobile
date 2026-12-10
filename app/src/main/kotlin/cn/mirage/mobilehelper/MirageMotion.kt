package cn.mirage.mobilehelper

import android.provider.Settings
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext

/**
 * Unified HyperOS-inspired silky + tasteful Q-bouncy motion curves and Compose helpers.
 * All specs degrade cleanly to instant transitions when system animator duration scale is 0.
 */
internal object MirageMotion {
    const val BOUNCY_DAMPING = 0.65f
    const val BOUNCY_STIFFNESS = 460f

    const val SNAPPY_DAMPING = 0.78f
    const val SNAPPY_STIFFNESS = 500f

    const val SILKY_DAMPING = 0.92f
    const val SILKY_STIFFNESS = 360f

    private const val COLOR_MS = 190
    private const val FADE_MS = 170

    @Composable
    fun rememberReduceMotion(): Boolean {
        val context = LocalContext.current
        return remember(context) {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }
    }

    fun <T> bouncySpring(
        reduceMotion: Boolean,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reduceMotion) {
        snap()
    } else {
        spring(
            dampingRatio = BOUNCY_DAMPING,
            stiffness = BOUNCY_STIFFNESS,
            visibilityThreshold = visibilityThreshold,
        )
    }

    fun <T> snappySpring(
        reduceMotion: Boolean,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reduceMotion) {
        snap()
    } else {
        spring(
            dampingRatio = SNAPPY_DAMPING,
            stiffness = SNAPPY_STIFFNESS,
            visibilityThreshold = visibilityThreshold,
        )
    }

    fun <T> silkySpring(
        reduceMotion: Boolean,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reduceMotion) {
        snap()
    } else {
        spring(
            dampingRatio = SILKY_DAMPING,
            stiffness = SILKY_STIFFNESS,
            visibilityThreshold = visibilityThreshold,
        )
    }

    fun <T> colorTween(reduceMotion: Boolean): FiniteAnimationSpec<T> = if (reduceMotion) {
        snap()
    } else {
        tween(durationMillis = COLOR_MS, easing = FastOutSlowInEasing)
    }

    fun <T> fadeTween(reduceMotion: Boolean, durationMs: Int = FADE_MS): FiniteAnimationSpec<T> = if (reduceMotion) {
        snap()
    } else {
        tween(durationMillis = durationMs, easing = FastOutSlowInEasing)
    }
}

/**
 * Adds a tactile Q-bouncy press scale to any clickable or selectable Compose surface
 * without intercepting or duplicating pointer events.
 */
@Composable
internal fun Modifier.miragePressScale(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.94f,
): Modifier {
    val reduceMotion = MirageMotion.rememberReduceMotion()
    val pressed by interactionSource.collectIsPressedAsState()
    val target = if (enabled && pressed) pressedScale else 1f
    val scale by animateFloatAsState(
        targetValue = target,
        animationSpec = MirageMotion.bouncySpring(reduceMotion, visibilityThreshold = 0.001f),
        label = "miragePressScale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
