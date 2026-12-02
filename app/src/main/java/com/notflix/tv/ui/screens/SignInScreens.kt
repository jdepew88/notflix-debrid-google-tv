package com.notflix.tv.ui.screens

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.notflix.tv.container
import com.notflix.tv.data.ApiException
import com.notflix.tv.data.CreateProfileResult
import com.notflix.tv.data.DeviceCode
import com.notflix.tv.data.DevicePoll
import com.notflix.tv.data.QualityPreset
import com.notflix.tv.ui.components.LoadingBlock
import com.notflix.tv.ui.components.NotflixButton
import com.notflix.tv.ui.components.TvTextField
import com.notflix.tv.ui.components.Wordmark
import com.notflix.tv.ui.theme.NotflixColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/** Name this TV gets in the approval page and in Settings → Linked devices on the website. */
private fun deviceName(): String = "TV · ${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".take(60)

/**
 * Sign in with your phone (device sign-in): the TV shows a QR code and a short code; the person
 * approves it in a browser, through authentik, and the TV signs itself in. No password is typed on
 * the TV, and nothing reusable is shown on screen.
 */
@Composable
fun DeviceSignInScreen(onSignedIn: () -> Unit, onUsePassword: () -> Unit, onChangeServer: () -> Unit) {
    val app = LocalContext.current.container
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf<DeviceCode?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val newCodeFocus = remember { FocusRequester() }
    // No "Use a password" where the server has no password sign-in (authentik only).
    val passwordSignIn by produceState(true) { value = app.api.healthInfo().passwordSignIn }

    LaunchedEffect(attempt) {
        code = null
        message = null
        val started = try {
            app.api.startDeviceSignIn(deviceName(), "android-tv")
        } catch (e: ApiException) {
            message = e.message
            return@LaunchedEffect
        } catch (e: IOException) {
            message = "Can't reach the Notflix server at ${app.server.baseUrl}."
            return@LaunchedEffect
        }
        code = started
        var interval = started.interval.coerceIn(2, 30)
        val deadline = System.currentTimeMillis() + started.expiresIn * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(interval * 1000L)
            when (val poll = try { app.api.pollDeviceSignIn(started.deviceCode) } catch (e: IOException) { DevicePoll.Pending }) {
                DevicePoll.Approved -> {
                    try {
                        app.user.refreshMe()
                        onSignedIn()
                    } catch (e: IOException) {
                        message = "Approved, but the server stopped answering. Try again."
                    }
                    return@LaunchedEffect
                }
                DevicePoll.Pending -> {}
                DevicePoll.SlowDown -> interval += 5
                DevicePoll.Denied -> { message = "Sign-in was declined."; code = null; return@LaunchedEffect }
                DevicePoll.Expired -> { message = "This code expired."; code = null; return@LaunchedEffect }
                is DevicePoll.Failed -> { message = poll.message; code = null; return@LaunchedEffect }
            }
        }
        message = "This code expired."
        code = null
    }
    LaunchedEffect(code, message) { runCatching { newCodeFocus.requestFocus() } }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(start = 96.dp, top = 56.dp, bottom = 40.dp, end = 96.dp)) {
            Wordmark(height = 34.dp)
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Sign in with your phone", style = MaterialTheme.typography.displaySmall)
                    val c = code
                    when {
                        c != null -> {
                            Text("Scan the code, or open this address on your phone or computer:", color = NotflixColors.Ink3, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 14.dp))
                            Text(c.verificationUri.removePrefix("https://").removePrefix("http://"), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 10.dp))
                            Text("and enter", color = NotflixColors.Ink3, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 10.dp))
                            Text(c.userCode, fontFamily = FontFamily.Monospace, fontSize = 48.sp, letterSpacing = 4.sp, modifier = Modifier.padding(top = 6.dp))
                            Text("Sign in there if asked, then approve this TV. It continues by itself.", color = NotflixColors.Ink4, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 16.dp))
                        }
                        message != null -> Text(message!!, color = NotflixColors.BrandHover, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 14.dp))
                        else -> LoadingBlock(Modifier.height(80.dp))
                    }
                    Row(Modifier.padding(top = 28.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        NotflixButton("Get a new code", onClick = { attempt++ }, primary = code == null, modifier = Modifier.focusRequester(newCodeFocus))
                        if (passwordSignIn) NotflixButton("Use a password", onClick = onUsePassword)
                    }
                }
                code?.let { c ->
                    Box(Modifier.background(Color.White, RoundedCornerShape(12.dp)).padding(14.dp)) {
                        QrCode(c.verificationUriComplete ?: c.verificationUri, 232.dp)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Server: ${app.connection.current?.url ?: "none"}", color = NotflixColors.Ink4, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.width(16.dp))
                NotflixButton("Change server", onClick = { scope.launch { onChangeServer() } })
            }
        }
    }
}

/** A QR code drawn from ZXing's bit matrix (black modules on the white box around it). */
@Composable
fun QrCode(text: String, size: Dp, modifier: Modifier = Modifier) {
    val matrix = remember(text) {
        QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    }
    Canvas(modifier.size(size)) {
        val cell = this.size.width / matrix.width
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix.get(x, y)) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

/**
 * Add profile, built for the remote: a name, Kids on/off and, optionally, the playback quality
 * (720p unless changed). One press of "Add profile" is enough. After creation only an administrator
 * can change the quality (on the website).
 */
@Composable
fun CreateProfileScreen(onDone: () -> Unit) {
    val app = LocalContext.current.container
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var isKids by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf(QualityPreset.DEFAULT) }
    var qualityOpen by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var needPassword by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val nameFocus = remember { FocusRequester() }
    val qualityFocus = remember { FocusRequester() }
    val supportsQuality = remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        nameFocus.requestFocus()
        supportsQuality.value = "profile-quality" in app.api.healthInfo().features
    }
    BackHandler(onBack = onDone)

    fun submit() {
        if (busy) return
        if (name.isBlank()) {
            error = "Enter a name for this profile."
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                when (val r = app.api.createProfile(name.trim(), isKids, quality.id.takeIf { supportsQuality.value }, password.takeIf { needPassword && it.isNotEmpty() })) {
                    is CreateProfileResult.Created -> {
                        app.user.applyState(r.state)
                        onDone()
                    }
                    is CreateProfileResult.PasswordRequired -> { needPassword = true; error = r.message }
                    is CreateProfileResult.Refused -> error = r.message
                }
            } catch (e: IOException) {
                error = "Can't reach the Notflix server."
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(start = 96.dp, top = 56.dp, end = 96.dp, bottom = 40.dp)) {
        Wordmark(height = 30.dp)
        Text("Add profile", style = MaterialTheme.typography.displaySmall, modifier = Modifier.padding(top = 36.dp, bottom = 24.dp))
        TvTextField(name, { name = it.take(30) }, "Name", modifier = Modifier.width(480.dp).focusRequester(nameFocus), imeAction = ImeAction.Next)
        Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            NotflixButton(if (isKids) "Kids profile: On" else "Kids profile: Off", onClick = { isKids = !isKids })
            if (supportsQuality.value) {
                NotflixButton("Playback quality: ${quality.label}", onClick = { qualityOpen = !qualityOpen }, modifier = Modifier.focusRequester(qualityFocus))
            }
        }
        if (supportsQuality.value) {
            if (qualityOpen) {
                Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    QualityPreset.entries.forEach { p ->
                        NotflixButton((if (p == quality) "✓ " else "") + p.label, onClick = { quality = p; qualityOpen = false; runCatching { qualityFocus.requestFocus() } }, primary = p == quality)
                    }
                }
            }
            Text(quality.help + " Optional: most people keep 720p.", color = NotflixColors.Ink4, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 10.dp))
        }
        if (needPassword) {
            TvTextField(password, { password = it }, "Account password", password = true, imeAction = ImeAction.Done, onImeAction = ::submit, modifier = Modifier.padding(top = 18.dp).width(480.dp))
        }
        error?.let { Text(it, color = NotflixColors.BrandHover, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 14.dp).width(640.dp)) }
        Row(Modifier.padding(top = 26.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NotflixButton(if (busy) "Adding…" else "Add profile", onClick = ::submit, primary = true, enabled = !busy)
            NotflixButton("Cancel", onClick = onDone)
        }
    }
}
