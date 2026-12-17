// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.R
import app.concat.editor.ui.editor.JobProgress
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Spacing
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What the server says about the newest build. */
data class AppUpdate(val code: Long, val name: String, val size: Long, val sha: String, val notes: String, val url: String)

data class UpdateUi(
    val checking: Boolean = false,
    val available: AppUpdate? = null,
    val downloading: Boolean = false,
    val fraction: Float = 0f,
    val done: Long = 0,
    val total: Long = 0,
    val ready: Boolean = false,
    val error: String? = null,
)

/**
 * The update check that runs when the app opens: ask the platform which build is newest,
 * and if ours is older offer to fetch it and hand it to the installer.
 *
 * Nothing here is secret - the check is the one endpoint the phone may call before signing in,
 * because an upgrade has to come before an account. The download link is a time-limited storage
 * link the server hands over per call, so the app never holds a key.
 */
class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    /** Same server address the AI voice panel uses - one place to type it, not two. */
    private val prefs = application.getSharedPreferences("aidub", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(UpdateUi())
    val ui: StateFlow<UpdateUi> = _ui
    private var work: Job? = null
    private var hushed = 0L

    private val currentCode: Long
        get() {
            val ctx = getApplication<Application>()
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            @Suppress("DEPRECATION")
            return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        }

    private fun apiUrl(): String =
        (prefs.getString("base", DEFAULT_BASE) ?: DEFAULT_BASE).trimEnd('/') + "/api"

    /** Once per launch, and never again for a version the user already waved away. */
    fun check(force: Boolean = false) {
        if (_ui.value.checking || (_ui.value.available != null && !force)) return
        _ui.update { it.copy(checking = true, error = null) }
        viewModelScope.launch {
            try {
                val body = io { get(apiUrl() + "/app/version?code=" + currentCode) }
                val up = if (body.optBoolean("hasUpdate")) {
                    AppUpdate(
                        body.optLong("versionCode"),
                        body.optString("versionName"),
                        body.optLong("sizeBytes"),
                        body.optString("sha256"),
                        body.optString("notes"),
                        body.optString("url"),
                    )
                } else {
                    null
                }
                _ui.update {
                    it.copy(
                        checking = false,
                        available = if (up != null && up.code != hushed) up else null,
                        error = if (up != null && up.url.isBlank()) getApplication<Application>().getString(R.string.update_noLink) else null,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // A silent failure at launch is right: the app works, there was just nothing to say.
                // Only a check the user asked for (force) reports back.
                _ui.update { it.copy(checking = false, error = if (force) message(error) else null) }
            }
        }
    }

    fun later() {
        _ui.value.available?.let { hushed = it.code }
        _ui.update { it.copy(available = null, error = null, ready = false, fraction = 0f) }
    }

    fun retry() {
        _ui.update { it.copy(error = null, ready = false, fraction = 0f, done = 0) }
        start()
    }

    fun cancel() {
        work?.cancel()
        work = null
        _ui.update { it.copy(downloading = false, fraction = 0f) }
    }

    /** Pull the package, counting bytes so the bar means something, and check it before offering it. */
    fun start() {
        val up = _ui.value.available ?: return
        if (_ui.value.downloading) return
        _ui.update { it.copy(downloading = true, error = null, ready = false, fraction = 0f, done = 0, total = up.size) }
        work = viewModelScope.launch {
            val file = try {
                io { fetch(up) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(downloading = false, error = message(error)) }
                return@launch
            }
            if (file == null) {
                _ui.update { it.copy(downloading = false, error = getApplication<Application>().getString(R.string.update_badHash)) }
                return@launch
            }
            _ui.update { it.copy(downloading = false, ready = true, fraction = 1f, done = file.length(), total = file.length()) }
            install()
        }
    }

    /** Hand the file to the system installer (Android asks once per app for this permission). */
    fun install() {
        val ctx = getApplication<Application>()
        val file = target(ctx)
        if (!file.isFile) {
            _ui.update { it.copy(error = ctx.getString(R.string.update_missing)) }
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            _ui.update { it.copy(error = ctx.getString(R.string.update_needPermission)) }
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            _ui.update { it.copy(error = ctx.getString(R.string.update_noInstaller)) }
        }
    }

    private fun target(ctx: Context): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val up = _ui.value.available
        return File(dir, "update-" + (up?.code ?: 0) + ".apk")
    }

    private fun message(error: Exception): String {
        val said = error.message ?: ""
        return said.ifBlank { error.javaClass.simpleName }
    }

    // -- the wire --

    private fun open(url: String): HttpURLConnection {
        val link = URL(url).openConnection() as HttpURLConnection
        link.requestMethod = "GET"
        link.connectTimeout = 15_000
        link.readTimeout = 60_000
        // The link points at object storage on another host, and HttpURLConnection does not
        // cross hosts on its own - follow it by hand, and cap the hops.
        link.instanceFollowRedirects = false
        return link
    }

    private fun get(url: String): JSONObject {
        var link = open(url)
        try {
            var hops = 0
            while (link.responseCode in 300..399 && hops < 4) {
                val next = link.getHeaderField("Location") ?: break
                link.disconnect()
                link = open(if (next.startsWith("http")) next else URL(URL(url), next).toString())
                hops++
            }
            val code = link.responseCode
            val text = (if (code in 200..299) link.inputStream else link.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("$code ${text.take(120)}")
            return JSONObject(text)
        } finally {
            link.disconnect()
        }
    }

    /** Returns the file, or null when the bytes are not the ones the server described. */
    private fun fetch(up: AppUpdate): File? {
        val ctx = getApplication<Application>()
        val file = target(ctx)
        file.delete()
        var link = open(up.url)
        try {
            var hops = 0
            while (link.responseCode in 300..399 && hops < 4) {
                val next = link.getHeaderField("Location") ?: break
                link.disconnect()
                link = open(if (next.startsWith("http")) next else URL(URL(up.url), next).toString())
                hops++
            }
            val code = link.responseCode
            if (code !in 200..299) throw IllegalStateException("$code")
            val total = if (up.size > 0) up.size else link.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            link.inputStream.use { input -> file.outputStream().use { out ->
                val buffer = ByteArray(1 shl 16)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    done += read
                    val fraction = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                    if (done % (1 shl 18) < buffer.size || fraction >= 1f) {
                        _ui.update { it.copy(done = done, total = total, fraction = fraction) }
                    }
                }
            } }
            if (up.sha.isNotBlank() && digest.digest().joinToString("") { "%02x".format(it) } != up.sha) {
                file.delete()
                return null
            }
            return if (file.length() > 0) file else null
        } finally {
            link.disconnect()
        }
    }

    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    companion object {
        private const val DEFAULT_BASE = "https://runningcomfy.com/zxapi"
    }
}

/**
 * The sheet that appears when the app is not the newest build: what is new, how big it is,
 * a bar while it comes down, then the system's own install prompt.
 */
@Composable
fun UpdateGate(vm: UpdateViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.check() }
    val up = ui.available ?: return
    val ctx = vm.getApplication<Application>()
    AlertDialog(
        onDismissRequest = { if (!ui.downloading) vm.later() },
        containerColor = ConcatColors.launchRaised,
        title = { Text(stringResource(R.string.update_title), style = ConcatType.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                Text(stringResource(R.string.update_message, uiText(up.name), currentName(ctx)), style = ConcatType.body)
                if (up.notes.isNotBlank()) Text(up.notes, style = ConcatType.caption, color = ConcatColors.fgDim)
                Text(
                    stringResource(R.string.update_size, sizeLabel(up.size)),
                    style = ConcatType.caption,
                    color = ConcatColors.fgDim,
                )
                if (ui.downloading) {
                    JobProgress(
                        stringResource(R.string.update_downloading),
                        ui.fraction,
                    )
                    Text(sizePair(ui.done, ui.total), style = ConcatType.caption, color = ConcatColors.fgDim)
                }
                ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (ui.error != null && !ui.ready) vm.retry() else vm.start() },
                enabled = !ui.downloading,
            ) {
                Text(stringResource(if (ui.ready) R.string.update_install else R.string.update_start))
            }
        },
        dismissButton = {
            TextButton(onClick = vm::later, enabled = !ui.downloading) {
                Text(stringResource(R.string.update_later))
            }
        },
    )
}

private fun uiText(name: String) = name.ifBlank { "?" }

private fun currentName(ctx: Context): String =
    runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?" }.getOrDefault("?")

private fun mb(bytes: Long): String {
    val mb = bytes.toDouble() / (1024 * 1024)
    return if (mb >= 10) "%.0f MB".format(mb) else "%.1f MB".format(mb)
}

private fun sizeLabel(bytes: Long) = if (bytes > 0) mb(bytes) else "?"

private fun sizePair(done: Long, total: Long) =
    if (total > 0) "${mb(done)} / ${mb(total)}" else mb(done)
