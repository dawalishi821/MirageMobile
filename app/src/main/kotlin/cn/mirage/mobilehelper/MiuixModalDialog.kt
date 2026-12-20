package cn.mirage.mobilehelper

import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Shared Compose-backed modal dialog host that enforces host-activity lifecycle dismissal,
 * `FLAG_SECURE` propagation, smooth scrim + spring enter/exit transitions, and detached-window guards.
 */
internal abstract class MiuixModalDialog(
    protected val activity: ComponentActivity,
    private val dimAmount: Float = 0.37f,
    private val horizontalPadding: Dp = 20.dp,
    private val resizeForIme: Boolean = false,
) : ComponentDialog(activity) {
    protected var actionConsumed = false

    private val secure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    private val visibleState = MutableTransitionState(false)
    private var cancelOnTouchOutside by mutableStateOf(true)
    private var dismissing by mutableStateOf(false)
    private val dismissFallback = Runnable {
        if (dismissing) {
            dismissImmediately()
        }
    }

    private val hostObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            dismissImmediately()
        }
    }

    protected open val useDarkTheme: Boolean
        get() = false

    override fun setCanceledOnTouchOutside(cancel: Boolean) {
        cancelOnTouchOutside = cancel
        super.setCanceledOnTouchOutside(cancel)
    }

    override fun setCancelable(flag: Boolean) {
        if (!flag) {
            cancelOnTouchOutside = false
        }
        super.setCancelable(flag)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.apply {
            setBackgroundDrawable(AndroidColor.TRANSPARENT.toDrawable())
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setWindowAnimations(0)
            configureEdgeToEdge(this)
            if (resizeForIme) {
                enableLegacyImeResize(this)
            }
            if (secure) {
                addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        setContentView(
            ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    MirageTheme(useDarkTheme) {
                        val reduceMotion = MirageMotion.rememberReduceMotion()
                        val exitMs = if (reduceMotion) 0 else EXIT_DURATION_MS
                        val transition = rememberTransition(visibleState, label = "modalDialog")
                        val scrimAlpha by transition.animateFloat(
                            transitionSpec = {
                                val durationMs = when {
                                    reduceMotion -> 0
                                    targetState -> 190
                                    else -> exitMs
                                }
                                tween(durationMillis = durationMs, easing = FastOutSlowInEasing)
                            },
                            label = "modalScrimAlpha",
                        ) { shown ->
                            if (shown) dimAmount else 0f
                        }

                        LaunchedEffect(
                            dismissing,
                            visibleState.isIdle,
                            visibleState.currentState,
                            visibleState.targetState,
                        ) {
                            if (dismissing && visibleState.isIdle
                                && !visibleState.currentState && !visibleState.targetState
                            ) {
                                dismissImmediately()
                            }
                        }

                        val contentAreaModifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = scrimAlpha))
                            .pointerInput(cancelOnTouchOutside) {
                                detectTapGestures {
                                    if (cancelOnTouchOutside && !dismissing) {
                                        cancel()
                                    }
                                }
                            }
                            .systemBarsPadding()
                            .displayCutoutPadding()
                            .let { mod -> if (resizeForIme) mod.imePadding() else mod }
                            .padding(horizontal = horizontalPadding, vertical = 12.dp)

                        Box(
                            modifier = contentAreaModifier,
                            contentAlignment = Alignment.Center,
                        ) {
                            transition.AnimatedVisibility(
                                visible = { it },
                                enter = scaleIn(
                                    initialScale = 0.88f,
                                    animationSpec = MirageMotion.bouncySpring(reduceMotion),
                                ) + slideInVertically(
                                    animationSpec = MirageMotion.bouncySpring<IntOffset>(reduceMotion),
                                    initialOffsetY = { it / 14 },
                                ) + fadeIn(animationSpec = MirageMotion.fadeTween(reduceMotion, 160)),
                                exit = scaleOut(
                                    targetScale = 0.92f,
                                    animationSpec = tween(durationMillis = exitMs, easing = FastOutSlowInEasing),
                                ) + slideOutVertically(
                                    animationSpec = tween(durationMillis = exitMs, easing = FastOutSlowInEasing),
                                    targetOffsetY = { it / 18 },
                                ) + fadeOut(
                                    animationSpec = tween(durationMillis = exitMs, easing = FastOutSlowInEasing),
                                ),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .wrapContentSize()
                                        .pointerInput(Unit) {
                                            detectTapGestures {
                                                // Consume non-control taps inside the card so the scrim stays quiet.
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    ModalContent()
                                }
                            }
                        }
                    }
                }
            },
        )
    }

    override fun show() {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }
        actionConsumed = false
        dismissing = false
        window?.decorView?.removeCallbacks(dismissFallback)
        visibleState.targetState = true
        try {
            super.show()
        } catch (_: WindowManager.BadTokenException) {
            return
        }
        activity.lifecycle.addObserver(hostObserver)
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    override fun dismiss() {
        if (!isShowing) {
            activity.lifecycle.removeObserver(hostObserver)
            return
        }
        if (dismissing) {
            return
        }
        if (activity.isFinishing || activity.isDestroyed || MirageViewMotion.isReduceMotion(context)) {
            dismissImmediately()
            return
        }
        dismissing = true
        visibleState.targetState = false
        val decor = window?.decorView
        if (decor != null) {
            decor.removeCallbacks(dismissFallback)
            decor.postDelayed(dismissFallback, EXIT_FAILSAFE_MS)
        } else {
            dismissImmediately()
        }
    }

    private fun dismissImmediately() {
        window?.decorView?.removeCallbacks(dismissFallback)
        dismissing = false
        visibleState.targetState = false
        activity.lifecycle.removeObserver(hostObserver)
        try {
            super.dismiss()
        } catch (_: IllegalArgumentException) {
            // Window may already be detached during configuration change or finish.
        }
    }

    @Composable
    protected abstract fun ModalContent()

    @Suppress("DEPRECATION")
    private fun configureEdgeToEdge(window: Window) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = AndroidColor.TRANSPARENT
        window.navigationBarColor = AndroidColor.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
    }

    // Legacy dialog resizing remains necessary on API 29 where IME insets are not dispatched to dialogs.
    @Suppress("DEPRECATION")
    private fun enableLegacyImeResize(window: Window) {
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    companion object {
        private const val EXIT_DURATION_MS = 165
        private const val EXIT_FAILSAFE_MS = 340L
    }
}
