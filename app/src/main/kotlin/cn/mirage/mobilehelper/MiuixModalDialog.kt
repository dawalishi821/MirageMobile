package cn.mirage.mobilehelper

import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Shared Compose-backed modal dialog host that enforces host-activity lifecycle dismissal,
 * `FLAG_SECURE` propagation, dim styling, and detached-window exception guards.
 */
internal abstract class MiuixModalDialog(
    protected val activity: ComponentActivity,
    private val dimAmount: Float = 0.37f,
    private val horizontalPadding: Dp = 20.dp,
    private val resizeForIme: Boolean = false,
) : ComponentDialog(activity) {
    protected var actionConsumed = false

    private val secure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private val hostObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            dismiss()
        }
    }

    protected open val useDarkTheme: Boolean
        get() = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.apply {
            setBackgroundDrawable(AndroidColor.TRANSPARENT.toDrawable())
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(dimAmount)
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
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadding, vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ModalContent()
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
        try {
            super.show()
        } catch (_: WindowManager.BadTokenException) {
            return
        }
        activity.lifecycle.addObserver(hostObserver)
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
    }

    override fun dismiss() {
        activity.lifecycle.removeObserver(hostObserver)
        try {
            super.dismiss()
        } catch (_: IllegalArgumentException) {
            // Window may already be detached during configuration change or finish.
        }
    }

    @Composable
    protected abstract fun ModalContent()

    // Legacy dialog resizing remains necessary on API 29; the content is not edge-to-edge.
    @Suppress("DEPRECATION")
    private fun enableLegacyImeResize(window: Window) {
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
}
