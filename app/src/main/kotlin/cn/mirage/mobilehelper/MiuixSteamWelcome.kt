package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

@SuppressLint("ViewConstructor")
internal class MiuixSteamWelcome(
    activity: ComponentActivity,
    private val login: Runnable,
    private val activation: Runnable,
    private val dismiss: Runnable,
) : MiuixView(activity) {
    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
                shape = SmoothRoundedCornerShape(16.dp),
                color = colors.surfaceVariant,
                border = BorderStroke(1.dp, colors.dividerLine),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val directAvailable = remember { DirectWorkshop.available() }
                    val welcomeText = stringResource(
                        if (directAvailable) {
                            R.string.steam_welcome_message
                        } else {
                            R.string.steam_welcome_message_sign_in_only
                        },
                    )
                    Text(
                        welcomeText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.onSurface,
                        fontSize = MirageType.SUBHEAD.sp,
                        lineHeight = 21.sp,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        WelcomeAction(R.string.steam_welcome_login, login::run, Modifier.weight(1f), primary = true)
                        if (directAvailable) {
                            WelcomeAction(R.string.steam_welcome_activation, activation::run, Modifier.weight(1f))
                        }
                        WelcomeAction(R.string.steam_welcome_later, dismiss::run, Modifier.weight(1f))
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
        primary: Boolean = false,
    ) {
        TextButton(
            text = stringResource(label),
            onClick = onClick,
            modifier = modifier,
            cornerRadius = 10.dp,
            minWidth = 0.dp,
            minHeight = 48.dp,
            insideMargin = PaddingValues(horizontal = 3.dp, vertical = 5.dp),
            colors = if (primary) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
        )
    }
}
