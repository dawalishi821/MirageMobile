package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.view.View
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.annotation.MainThread
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.unit.IntSize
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
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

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
    private var topTabsSelected by mutableStateOf<Int?>(null)
    private var topTabSelect by mutableStateOf<IntConsumer?>(null)
    private var connectionStatus by mutableStateOf<String?>(null)
    private var connectionConnected by mutableStateOf(false)
    private var connectionClick by mutableStateOf<Runnable?>(null)

    @MainThread
    fun renderConnection(status: String?, connected: Boolean, onClick: Runnable?) {
        connectionStatus = status?.takeIf { it.isNotEmpty() }
        connectionConnected = connected
        connectionClick = onClick
    }

    @MainThread
    fun setTopTabs(selectedIndex: Int?, onSelect: IntConsumer?) {
        topTabsSelected = selectedIndex
        topTabSelect = onSelect
    }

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
        val onConnectionClick = remember(connectionClick) {
            connectionClick?.let { click -> { click.run() } }
        }
        val onTopTabSelect = remember(topTabSelect) {
            topTabSelect?.let { select -> { idx: Int -> select.accept(idx) } }
        }
        BrandedTopBar(
            page = title,
            onBack = if (showBack) back::run else null,
            actionCount = actions.size,
            connectionStatus = connectionStatus,
            connectionConnected = connectionConnected,
            onConnectionClick = onConnectionClick,
            topTabsSelected = topTabsSelected,
            onTopTabSelect = onTopTabSelect,
        ) {
            for (action in actions) {
                ToolbarIcon(
                    icon = action.icon,
                    label = action.label,
                    onClick = action.run::run,
                )
            }
        }
    }

    private data class HeaderAction(
        @param:DrawableRes @get:DrawableRes val icon: Int,
        val label: String,
        val run: Runnable,
    )
}

@Composable
internal fun BrandedTopBar(
    page: String,
    onBack: (() -> Unit)?,
    actionCount: Int,
    modifier: Modifier = Modifier,
    connectionStatus: String? = null,
    connectionConnected: Boolean = false,
    onConnectionClick: (() -> Unit)? = null,
    topTabsSelected: Int? = null,
    onTopTabSelect: ((Int) -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
) {
    val brand = stringResource(R.string.brand_name)
    val brandStyle = remember { TextStyle(fontSize = MirageType.TITLE.sp, fontWeight = FontWeight.SemiBold) }
    val tabLabelStyle = remember { TextStyle(fontSize = MirageType.SUBHEAD.sp, fontWeight = FontWeight.Bold) }
    val statusTextStyle = remember { TextStyle(fontSize = MirageType.CAPTION.sp, fontWeight = FontWeight.Medium) }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val titleWidth = remember(brand, textMeasurer, density) {
        with(density) {
            textMeasurer.measure(brand, style = brandStyle, maxLines = 1).size.width.toDp()
        }
    }
    val showTopTabs = topTabsSelected != null && onTopTabSelect != null
    val tabLabels = if (showTopTabs) BottomNavigation.Tab.entries.map { tabIconAndLabel(it).second } else emptyList()
    val tabsWidth = remember(tabLabels, textMeasurer, density) {
        if (tabLabels.isEmpty()) {
            0.dp
        } else {
            with(density) {
                var sum = 6.dp + 3.dp * (tabLabels.size - 1)
                for (label in tabLabels) {
                    val labelW = textMeasurer.measure(label, style = tabLabelStyle, maxLines = 1).size.width.toDp()
                    sum += 20.dp + 18.dp + 5.dp + labelW
                }
                sum
            }
        }
    }
    val statusPillWidth = remember(connectionStatus, textMeasurer, density) {
        if (connectionStatus.isNullOrEmpty()) {
            0.dp
        } else {
            with(density) {
                val labelW = textMeasurer.measure(
                    connectionStatus,
                    style = statusTextStyle,
                    maxLines = 1,
                ).size.width.toDp()
                // 24dp horizontal padding + 7dp dot + 7dp spacing = 38dp chrome, capped at 220dp + 6dp end padding.
                (labelW + 38.dp).coerceAtMost(220.dp) + 6.dp
            }
        }
    }
    Surface(modifier = modifier.fillMaxWidth(), color = colorResource(R.color.mirage_bar)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val leftPadding = if (onBack == null) 16.dp else 2.dp
            val showInlineStatus = !connectionStatus.isNullOrEmpty()
            val statusReserve = when {
                !showInlineStatus -> 0.dp
                showTopTabs -> minOf(112.dp, statusPillWidth) + 8.dp
                else -> statusPillWidth + 8.dp
            }
            val brandEndReserve = if (showTopTabs) 12.dp else 0.dp
            val required = titleWidth + leftPadding + brandEndReserve + 8.dp + tabsWidth + statusReserve +
                48.dp * (actionCount + if (onBack == null) 0 else 1)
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
                    if (showTopTabs) {
                        Text(
                            brand,
                            color = Color.White,
                            style = brandStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                        HeaderCapsuleTabs(
                            selected = topTabsSelected,
                            onSelect = onTopTabSelect,
                        )
                        if (showInlineStatus) {
                            Box(
                                modifier = Modifier.weight(1f).padding(start = 8.dp, end = 6.dp),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                HeaderConnectionPill(
                                    status = connectionStatus,
                                    connected = connectionConnected,
                                    onClick = onConnectionClick,
                                )
                            }
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    } else {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                brand,
                                color = Color.White,
                                style = brandStyle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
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
                        if (showInlineStatus) {
                            HeaderConnectionPill(
                                status = connectionStatus,
                                connected = connectionConnected,
                                onClick = onConnectionClick,
                                modifier = Modifier.padding(start = 8.dp, end = 6.dp),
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
private fun HeaderCapsuleTabs(
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    val semantic = LocalMirageColors.current
    val brandBar = colorResource(R.color.mirage_bar)
    val reduceMotion = MirageMotion.rememberReduceMotion()
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(semantic.headerPillSurface)
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (tab in BottomNavigation.Tab.entries) {
            val (icon, label) = tabIconAndLabel(tab)
            val active = tab.ordinal == selected
            val interactionSource = remember(tab) { MutableInteractionSource() }
            val contentTint by animateColorAsState(
                targetValue = if (active) brandBar else Color.White.copy(alpha = 0.90f),
                animationSpec = MirageMotion.colorTween(reduceMotion),
                label = "capsuleTabTint",
            )
            val bg by animateColorAsState(
                targetValue = if (active) Color.White else Color.Transparent,
                animationSpec = MirageMotion.colorTween(reduceMotion),
                label = "capsuleTabBg",
            )
            Row(
                modifier = Modifier
                    .miragePressScale(interactionSource, pressedScale = 0.93f)
                    .clip(CircleShape)
                    .background(bg)
                    .selectable(
                        selected = active,
                        interactionSource = interactionSource,
                        indication = null,
                        role = Role.Tab,
                        onClick = { onSelect(tab.ordinal) },
                    )
                    .heightIn(min = 40.dp)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    tint = contentTint,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = label,
                    color = contentTint,
                    fontSize = MirageType.SUBHEAD.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun HeaderConnectionPill(
    status: String,
    connected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalMirageColors.current
    val reduceMotion = MirageMotion.rememberReduceMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val pillBackground by animateColorAsState(
        targetValue = if (connected) semantic.badgeSuccess else semantic.headerPillSurface,
        animationSpec = MirageMotion.colorTween(reduceMotion),
        label = "connPillBg",
    )
    val dotColor by animateColorAsState(
        targetValue = if (connected) Color.White else Color.White.copy(alpha = 0.72f),
        animationSpec = MirageMotion.colorTween(reduceMotion),
        label = "connDotColor",
    )
    val clickMod = if (onClick == null) {
        Modifier
    } else {
        Modifier
            .miragePressScale(interactionSource, pressedScale = 0.94f)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
    }
    Row(
        modifier = modifier
            .widthIn(max = 220.dp)
            .animateContentSize(animationSpec = MirageMotion.snappySpring<IntSize>(reduceMotion))
            .clip(CircleShape)
            .background(pillBackground)
            .then(clickMod)
            .heightIn(min = 36.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.size(7.dp).background(dotColor, CircleShape))
        Text(
            text = status,
            color = Color.White,
            fontSize = MirageType.CAPTION.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
        val colors = MiuixTheme.colorScheme
        val accent = colorResource(R.color.mirage_accent)
        val reduceMotion = MirageMotion.rememberReduceMotion()
        Surface(color = colors.surface) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider()
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Row(
                        Modifier
                            .widthIn(max = WindowLayout.BOTTOM_NAV_MAX_WIDTH_DP.dp)
                            .fillMaxWidth()
                            .selectableGroup(),
                    ) {
                        for (tab in BottomNavigation.Tab.entries) {
                            val (icon, label) = tabIconAndLabel(tab)
                            val active = tab.ordinal == selected
                            val interactionSource = remember(tab) { MutableInteractionSource() }
                            val tint by animateColorAsState(
                                targetValue = if (active) accent else colors.onSurfaceSecondary,
                                animationSpec = MirageMotion.colorTween(reduceMotion),
                                label = "bottomNavTint",
                            )
                            val iconScale by animateFloatAsState(
                                targetValue = if (active) 1.07f else 1f,
                                animationSpec = MirageMotion.bouncySpring(reduceMotion, visibilityThreshold = 0.001f),
                                label = "bottomNavIconScale",
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .miragePressScale(interactionSource, pressedScale = 0.91f)
                                    .selectable(
                                        selected = active,
                                        interactionSource = interactionSource,
                                        indication = null,
                                        role = Role.Tab,
                                        onClick = { openTab.accept(tab.ordinal) },
                                    )
                                    .heightIn(min = 60.dp)
                                    .padding(vertical = 6.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    painterResource(icon),
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.graphicsLayer {
                                        scaleX = iconScale
                                        scaleY = iconScale
                                    },
                                )
                                Text(
                                    label,
                                    color = tint,
                                    fontSize = MirageType.CAPTION.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixNavigationRail(
    activity: ComponentActivity,
    private val selected: Int,
    private val openTab: IntConsumer,
) : MiuixView(activity) {
    private var bottomInsetPxState by mutableIntStateOf(0)

    @MainThread
    fun setBottomInsetPx(insetPx: Int) {
        bottomInsetPxState = maxOf(0, insetPx)
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        val accent = colorResource(R.color.mirage_accent)
        val reduceMotion = MirageMotion.rememberReduceMotion()
        val bottomInsetDp = with(LocalDensity.current) { bottomInsetPxState.toDp() }
        Surface(
            modifier = Modifier
                .width(WindowLayout.NAVIGATION_RAIL_WIDTH_DP.dp)
                .fillMaxHeight(),
            color = colors.surface,
        ) {
            Row(Modifier.fillMaxHeight()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 12.dp + bottomInsetDp)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    for (tab in BottomNavigation.Tab.entries) {
                        val (icon, label) = tabIconAndLabel(tab)
                        val active = tab.ordinal == selected
                        val interactionSource = remember(tab) { MutableInteractionSource() }
                        val tint by animateColorAsState(
                            targetValue = if (active) accent else colors.onSurfaceSecondary,
                            animationSpec = MirageMotion.colorTween(reduceMotion),
                            label = "railTint",
                        )
                        val indicator by animateColorAsState(
                            targetValue = if (active) colors.primaryContainer else Color.Transparent,
                            animationSpec = MirageMotion.colorTween(reduceMotion),
                            label = "railIndicator",
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (active) 1.07f else 1f,
                            animationSpec = MirageMotion.bouncySpring(reduceMotion, visibilityThreshold = 0.001f),
                            label = "railIconScale",
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .miragePressScale(interactionSource, pressedScale = 0.92f)
                                .clip(SmoothRoundedCornerShape(14.dp))
                                .background(indicator)
                                .selectable(
                                    selected = active,
                                    interactionSource = interactionSource,
                                    indication = null,
                                    role = Role.Tab,
                                    onClick = { openTab.accept(tab.ordinal) },
                                )
                                .heightIn(min = 62.dp)
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                painterResource(icon),
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                },
                            )
                            Text(
                                label,
                                color = tint,
                                fontSize = MirageType.CAPTION.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(colors.dividerLine),
                )
            }
        }
    }
}

private fun tabIconAndLabel(tab: BottomNavigation.Tab): Pair<Int, String> = when (tab) {
    BottomNavigation.Tab.DOWNLOADS ->
        R.drawable.ic_tab_downloads to AppLocale.tr("已下载", "Downloads")
    BottomNavigation.Tab.WORKSHOP ->
        R.drawable.ic_tab_workshop to AppLocale.tr("工坊", "Workshop")
    BottomNavigation.Tab.SUBSCRIBED ->
        R.drawable.ic_tab_subscriptions to AppLocale.tr("已订阅", "Subscribed")
}

@SuppressLint("ViewConstructor")
internal class MiuixSettingRow(activity: ComponentActivity, title: String, private val open: Runnable) :
    MiuixView(activity) {
    private var label by mutableStateOf(title)
    private var summaryText by mutableStateOf<String?>(null)
    private var trailingText by mutableStateOf<String?>(null)
    private var actionLinkText by mutableStateOf<String?>(null)
    private var actionLinkHandler by mutableStateOf<Runnable?>(null)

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

    @MainThread
    fun setActionLink(text: String?, onClick: Runnable?) {
        actionLinkText = text?.takeIf { it.isNotEmpty() }
        actionLinkHandler = onClick
    }

    @Composable
    override fun MiuixContent() {
        val linkText = actionLinkText
        val linkHandler = actionLinkHandler
        Column(Modifier.fillMaxWidth()) {
            SuperArrow(
                title = label,
                summary = summaryText,
                rightText = trailingText,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                enabled = composeEnabled,
                onClick = { if (composeEnabled) open.run() },
            )
            if (linkText != null && linkHandler != null) {
                Text(
                    text = linkText,
                    color = colorResource(R.color.mirage_accent),
                    fontSize = MirageType.FOOTNOTE.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable(onClick = linkHandler::run)
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                )
            }
        }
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
    private var actionLinkText by mutableStateOf<String?>(null)
    private var actionLinkHandler by mutableStateOf<Runnable?>(null)

    @MainThread
    fun setSummary(text: String?) {
        summaryText = text?.takeIf { it.isNotEmpty() }
    }

    @MainThread
    fun setActionLink(text: String?, onClick: Runnable?) {
        actionLinkText = text?.takeIf { it.isNotEmpty() }
        actionLinkHandler = onClick
    }

    @Composable
    override fun MiuixContent() {
        val linkText = actionLinkText
        val linkHandler = actionLinkHandler
        Column(Modifier.fillMaxWidth()) {
            SuperSwitch(
                title = title,
                summary = summaryText,
                checked = checked,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                onCheckedChange = { if (onChange == null) checked = it else onChange.accept(it) },
                enabled = composeEnabled,
            )
            if (linkText != null && linkHandler != null) {
                Text(
                    text = linkText,
                    color = colorResource(R.color.mirage_accent),
                    fontSize = MirageType.FOOTNOTE.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable(onClick = linkHandler::run)
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                )
            }
        }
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
        val reduceMotion = MirageMotion.rememberReduceMotion()
        val prominent = primary || segmentSelected == true
        val background by animateColorAsState(
            targetValue = when {
                prominent -> colors.primary
                segmentSelected == false -> Color.Transparent
                else -> colors.secondaryVariant
            },
            animationSpec = MirageMotion.colorTween(reduceMotion),
            label = "miuixButtonBg",
        )
        val foreground by animateColorAsState(
            targetValue = when {
                composeEnabled && prominent -> colors.onPrimary
                composeEnabled -> colors.onSecondaryVariant
                prominent -> colors.disabledOnPrimaryButton
                else -> colors.onSurfaceSecondary
            },
            animationSpec = MirageMotion.colorTween(reduceMotion),
            label = "miuixButtonFg",
        )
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
            AutoFitButtonText(
                text = text,
                modifier = if (description == null) Modifier else Modifier.clearAndSetSemantics {
                    contentDescription = description
                },
                style = MiuixTheme.textStyles.button,
                maxFontSize = if (compact) MirageType.FOOTNOTE.sp else MirageType.SUBHEAD.sp,
                color = foreground,
                textAlign = TextAlign.Center,
                fallbackMaxLines = 2,
            )
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixDensityToggle(
    activity: ComponentActivity,
    initialIndex: Int,
    private val onSelect: IntConsumer,
) : MiuixView(activity) {
    private var selected by mutableIntStateOf(initialIndex)

    @MainThread
    fun setSelectedIndex(index: Int) {
        selected = index
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        val accent = colorResource(R.color.mirage_accent)
        val reduceMotion = MirageMotion.rememberReduceMotion()
        val options = remember(AppLocale.isEnglish()) {
            listOf(
                AppLocale.tr("小", "S") to AppLocale.tr("小图标", "Small cards"),
                AppLocale.tr("中", "M") to AppLocale.tr("中图标", "Medium cards"),
                AppLocale.tr("大", "L") to AppLocale.tr("大图标", "Large cards"),
            )
        }
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(colors.secondaryVariant)
                .padding(3.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (index in options.indices) {
                val (label, description) = options[index]
                val active = index == selected
                val interactionSource = remember(index) { MutableInteractionSource() }
                val bg by animateColorAsState(
                    targetValue = if (active) colors.surface else Color.Transparent,
                    animationSpec = MirageMotion.colorTween(reduceMotion),
                    label = "densityToggleBg",
                )
                val fg by animateColorAsState(
                    targetValue = if (active) accent else colors.onSurfaceSecondary,
                    animationSpec = MirageMotion.colorTween(reduceMotion),
                    label = "densityToggleFg",
                )
                Box(
                    modifier = Modifier
                        .miragePressScale(interactionSource, pressedScale = 0.90f)
                        .clip(CircleShape)
                        .background(bg)
                        .selectable(
                            selected = active,
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Tab,
                            onClick = {
                                selected = index
                                onSelect.accept(index)
                            },
                        )
                        .heightIn(min = 38.dp)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics { contentDescription = description },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = fg,
                        fontSize = MirageType.CAPTION.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixSegmentedToggle(
    activity: ComponentActivity,
    labels: Array<String>,
    initialIndex: Int,
    private val onSelect: IntConsumer,
) : MiuixView(activity) {
    private val labels = labels.copyOf()
    private var selected by mutableIntStateOf(
        initialIndex.coerceIn(0, (labels.size - 1).coerceAtLeast(0)),
    )

    @MainThread
    fun setSelectedIndex(index: Int) {
        if (index in labels.indices) {
            selected = index
        }
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        val reduceMotion = MirageMotion.rememberReduceMotion()
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(colors.secondaryVariant)
                .padding(3.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (index in labels.indices) {
                val active = index == selected
                val interactionSource = remember(index) { MutableInteractionSource() }
                val bg by animateColorAsState(
                    targetValue = if (active) colors.primary else Color.Transparent,
                    animationSpec = MirageMotion.colorTween(reduceMotion),
                    label = "segmentToggleBg",
                )
                val fg by animateColorAsState(
                    targetValue = if (active) colors.onPrimary else colors.onSurfaceSecondary,
                    animationSpec = MirageMotion.colorTween(reduceMotion),
                    label = "segmentToggleFg",
                )
                Box(
                    modifier = Modifier
                        .miragePressScale(interactionSource, pressedScale = 0.92f)
                        .clip(CircleShape)
                        .background(bg)
                        .selectable(
                            selected = active,
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Tab,
                            onClick = {
                                selected = index
                                onSelect.accept(index)
                            },
                        )
                        .heightIn(min = 34.dp)
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = labels[index],
                        color = fg,
                        fontSize = MirageType.FOOTNOTE.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
