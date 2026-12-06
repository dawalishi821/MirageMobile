package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.IntConsumer
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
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
            val available = maxWidth - (arrowWidth + innerPadding) * 2 - gap
            val jumpWidth = inputWidth + totalWidth + 13.dp + gap * 3
            val pageOptions = remember(pages) {
                (pages.localPageCount downTo 1).map(pages::entries)
            }
            fun entriesWidth(entries: List<Int?>): Dp = entries.fold(0.dp) { width, page ->
                width + (if (page == null) ellipsisWidth else chipWidth) + gap
            }
            val preferred = pageOptions.firstOrNull { entriesWidth(it) <= available } ?: pageOptions.last()
            val jumpOnNewRow = input != null && entriesWidth(preferred) + jumpWidth > available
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
                        Arrow(true, previousEnabled, onPrevious::run, Modifier.width(arrowWidth))
                        if (input != null) {
                            for (number in preferred) {
                                if (number == null) {
                                    Text("…", Modifier.width(ellipsisWidth), color = colors.onSurfaceSecondary,
                                        textAlign = TextAlign.Center, fontSize = MirageType.SUBHEAD.sp)
                                } else {
                                    PageChip(number, number == pages.current, previousEnabled || nextEnabled,
                                        Modifier.width(chipWidth))
                                }
                            }
                        } else {
                            Text(
                                summary,
                                Modifier.padding(horizontal = 8.dp),
                                color = colors.onSurface,
                                fontSize = MirageType.FOOTNOTE.sp,
                            )
                        }
                        Arrow(false, nextEnabled, onNext::run, Modifier.width(arrowWidth))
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
    private fun PageChip(number: Int, current: Boolean, enabled: Boolean, modifier: Modifier = Modifier) {
        val colors = MiuixTheme.colorScheme
        Button(
            onClick = { onPage?.accept(number) },
            modifier = modifier.semantics {
                contentDescription = if (current) {
                    AppLocale.trf("当前页，第 %d 页", "Current page, page %d", number)
                } else {
                    AppLocale.trf("第 %d 页", "Page %d", number)
                }
                selected = current
            },
            enabled = enabled && !current,
            cornerRadius = 10.dp,
            minHeight = 44.dp,
            minWidth = 0.dp,
            insideMargin = PaddingValues(horizontal = 2.dp),
            colors = ButtonDefaults.buttonColors(
                color = Color.Transparent,
                disabledColor = if (current) colors.primary else Color.Transparent,
            ),
        ) {
            Text(
                number.toString(),
                color = if (current) colors.onPrimary else if (enabled) colors.onSurface else colors.disabledOnSurface,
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
        action: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val pointsLeft = previous == (LocalLayoutDirection.current == LayoutDirection.Ltr)
        val colors = MiuixTheme.colorScheme
        val arrowColor = if (enabled) colors.onSurface else colors.disabledOnSurface
        Button(
            onClick = action,
            modifier = modifier.semantics {
                contentDescription = if (previous) {
                    AppLocale.tr("上一页", "Previous page")
                } else {
                    AppLocale.tr("下一页", "Next page")
                }
            },
            enabled = enabled,
            cornerRadius = 10.dp,
            minHeight = 44.dp,
            minWidth = 0.dp,
            insideMargin = PaddingValues(0.dp),
            colors = ButtonDefaults.buttonColors(color = Color.Transparent, disabledColor = Color.Transparent),
        ) {
            Canvas(Modifier.size(20.dp)) {
                val tip = size.width * if (pointsLeft) 0.36f else 0.64f
                val tail = size.width - tip
                val center = size.height / 2
                val stroke = 2.dp.toPx()
                drawLine(arrowColor, Offset(tail, center * 0.46f), Offset(tip, center), stroke, StrokeCap.Round)
                drawLine(arrowColor, Offset(tip, center), Offset(tail, center * 1.54f), stroke, StrokeCap.Round)
            }
        }
    }
}
