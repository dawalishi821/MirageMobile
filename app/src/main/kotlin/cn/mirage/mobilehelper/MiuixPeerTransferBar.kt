package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.Consumer
import java.util.function.Predicate
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

/**
 * Floating outbound transfer progress card rendered at the bottom of screens for both
 * Mirage Peer Sync and Official App (MPKG) transfers.
 * Shows an animated status badge on the left, title + status line + capsule progress bar in the
 * center, and a dismiss/cancel button on the right, with smooth slide/fade enter and exit.
 */
@SuppressLint("ViewConstructor")
internal class MiuixPeerTransferBar(
    activity: ComponentActivity,
    private val canOpen: Predicate<PeerTransferBarState>,
    private val onOpen: Consumer<PeerTransferBarState>,
    private val onClose: Consumer<PeerTransferBarState>,
) : MiuixView(activity) {
    private var transferState by mutableStateOf<PeerTransferBarState?>(null)
    private var displayedState by mutableStateOf<PeerTransferBarState?>(null)
    var onHidden: Runnable? = null

    @MainThread
    fun render(state: PeerTransferBarState?) {
        if (state != null) {
            displayedState = state
            if (transferState != state) {
                transferState = state
            }
            if (visibility != VISIBLE) {
                visibility = VISIBLE
            }
        } else if (transferState != null) {
            transferState = null
        } else if (displayedState == null && visibility != GONE) {
            visibility = GONE
            onHidden?.run()
        }
    }

    @Composable
    override fun MiuixContent() {
        val visibleState = remember { MutableTransitionState(false) }
        visibleState.targetState = transferState != null
        LaunchedEffect(visibleState.isIdle, visibleState.currentState, visibleState.targetState) {
            if (visibleState.isIdle && !visibleState.currentState && !visibleState.targetState) {
                displayedState = null
                if (visibility != GONE) {
                    visibility = GONE
                    onHidden?.run()
                }
            }
        }

        val reduceMotion = MirageMotion.rememberReduceMotion()
        val exitMs = if (reduceMotion) 0 else 180

        AnimatedVisibility(
            visibleState = visibleState,
            enter = slideInVertically(
                animationSpec = MirageMotion.bouncySpring<IntOffset>(reduceMotion),
                initialOffsetY = { it / 2 },
            ) + scaleIn(
                initialScale = 0.94f,
                animationSpec = MirageMotion.bouncySpring(reduceMotion),
            ) + fadeIn(animationSpec = MirageMotion.fadeTween(reduceMotion, 180)),
            exit = slideOutVertically(
                animationSpec = tween(durationMillis = exitMs, easing = FastOutSlowInEasing),
                targetOffsetY = { it / 2 },
            ) + scaleOut(
                targetScale = 0.95f,
                animationSpec = tween(durationMillis = exitMs, easing = FastOutSlowInEasing),
            ) + fadeOut(animationSpec = tween(durationMillis = exitMs)),
        ) {
            val state = displayedState ?: return@AnimatedVisibility
            TransferCardContent(state = state, reduceMotion = reduceMotion)
        }
    }

    @Composable
    private fun TransferCardContent(
        state: PeerTransferBarState,
        reduceMotion: Boolean,
        modifier: Modifier = Modifier,
    ) {
        val colors = MiuixTheme.colorScheme
        val semantic = LocalMirageColors.current

        val cardBackground = semantic.transferCardBackground
        val cardBorder = semantic.transferCardBorder
        val successGreen = semantic.transferSuccess
        val successTextGreen = semantic.transferSuccessText
        val sendingBlue = semantic.transferSending
        val errorRed = colorResource(R.color.mirage_error)
        val errorBadgeRed = semantic.transferErrorBadge

        val tileBackground = when (state.status) {
            PeerTransferBarState.Status.FAILED -> semantic.transferFailedTile
            else -> semantic.transferActiveTile
        }

        val targetBarColor = when (state.status) {
            PeerTransferBarState.Status.COMPLETED -> successGreen
            PeerTransferBarState.Status.FAILED -> errorBadgeRed
            else -> sendingBlue
        }
        val barColor by animateColorAsState(
            targetValue = targetBarColor,
            animationSpec = tween(durationMillis = if (reduceMotion) 0 else 220),
            label = "transferBarColor",
        )

        val displayTitle = state.title.ifEmpty { AppLocale.tr("壁纸", "Wallpaper") }
        val headline = formatHeadline(state, displayTitle)

        val baseStatusText = when (state.status) {
            PeerTransferBarState.Status.COMPLETED -> AppLocale.tr("已完成", "Completed")
            PeerTransferBarState.Status.PREPARING -> state.detailHint.ifEmpty {
                if (state.incoming) {
                    AppLocale.tr("正在准备接收…", "Preparing to receive…")
                } else {
                    AppLocale.tr("正在准备传输…", "Preparing transfer…")
                }
            }
            PeerTransferBarState.Status.SENDING -> {
                if (state.totalBytes > 0L) {
                    val sentText = PeerTransferBarState.formatBytes(state.transferredBytes)
                    val totalText = PeerTransferBarState.formatBytes(state.totalBytes)
                    "${state.percent}% · $sentText / $totalText"
                } else if (state.incoming) {
                    AppLocale.tr("正在接收…", "Receiving…")
                } else {
                    AppLocale.tr("正在传输…", "Sending…")
                }
            }
            PeerTransferBarState.Status.FAILED -> state.errorMessage.ifEmpty {
                if (state.incoming) {
                    AppLocale.tr("接收失败", "Receive failed")
                } else {
                    AppLocale.tr("传输失败", "Transfer failed")
                }
            }
        }
        val statusText = if (state.queuedCount > 0) {
            baseStatusText + AppLocale.trf(" · 排队 +%d", " · +%d queued", state.queuedCount)
        } else {
            baseStatusText
        }
        val statusColor = when (state.status) {
            PeerTransferBarState.Status.COMPLETED -> successTextGreen
            PeerTransferBarState.Status.FAILED -> errorRed
            else -> colors.onSurfaceSecondary
        }

        val shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp)
        val openModifier = if (canOpen.test(state)) {
            Modifier.clickable { onOpen.accept(state) }
        } else {
            Modifier
        }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = MirageSpace.M.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth(),
                shape = shape,
                color = cardBackground,
                border = BorderStroke(1.dp, cardBorder),
                shadowElevation = 8.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(openModifier)
                        .padding(start = 14.dp, top = 13.dp, end = 8.dp, bottom = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusIconTile(
                        status = state.status,
                        incoming = state.incoming,
                        reduceMotion = reduceMotion,
                        tileBackground = tileBackground,
                        successGreen = successGreen,
                        sendingBlue = sendingBlue,
                        errorRed = errorBadgeRed,
                    )
                    Spacer(Modifier.width(13.dp))
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(
                            text = headline,
                            color = colors.onSurface,
                            fontSize = MirageType.SUBHEAD.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 19.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = statusText,
                            color = statusColor,
                            fontSize = MirageType.CAPTION.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(MirageSpace.S.dp))
                        key(state.transferId) {
                            CapsuleProgressBar(
                                progress = state.progressFraction,
                                indeterminate = state.indeterminate,
                                reduceMotion = reduceMotion,
                                fillColor = barColor,
                            )
                        }
                    }
                    Spacer(Modifier.width(MirageSpace.XS.dp))
                    CloseActionButton(
                        active = state.isActive(),
                        incoming = state.incoming,
                        iconColor = colors.onSurfaceSecondary,
                        onClick = { onClose.accept(state) },
                    )
                }
            }
        }
    }

    private fun formatHeadline(state: PeerTransferBarState, displayTitle: String): String {
        val peerName = state.peerName
        val hasPeer = peerName.isNotEmpty()
        if (state.incoming) {
            return when (state.status) {
                PeerTransferBarState.Status.COMPLETED -> if (hasPeer) {
                    AppLocale.trf(
                        "已接收来自“%1\$s”的“%2\$s”",
                        "Received \"%2\$s\" from \"%1\$s\"",
                        peerName,
                        displayTitle,
                    )
                } else {
                    AppLocale.trf("已接收“%s”", "Received \"%s\"", displayTitle)
                }
                PeerTransferBarState.Status.FAILED -> if (hasPeer) {
                    AppLocale.trf(
                        "未能接收来自“%1\$s”的“%2\$s”",
                        "Failed to receive \"%2\$s\" from \"%1\$s\"",
                        peerName,
                        displayTitle,
                    )
                } else {
                    AppLocale.trf("未能接收“%s”", "Failed to receive \"%s\"", displayTitle)
                }
                PeerTransferBarState.Status.PREPARING,
                PeerTransferBarState.Status.SENDING -> if (hasPeer) {
                    AppLocale.trf(
                        "正在接收来自“%1\$s”的“%2\$s”",
                        "Receiving \"%2\$s\" from \"%1\$s\"",
                        peerName,
                        displayTitle,
                    )
                } else {
                    AppLocale.trf("正在接收“%s”", "Receiving \"%s\"", displayTitle)
                }
            }
        }
        return when (state.status) {
            PeerTransferBarState.Status.COMPLETED -> if (hasPeer) {
                AppLocale.trf(
                    "已将“%s”发送至“%s”",
                    "Sent \"%s\" to \"%s\"",
                    displayTitle,
                    peerName,
                )
            } else {
                AppLocale.trf("已发送“%s”", "Sent \"%s\"", displayTitle)
            }
            PeerTransferBarState.Status.FAILED -> if (hasPeer) {
                AppLocale.trf(
                    "未能将“%s”发送至“%s”",
                    "Failed to send \"%s\" to \"%s\"",
                    displayTitle,
                    peerName,
                )
            } else {
                AppLocale.trf("未能发送“%s”", "Failed to send \"%s\"", displayTitle)
            }
            PeerTransferBarState.Status.PREPARING,
            PeerTransferBarState.Status.SENDING -> if (hasPeer) {
                AppLocale.trf(
                    "正在将“%s”传输至“%s”",
                    "Sending \"%s\" to \"%s\"",
                    displayTitle,
                    peerName,
                )
            } else {
                AppLocale.trf("正在传输“%s”", "Sending \"%s\"", displayTitle)
            }
        }
    }

    @Composable
    private fun StatusIconTile(
        status: PeerTransferBarState.Status,
        incoming: Boolean,
        reduceMotion: Boolean,
        tileBackground: Color,
        successGreen: Color,
        sendingBlue: Color,
        errorRed: Color,
        modifier: Modifier = Modifier,
    ) {
        val isSpinning = !reduceMotion && (
            status == PeerTransferBarState.Status.PREPARING
                || status == PeerTransferBarState.Status.SENDING
            )
        val spinAngleState: State<Float> = if (isSpinning) {
            val transition = rememberInfiniteTransition(label = "transferIconSpin")
            transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "transferIconAngle",
            )
        } else {
            remember { mutableFloatStateOf(0f) }
        }
        val glyphPath = remember { Path() }

        Box(
            modifier = modifier
                .size(48.dp)
                .clip(SmoothRoundedCornerShape(MirageSpace.RADIUS_TILE.dp))
                .background(tileBackground),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(34.dp)) {
                val center = Offset(size.width / 2f, size.height / 2f)
                when (status) {
                    PeerTransferBarState.Status.COMPLETED -> {
                        val radius = size.minDimension * 0.44f
                        drawCircle(color = successGreen, radius = radius, center = center)
                        glyphPath.reset()
                        glyphPath.moveTo(center.x - radius * 0.42f, center.y + radius * 0.04f)
                        glyphPath.lineTo(center.x - radius * 0.10f, center.y + radius * 0.36f)
                        glyphPath.lineTo(center.x + radius * 0.45f, center.y - radius * 0.28f)
                        drawPath(
                            path = glyphPath,
                            color = Color.White,
                            style = Stroke(
                                width = 2.7.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                    PeerTransferBarState.Status.FAILED -> {
                        val radius = size.minDimension * 0.44f
                        drawCircle(color = errorRed, radius = radius, center = center)
                        val stroke = 2.6.dp.toPx()
                        drawLine(
                            color = Color.White,
                            start = Offset(center.x, center.y - radius * 0.40f),
                            end = Offset(center.x, center.y + radius * 0.08f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        drawCircle(
                            color = Color.White,
                            radius = stroke * 0.56f,
                            center = Offset(center.x, center.y + radius * 0.42f),
                        )
                    }
                    PeerTransferBarState.Status.PREPARING,
                    PeerTransferBarState.Status.SENDING -> {
                        val ringInset = 1.8.dp.toPx()
                        drawArc(
                            color = sendingBlue.copy(alpha = 0.22f),
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = Offset(ringInset, ringInset),
                            size = Size(size.width - ringInset * 2f, size.height - ringInset * 2f),
                            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                        )
                        drawArc(
                            color = sendingBlue,
                            startAngle = spinAngleState.value,
                            sweepAngle = 115f,
                            useCenter = false,
                            topLeft = Offset(ringInset, ringInset),
                            size = Size(size.width - ringInset * 2f, size.height - ringInset * 2f),
                            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                        )
                        val radius = size.minDimension * 0.34f
                        drawCircle(color = sendingBlue, radius = radius, center = center)
                        val stroke = 2.1.dp.toPx()
                        val dir = if (incoming) 1f else -1f
                        drawLine(
                            color = Color.White,
                            start = Offset(center.x, center.y - dir * radius * 0.40f),
                            end = Offset(center.x, center.y + dir * radius * 0.36f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        glyphPath.reset()
                        glyphPath.moveTo(center.x - radius * 0.34f, center.y + dir * radius * 0.04f)
                        glyphPath.lineTo(center.x, center.y + dir * radius * 0.40f)
                        glyphPath.lineTo(center.x + radius * 0.34f, center.y + dir * radius * 0.04f)
                        drawPath(
                            path = glyphPath,
                            color = Color.White,
                            style = Stroke(
                                width = stroke,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun CapsuleProgressBar(
        progress: Float,
        indeterminate: Boolean,
        reduceMotion: Boolean,
        fillColor: Color,
        modifier: Modifier = Modifier,
    ) {
        val animatedProgressState = animateFloatAsState(
            targetValue = progress.coerceIn(0f, 1f),
            animationSpec = tween(durationMillis = if (reduceMotion) 0 else 180),
            label = "transferBarProgress",
        )
        val slideOffsetState: State<Float> = if (indeterminate && !reduceMotion) {
            val transition = rememberInfiniteTransition(label = "transferBarIndeterminate")
            transition.animateFloat(
                initialValue = -0.36f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1100, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "transferBarSlide",
            )
        } else {
            remember { mutableFloatStateOf(0.32f) }
        }

        val semantic = LocalMirageColors.current
        val trackColor = semantic.transferTrack
        val trackStroke = semantic.transferTrackStroke
        val clipPath = remember { Path() }

        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(7.dp),
        ) {
            val radius = size.height / 2f
            val corner = CornerRadius(radius, radius)
            clipPath.reset()
            clipPath.addRoundRect(RoundRect(0f, 0f, size.width, size.height, corner))
            drawRoundRect(
                color = trackColor,
                cornerRadius = corner,
            )
            clipPath(clipPath) {
                if (indeterminate) {
                    val segWidth = size.width * 0.36f
                    val startX = slideOffsetState.value * size.width
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(startX, 0f),
                        size = Size(segWidth, size.height),
                        cornerRadius = corner,
                    )
                } else {
                    val currentProgress = animatedProgressState.value
                    if (currentProgress > 0f) {
                        val fillWidth = (size.width * currentProgress).coerceIn(size.height, size.width)
                        drawRoundRect(
                            color = fillColor,
                            topLeft = Offset.Zero,
                            size = Size(fillWidth, size.height),
                            cornerRadius = corner,
                        )
                    }
                }
            }
            drawRoundRect(
                color = trackStroke,
                cornerRadius = corner,
                style = Stroke(width = 0.6.dp.toPx()),
            )
        }
    }

    @Composable
    private fun CloseActionButton(
        active: Boolean,
        incoming: Boolean,
        iconColor: Color,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val description = when {
            active && incoming -> AppLocale.tr("关闭或取消接收", "Dismiss or cancel receive")
            active -> AppLocale.tr("关闭或取消传输", "Dismiss or cancel transfer")
            else -> AppLocale.tr("关闭传输提示", "Dismiss transfer bar")
        }
        Box(
            modifier = modifier
                .size(44.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(13.dp)) {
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
    }
}
