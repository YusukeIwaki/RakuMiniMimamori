package io.github.yusukeiwaki.rakuminimimamori.ota

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.yusukeiwaki.rakuminimimamori.shared.CallEngine
import io.github.yusukeiwaki.rakuminimimamori.shared.CallInstallGate
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

interface OtaHost {
    val ota: OtaUpdates
}

class OtaUpdates(
    private val context: Context,
    baseUrl: String,
    private val deviceOwner: Boolean,
    private val createSession: (PackageInstaller.SessionParams) -> Int = context.packageManager.packageInstaller::createSession,
    private val engine: () -> CallEngine,
) {
    val callGate = CallInstallGate()
    private val app = if (deviceOwner) "child" else "parent"
    private val endpoint = "${baseUrl.trimEnd('/')}/ota/$app"
    private val store = context.getSharedPreferences("ota", Context.MODE_PRIVATE)
    private val directory = File(context.noBackupFilesDir, "ota")
    private val packages = context.packageManager
    private val installer = packages.packageInstaller
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val downloadLock = Mutex()
    private val installLock = Mutex()
    private val work get() = WorkManager.getInstance(context)
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(90, TimeUnit.SECONDS).build()
    @Volatile private var foreground: Activity? = null
    private var prompt: AlertDialog? = null

    fun start() {
        reconcileSession()
        requestDownload()
        work.enqueueUniquePeriodicWork("ota-poll", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DownloadUpdateWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS).setConstraints(network).build())
        if (deviceOwner) queueSilentInstall()
    }

    fun requestDownload(fromPush: Boolean = false) {
        val policy = if (fromPush) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        work.enqueueUniqueWork("ota-download", policy,
            OneTimeWorkRequestBuilder<DownloadUpdateWorker>().setConstraints(network)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
    }

    private fun queueSilentInstall() {
        work.enqueueUniqueWork("ota-install", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SilentUpdateWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build())
    }

    @Suppress("DEPRECATION")
    private fun installedPackage() =
        packages.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)

    private fun readyRelease(): Release? {
        val saved = store.getString("ready", null) ?: return null
        return Release.parse(JSONObject(saved), context.packageName, installedPackage().longVersionCode)
            ?.takeIf { apk(it).length() == it.bytes }
    }

    private fun apk(release: Release) = File(directory, "${release.key}.apk")

    internal suspend fun download() = downloadLock.withLock {
        val installed = installedPackage().longVersionCode
        val manifest = http.newCall(Request.Builder().url("$endpoint/latest.json").build()).execute().use { response ->
            if (response.code == 404) return@withLock
            if (!response.isSuccessful) throw IOException("OTA manifest HTTP ${response.code}")
            val stream = response.body?.byteStream() ?: throw IOException("OTA manifest missing")
            val bytes = stream.readNBytesCompat(4097)
            if (bytes.size > 4096) throw IOException("OTA manifest too large")
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
        val release = Release.parse(manifest, context.packageName, installed)
        if (release == null) {
            if (manifest.optLong("versionCode", Long.MAX_VALUE) <= installed) {
                store.edit().remove("ready").apply()
                directory.listFiles()?.forEach { it.delete() }
            }
            return@withLock
        }
        if (store.getString("rejected", null) == release.key) return@withLock
        if (release == readyRelease()) {
            if (deviceOwner) queueSilentInstall()
            return@withLock
        }
        store.edit().remove("ready").apply()
        directory.mkdirs()
        val partial = File(directory, "${release.key}.part")
        directory.listFiles()?.filter { it.extension == "part" && it != partial }?.forEach { it.delete() }
        val ready = apk(release)
        val candidate = if (ready.length() == release.bytes && fileHash(ready) == release.sha256) ready else {
            ReleaseDownload({ start, end ->
                val response = http.newCall(Request.Builder().url("$endpoint/${release.key}.apk")
                    .header("Range", "bytes=$start-$end").header("Accept-Encoding", "identity").build()).execute()
                object : ReleaseDownload.RangeResponse {
                    override val status = response.code
                    override val contentRange = response.header("Content-Range")
                    override val stream get() = checkNotNull(response.body).byteStream()
                    override fun close() = response.close()
                }
            }).fetch(release, partial)
            // Archive parsing needs an .apk extension on supported Android versions.
            if (!partial.renameTo(ready)) throw IOException("Could not finalize downloaded APK")
            ready
        }
        if (!verifyArchive(candidate, release)) {
            store.edit().putString("rejected", release.key).apply()
            candidate.delete()
            Log.w("MimamoriOta", "APK package, version or signing certificate does not match")
            return@withLock
        }
        if (!store.edit().putString("ready", release.json().toString()).commit()) throw IOException("Could not save OTA state")
        directory.listFiles()?.filter { it != ready }?.forEach { it.delete() }
        if (deviceOwner) queueSilentInstall()
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(limit)
        while (output.size() < limit) {
            val count = read(buffer, 0, limit - output.size())
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    @Suppress("DEPRECATION")
    private fun verifyArchive(file: File, release: Release): Boolean {
        val current = installedPackage()
        // Android 9 only collects archive certificates when GET_SIGNATURES is also requested.
        val archiveFlags = PackageManager.GET_SIGNING_CERTIFICATES or
            (if (Build.VERSION.SDK_INT == 28) PackageManager.GET_SIGNATURES else 0)
        val candidate = packages.getPackageArchiveInfo(file.absolutePath, archiveFlags) ?: return false
        val signatures = current.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        return candidate.packageName == current.packageName && candidate.longVersionCode == release.versionCode &&
            candidate.versionName == release.versionName && candidate.longVersionCode > current.longVersionCode && signatures.isNotEmpty() &&
            signatures == candidate.signingInfo?.apkContentsSigners?.toSet()
    }

    fun onResume(activity: Activity) {
        if (deviceOwner) return
        foreground = activity
        reconcileSession()
        requestDownload()
        if (prompt != null || callGate.isInstalling || engine().currentCallId != null) return
        val release = readyRelease() ?: return
        prompt = AlertDialog.Builder(activity)
            .setTitle("アプリを更新")
            .setMessage("バージョン ${release.versionName} をダウンロード済みです。今すぐインストールしますか？")
            .setNegativeButton("後で", null)
            .setPositiveButton("更新する") { _, _ ->
                if (!packages.canRequestPackageInstalls()) {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")))
                } else {
                    scope.launch {
                        val started = runCatching {
                            withContext(Dispatchers.IO) { install(release, activity) }
                        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
                        if (!started && foreground === activity) {
                            Toast.makeText(activity, "今は更新できません。アプリを開き直してお試しください。", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }.create().also { dialog ->
                dialog.setOnDismissListener { if (prompt === dialog) prompt = null }
                dialog.show()
            }
    }

    fun onPause(activity: Activity) {
        if (foreground !== activity) return
        foreground = null
        prompt?.dismiss()
    }

    internal suspend fun installSilently(): Boolean {
        val policy = context.getSystemService(DevicePolicyManager::class.java)
        if (!deviceOwner || policy?.isDeviceOwnerApp(context.packageName) != true) return true
        val release = readyRelease() ?: return true
        return install(release, null)
    }

    private suspend fun install(release: Release, activity: Activity?): Boolean = installLock.withLock {
        reconcileSession()
        if (callGate.isInstalling || engine().currentCallId != null) return@withLock false
        if (readyRelease() != release) return@withLock false
        val file = apk(release)
        if (fileHash(file) != release.sha256 || !verifyArchive(file, release)) {
            file.delete()
            throw InvalidApk("APK validation failed before install")
        }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(release.bytes)
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(if (deviceOwner) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                else PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val id = createSession(params)
        var committed = false
        try {
            installer.openSession(id).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("base.apk", 0, release.bytes).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                if (readyRelease() != release || (activity != null && foreground !== activity)) return@withLock false
                committed = engine().commitUpdateWhenIdle(id) {
                    if (activity != null && foreground !== activity) throw IOException("Update activity paused")
                    if (!store.edit().putInt("session", id).commit()) throw IOException("Could not save install session")
                    val result = Intent(context, InstallResultReceiver::class.java).setAction(INSTALL_RESULT)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    session.commit(PendingIntent.getBroadcast(context, id, result, flags).intentSender)
                }
            }
        } finally {
            if (!committed) abandon(id)
        }
        committed
    }

    @Synchronized
    private fun reconcileSession() {
        val id = store.getInt("session", -1)
        if (id < 0) return
        val session = installer.getSessionInfo(id)
        when {
            session == null -> finish(id)
            !callGate.isInstalling && !session.isSealed -> abandon(id)
            else -> callGate.reserve(id, hasCall = false)
        }
    }

    @Synchronized
    private fun finish(id: Int) {
        if (store.getInt("session", -1) == id) store.edit().remove("session").apply()
        callGate.release(id)
    }

    private fun abandon(id: Int) {
        runCatching { installer.abandonSession(id) }
        finish(id)
    }

    internal fun onInstallResult(intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || id != store.getInt("session", -1)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            val activity = foreground
            if (deviceOwner || confirmation == null || activity == null ||
                runCatching { activity.startActivity(confirmation) }.isFailure) abandon(id)
            return
        }
        finish(id)
        if (status != PackageInstaller.STATUS_SUCCESS) {
            Log.w("MimamoriOta", "Install failed: $status")
            if (!deviceOwner && status != PackageInstaller.STATUS_FAILURE_ABORTED) foreground?.let {
                Toast.makeText(it, "アップデートは完了しませんでした。", Toast.LENGTH_LONG).show()
            }
        }
    }

    internal companion object {
        const val INSTALL_RESULT = "io.github.yusukeiwaki.rakuminimimamori.OTA_INSTALL_RESULT"
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == OtaUpdates.INSTALL_RESULT) (context.applicationContext as OtaHost).ota.onInstallResult(intent)
    }
}

class DownloadUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            (applicationContext as OtaHost).ota.download()
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("MimamoriOta", "Download will retry", error)
            Result.retry()
        }
    }
}

class SilentUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            if ((applicationContext as OtaHost).ota.installSilently()) Result.success() else Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("MimamoriOta", "Silent update will retry", error)
            Result.retry()
        }
    }
}
