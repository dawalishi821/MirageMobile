package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import android.os.IBinder
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.atomic.AtomicBoolean
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

internal class MiuixInputController(
    private val activity: ComponentActivity,
    label: String,
    inputType: Int,
) {
    private var value by mutableStateOf(TextFieldValue())
    private var validation by mutableStateOf<String?>(null)
    val errorMessage: String? get() = validation
    private var focusRequest by mutableIntStateOf(0)
    private var clearRequest by mutableIntStateOf(0)
    private var focused by mutableStateOf(false)
    private val multiline = inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
    private val secret = inputType and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD
    private val numeric = inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER
    private val suggestions = !secret && inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0

    var enabled by mutableStateOf(true)
    var hint by mutableStateOf(label)
    var placeholder by mutableStateOf<String?>(null)
    var imeOptions by mutableIntStateOf(EditorInfo.IME_ACTION_NONE)
    var action: Runnable? = null
    var textChanged: Runnable? = null
    var selectAllOnFocus = false
    var maxLength = Int.MAX_VALUE

    fun getText(): String = value.text

    fun setText(text: String) {
        val filtered = filter(text)
        if (filtered == value.text) return
        value = TextFieldValue(filtered, TextRange(filtered.length))
        validation = null
        textChanged?.run()
    }

    fun length(): Int = value.text.length

    fun getSelectionEnd(): Int = value.selection.end

    fun setSelection(index: Int) {
        value = value.copy(selection = TextRange(index.coerceIn(0, length())))
    }

    fun setError(message: String?) {
        validation = message
    }

    fun focusInput() {
        focusRequest++
    }

    @JvmOverloads
    fun clearInputFocus(viewWindowToken: IBinder? = null) {
        focusRequest = 0
        clearRequest++
        val token = viewWindowToken ?: activity.window?.decorView?.windowToken
        if (token != null) {
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
        }
    }

    fun isInputFocused(): Boolean = focused

    private fun filter(text: String): String {
        val accepted = if (numeric) text.filter { it in '0'..'9' } else text
        if (accepted.length <= maxLength) return accepted
        val end = if (maxLength > 0 && accepted[maxLength - 1].isHighSurrogate()) maxLength - 1 else maxLength
        return accepted.substring(0, end)
    }

    @Composable
    fun Field(
        modifier: Modifier = Modifier,
        backgroundColor: Color = MiuixTheme.colorScheme.secondaryVariant,
        errorColor: Color = colorResource(R.color.mirage_error),
        validationBelow: Boolean = true,
        verticalPadding: Dp = 12.dp,
    ) {
        val requester = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val enterDown = remember { AtomicBoolean(false) }
        LaunchedEffect(focusRequest, enabled) {
            if (focusRequest != 0 && enabled) {
                focusRequest = 0
                requester.requestFocus()
                keyboard?.show()
            }
        }
        LaunchedEffect(clearRequest) {
            if (clearRequest > 0) {
                clearRequest = 0
                keyboard?.hide()
                if (focused) focusManager.clearFocus()
            }
        }
        LaunchedEffect(focused) {
            if (focused && selectAllOnFocus) {
                // A tap can set the caret after requesting focus. Select the text after that gesture.
                withFrameNanos { }
                if (focused) value = value.copy(selection = TextRange(0, length()))
            }
        }
        val problem = validation
        val submit = {
            action?.run()
            Unit
        }
        val keyboardAction = when (imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> ImeAction.Search
            EditorInfo.IME_ACTION_NEXT -> ImeAction.Next
            EditorInfo.IME_ACTION_GO -> ImeAction.Go
            EditorInfo.IME_ACTION_DONE -> ImeAction.Done
            else -> ImeAction.Default
        }
        val colors = MiuixTheme.colorScheme
        val onValueChange: (TextFieldValue) -> Unit = { next ->
            val was = value.text
            val filtered = filter(next.text)
            value = if (filtered == next.text) next else TextFieldValue(
                filtered,
                TextRange(next.selection.end.coerceAtMost(filtered.length)),
            )
            if (was != filtered) {
                validation = null
                textChanged?.run()
            }
        }
        val fieldModifier = Modifier.fillMaxWidth()
            .focusRequester(requester)
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) {
                    enterDown.set(false)
                }
            }
            .onPreviewKeyEvent {
                if (!enabled || action == null || (it.key != Key.Enter && it.key != Key.NumPadEnter)) {
                    false
                } else {
                    when (it.type) {
                        KeyEventType.KeyDown -> enterDown.set(true)
                        KeyEventType.KeyUp -> if (enterDown.getAndSet(false)) {
                            submit()
                        }
                        else -> Unit
                    }
                    true
                }
            }
            .semantics {
                contentDescription = hint
                if (problem != null) error(problem)
            }
        val textStyle = MiuixTheme.textStyles.main.copy(
            fontSize = MirageType.BODY.sp,
            color = if (enabled) colors.onSurface else colors.onSurfaceSecondary,
            textAlign = if (numeric) TextAlign.Center else TextAlign.Start,
        )
        val fieldKeyboardOptions = KeyboardOptions(
            keyboardType = when {
                secret -> KeyboardType.Password
                numeric -> KeyboardType.Number
                else -> KeyboardType.Text
            },
            autoCorrectEnabled = suggestions,
            imeAction = keyboardAction,
        )
        val fieldKeyboardActions = if (action == null) KeyboardActions.Default else KeyboardActions(
            onSearch = { submit() },
            onNext = { submit() },
            onGo = { submit() },
            onDone = { submit() },
        )
        val borderColor = if (problem == null) colors.onPrimaryContainer else errorColor
        Column(modifier.fillMaxWidth()) {
            if (numeric) {
                // Miuix TextField anchors its inner TextField inside a CenterStart Box without
                // fillMaxWidth/propagateMinConstraints, so single-line centered digits shift left
                // on fields wider than Compose's ~10-char default minWidth.
                val shape = remember { SmoothRoundedCornerShape(16.dp) }
                val interactionSource = remember { MutableInteractionSource() }
                val isFocused by interactionSource.collectIsFocusedAsState()
                val showBorder = isFocused || problem != null
                val borderWidth by animateDpAsState(
                    targetValue = if (showBorder) 2.dp else 0.dp,
                    label = "inputBorderWidth",
                )
                val animatedBorderColor by animateColorAsState(
                    targetValue = if (showBorder) borderColor else backgroundColor,
                    label = "inputBorderColor",
                )
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = fieldModifier,
                    enabled = enabled,
                    textStyle = textStyle,
                    keyboardOptions = fieldKeyboardOptions,
                    keyboardActions = fieldKeyboardActions,
                    singleLine = true,
                    minLines = 1,
                    maxLines = 1,
                    visualTransformation = VisualTransformation.None,
                    interactionSource = interactionSource,
                    cursorBrush = SolidColor(colors.primary),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(backgroundColor, shape)
                                .then(
                                    if (borderWidth > 0.dp) {
                                        Modifier.border(borderWidth, animatedBorderColor, shape)
                                    } else {
                                        Modifier
                                    },
                                )
                                .padding(horizontal = 5.dp, vertical = verticalPadding),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                                propagateMinConstraints = true,
                            ) {
                                innerTextField()
                            }
                        }
                    },
                )
            } else {
                TextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = fieldModifier,
                    insideMargin = DpSize(12.dp, verticalPadding),
                    label = placeholder ?: hint,
                    labelColor = colors.onSurfaceSecondary,
                    useLabelAsPlaceholder = true,
                    enabled = enabled,
                    textStyle = textStyle,
                    keyboardOptions = fieldKeyboardOptions,
                    keyboardActions = fieldKeyboardActions,
                    visualTransformation = if (secret) PasswordVisualTransformation('*') else VisualTransformation.None,
                    singleLine = !multiline,
                    minLines = if (multiline) 3 else 1,
                    maxLines = if (multiline) 6 else 1,
                    borderColor = borderColor,
                    backgroundColor = backgroundColor,
                )
            }
            if (problem != null && validationBelow) {
                Text(problem, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    color = errorColor, fontSize = MirageType.CAPTION.sp)
            }
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixInput(
    activity: ComponentActivity,
    label: String,
    inputType: Int,
) : MiuixView(activity) {
    private val controller = MiuixInputController(activity, label, inputType)

    val errorMessage: String? get() = controller.errorMessage

    var hint: String
        get() = controller.hint
        set(value) { controller.hint = value }

    var placeholder: String?
        get() = controller.placeholder
        set(value) { controller.placeholder = value }

    var imeOptions: Int
        get() = controller.imeOptions
        set(value) { controller.imeOptions = value }

    var action: Runnable?
        get() = controller.action
        set(value) { controller.action = value }

    var textChanged: Runnable?
        get() = controller.textChanged
        set(value) { controller.textChanged = value }

    var selectAllOnFocus: Boolean
        get() = controller.selectAllOnFocus
        set(value) { controller.selectAllOnFocus = value }

    var maxLength: Int
        get() = controller.maxLength
        set(value) { controller.maxLength = value }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        controller.enabled = enabled
    }

    fun getText(): String = controller.getText()

    @MainThread
    fun setText(text: String) = controller.setText(text)

    fun length(): Int = controller.length()

    fun getSelectionEnd(): Int = controller.getSelectionEnd()

    @MainThread
    fun setSelection(index: Int) = controller.setSelection(index)

    @MainThread
    fun setError(message: String?) = controller.setError(message)

    @MainThread
    fun focusInput() = controller.focusInput()

    @MainThread
    fun clearInputFocus() = controller.clearInputFocus(windowToken)

    fun isInputFocused(): Boolean = controller.isInputFocused()

    @Composable
    override fun MiuixContent() {
        controller.Field()
    }
}
