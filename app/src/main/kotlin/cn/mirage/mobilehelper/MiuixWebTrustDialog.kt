package cn.mirage.mobilehelper

import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

/**
 * Security confirmation dialog shown before opening, applying, or baking an untrusted Web wallpaper.
 * Locks "Trust & Continue" and "Continue Once" for 5 seconds while keeping "Cancel" immediately available.
 */
internal class MiuixWebTrustDialog(
    activity: ComponentActivity,
    private val wallpaperTitle: String?,
    private val onTrustAndContinue: Runnable,
    private val onContinueOnce: Runnable,
) : MiuixModalDialog(activity = activity, dimAmount = 0.42f, horizontalPadding = 18.dp, resizeForIme = false) {

    init {
        setCanceledOnTouchOutside(false)
    }

    private fun consumeAndRun(action: Runnable) {
        if (actionConsumed) return
        actionConsumed = true
        dismiss()
        action.run()
    }

    @Composable
    override fun ModalContent() {
        val colors = MiuixTheme.colorScheme
        val warningRed = colorResource(R.color.mirage_danger_fill)
        var secondsLeft by remember { mutableIntStateOf(COUNTDOWN_SECONDS) }
        LaunchedEffect(Unit) {
            while (secondsLeft > 0) {
                delay(1_000L)
                secondsLeft -= 1
            }
        }
        val ready = secondsLeft == 0
        val displayTitle = wallpaperTitle.orEmpty().trim().ifEmpty {
            AppLocale.tr("未命名网页壁纸", "Untitled Web Wallpaper")
        }
        val countdownText = when {
            secondsLeft > 1 -> AppLocale.trf("请等待 %d 秒。", "Please wait %d seconds.", secondsLeft)
            secondsLeft == 1 -> AppLocale.tr("请等待 1 秒。", "Please wait 1 second.")
            else -> AppLocale.tr("确认来源可信后可继续操作。", "You may continue if you trust the source.")
        }

        Surface(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth(),
            color = colors.surfaceVariant,
            shape = SmoothRoundedCornerShape(24.dp),
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(
                    text = AppLocale.tr("正在打开网页类壁纸", "Opening Web Wallpaper"),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .semantics { heading() },
                    color = colors.onSurface,
                    fontSize = MirageType.TITLE.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    WarningTriangleIcon(
                        triangleColor = warningRed,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = AppLocale.tr(
                                "你即将把以下网页类壁纸作为壁纸运行：",
                                "You are about to run the following web wallpaper:",
                            ),
                            color = colors.onSurface,
                            fontSize = MirageType.SUBHEAD.sp,
                            lineHeight = 20.sp,
                        )
                        Text(
                            text = displayTitle,
                            color = colors.onSurface,
                            fontSize = MirageType.BODY.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 22.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = AppLocale.tr(
                                "Mirage 无法控制该壁纸的行为，网页壁纸可能包含可执行脚本。请确认它来自可信来源后再继续。",
                                "Mirage cannot control this wallpaper's behavior. Web wallpapers may contain " +
                                    "executable scripts. Make sure it comes from a trusted source before continuing.",
                            ),
                            color = colors.onSurfaceSecondary,
                            fontSize = MirageType.SUBHEAD.sp,
                            lineHeight = 20.sp,
                        )
                        Text(
                            text = countdownText,
                            modifier = if (ready) {
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                            } else {
                                Modifier
                            },
                            color = if (ready) colors.onSurfaceSecondary else colors.onSurface,
                            fontSize = MirageType.SUBHEAD.sp,
                            fontWeight = if (ready) FontWeight.Normal else FontWeight.Medium,
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { consumeAndRun(onTrustAndContinue) },
                        enabled = ready,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 46.dp),
                        cornerRadius = 14.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
                        colors = ButtonDefaults.buttonColors(
                            color = warningRed,
                            disabledColor = warningRed.copy(alpha = 0.36f),
                        ),
                    ) {
                        AutoFitButtonText(
                            text = AppLocale.tr("信任并继续", "Trust & Continue"),
                            color = if (ready) Color.White else Color.White.copy(alpha = 0.72f),
                            maxFontSize = MirageType.BODY.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { consumeAndRun(onContinueOnce) },
                            enabled = ready,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp),
                            cornerRadius = 14.dp,
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                color = colors.secondaryVariant,
                                disabledColor = colors.secondaryVariant.copy(alpha = 0.52f),
                            ),
                        ) {
                            AutoFitButtonText(
                                text = AppLocale.tr("仅本次继续", "Continue Once"),
                                color = if (ready) {
                                    colors.onSecondaryVariant
                                } else {
                                    colors.onSecondaryVariant.copy(alpha = 0.42f)
                                },
                                maxFontSize = MirageType.SUBHEAD.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Button(
                            onClick = { dismiss() },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp),
                            cornerRadius = 14.dp,
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                color = colors.secondaryVariant,
                            ),
                        ) {
                            AutoFitButtonText(
                                text = AppLocale.tr("取消", "Cancel"),
                                color = colors.onSecondaryVariant,
                                maxFontSize = MirageType.SUBHEAD.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun WarningTriangleIcon(
        triangleColor: Color,
        modifier: Modifier = Modifier,
    ) {
        val path = remember { Path() }
        Canvas(modifier.size(52.dp)) {
            val w = size.width
            val h = size.height
            val cornerStroke = 6.dp.toPx()
            path.reset()
            path.moveTo(w * 0.50f, h * 0.14f)
            path.lineTo(w * 0.88f, h * 0.84f)
            path.lineTo(w * 0.12f, h * 0.84f)
            path.close()
            drawPath(
                path = path,
                color = triangleColor,
                style = Stroke(
                    width = cornerStroke,
                    join = StrokeJoin.Round,
                    cap = StrokeCap.Round,
                ),
            )
            drawPath(path = path, color = triangleColor, style = Fill)

            val barStroke = 4.2.dp.toPx()
            drawLine(
                color = Color.White,
                start = Offset(w * 0.50f, h * 0.36f),
                end = Offset(w * 0.50f, h * 0.58f),
                strokeWidth = barStroke,
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = Color.White,
                radius = 2.6.dp.toPx(),
                center = Offset(w * 0.50f, h * 0.72f),
            )
        }
    }

    companion object {
        private const val COUNTDOWN_SECONDS = 5
    }
}
