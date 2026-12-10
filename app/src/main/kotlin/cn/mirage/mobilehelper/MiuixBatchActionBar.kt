package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.Consumer
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

@Immutable
internal data class BatchActionItem(
    val id: String,
    val label: String,
    val prominent: Boolean,
    val enabled: Boolean,
)

@Immutable
internal data class BatchActionBarState(
    val selectedCount: Int,
    val allSelected: Boolean,
    val hintText: String,
    val actions: List<BatchActionItem>,
)

@SuppressLint("ViewConstructor")
internal class MiuixBatchActionBar(
    activity: ComponentActivity,
    private val onClose: Runnable,
    private val onToggleSelectAll: Runnable,
    private val onAction: Consumer<String>,
) : MiuixView(activity) {
    private var uiState by mutableStateOf(
        BatchActionBarState(
            selectedCount = 0,
            allSelected = false,
            hintText = "",
            actions = emptyList(),
        ),
    )

    @MainThread
    fun render(state: BatchActionBarState) {
        uiState = state
    }

    @Composable
    override fun MiuixContent() {
        val state = uiState
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current
        val accent = colorResource(R.color.mirage_accent)
        val reduceMotion = MirageMotion.rememberReduceMotion()
        val closeInteraction = remember { MutableInteractionSource() }
        val selectAllInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MirageSpace.M.dp, vertical = MirageSpace.S.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = WindowLayout.SETTINGS_MAX_WIDTH_DP.dp)
                    .fillMaxWidth(),
                shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp),
                color = semantic.transferCardBackground,
                border = BorderStroke(1.dp, semantic.transferCardBorder),
                shadowElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = MirageSpace.M.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val closeDesc = AppLocale.tr("退出多选", "Exit selection")
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .miragePressScale(closeInteraction, pressedScale = 0.88f)
                                .clip(CircleShape)
                                .background(colors.secondaryVariant)
                                .clickable(
                                    interactionSource = closeInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onClose::run,
                                )
                                .semantics { contentDescription = closeDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            val iconColor = colors.onSurfaceSecondary
                            Canvas(Modifier.size(11.dp)) {
                                val stroke = 1.8.dp.toPx()
                                val pad = stroke / 2f
                                drawLine(
                                    color = iconColor,
                                    start = Offset(pad, pad),
                                    end = Offset(size.width - pad, size.height - pad),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                                drawLine(
                                    color = iconColor,
                                    start = Offset(size.width - pad, pad),
                                    end = Offset(pad, size.height - pad),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            AnimatedContent(
                                targetState = state.selectedCount,
                                modifier = Modifier.clipToBounds(),
                                transitionSpec = {
                                    val dir = if (targetState >= initialState) 1 else -1
                                    val enter = slideInVertically(
                                        animationSpec = MirageMotion.snappySpring<IntOffset>(reduceMotion),
                                        initialOffsetY = { h -> dir * h },
                                    ) + fadeIn(animationSpec = MirageMotion.fadeTween(reduceMotion, 140))
                                    val exit = slideOutVertically(
                                        animationSpec = MirageMotion.snappySpring<IntOffset>(reduceMotion),
                                        targetOffsetY = { h -> -dir * h },
                                    ) + fadeOut(animationSpec = MirageMotion.fadeTween(reduceMotion, 110))
                                    enter togetherWith exit
                                },
                                label = "batchSelectedCount",
                            ) { count ->
                                Text(
                                    text = AppLocale.trf("已选 %d 项", "%d selected", count),
                                    color = colors.onSurface,
                                    fontSize = MirageType.SUBHEAD.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (state.hintText.isNotEmpty()) {
                                Text(
                                    text = state.hintText,
                                    color = colors.onSurfaceSecondary,
                                    fontSize = MirageType.CAPTION.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        val selectAllLabel = if (state.allSelected) {
                            AppLocale.tr("取消全选", "Clear All")
                        } else {
                            AppLocale.tr("全选", "Select All")
                        }
                        Text(
                            text = selectAllLabel,
                            color = accent,
                            fontSize = MirageType.FOOTNOTE.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .miragePressScale(selectAllInteraction, pressedScale = 0.92f)
                                .clip(SmoothRoundedCornerShape(MirageSpace.S.dp))
                                .clickable(
                                    interactionSource = selectAllInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onToggleSelectAll::run,
                                )
                                .padding(horizontal = MirageSpace.S.dp, vertical = 6.dp),
                        )
                    }

                    if (state.actions.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            for (action in state.actions) {
                                key(action.id) {
                                    val bg = if (action.prominent) colors.primary else colors.secondaryVariant
                                    val fg = if (action.prominent) colors.onPrimary else colors.onSecondaryVariant
                                    val interactionSource = remember(action.id) { MutableInteractionSource() }
                                    val pillAlpha by animateFloatAsState(
                                        targetValue = if (action.enabled) 1f else 0.42f,
                                        animationSpec = MirageMotion.fadeTween(reduceMotion, 150),
                                        label = "batchActionAlpha",
                                    )
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 40.dp)
                                            .miragePressScale(
                                                interactionSource,
                                                enabled = action.enabled,
                                                pressedScale = 0.94f,
                                            )
                                            .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_SMALL.dp))
                                            .background(bg)
                                            .alpha(pillAlpha)
                                            .clickable(
                                                interactionSource = interactionSource,
                                                indication = null,
                                                enabled = action.enabled,
                                                role = Role.Button,
                                                onClick = { onAction.accept(action.id) },
                                            )
                                            .padding(horizontal = 10.dp, vertical = MirageSpace.S.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = action.label,
                                            color = fg,
                                            fontSize = MirageType.FOOTNOTE.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
