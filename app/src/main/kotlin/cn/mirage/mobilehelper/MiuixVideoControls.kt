package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal interface VideoPlayerHost {
    fun finish()
    fun setFullscreen(fullscreen: Boolean)
    fun jump(amountMs: Int)
    fun togglePlayback()
    fun chooseSpeed()
    fun toggleMute()
    fun toggleLoop()
    fun startScrub()
    fun previewScrub(fraction: Float)
    fun finishScrub(fraction: Float)
    fun cancelScrub()
}

@SuppressLint("ViewConstructor")
internal class MiuixVideoHeader(
    activity: ComponentActivity,
    private val host: VideoPlayerHost,
    title: String,
) : MiuixView(activity, dark = true) {
    init {
        // MiuixVideoHeader is reparented between root and viewport during fullscreen transitions.
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    }

    var title by mutableStateOf(title)
    var fullscreen by mutableStateOf(false)

    @Composable
    override fun MiuixContent() {
        if (fullscreen) {
            Text(
                stringResource(R.string.brand_name),
                modifier = Modifier.padding(start = 16.dp, top = 10.dp, end = 16.dp),
                color = Color.White,
                style = TextStyle(fontSize = 14.sp, shadow = Shadow(Color.Black, blurRadius = 8f)),
            )
        } else {
            BrandedTopBar(title, host::finish, 1) {
                ToolbarIcon(R.drawable.ic_player_screen, AppLocale.tr("全屏", "Fullscreen")) {
                    host.setFullscreen(true)
                }
            }
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixVideoStatus(activity: ComponentActivity) : MiuixView(activity, dark = true) {
    var message by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true)

    @Composable
    override fun MiuixContent() {
        val statusText = message ?: AppLocale.tr("正在打开视频…", "Opening video…")
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (loading) CircularProgressIndicator(size = 30.dp)
            Text(statusText, color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center)
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixVideoControls(
    activity: ComponentActivity,
    private val host: VideoPlayerHost,
) : MiuixView(activity, dark = true) {
    private data class PlaybackState(
        val prepared: Boolean = false,
        val playing: Boolean = false,
        val speed: String = "1×",
        val muted: Boolean = false,
        val looping: Boolean = false,
        val fullscreen: Boolean = false,
        val seekable: Boolean = false,
    )

    private var state by mutableStateOf(PlaybackState())
    private var progress by mutableFloatStateOf(0f)
    private var time by mutableStateOf("00:00 / 00:00")

    fun render(
        prepared: Boolean,
        playing: Boolean,
        speed: String,
        muted: Boolean,
        looping: Boolean,
        fullscreen: Boolean,
        seekable: Boolean,
    ) {
        state = PlaybackState(prepared, playing, speed, muted, looping, fullscreen, seekable)
    }

    fun timeline(progress: Float, time: String) {
        this.progress = progress.coerceIn(0f, 1f)
        this.time = time
    }

    @Composable
    override fun MiuixContent() {
        val playback = state
        Surface(color = Color(0xEE17171A)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(time, color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Timeline(enabled = playback.seekable, modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    VideoTextButton("−10", AppLocale.tr("后退 10 秒", "Rewind 10s"), playback.prepared) {
                        host.jump(-10000)
                    }
                    VideoIcon(
                        if (playback.playing) R.drawable.ic_player_pause else R.drawable.ic_player_play,
                        if (playback.playing) AppLocale.tr("暂停", "Pause") else AppLocale.tr("播放", "Play"),
                        playback.prepared,
                        primary = true,
                        onClick = host::togglePlayback,
                    )
                    VideoTextButton("+10", AppLocale.tr("前进 10 秒", "Forward 10s"), playback.prepared) {
                        host.jump(10000)
                    }
                    VideoTextButton(
                        playback.speed,
                        stringResource(R.string.video_speed_accessibility, playback.speed),
                        playback.prepared,
                        onClick = host::chooseSpeed,
                    )
                    VideoIcon(
                        if (playback.muted) R.drawable.ic_player_muted else R.drawable.ic_player_volume,
                        if (playback.muted) AppLocale.tr("取消静音", "Unmute") else AppLocale.tr("静音", "Mute"),
                        playback.prepared,
                        onClick = host::toggleMute,
                    )
                    VideoIcon(
                        R.drawable.ic_player_loop,
                        if (playback.looping) {
                            AppLocale.tr("关闭循环", "Disable loop")
                        } else {
                            AppLocale.tr("开启循环", "Enable loop")
                        },
                        playback.prepared,
                        active = playback.looping,
                        onClick = host::toggleLoop,
                    )
                    if (playback.fullscreen) {
                        VideoIcon(
                            R.drawable.ic_player_screen,
                            AppLocale.tr("退出全屏", "Exit fullscreen"),
                            true,
                        ) { host.setFullscreen(false) }
                    }
                }
            }
        }
    }

    @Composable
    private fun Timeline(enabled: Boolean, modifier: Modifier = Modifier) {
        val colors = MiuixTheme.colorScheme
        Box(
            modifier.height(44.dp)
                .semantics {
                    contentDescription = AppLocale.tr("播放进度", "Playback progress")
                    progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                    if (enabled) setProgress {
                        host.finishScrub(it.coerceIn(0f, 1f))
                        true
                    } else disabled()
                }
                .onKeyEvent {
                    val delta = when (it.key) {
                        Key.DirectionLeft -> -0.02f
                        Key.DirectionRight -> 0.02f
                        else -> return@onKeyEvent false
                    }
                    if (!enabled) return@onKeyEvent false
                    if (it.type == KeyEventType.KeyDown) host.finishScrub((progress + delta).coerceIn(0f, 1f))
                    true
                }
                .focusable(enabled)
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        var target = (down.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        var released = false
                        down.consume()
                        host.startScrub()
                        try {
                            host.previewScrub(target)
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                if (change == null || change.isConsumed) break
                                target = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                change.consume()
                                if (!change.pressed) {
                                    released = true
                                    break
                                }
                                host.previewScrub(target)
                            }
                        } finally {
                            if (released) host.finishScrub(target) else host.cancelScrub()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // The player commits a seek on release, so the track itself only renders progress.
            Slider(
                progress = progress,
                onProgressChange = {},
                enabled = false,
                effect = true,
                height = 8.dp,
                colors = SliderDefaults.sliderColors(
                    disabledForegroundColor = if (enabled) colors.primary else colors.disabledPrimarySlider,
                ),
            )
        }
    }
}

@Composable
private fun VideoIcon(
    glyph: Int,
    label: String,
    enabled: Boolean,
    primary: Boolean = false,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(42.dp),
        enabled = enabled,
        cornerRadius = 21.dp,
        backgroundColor = if (primary && enabled) colors.primary else Color.Unspecified,
    ) {
        Icon(painterResource(glyph), contentDescription = label, tint = when {
            !enabled -> colors.disabledOnSurface
            primary -> colors.onPrimary
            active -> colors.onPrimaryContainer
            else -> colors.onSurface
        })
    }
}

@Composable
private fun VideoTextButton(text: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Button(
        onClick = onClick,
        modifier = Modifier.size(width = 46.dp, height = 42.dp),
        enabled = enabled,
        minWidth = 0.dp,
        minHeight = 0.dp,
        colors = ButtonDefaults.buttonColors(color = Color.Transparent, disabledColor = Color.Transparent),
        insideMargin = PaddingValues(0.dp),
    ) {
        Text(text, Modifier.clearAndSetSemantics { contentDescription = label },
            color = if (enabled) colors.onSurface else colors.disabledOnSurface, fontSize = 14.sp,
            maxLines = 1, softWrap = false)
    }
}
