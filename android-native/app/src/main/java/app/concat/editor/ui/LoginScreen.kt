// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.R
import app.concat.editor.api.ZxAuth
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CODE_LEN = 4

/**
 * The app's front door (12-18): a phone number, then four underlines for the code.
 * It is deliberately not a form with a submit button - the person types the fourth
 * digit and the app goes, the way the web page does.
 *
 * No password here except the small line at the bottom, and that is not a design
 * choice but a stopgap: while the SMS channel is still the development one, the
 * code only ever lands in the server's own log, so the accounts that already have
 * a password would otherwise have no way in. When the channel goes live that line
 * goes away.
 */
@Composable
fun LoginScreen() {
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var onCode by remember { mutableStateOf(false) }
    var withPassword by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var left by remember { mutableStateOf(0) }
    var devChannel by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val keys = LocalSoftwareKeyboardController.current

    // The countdown the reference sheet showed: `56s 后重新获取`, and no button.
    LaunchedEffect(left) {
        while (left > 0) {
            delay(1000)
            left -= 1
        }
    }
    LaunchedEffect(onCode) {
        if (onCode) {
            delay(120)
            runCatching { focus.requestFocus() }
            keys?.show()
        }
    }

    /** Send the code, then step across to the four boxes. */
    fun send() {
        if (busy || phone.length != 11) return
        busy = true
        error = null
        scope.launch {
            val said = withContext(Dispatchers.IO) { ZxAuth.sendCode(phone) }
            val dev = ZxAuth.lastChannel == "dev"
            busy = false
            error = said
            devChannel = dev
            if (said == null) {
                left = ZxAuth.lastInterval
                code = ""
                onCode = true
            }
        }
    }

    /** Typed the fourth digit: go, and if the code is wrong, empty the boxes again. */
    fun submit() {
        if (busy) return
        busy = true
        error = null
        keys?.hide()
        scope.launch {
            val said = withContext(Dispatchers.IO) { ZxAuth.submitCode(phone, code) }
            busy = false
            error = said
            code = ""
            if (said != null) {
                delay(120)
                runCatching { focus.requestFocus() }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.background)
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 26.dp, vertical = 44.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        Text(
            stringResource(R.string.login_title),
            color = Palette.text,
            fontSize = 26.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.login_subtitle), color = Palette.muted, fontSize = 13.sp)
        Spacer(Modifier.height(30.dp))

        if (withPassword) {
            PasswordDoor(user, pass, busy) { nextUser, nextPass ->
                user = nextUser
                pass = nextPass
            }
            Spacer(Modifier.height(20.dp))
            error?.let { Text(it, color = ConcatColors.warn, fontSize = 13.sp) }
            Spacer(Modifier.height(6.dp))
            Button(
                onClick = {
                    if (busy || user.isBlank() || pass.isBlank()) return@Button
                    busy = true
                    error = null
                    scope.launch {
                        val said = withContext(Dispatchers.IO) { ZxAuth.passwordSignIn(user, pass) }
                        busy = false
                        error = said
                        if (said == null) pass = ""
                    }
                },
                enabled = user.isNotBlank() && pass.isNotBlank() && !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (busy) R.string.login_signing else R.string.login_signIn)) }
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.login_useCode),
                color = Palette.accent,
                fontSize = 13.sp,
                modifier = Modifier
                    .padding(vertical = 8.dp)
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) { withPassword = false; error = null },
            )
            Spacer(Modifier.height(18.dp))
            Text(stringResource(R.string.login_serverNote), color = ConcatColors.fgDim, fontSize = 11.sp)
            return@Column
        }

        if (onCode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ZxAuth.maskPhone(phone), color = Palette.text, fontSize = 16.sp)
                Spacer(Modifier.width(10.dp))
                OutlinedButton(onClick = { onCode = false; code = ""; error = null }, enabled = !busy) {
                    Text(stringResource(R.string.login_change), fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(28.dp))
            Text(stringResource(R.string.login_codeTitle, CODE_LEN), color = Palette.muted, fontSize = 13.sp)
            Spacer(Modifier.height(14.dp))
            CodeBoxes(code, focus, enabled = !busy) { typed ->
                code = typed
                error = null
                if (typed.length == CODE_LEN && !busy) submit()
            }
            Spacer(Modifier.height(22.dp))
            Text(
                stringResource(if (left > 0) R.string.login_again else R.string.login_againNow, left),
                color = if (left > 0) Palette.muted else Palette.accent,
                fontSize = 13.sp,
                modifier = Modifier
                    .padding(vertical = 6.dp)
                    .clickable(
                        enabled = left == 0 && !busy,
                        role = androidx.compose.ui.semantics.Role.Button,
                    ) { send() },
            )
            if (devChannel) {
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.login_devHint), color = ConcatColors.warn, fontSize = 12.sp)
            }
            return@Column
        }

        Text(stringResource(R.string.login_phone), color = Palette.muted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("+86", color = Palette.text, fontSize = 18.sp)
            Spacer(Modifier.width(14.dp))
            BasicTextField(
                value = phone,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(11)
                    phone = digits
                    if (digits.length == 11) error = null
                },
                modifier = Modifier.weight(1f),
                singleLine = true,
                enabled = !busy,
                cursorBrush = SolidColor(Palette.accent),
                textStyle = TextStyle(color = Palette.text, fontSize = 20.sp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                decorationBox = { inner ->
                    Column {
                        inner()
                        Spacer(Modifier.height(8.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(ConcatColors.lineStrong))
                    }
                },
            )
            if (phone.isNotEmpty()) {
                Text(
                    "✕",
                    color = Palette.muted,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .padding(start = 14.dp)
                        .clickable(role = androidx.compose.ui.semantics.Role.Button) { phone = "" },
                )
            }
        }
        Spacer(Modifier.height(30.dp))
        error?.let { Text(it, color = ConcatColors.warn, fontSize = 13.sp); Spacer(Modifier.height(14.dp)) }
        Button(
            onClick = ::send,
            enabled = phone.length == 11 && !busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(if (busy) R.string.login_sending else R.string.login_send)) }
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(R.string.login_usePassword),
            color = Palette.muted,
            fontSize = 13.sp,
            modifier = Modifier
                .padding(vertical = 8.dp)
                .clickable(role = androidx.compose.ui.semantics.Role.Button) { withPassword = true; error = null },
        )
    }
}

/** The stopgap door: account and password, the way the dubbing panel used to ask. */
@Composable
private fun PasswordDoor(user: String, pass: String, busy: Boolean, onChange: (String, String) -> Unit) {
    OutlinedTextField(
        value = user,
        onValueChange = { onChange(it, pass) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        enabled = !busy,
        placeholder = { Text(stringResource(R.string.login_username)) },
    )
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = pass,
        onValueChange = { onChange(user, it) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        enabled = !busy,
        placeholder = { Text(stringResource(R.string.login_password)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

/**
 * Four underlines with one invisible field behind them, so the person types into
 * the boxes and the fourth digit is the submit. `NumberPassword` keeps the phone's
 * own suggestion bar from offering the code back.
 */
@Composable
private fun CodeBoxes(code: String, focus: FocusRequester, enabled: Boolean, onTyped: (String) -> Unit) {
    Box {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            for (i in 0 until CODE_LEN) {
                val filled = i < code.length
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (filled) code[i].toString() else "",
                        color = Palette.text,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.width(34.dp).height(40.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    Box(
                        Modifier
                            .width(34.dp)
                            .height(2.dp)
                            .background(if (filled) Palette.accent else ConcatColors.lineStrong)
                    )
                }
            }
        }
        BasicTextField(
            value = code,
            onValueChange = { raw -> onTyped(raw.filter { it.isDigit() }.take(CODE_LEN)) },
            modifier = Modifier.matchParentSize().focusRequester(focus),
            enabled = enabled,
            singleLine = true,
            cursorBrush = SolidColor(Color.Transparent),
            textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        )
    }
}

