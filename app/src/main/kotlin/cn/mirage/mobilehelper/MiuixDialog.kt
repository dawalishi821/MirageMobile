package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.function.BiConsumer
import java.util.function.Consumer
import java.util.function.IntConsumer
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

internal class MiuixDialog(activity: ComponentActivity) :
    MiuixModalDialog(activity = activity, dimAmount = 0.37f, horizontalPadding = 20.dp, resizeForIme = true) {
    private data class Action(
        val label: String,
        val callback: Runnable?,
        val autoDismiss: Boolean = true,
        val destructive: Boolean = false,
    )

    private var dialogTitle: String? = null
    private var message: String? = null
    private var body: View? = null
    private var choices = emptyList<String>()
    private var onItem: IntConsumer? = null
    private var onMulti: BiConsumer<Int, Boolean>? = null
    var selectedIndex by mutableIntStateOf(-1)
        private set
    private var singleChoice = false
    private var multiChoice = false
    private var allChoiceAtStart = false
    private var checked by mutableStateOf(emptySet<Int>())
    private var positive: Action? = null
    private var negative: Action? = null
    private var neutral: Action? = null
    var positiveEnabled by mutableStateOf(true)
    var negativeEnabled by mutableStateOf(true)
    var dark by mutableStateOf(false)
    private var maxWidthDp by mutableIntStateOf(WindowLayout.DEFAULT_DIALOG_MAX_WIDTH_DP)

    override val useDarkTheme: Boolean
        get() = dark

    init {
        setCanceledOnTouchOutside(true)
    }

    fun title(value: String) = apply { dialogTitle = value }
    fun maxWidthDp(value: Int) = apply { maxWidthDp = value.coerceAtLeast(320) }
    fun message(value: String) = apply { message = value }
    fun content(view: View) = apply { body = view }
    fun allChoiceAtStart(enabled: Boolean) = apply { allChoiceAtStart = enabled }
    fun positive(label: String, callback: Runnable?) = apply { positive = Action(label, callback) }
    fun submit(label: String, callback: Runnable) = apply { positive = Action(label, callback, autoDismiss = false) }
    fun negative(label: String, callback: Runnable?) = apply { negative = Action(label, callback) }
    fun neutral(label: String, callback: Runnable?) = apply { neutral = Action(label, callback) }

    /**
     * Confirming action that destroys data the person deliberately asked to remove (Delete, Sign Out).
     * Rendered in the error color instead of the primary fill so it is never mistaken for a safe default.
     */
    fun destructive(label: String, callback: Runnable?) = apply {
        positive = Action(label, callback, destructive = true)
    }

    /**
     * Destructive option the person did not come here to choose (e.g. "Cancel transfer" when they only
     * wanted to hide a bar). Placed in the secondary slot, in the error color; keep the safe action positive.
     */
    fun negativeDestructive(label: String, callback: Runnable?) = apply {
        negative = Action(label, callback, destructive = true)
    }

    fun items(values: Array<String>, callback: IntConsumer) = apply {
        choices = values.toList()
        singleChoice = false
        multiChoice = false
        onItem = callback
    }

    fun singleChoiceItems(values: Array<String>, selected: Int, callback: IntConsumer?) = apply {
        choices = values.toList()
        selectedIndex = selected.coerceIn(-1, values.lastIndex)
        singleChoice = true
        multiChoice = false
        onItem = callback
    }

    fun multiChoiceItems(values: Array<String>, callback: BiConsumer<Int, Boolean>) = apply {
        choices = values.toList()
        singleChoice = false
        multiChoice = true
        onMulti = callback
    }

    fun multiChoiceItems(values: Array<String>, selected: IntArray, callback: Consumer<IntArray>) = apply {
        choices = values.toList()
        singleChoice = false
        multiChoice = true
        checked = ChoiceSelection.normalize(selected.asIterable(), choices.size, allChoiceAtStart)
        onMulti = null
        positive(AppLocale.tr("确定", "OK"), Runnable { callback.accept(checked.sorted().toIntArray()) })
        negative(AppLocale.tr("取消", "Cancel"), null)
    }

    @Composable
    override fun ModalContent() {
        val colors = MiuixTheme.colorScheme
        Surface(
            modifier = Modifier.widthIn(max = maxWidthDp.dp).fillMaxWidth()
                .then(if (singleChoice) Modifier.selectableGroup() else Modifier),
            color = colors.surfaceVariant,
            shape = SmoothRoundedCornerShape(24.dp),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                dialogTitle?.let {
                    Text(it, Modifier.fillMaxWidth().padding(bottom = 10.dp).semantics { heading() },
                        color = colors.onSurface, fontSize = MirageType.TITLE.sp,
                        fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                }

                if (body == null) {
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        if (message != null) item(key = "message") { Message() }
                        itemsIndexed(choices, key = { index, _ -> index }) { index, label ->
                            Choice(index, label)
                        }
                    }
                } else {
                    val bodyModifier = if (body is ScrollView) {
                        Modifier.weight(1f, fill = false)
                    } else {
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    }
                    Column(bodyModifier) {
                        Message()
                        Choices()
                        AndroidView(
                            factory = {
                                requireNotNull(body).apply {
                                    (parent as? ViewGroup)?.removeView(this)
                                    outlineProvider = ViewOutlineProvider.BOUNDS
                                    clipToOutline = true
                                }
                            },
                            modifier = Modifier.fillMaxWidth().clipToBounds(),
                        )
                    }
                }

                val buttonEntries = buildList {
                    neutral?.let { add(DialogButtonEntry(it, enabled = true, primary = false)) }
                    negative?.let { add(DialogButtonEntry(it, enabled = negativeEnabled, primary = false)) }
                    positive?.let { add(DialogButtonEntry(it, enabled = positiveEnabled, primary = true)) }
                }
                if (buttonEntries.isNotEmpty()) {
                    DialogButtonRow(buttonEntries)
                }
            }
        }
    }

    @Composable
    private fun Message() {
        message?.let {
            Text(it, Modifier.fillMaxWidth().padding(vertical = 6.dp),
                color = MiuixTheme.colorScheme.onSurfaceSecondary, fontSize = MirageType.BODY.sp, lineHeight = 22.sp)
        }
    }

    @Composable
    private fun Choices() {
        Column(if (singleChoice) Modifier.selectableGroup() else Modifier) {
            choices.forEachIndexed { index, label -> Choice(index, label) }
        }
    }

    @Composable
    private fun Choice(index: Int, label: String) {
        val selected = if (singleChoice) selectedIndex == index else index in checked
        Row(
            Modifier.fillMaxWidth().then(when {
                multiChoice -> Modifier.toggleable(selected, role = Role.Checkbox) { value ->
                    checked = ChoiceSelection.toggle(checked, index, value, allChoiceAtStart, choices.size)
                    onMulti?.accept(index, value)
                }
                singleChoice -> Modifier.selectable(selected, role = Role.RadioButton) {
                    selectedIndex = index
                    if (onItem != null) {
                        if (actionConsumed) return@selectable
                        actionConsumed = true
                        onItem?.accept(index)
                        dismiss()
                    }
                }
                else -> Modifier.clickable {
                    if (actionConsumed) return@clickable
                    actionConsumed = true
                    onItem?.accept(index)
                    dismiss()
                }
            }).heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (singleChoice || multiChoice) Checkbox(selected, onCheckedChange = null)
            Text(label, color = MiuixTheme.colorScheme.onSurface, fontSize = MirageType.BODY.sp)
        }
    }

    private data class DialogButtonEntry(
        val action: Action,
        val enabled: Boolean,
        val primary: Boolean,
    )

    @Composable
    private fun DialogButtonRow(entries: List<DialogButtonEntry>) {
        val maxFontSp = MirageType.BODY
        val minFontSp = AdaptiveButtonTextMath.DEFAULT_MIN_FONT_SP
        val horizontalPadDp = 6.dp
        val gapDp = 8.dp
        val labels = entries.map { it.action.label }

        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            val allocation = rememberButtonRowAllocation(
                labels = labels,
                rowWidthPx = constraints.maxWidth.toFloat(),
                gap = gapDp,
                horizontalPadding = horizontalPadDp,
                maxFontSp = maxFontSp,
                minFontSp = minFontSp,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gapDp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                entries.forEachIndexed { index, entry ->
                    DialogButton(
                        action = entry.action,
                        modifier = Modifier.weight(allocation.weights.getOrElse(index) { 1f }),
                        enabled = entry.enabled,
                        primary = entry.primary,
                        maxFontSize = allocation.sharedFontSizeSp.sp,
                        minFontSize = minFontSp.sp,
                        horizontalPadding = horizontalPadDp,
                    )
                }
            }
        }
    }

    @Composable
    private fun DialogButton(
        action: Action,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        primary: Boolean = false,
        maxFontSize: TextUnit = MirageType.BODY.sp,
        minFontSize: TextUnit = AdaptiveButtonTextMath.DEFAULT_MIN_FONT_SP.sp,
        horizontalPadding: Dp = 6.dp,
    ) {
        val colors = MiuixTheme.colorScheme
        val errorColor = colorResource(R.color.mirage_error)
        val buttonColors = if (primary && !action.destructive) {
            ButtonDefaults.buttonColors(
                color = colors.primary,
                disabledColor = colors.disabledPrimaryButton,
            )
        } else {
            ButtonDefaults.buttonColors(
                color = colors.secondaryVariant,
                disabledColor = colors.disabledSecondaryVariant,
            )
        }
        val textColor = when {
            action.destructive -> if (enabled) errorColor else colors.onSurfaceSecondary
            primary -> if (enabled) colors.onPrimary else colors.disabledOnPrimaryButton
            else -> if (enabled) colors.onSecondaryVariant else colors.onSurfaceSecondary
        }
        Button(
            onClick = {
                if (actionConsumed) return@Button
                if (action.autoDismiss) {
                    actionConsumed = true
                }
                action.callback?.run()
                if (action.autoDismiss) {
                    dismiss()
                }
            },
            modifier = modifier,
            enabled = enabled,
            insideMargin = PaddingValues(horizontal = horizontalPadding, vertical = 8.dp),
            minHeight = 46.dp,
            minWidth = 0.dp,
            colors = buttonColors,
        ) {
            AutoFitButtonText(
                text = action.label,
                color = textColor,
                style = MiuixTheme.textStyles.button,
                maxFontSize = maxFontSize,
                minFontSize = minFontSize,
            )
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixSelect(
    private val activity: ComponentActivity,
    private val label: String,
    values: Array<String>,
) : MiuixView(activity) {
    init { require(values.isNotEmpty()) { "A selector must contain at least one choice" } }

    private var options by mutableStateOf(values.copyOf())
    private var selectedIndex by mutableIntStateOf(0)
    private var summaryText by mutableStateOf<String?>(null)
    private var customRightText by mutableStateOf<String?>(null)
    private var activeDialog: MiuixDialog? = null
    var selection: Int
        get() = selectedIndex
        set(value) { selectedIndex = value.coerceIn(options.indices) }
    var onSelectionChanged: IntConsumer? = null

    @MainThread
    fun setValues(nextValues: Array<String>) {
        if (nextValues.isEmpty() || options.contentEquals(nextValues)) return
        options = nextValues.copyOf()
        selectedIndex = selectedIndex.coerceIn(options.indices)
    }

    @MainThread
    fun setRightTextOverride(text: String?) {
        customRightText = text?.takeIf { it.isNotEmpty() }
    }

    @MainThread
    fun setSummary(text: String?) {
        summaryText = text?.takeIf { it.isNotEmpty() }
    }

    @Composable
    override fun MiuixContent() {
        SuperArrow(
            title = label,
            summary = summaryText,
            rightText = customRightText ?: options.getOrElse(selection) { options.first() },
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            enabled = composeEnabled,
            onClick = select@{
                if (!composeEnabled) return@select
                if (activeDialog?.isShowing == true) return@select
                val currentOptions = options
                val dialog = MiuixDialog(activity).title(label)
                    .singleChoiceItems(currentOptions, selection) {
                        selection = it
                        onSelectionChanged?.accept(it)
                    }
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                activeDialog = dialog
                dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
                dialog.show()
            },
        )
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixMultiSelect(
    private val activity: ComponentActivity,
    private val label: String,
    private val values: Array<String>,
    private val hasAllChoice: Boolean,
) : MiuixView(activity) {
    private var selected by mutableStateOf(emptySet<Int>())
    private var activeDialog: MiuixDialog? = null
    var onSelectionChanged: Consumer<IntArray>? = null

    @MainThread
    fun setSelection(indices: IntArray) {
        selected = ChoiceSelection.normalize(indices.asIterable(), values.size, hasAllChoice)
    }
    fun getSelection(): IntArray = selected.sorted().toIntArray()

    @Composable
    override fun MiuixContent() {
        SuperArrow(
            title = label,
            rightText = when (selected.size) {
                0 -> AppLocale.tr("全部", "All")
                1 -> values.getOrElse(selected.first()) { "" }
                else -> AppLocale.trf("已选 %d 项", "%d selected", selected.size)
            },
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            enabled = composeEnabled,
            onClick = select@{
                if (!composeEnabled) return@select
                if (activeDialog?.isShowing == true) return@select
                val dialog = MiuixDialog(activity).title(label).allChoiceAtStart(hasAllChoice)
                    .multiChoiceItems(values, getSelection()) {
                        setSelection(it)
                        onSelectionChanged?.accept(getSelection())
                    }
                activeDialog = dialog
                dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
                dialog.show()
            },
        )
    }
}
