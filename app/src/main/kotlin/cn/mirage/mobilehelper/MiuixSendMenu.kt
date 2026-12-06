package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

/**
 * Two-section direct send target menu (Mirage Peer Sync & Official Wallpaper Engine MPKG).
 * Only sections with online/connected paired devices are passed in; tapping any target sends right away.
 */
@SuppressLint("ViewConstructor")
internal class MiuixSendMenu(
    activity: ComponentActivity,
    private val sections: List<Section>,
) : MiuixView(activity) {

    internal data class Target(
        val label: String,
        val subtitle: String?,
        val desktop: Boolean,
        val onClick: Runnable,
    )

    internal data class Section(
        val header: String,
        val targets: List<Target>,
    )

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        Column(Modifier.fillMaxWidth()) {
            sections.forEachIndexed { sectionIndex, section ->
                if (sectionIndex > 0) {
                    Spacer(Modifier.height(6.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(10.dp))
                }
                Text(
                    text = section.header,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    color = colors.onSurfaceSecondary,
                    fontSize = MirageType.SUBHEAD.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                section.targets.forEach { target ->
                    TargetRow(target, colors.onSurface, colors.onSurfaceSecondary)
                }
            }
        }
    }

    @Composable
    private fun TargetRow(
        target: Target,
        foreground: Color,
        secondary: Color,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SmoothRoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = target.onClick::run)
                .heightIn(min = 48.dp)
                .padding(horizontal = 6.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DeviceIcon(target.desktop, foreground)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = target.label,
                    color = foreground,
                    fontSize = MirageType.BODY.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!target.subtitle.isNullOrEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = target.subtitle,
                        color = secondary,
                        fontSize = MirageType.CAPTION.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    @Composable
    private fun DeviceIcon(desktop: Boolean, color: Color) {
        Canvas(Modifier.size(20.dp)) {
            val w = size.width
            val h = size.height
            val stroke = 1.6.dp.toPx()
            val strokeStyle = Stroke(width = stroke, cap = StrokeCap.Round)
            if (desktop) {
                val screenW = w * 0.72f
                val screenH = h * 0.48f
                drawRoundRect(
                    color = color,
                    topLeft = Offset((w - screenW) / 2f, h * 0.18f),
                    size = Size(screenW, screenH),
                    cornerRadius = CornerRadius(2.2.dp.toPx(), 2.2.dp.toPx()),
                    style = strokeStyle,
                )
                drawLine(
                    color = color,
                    start = Offset(w * 0.08f, h * 0.78f),
                    end = Offset(w * 0.92f, h * 0.78f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            } else {
                val bodyW = w * 0.52f
                val bodyH = h * 0.80f
                val left = (w - bodyW) / 2f
                val top = (h - bodyH) / 2f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(left, top),
                    size = Size(bodyW, bodyH),
                    cornerRadius = CornerRadius(2.4.dp.toPx(), 2.4.dp.toPx()),
                    style = strokeStyle,
                )
                drawLine(
                    color = color,
                    start = Offset(w * 0.42f, top + bodyH - 3.dp.toPx()),
                    end = Offset(w * 0.58f, top + bodyH - 3.dp.toPx()),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
