package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

@SuppressLint("ViewConstructor")
internal class MiuixSteamWelcome(
    activity: ComponentActivity,
    private val login: Runnable,
    private val activation: Runnable,
    private val dismiss: Runnable,
) : MiuixView(activity) {
    private data class WelcomeActionItem(
        val label: String,
        val onClick: () -> Unit,
        val primary: Boolean = false,
    )

    companion object {
        private val WIDE_MAX_WIDTH = 960.dp
        private val COMPACT_MAX_WIDTH = 460.dp
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            val wide = maxWidth >= WindowLayout.WIDE_DIALOG_MIN_WIDTH_DP.dp
            val directAvailable = remember { DirectWorkshop.available() }
            val welcomeText = stringResource(
                if (directAvailable) {
                    R.string.steam_welcome_message
                } else {
                    R.string.steam_welcome_message_sign_in_only
                },
            )
            Surface(
                modifier = Modifier
                    .widthIn(max = if (wide) WIDE_MAX_WIDTH else COMPACT_MAX_WIDTH)
                    .fillMaxWidth(),
                shape = SmoothRoundedCornerShape(16.dp),
                color = colors.surfaceVariant,
                border = BorderStroke(1.dp, colors.dividerLine),
            ) {
                if (wide) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            welcomeText,
                            modifier = Modifier
                                .weight(1f)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.onSurface,
                            fontSize = MirageType.SUBHEAD.sp,
                            lineHeight = 21.sp,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WelcomeAction(
                                R.string.steam_welcome_login,
                                login::run,
                                horizontalPad = 14.dp,
                                primary = true,
                            )
                            if (directAvailable) {
                                WelcomeAction(
                                    R.string.steam_welcome_activation,
                                    activation::run,
                                    horizontalPad = 14.dp,
                                )
                            }
                            WelcomeAction(
                                R.string.steam_welcome_later,
                                dismiss::run,
                                horizontalPad = 14.dp,
                            )
                        }
                    }
                } else {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            welcomeText,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.onSurface,
                            fontSize = MirageType.SUBHEAD.sp,
                            lineHeight = 21.sp,
                        )
                        val compactActions = buildList {
                            add(WelcomeActionItem(stringResource(R.string.steam_welcome_login), login::run, true))
                            if (directAvailable) {
                                add(
                                    WelcomeActionItem(
                                        stringResource(R.string.steam_welcome_activation),
                                        activation::run,
                                    ),
                                )
                            }
                            add(WelcomeActionItem(stringResource(R.string.steam_welcome_later), dismiss::run))
                        }
                        val labels = compactActions.map { it.label }
                        val gapDp = 6.dp
                        val hPadDp = 5.dp
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val allocation = rememberButtonRowAllocation(
                                labels = labels,
                                rowWidthPx = constraints.maxWidth.toFloat(),
                                gap = gapDp,
                                horizontalPadding = hPadDp,
                                maxFontSp = MirageType.SUBHEAD,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(gapDp),
                            ) {
                                compactActions.forEachIndexed { index, item ->
                                    WelcomeActionButton(
                                        label = item.label,
                                        onClick = item.onClick,
                                        modifier = Modifier.weight(allocation.weights.getOrElse(index) { 1f }),
                                        horizontalPad = hPadDp,
                                        primary = item.primary,
                                        maxFontSize = allocation.sharedFontSizeSp.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun WelcomeAction(
        @StringRes label: Int,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        horizontalPad: Dp = 5.dp,
        primary: Boolean = false,
    ) {
        WelcomeActionButton(
            label = stringResource(label),
            onClick = onClick,
            modifier = modifier,
            horizontalPad = horizontalPad,
            primary = primary,
        )
    }

    @Composable
    private fun WelcomeActionButton(
        label: String,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        horizontalPad: Dp = 5.dp,
        primary: Boolean = false,
        maxFontSize: TextUnit = MirageType.SUBHEAD.sp,
    ) {
        val colors = MiuixTheme.colorScheme
        Button(
            onClick = onClick,
            modifier = modifier,
            cornerRadius = 10.dp,
            minWidth = 0.dp,
            minHeight = 44.dp,
            insideMargin = PaddingValues(horizontal = horizontalPad, vertical = 5.dp),
            colors = if (primary) {
                ButtonDefaults.buttonColors(color = colors.primary)
            } else {
                ButtonDefaults.buttonColors(color = colors.secondaryVariant)
            },
        ) {
            AutoFitButtonText(
                text = label,
                color = if (primary) colors.onPrimary else colors.onSecondaryVariant,
                style = MiuixTheme.textStyles.button,
                maxFontSize = maxFontSize,
            )
        }
    }
}
