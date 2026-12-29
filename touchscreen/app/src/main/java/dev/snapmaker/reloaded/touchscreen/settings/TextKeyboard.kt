package dev.snapmaker.reloaded.touchscreen.settings

import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.pressBackground
import dev.snapmaker.reloaded.touchscreen.pressState
import androidx.compose.ui.graphics.SolidColor
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog

private val KEY_SHAPE = RoundedCornerShape(12.dp)
private val NUMERIC_ROWS = listOf("1234", "5678", "90")
private val NUMERIC_SIGNED_ROWS = listOf("1234", "5678", "90.")
private val QWERTY_LOWER_ROWS = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
private val QWERTY_UPPER_ROWS = QWERTY_LOWER_ROWS.map { it.uppercase() }
private val SYMBOL_1_ROWS = listOf("1234567890", "-/:;()$&@\"", ",.?!'")
private val SYMBOL_2_ROWS = listOf("[]{}#%^*+=", "_\\|~<>$£¥·", ",.?!'")

@Composable
private fun KeyboardPreviewBar(title: String, input: State<String>, password: Boolean, help: String, valid: State<Boolean>) {
    val text by input
    Column(Modifier.fillMaxWidth().height(156.dp).background(Color(0xFF212121)).padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        if (title.isNotBlank()) Text(title, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val scroll = rememberScrollState()
        LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
        Text(if (password) "•".repeat(text.length) else text, color = Color.White, fontSize = 40.sp,
            maxLines = 1, modifier = Modifier.horizontalScroll(scroll))
        if (help.isNotBlank()) Text(help, fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (valid.value) Color.LightGray else MaterialTheme.colorScheme.error)
    }
}

/** The stock A400 alphabet/number/symbol keyboard, kept inside the app (no Android IME). */
@Composable
internal fun TextKeyboard(title: String, initial: String, help: String, valid: (String) -> Boolean,
                          onDismiss: () -> Unit, onDone: (String) -> Unit, numeric: Boolean = false,
                          password: Boolean = false, maxLength: Int = Int.MAX_VALUE, signedDecimal: Boolean = false) {
    val input = remember { mutableStateOf(initial) }
    var text by input
    val erase = remember { { if (text.isNotEmpty()) text = text.substring(0, text.offsetByCodePoints(text.length, -1)) } }
    var page by remember { mutableIntStateOf(0) }
    var upper by remember { mutableStateOf(false) }
    val rows = when (page) {
        1 -> SYMBOL_1_ROWS
        2 -> SYMBOL_2_ROWS
        else -> if (upper) QWERTY_UPPER_ROWS else QWERTY_LOWER_ROWS
    }
    val cancel = stringResource(R.string.cancel)
    val done = stringResource(R.string.settings_keyboard_done)
    val space = stringResource(R.string.settings_keyboard_space)
    val isValid = remember(valid) { derivedStateOf { valid(text) } }
    val canTypeMore = remember(maxLength) { derivedStateOf { text.length < maxLength } }
    val canAddDot = remember { derivedStateOf { '.' !in text } }
    StockFullscreenDialog(onDismiss) {
        // Stock view_custom_keyboard.xml: full-width lower panel over an 80% black scrim.
        Column(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .8f))) {
            Spacer(Modifier.height(220.dp))
            KeyboardPreviewBar(title, input, password, help, isValid)
            Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xFF212121)),
                contentAlignment = Alignment.Center) {
                // Preserve the stock widths and stagger instead of squeezing keys into equal weights.
                Box(Modifier.width(1188.dp).height(352.dp)) {
                    if (numeric) {
                        (if (signedDecimal) NUMERIC_SIGNED_ROWS else NUMERIC_ROWS).forEachIndexed { row, letters ->
                            letters.forEachIndexed { column, letter ->
                                KeyboardKey(letter.toString(), 11.75f + column * 238.75f, row * 122.83f,
                                    if (letter == '0' && !signedDecimal) 465.75f else 227f, 110.5f, enabledWhen = if (letter == '.') canAddDot else null) { text += letter }
                            }
                        }
                        KeyboardKey("⌫", 966.75f, 0f, 227f, 233f, special = true,
                            icon = R.drawable.stock_keyboard_delete, repeat = true, onClick = erase)
                        if (signedDecimal) KeyboardKey("±", 728f, 245.66f, 107f, 110.5f, special = true) {
                            text = if (text.startsWith("-")) text.drop(1) else "-$text"
                        }
                        KeyboardKey(if (signedDecimal) "×" else cancel, if (signedDecimal) 847f else 728f, 245.66f, if (signedDecimal) 108f else 227f, 110.5f, special = true, onClick = onDismiss)
                        KeyboardKey(done, 966.75f, 245.66f, 227f, 110.5f, done = true,
                            enabledWhen = isValid) { onDone(text) }
                    } else {
                        rows.forEachIndexed { row, letters ->
                            val start = when {
                                row == 1 && page == 0 -> 65f
                                row == 2 && page == 0 -> 240f
                                row == 2 -> 163f
                                else -> 4f
                            }
                            val keyWidth = if (row == 2 && page != 0) 160f else 107f
                            letters.forEachIndexed { column, letter ->
                                KeyboardKey(letter.toString(), start + column * (keyWidth + 12f),
                                    (if (row == 0) 0f else row * 92f - 2f), keyWidth,
                                    height = if (row == 0) 78f else 80f, enabledWhen = canTypeMore) { text += letter }
                            }
                        }
                        KeyboardKey(if (page == 0) "⇧" else if (page == 1) "#+=" else "123",
                            4f, 182f, if (page == 0) 224f else 107f, special = true,
                            selected = page == 0 && upper,
                            icon = if (page == 0) R.drawable.stock_keyboard_shift else null) {
                            if (page == 0) upper = !upper else page = if (page == 1) 2 else 1
                        }
                        KeyboardKey("⌫", (if (page == 0) 1073f else 1071f), 182f, 112f, special = true,
                            icon = R.drawable.stock_keyboard_delete, repeat = true, onClick = erase)
                        KeyboardKey(if (page == 0) "123" else "ABC", 4f, 274f, 227f, height = 78f, special = true) {
                            page = if (page == 0) 1 else 0; upper = false
                        }
                        KeyboardKey(space, 243f, 274f, 466f, height = 78f, special = true, enabledWhen = canTypeMore) { text += ' ' }
                        KeyboardKey(cancel, 721f, 274f, 227f, height = 78f, special = true, onClick = onDismiss)
                        KeyboardKey(done, 960f, 274f, 227f, height = 78f, done = true,
                            enabledWhen = isValid) { onDone(text) }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyboardKey(label: String, x: Float, y: Float, width: Float, height: Float = 80f,
                        special: Boolean = false, done: Boolean = false, enabledWhen: State<Boolean>? = null,
                        selected: Boolean = false, icon: Int? = null, repeat: Boolean = false, onClick: () -> Unit) {
    val enabled = enabledWhen?.value ?: true
    val interaction = remember { MutableInteractionSource() }
    val pressed = interaction.pressState()
    val action = stockClick(onClick)
    var repeated by remember { mutableStateOf(false) }
    if (repeat) LaunchedEffect(pressed) {
        snapshotFlow { pressed.value }.collectLatest { held ->
            if (!held) return@collectLatest
            repeated = false
            delay(450)
            while (true) {
                repeated = true
                action()
                delay(85)
            }
        }
    }
    val background = when {
        selected -> Color(0xFF6E6E6E)
        done && enabled -> Color(0xFF1A41F5)
        special -> Color(0xFF3E3E3E)
        else -> Color(0xFF2E2E2E)
    }
    Box(Modifier.offset(x.dp, y.dp).size(width.dp, height.dp)
        .pressBackground(pressed, KEY_SHAPE, SolidColor(background), SolidColor(Color(0xFF6E6E6E)))
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = { if (!repeated) action() }),
        contentAlignment = Alignment.Center) {
        if (icon != null) Icon(painterResource(icon), label, Modifier.size(40.dp, 31.dp), tint = Color.Unspecified)
        else Text(label, color = Color.White, fontSize = if (special || done) 40.sp else 34.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Normal)
    }
}

@Composable
internal fun NumberInput(value: String, onValueChange: (String) -> Unit, label: String,
                         modifier: Modifier = Modifier, enabled: Boolean = true) {
    var editing by remember { mutableStateOf(false) }
    OutlinedButton(onClick = stockClick({ editing = true }), enabled = enabled, modifier = modifier) {
        Column { Text(label); Text(value) }
    }
    if (editing && enabled) TextKeyboard(label, value, "", { it.toBigDecimalOrNull() != null },
        onDismiss = { editing = false }, onDone = { onValueChange(it); editing = false }, numeric = true, signedDecimal = true)
}
