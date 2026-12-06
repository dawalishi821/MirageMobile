package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.view.View
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.annotation.MainThread
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.Consumer
import java.util.function.IntConsumer
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

private data class CachedThemePalette(val colors: Colors, val selection: TextSelectionColors)

private object MirageThemeCache {
    private val palettes = HashMap<Int, CachedThemePalette>(4)

    fun palette(context: Context, dark: Boolean, forceDark: Boolean, uiNightMask: Int): CachedThemePalette {
        val key = (if (forceDark) 1 else 0) or (if (dark) 2 else 0) or (uiNightMask shl 2)
        synchronized(palettes) {
            palettes[key]?.let { return it }
        }
        val primary = Color(context.getColor(R.color.mirage_brand))
        val accent = if (forceDark) {
            lerp(primary, Color.White, 0.65f)
        } else {
            Color(context.getColor(R.color.mirage_accent))
        }
        val background = Color(context.getColor(R.color.mirage_settings))
        val surface = Color(context.getColor(R.color.mirage_surface))
        val panel = Color(context.getColor(R.color.mirage_panel))
        val text = Color(context.getColor(R.color.mirage_text))
        val muted = Color(context.getColor(R.color.mirage_muted))
        val divider = Color(context.getColor(R.color.mirage_divider))
        val base = if (forceDark) darkColorScheme() else if (dark) darkColorScheme(
            background = background, onBackground = text,
            surface = surface, surfaceVariant = surface, onSurface = text, onSurfaceSecondary = muted,
            secondaryVariant = panel, secondaryContainer = panel, onSecondaryVariant = text,
            dividerLine = divider,
        ) else lightColorScheme(
            background = background, onBackground = text,
            surface = surface, surfaceVariant = surface, onSurface = text, onSurfaceSecondary = muted,
            dividerLine = divider,
        )
        val disabled = lerp(primary, base.surface, 0.72f)
        val colors = base.copy(
            primary = primary, onPrimary = Color.White,
            primaryVariant = primary, onPrimaryVariant = Color.White,
            primaryContainer = lerp(primary, base.surface, 0.92f), onPrimaryContainer = accent,
            disabledPrimary = disabled, disabledPrimaryButton = disabled, disabledPrimarySlider = disabled,
        )
        val selection = TextSelectionColors(colors.onPrimaryContainer, colors.primary.copy(alpha = 0.34f))
        val built = CachedThemePalette(colors, selection)
        synchronized(palettes) {
            palettes[key] = built
        }
        return built
    }
}

internal val LocalMirageDarkTheme = staticCompositionLocalOf { false }

@Composable
internal fun MirageTheme(forceDark: Boolean = false, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val effectiveDark = forceDark || dark
    val context = LocalContext.current
    val uiNightMask = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val palette = remember(forceDark, dark, uiNightMask) {
        MirageThemeCache.palette(context, dark, forceDark, uiNightMask)
    }
    MiuixTheme(colors = palette.colors) {
        CompositionLocalProvider(
            LocalMirageDarkTheme provides effectiveDark,
            LocalMirageColors provides if (effectiveDark) MirageSemanticColors.Dark else MirageSemanticColors.Light,
            LocalTextSelectionColors provides palette.selection,
            content = content,
        )
    }
}

internal abstract class MiuixView(activity: ComponentActivity, private val dark: Boolean = false) :
    AbstractComposeView(activity) {
    protected var composeEnabled by mutableStateOf(true)
        private set

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        composeEnabled = enabled
    }

    @Composable
    final override fun Content() {
        MirageTheme(dark) {
            MiuixContent()
        }
    }

    @Composable
    protected abstract fun MiuixContent()
}

@SuppressLint("ViewConstructor")
internal class MiuixHeader(
    activity: ComponentActivity,
    private val showSettings: Boolean,
    private val back: Runnable,
    private val settings: Runnable,
) : MiuixView(activity) {
    var title by mutableStateOf("")
    var showBack by mutableStateOf(false)
    var search by mutableStateOf<Runnable?>(null)
    var filter by mutableStateOf<Runnable?>(null)
    var refresh by mutableStateOf<Runnable?>(null)

    @Composable
    override fun MiuixContent() {
        val actions = listOfNotNull(
            search?.let { HeaderAction(R.drawable.ic_toolbar_search, AppLocale.tr("搜索", "Search"), it) },
            filter?.let { HeaderAction(R.drawable.ic_toolbar_filter, AppLocale.tr("筛选", "Filter"), it) },
            refresh?.let { HeaderAction(R.drawable.ic_toolbar_refresh, AppLocale.tr("刷新", "Refresh"), it) },
            if (showSettings) {
                HeaderAction(R.drawable.ic_toolbar_settings, AppLocale.tr("设置", "Settings"), settings)
            } else {
                null
            },
        )
        BrandedTopBar(title, if (showBack) back::run else null, actions.size) {
            for (action in actions) ToolbarIcon(action.icon, action.label, onClick = action.run::run)
        }
    }

    private data class HeaderAction(val icon: Int, val label: String, val run: Runnable)
}

@Composable
internal fun BrandedTopBar(
    page: String,
    onBack: (() -> Unit)?,
    actionCount: Int,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
) {
    val brand = stringResource(R.string.brand_name)
    val brandStyle = remember { TextStyle(fontSize = MirageType.TITLE.sp, fontWeight = FontWeight.SemiBold) }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val titleWidth = remember(brand, textMeasurer, density) {
        with(density) {
            textMeasurer.measure(brand, style = brandStyle, maxLines = 1).size.width.toDp()
        }
    }
    Surface(modifier = modifier.fillMaxWidth(), color = colorResource(R.color.mirage_bar)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val leftPadding = if (onBack == null) 16.dp else 2.dp
            val required = titleWidth + leftPadding + 8.dp + 48.dp * (actionCount + if (onBack == null) 0 else 1)
            val stackActions = actionCount > 0 && maxWidth < required
            Column {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp)
                        .padding(start = leftPadding, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onBack != null) {
                        ToolbarIcon(R.drawable.ic_player_back, AppLocale.tr("返回", "Back"), onClick = onBack)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(brand, color = Color.White, style = brandStyle, maxLines = 1)
                        if (page.isNotEmpty()) {
                            Text(
                                page,
                                modifier = Modifier.semantics { heading() },
                                color = Color.White.copy(alpha = 0.87f),
                                fontSize = MirageType.SUBHEAD.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!stackActions) actions()
                }
                if (stackActions) {
                    Row(Modifier.align(Alignment.End).padding(end = 8.dp), content = actions)
                }
            }
        }
    }
}

@Composable
internal fun ToolbarIcon(
    @DrawableRes icon: Int,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, modifier = modifier.size(48.dp)) {
        Icon(painterResource(icon), contentDescription = label, tint = Color.White)
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixNavigation(
    activity: ComponentActivity,
    private val selected: Int,
    private val openTab: IntConsumer,
) : MiuixView(activity) {

    @Composable
    override fun MiuixContent() {
        Surface(color = MiuixTheme.colorScheme.surface) {
            Column {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    for (tab in BottomNavigation.Tab.entries) {
                        val (icon, label) = when (tab) {
                            BottomNavigation.Tab.DOWNLOADS ->
                                R.drawable.ic_tab_downloads to AppLocale.tr("已下载", "Downloads")
                            BottomNavigation.Tab.WORKSHOP ->
                                R.drawable.ic_tab_workshop to AppLocale.tr("工坊", "Workshop")
                            BottomNavigation.Tab.SUBSCRIBED ->
                                R.drawable.ic_tab_subscriptions to AppLocale.tr("已订阅", "Subscribed")
                        }
                        val active = tab.ordinal == selected
                        val colors = MiuixTheme.colorScheme
                        val tint = if (active) colorResource(R.color.mirage_accent) else colors.onSurfaceSecondary
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .selectable(
                                    selected = active,
                                    role = Role.Tab,
                                    onClick = { openTab.accept(tab.ordinal) },
                                )
                                .heightIn(min = 60.dp)
                                .padding(vertical = 6.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(painterResource(icon), contentDescription = null, tint = tint)
                            Text(label, color = tint, fontSize = MirageType.CAPTION.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixSettingRow(activity: ComponentActivity, title: String, private val open: Runnable) :
    MiuixView(activity) {
    private var label by mutableStateOf(title)
    private var summaryText by mutableStateOf<String?>(null)
    private var trailingText by mutableStateOf<String?>(null)

    @MainThread
    fun setTitle(text: String) {
        label = text
    }

    @MainThread
    fun setSummary(text: String?) {
        summaryText = text?.takeIf { it.isNotEmpty() }
    }

    @MainThread
    fun setRightText(text: String?) {
        trailingText = text?.takeIf { it.isNotEmpty() }
    }

    @Composable
    override fun MiuixContent() {
        SuperArrow(
            title = label,
            summary = summaryText,
            rightText = trailingText,
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            enabled = composeEnabled,
            onClick = { if (composeEnabled) open.run() },
        )
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixConnectionBanner(activity: ComponentActivity, private val open: Runnable?) :
    MiuixView(activity) {
    private var status by mutableStateOf<String?>(null)
    private var connected by mutableStateOf(false)

    @MainThread
    fun render(status: String, connected: Boolean) {
        this.status = status
        this.connected = connected
    }

    @Composable
    override fun MiuixContent() {
        val statusText = status ?: AppLocale.tr("未连接", "Disconnected")
        val colors = MiuixTheme.colorScheme
        val foreground = if (connected) colorResource(R.color.mirage_success) else colors.onSurfaceSecondary
        val background = if (connected) colorResource(R.color.mirage_success_bg) else colors.secondaryVariant
        val action = if (open == null) Modifier else Modifier.clickable(onClick = open::run)
        Row(
            modifier = Modifier.fillMaxWidth().background(background).then(action)
                .heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 6.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.size(6.dp).background(foreground, CircleShape))
            Text(
                statusText,
                color = foreground,
                fontSize = MirageType.FOOTNOTE.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixToggle(
    activity: ComponentActivity,
    private val title: String,
    private val onChange: Consumer<Boolean>?,
) : MiuixView(activity) {
    var checked by mutableStateOf(false)
    private var summaryText by mutableStateOf<String?>(null)

    @MainThread
    fun setSummary(text: String?) {
        summaryText = text?.takeIf { it.isNotEmpty() }
    }

    @Composable
    override fun MiuixContent() {
        SuperSwitch(
            title = title,
            summary = summaryText,
            checked = checked,
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            onCheckedChange = { if (onChange == null) checked = it else onChange.accept(it) },
            enabled = composeEnabled,
        )
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixButton(activity: ComponentActivity, label: String, private val action: View.OnClickListener) :
    MiuixView(activity) {
    var text by mutableStateOf(label)
    var primary by mutableStateOf(false)
    var compact by mutableStateOf(false)
    var accessibilityLabel by mutableStateOf<String?>(null)
    private var segmentSelected by mutableStateOf<Boolean?>(null)

    @MainThread
    fun setSegmentSelected(selected: Boolean) {
        segmentSelected = selected
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        val prominent = primary || segmentSelected == true
        val background = when {
            prominent -> colors.primary
            segmentSelected == false -> Color.Transparent
            else -> colors.secondaryVariant
        }
        val description = accessibilityLabel
        val selectedSegment = segmentSelected
        Button(
            onClick = { action.onClick(this) },
            modifier = if (selectedSegment == null) Modifier else Modifier.semantics {
                selected = selectedSegment
            },
            enabled = composeEnabled,
            minWidth = if (compact) 0.dp else 52.dp,
            minHeight = if (compact) 44.dp else 48.dp,
            insideMargin = PaddingValues(horizontal = if (compact) 4.dp else 12.dp, vertical = 6.dp),
            colors = ButtonDefaults.buttonColors(
                color = background,
                disabledColor = if (prominent) colors.disabledPrimaryButton else colors.disabledSecondaryVariant,
            ),
        ) {
            val foreground = when {
                composeEnabled && prominent -> colors.onPrimary
                composeEnabled -> colors.onSecondaryVariant
                prominent -> colors.disabledOnPrimaryButton
                else -> colors.onSurfaceSecondary
            }
            Text(
                text = text,
                modifier = if (description == null) Modifier else Modifier.clearAndSetSemantics {
                    contentDescription = description
                },
                style = MiuixTheme.textStyles.button,
                fontSize = if (compact) MirageType.FOOTNOTE.sp else MirageType.SUBHEAD.sp,
                color = foreground,
                textAlign = TextAlign.Center,
                maxLines = if (compact) 2 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
