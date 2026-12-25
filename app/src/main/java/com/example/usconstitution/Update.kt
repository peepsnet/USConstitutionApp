package com.example.usconstitution

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val LATEST_RELEASE_URL = "https://api.github.com/repos/peepsnet/USConstitutionApp/releases/latest"
private const val PREFS = "updates"
private const val KEY_LAST_CHECK = "last_check"
private const val KEY_SKIPPED = "skipped_version"
private val CHECK_INTERVAL_MS = TimeUnit.DAYS.toMillis(1)

/** A published version of the app. [sha256] is null when GitHub gives no checksum for the APK. */
data class Release(
    val version: String,
    val pageUrl: String,
    val apkUrl: String,
    val size: Long,
    val sha256: String?,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: Release) : UpdateState
    data class Downloading(val release: Release, val progress: Float) : UpdateState
    data class Ready(val release: Release, val apk: File) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/** The version of the app that is installed, such as "3.0.0". */
fun installedVersion(context: Context): String =
    context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

/** Compares dotted versions number by number, so 3.10.0 is newer than 3.9.0. A leading "v" is ignored. */
fun isNewerVersion(candidate: String, installed: String): Boolean {
    fun numbers(version: String) =
        version.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val a = numbers(candidate)
    val b = numbers(installed)
    for (i in 0 until maxOf(a.size, b.size)) {
        val difference = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
        if (difference != 0) return difference > 0
    }
    return false
}

/**
 * Looks for a newer version among the project's GitHub Releases and downloads it if the user agrees.
 * Android's own installer then asks for confirmation, and refuses an APK signed with another key.
 *
 * This lives for the life of the process, so a download carries on when the screen rotates.
 */
object Updater {
    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    /** The check made when the app opens: at most once a day, and silent unless there is an update. */
    fun checkOnLaunch(context: Context) {
        val sinceLast = System.currentTimeMillis() - prefs(context).getLong(KEY_LAST_CHECK, 0)
        // A negative time means the clock was set back; check rather than wait for it to catch up.
        if (sinceLast in 0 until CHECK_INTERVAL_MS) return
        check(context, quiet = true)
    }

    /** The check the user asks for: always reports a result, and offers a version skipped earlier. */
    fun checkNow(context: Context) = check(context, quiet = false)

    private fun check(context: Context, quiet: Boolean) {
        val app = context.applicationContext
        if (quiet && (state != UpdateState.Idle || job?.isActive == true)) return
        job?.cancel()
        if (!quiet) state = UpdateState.Checking
        job = scope.launch {
            try {
                val release = withContext(Dispatchers.IO) { fetchLatestRelease() }
                prefs(app).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                val newer = isNewerVersion(release.version, installedVersion(app))
                val skipped = quiet && release.version == prefs(app).getString(KEY_SKIPPED, null)
                state = when {
                    newer && !skipped -> UpdateState.Available(release)
                    quiet -> UpdateState.Idle
                    else -> UpdateState.UpToDate
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!quiet) {
                    state = UpdateState.Failed("Could not check for updates. Check your internet connection and try again.")
                }
            }
        }
    }

    fun download(context: Context, release: Release) {
        val app = context.applicationContext
        job?.cancel()
        state = UpdateState.Downloading(release, 0f)
        job = scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    downloadApk(app, release) { progress ->
                        // Queued on the main thread; dropped if the download has been cancelled.
                        launch(Dispatchers.Main) { state = UpdateState.Downloading(release, progress) }
                    }
                }
                state = UpdateState.Ready(release, apk)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = UpdateState.Failed("The update could not be downloaded. Check your internet connection and try again.")
            }
        }
    }

    /** Hands the downloaded APK to Android's installer. */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(intent)
        } catch (e: RuntimeException) { // No installer, or installing apps is blocked on this device.
            state = UpdateState.Failed("This device did not allow the update to be installed.")
        }
    }

    fun skip(context: Context, release: Release) {
        prefs(context).edit().putString(KEY_SKIPPED, release.version).apply()
        dismiss()
    }

    /** Closes the dialog, cancelling a check or download that is still running. */
    fun dismiss() {
        job?.cancel()
        state = UpdateState.Idle
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

private fun connect(url: String): HttpURLConnection {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 15_000
    connection.readTimeout = 15_000
    connection.setRequestProperty("User-Agent", "USConstitutionApp") // GitHub's API requires one.
    return connection
}

private fun fetchLatestRelease(): Release {
    val connection = connect(LATEST_RELEASE_URL)
    try {
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
        return parseRelease(connection.inputStream.bufferedReader().use { it.readText() })
    } finally {
        connection.disconnect()
    }
}

private fun parseRelease(json: String): Release {
    val release = JSONObject(json)
    val assets = release.getJSONArray("assets")
    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name").endsWith(".apk", ignoreCase = true) }
        ?: throw IOException("The release has no APK")
    return Release(
        version = release.getString("tag_name").removePrefix("v"),
        pageUrl = release.getString("html_url"),
        apkUrl = apk.getString("browser_download_url"),
        size = apk.getLong("size"),
        sha256 = apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
    )
}

private fun CoroutineScope.downloadApk(context: Context, release: Release, onProgress: (Float) -> Unit): File {
    val folder = File(context.cacheDir, "updates")
    folder.deleteRecursively() // Only the newest download is kept.
    folder.mkdirs()
    val file = File(folder, "update.apk")
    val digest = MessageDigest.getInstance("SHA-256")
    val connection = connect(release.apkUrl)
    try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
        connection.inputStream.use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                var shownPercent = 0
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    total += count
                    val percent = (total * 100 / release.size.coerceAtLeast(1)).toInt().coerceAtMost(100)
                    if (percent != shownPercent) {
                        shownPercent = percent
                        onProgress(percent / 100f)
                    }
                }
                if (total != release.size) throw IOException("Incomplete download")
            }
        }
    } finally {
        connection.disconnect()
    }
    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
    if (release.sha256 != null && !sha256.equals(release.sha256, ignoreCase = true)) {
        file.delete()
        throw IOException("Checksum mismatch")
    }
    return file
}

/** Shows whatever the [Updater] has to say; nothing at all while it is idle. */
@Composable
fun UpdateDialog() {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    when (val state = Updater.state) {
        UpdateState.Idle -> Unit

        UpdateState.Checking -> UpdateAlert(
            title = "Checking for updates",
            buttons = { TextButton(onClick = Updater::dismiss) { Text("Cancel") } },
        ) { LinearProgressIndicator(Modifier.fillMaxWidth()) }

        UpdateState.UpToDate -> UpdateAlert(
            title = "You're up to date",
            buttons = { TextButton(onClick = Updater::dismiss) { Text("OK") } },
        ) { Text("Version ${installedVersion(context)} is the latest version.") }

        is UpdateState.Available -> UpdateAlert(
            title = "Update available",
            buttons = {
                TextButton(onClick = { Updater.skip(context, state.release) }) { Text("Skip") }
                TextButton(onClick = Updater::dismiss) { Text("Later") }
                TextButton(onClick = { Updater.download(context, state.release) }) { Text("Update") }
            },
        ) {
            Text(
                "Version ${state.release.version} is available. You have version ${installedVersion(context)}. " +
                    "Would you like to update?",
            )
            TextButton(onClick = { runCatching { uriHandler.openUri(state.release.pageUrl) } }) { Text("See what's new") }
        }

        is UpdateState.Downloading -> UpdateAlert(
            title = "Downloading version ${state.release.version}",
            // Only the Cancel button stops a download, not a stray tap outside the dialog.
            onDismiss = {},
            buttons = { TextButton(onClick = Updater::dismiss) { Text("Cancel") } },
        ) {
            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            Text("${(state.progress * 100).roundToInt()}%")
        }

        is UpdateState.Ready -> UpdateAlert(
            title = "Ready to install",
            buttons = {
                TextButton(onClick = Updater::dismiss) { Text("Later") }
                TextButton(onClick = { Updater.install(context, state.apk) }) { Text("Install") }
            },
        ) {
            Text(
                "Android will ask you to confirm. The first time, it may also ask you to allow this app to " +
                    "install updates. Your bookmarks and settings are kept.",
            )
        }

        is UpdateState.Failed -> UpdateAlert(
            title = "Update problem",
            buttons = { TextButton(onClick = Updater::dismiss) { Text("OK") } },
        ) { Text(state.message) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateAlert(
    title: String,
    buttons: @Composable () -> Unit,
    onDismiss: () -> Unit = Updater::dismiss,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { FlowRow(horizontalArrangement = Arrangement.End) { buttons() } },
        icon = { Icon(Icons.Filled.SystemUpdate, contentDescription = null) },
        title = { Text(title) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() } },
    )
}
