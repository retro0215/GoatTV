package tv.own.owntv.core.update

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import tv.own.owntv.BuildConfig
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * In-app updates straight from GitHub Releases: checks the repo's latest release, compares its tag
 * with the installed version, downloads the release APK, and hands it to the system installer.
 * No server of our own Ã¢â‚¬â€ the releases CI already publishes `OwnTV-vX.Y.Z.apk` (arm) and
 * `OwnTV-x86_64-vX.Y.Z.apk` per tag; the asset matching this device's ABI is chosen, so updates
 * also work on an x86_64 emulator.
 */
class UpdateManager(
    private val context: Context,
    sharedClient: OkHttpClient,
) {
    /**
     * The shared client (proxy, DNS, user agent) with an updater-only connection pool. GitHub closes an
     * idle HTTP/1.1 connection after ~30 s, but OkHttp keeps pooled connections for 5 min and the shared
     * client disables OkHttp's retry, so a check 30 s - 5 min after the previous one reused the dead
     * socket and failed with "unexpected end of stream". Idle connections here expire before GitHub
     * drops them, and OkHttp may transparently retry a GET on a fresh connection.
     */
    private val client: OkHttpClient = updateClient(sharedClient)

    /**
     * A release this brand may update to. [sizeBytes] and [sha256] come from the release metadata (GitHub's asset
     * `size` and `digest`) when present: integrity checks on the download, not proof of authenticity (UPD-001).
     */
    data class UpdateInfo(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val sizeBytes: Long? = null,
        val sha256: String? = null,
    )

    sealed interface Failure {
        data class CheckHttp(val code: Int) : Failure
        data object NoCompatibleApk : Failure
        data object InvalidReleaseResponse : Failure
        data object CheckNetwork : Failure
        data class DownloadHttp(val code: Int) : Failure
        data object EmptyDownload : Failure
        data object DownloadNetwork : Failure
        data object Install : Failure

        /** UPD-001: storage cannot hold the APK twice (the download plus the installer's staging copy). */
        data class NotEnoughSpace(val requiredBytes: Long) : Failure

        /** UPD-001: the file is incomplete, corrupted or unreadable; downloading again may help. */
        data object DamagedDownload : Failure

        /** UPD-001: not this app's update (package, brand, signing identity or announced version). Never installed. */
        data object NotThisApp : Failure

        /** UPD-001: the downloaded package is not newer than the installed app. */
        data object NotNewer : Failure

        /** UPD-001: the download did not come from GitHub's release hosts over HTTPS. */
        data object UntrustedSource : Failure

        /** UPD-003: GitHub's API quota is used up for now; nothing is concluded. */
        data object RateLimited : Failure

        /** UPD-003: the release feed was searched as far as allowed without finding this brand's release. */
        data object DiscoveryIncomplete : Failure

        /** UPD-004: "install unknown apps" is not allowed for this app; nothing was staged. */
        data object InstallPermission : Failure

        /** UPD-004: the system installer refused the update; [message] is its own wording when it gave one. */
        data class InstallRejected(val message: String?) : Failure
    }

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val info: UpdateInfo) : State
        data class Downloading(val percent: Int) : State
        data class Failed(val failure: Failure, val retryInfo: UpdateInfo? = null) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()


    private fun failureFor(error: Throwable, checking: Boolean): Failure = when (error) {
        is CheckHttpException -> Failure.CheckHttp(error.code)
        is DownloadHttpException -> Failure.DownloadHttp(error.code)
        is NoCompatibleApkException -> Failure.NoCompatibleApk
        is InvalidReleaseResponseException -> Failure.InvalidReleaseResponse
        is EmptyDownloadException -> Failure.EmptyDownload
        is RateLimitedException -> Failure.RateLimited
        is DiscoveryIncompleteException -> Failure.DiscoveryIncomplete
        is InstallPermissionException -> Failure.InstallPermission
        is UpdateRejected -> when (error.kind) {
            UpdateRejected.Kind.DAMAGED -> Failure.DamagedDownload
            UpdateRejected.Kind.NOT_THIS_APP -> Failure.NotThisApp
            UpdateRejected.Kind.NOT_NEWER -> Failure.NotNewer
            UpdateRejected.Kind.UNTRUSTED_SOURCE -> Failure.UntrustedSource
            UpdateRejected.Kind.NOT_ENOUGH_SPACE -> Failure.NotEnoughSpace(error.requiredBytes)
        }
        else -> if (checking) Failure.CheckNetwork else Failure.DownloadNetwork
    }

    val currentVersion: String = BuildConfig.VERSION_NAME

    /** Queries GitHub's latest release for THIS brand; moves to Available / UpToDate / a semantic failure. */
    fun check() {
        // The isolated test APK never offers (or installs) a customer release over anything.
        if (tv.own.owntv.core.isolation.IsolatedTestBuild.active) { _state.value = State.UpToDate; return }
        if (_state.value is State.Checking || _state.value is State.Downloading) return
        _state.value = State.Checking
        scope.launch {
            runCatching {
                // UPD-003: the shared four-brand feed, page by page (bounded, usually one request). One bounded
                // retry per page for a dropped connection or timeout. HTTP errors, rate limits and unusable
                // responses are answers, not network blips, and are never retried.
                val info = ReleaseDiscovery.find(
                    fetch = { page -> withNetworkRetry { ReleaseDiscovery.fetchPage(client, BuildConfig.REPO_PATH, BuildConfig.BRAND_UA, page) } },
                    select = { body ->
                        ReleaseSelection.selectOrNull(
                            body = body,
                            tagPrefix = BuildConfig.RELEASE_TAG_PREFIX,
                            // Production builds ignore pre-releases.
                            includePrereleases = BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC_BUILD,
                            apkPrefix = BuildConfig.UPDATE_APK_PREFIX,
                            // Releases carry one APK per ABI flavor (arm = generic, x86_64 suffixed). Never
                            // silently install an APK for the wrong ABI.
                            wantX86 = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "x86_64",
                        )
                    },
                )
                if (ReleaseSelection.isNewer(info.version, currentVersion)) _state.value = State.Available(info)
                else _state.value = State.UpToDate
            }.onFailure { error ->
                SafeLog.w(TAG, "update check failed: ${error.message}", error)
                _state.value = State.Failed(failureFor(error, checking = true))
            }
        }
    }

    /** Downloads the release APK with progress, then opens the system installer. */
    fun downloadAndInstall() {
        if (tv.own.owntv.core.isolation.IsolatedTestBuild.active) return
        val info = (_state.value as? State.Available)?.info ?: return
        _state.value = State.Downloading(0)
        scope.launch {
            val dir = File(context.filesDir, UpdateFileCleanup.DIR)
            val out = File(dir, UpdateFileCleanup.APK)
            // STORAGE-006: written to a `.part` file and renamed only once complete, so an interrupted download is
            // recognisable (and removable) instead of sitting under the name the installer is given.
            val part = File(dir, UpdateFileCleanup.APK + UpdateFileCleanup.PART_SUFFIX)
            synchronized(fileLock) { downloading = true }
            runCatching {
                dir.mkdirs()
                // UPD-001: an APK from an earlier attempt is never what gets installed — only the file verified now.
                out.delete()
                val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val facts = PackageFactsReader(context)
                var verifiedSha256 = ""
                UpdateInstallGate.proceed(
                    download = {
                        verifiedSha256 = UpdateDownloader(client, BuildConfig.BRAND_UA, ::volumeFreeBytes).download(
                            info, part,
                            isActive = { job?.isActive != false },
                            onProgress = { _state.value = State.Downloading(it) },
                        ).sha256
                    },
                    // The package itself, read back by Android's own archive parser and signature verifier (off the
                    // main thread: this scope is Dispatchers.IO).
                    verify = {
                        ApkVerifier.verifyPackage(facts.archive(part), facts.installed(), ApkVerifier.Expected(info.version, info.sizeBytes, info.sha256))
                            ?.also { SafeLog.w(TAG, "update refused before install: $it") }
                    },
                    finalize = {
                        if (!part.renameTo(out)) {
                            out.delete()
                            if (!part.renameTo(out)) throw IOException("update file could not be finalised")
                        }
                    },
                    install = { installVerified(out, verifiedSha256, info) },
                )
                _state.value = State.Available(info) // dialog stays sane if the user cancels install
            }.onFailure { error ->
                SafeLog.w(TAG, "update download failed: ${error.message}", error)
                // A failed or cancelled download leaves no partial file. A complete APK whose installer failed to
                // open is kept as a pending update; the cleanup removes it once that version is installed.
                runCatching { part.delete() }
                // UPD-001: a refused or unfinished file never lingers to be offered again.
                if (error !is InstallException) runCatching { out.delete() }
                val failure = if (error is InstallException) Failure.Install else failureFor(error, checking = false)
                _state.value = State.Failed(failure, retryInfo = info)
            }
            synchronized(fileLock) { downloading = false }
        }
    }

    private val fileLock = Any()
    private var downloading = false

    @android.annotation.SuppressLint("UsableSpace") // conservative on purpose: never count on the OS freeing caches
    private fun volumeFreeBytes(dir: File): Long = dir.usableSpace

    /**
     * STORAGE-006: remove obsolete update files (see [UpdateFileCleanup]): the installed APK, unreadable leftovers
     * and abandoned partial downloads. Never while a download runs; a pending (newer, not installed) APK stays.
     * Called at start-up and by the daily storage maintenance. Returns the files deleted.
     */
    fun cleanUpDownloadedUpdates(): Int = synchronized(fileLock) {
        runCatching {
            UpdateFileCleanup.sweep(File(context.filesDir, UpdateFileCleanup.DIR), downloading, currentVersion, ::archiveVersionName)
        }.onFailure { SafeLog.w(TAG, "update file cleanup failed: ${it.javaClass.simpleName}") }.getOrDefault(0)
    }

    /** The versionName inside an APK file, or null when it does not parse as a package. */
    private fun archiveVersionName(apk: File): String? {
        val pm = context.packageManager
        val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(apk.path, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.path, 0)
        }
        return info?.takeIf { it.packageName == context.packageName }?.versionName
    }

    private val installer = UpdateInstaller(UpdateInstaller.AndroidBackend(context))
    @Volatile private var installingInfo: UpdateInfo? = null
    private var installReceiverRegistered = false

    /**
     * UPD-004: hands the VERIFIED file to Android's PackageInstaller (see [UpdateInstaller]): permission first, one
     * session, the exact verified bytes, Android's own confirmation, and its result reported back. Falls back to the
     * previous ACTION_VIEW route only when this device cannot open a session — with the same verified file.
     */
    private fun installVerified(apk: File, verifiedSha256: String, info: UpdateInfo) {
        registerInstallReceiver()
        installingInfo = info
        when (installer.install(apk, verifiedSha256)) {
            is UpdateInstaller.Result.Committed -> Log.i(TAG, "update staged; waiting for the installer")
            UpdateInstaller.Result.PermissionNeeded -> throw InstallPermissionException()
            UpdateInstaller.Result.BytesChanged -> throw UpdateRejected(UpdateRejected.Kind.DAMAGED)
            UpdateInstaller.Result.UseFallback -> {
                Log.w(TAG, "installer session unavailable; using the system installer screen")
                runCatching { install(apk) }.getOrElse { throw InstallException(it) }
            }
        }
    }

    /** Registered once, for the process: the confirmation round trip outlives any one call. */
    @Synchronized
    private fun registerInstallReceiver() {
        if (installReceiverRegistered) return
        installReceiverRegistered = true
        androidx.core.content.ContextCompat.registerReceiver(
            context,
            installStatusReceiver,
            android.content.IntentFilter(context.packageName + UpdateInstaller.STATUS_ACTION_SUFFIX),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private val installStatusReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, android.content.pm.PackageInstaller.STATUS_FAILURE)
            when (UpdateInstaller.outcome(status)) {
                // Android's own confirmation screen: the customer decides. Never skipped.
                UpdateInstaller.Outcome.NEEDS_CONFIRMATION -> {
                    val confirm = androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    val shown = confirm?.let { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess } ?: false
                    if (!shown) _state.value = State.Failed(Failure.Install, retryInfo = installingInfo)
                }
                // The app is being replaced; nothing to report (and no success is claimed before this).
                UpdateInstaller.Outcome.INSTALLED -> Log.i(TAG, "update installed")
                // Declining the confirmation is a choice: the dialog stays on "Available"; the APK stays pending.
                UpdateInstaller.Outcome.CANCELLED -> Log.i(TAG, "update install cancelled")
                UpdateInstaller.Outcome.FAILED -> {
                    val message = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)?.takeIf { it.isNotBlank() }?.take(200)
                    SafeLog.w(TAG, "update install refused status=$status")
                    _state.value = State.Failed(Failure.InstallRejected(message), retryInfo = installingInfo)
                }
            }
        }
    }

    /**
     * UPD-004: installer sessions a killed process left behind. Called once at process start only — never while a
     * session this process created may be waiting for the customer's confirmation.
     */
    fun abandonStaleInstallSessions(): Int = synchronized(fileLock) {
        if (downloading) 0 else runCatching { installer.abandonOwnSessions() }.getOrDefault(0)
    }

    /** UPD-004: the system's "install unknown apps" screen for this app (absent on some TV builds). */
    private fun openInstallPermissionSettings(): Boolean {
        // The per-app permission exists from Android 8; before that it was granted at install time.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return false
        return runCatching {
            val intent = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, ("package:" + context.packageName).toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.isSuccess
    }

    private fun install(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** Retries the failed phase without losing a successfully resolved release asset. */
    fun retry() {
        val failed = _state.value as? State.Failed ?: return
        val info = failed.retryInfo
        // UPD-004: missing permission — open the system setting, then let the customer press Update again.
        if (failed.failure is Failure.InstallPermission && info != null) {
            if (!openInstallPermissionSettings()) Log.w(TAG, "install-permission settings screen not available")
            _state.value = State.Available(info)
            return
        }
        // UPD-001: a file refused as not this app's, not newer, or from an untrusted host would be refused again —
        // re-check the release instead of downloading the same asset in a loop.
        if (info != null && failed.failure !is Failure.CheckHttp && failed.failure !is Failure.NoCompatibleApk &&
            failed.failure !is Failure.InvalidReleaseResponse && failed.failure !is Failure.CheckNetwork &&
            failed.failure !is Failure.NotThisApp && failed.failure !is Failure.NotNewer && failed.failure !is Failure.UntrustedSource
        ) {
            _state.value = State.Available(info)
            downloadAndInstall()
        } else {
            check()
        }
    }

    fun reset() {
        if (_state.value !is State.Downloading) _state.value = State.Idle
    }

    private class InstallException(cause: Throwable) : IOException(cause)

    companion object {
        private const val TAG = "UpdateManager"

        /** Below GitHub's ~30 s idle timeout, so a pooled connection is never one GitHub already closed. */
        internal const val KEEP_ALIVE_SECONDS = 20L
        private const val MAX_IDLE_CONNECTIONS = 2

        /** Total attempts for an update check: the first plus one retry. */
        internal const val CHECK_ATTEMPTS = 2
        internal const val RETRY_BACKOFF_MS = 1_500L

        internal fun updateClient(shared: OkHttpClient): OkHttpClient = shared.newBuilder()
            .connectionPool(ConnectionPool(MAX_IDLE_CONNECTIONS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS))
            .retryOnConnectionFailure(true)
            // UPD-001: never follow a redirect that changes the scheme (an https asset URL sent to http).
            .followSslRedirects(false)
            .build()

        /** Network failures (dropped connection, timeout, DNS), not HTTP errors or unusable responses. */
        internal fun isTransient(error: Throwable): Boolean = error is IOException &&
            error !is CheckHttpException && error !is DownloadHttpException &&
            error !is NoCompatibleApkException && error !is InvalidReleaseResponseException &&
            error !is RateLimitedException && error !is DiscoveryIncompleteException &&
            error !is EmptyDownloadException

        /** Runs [block] up to [attempts] times while it fails with a transient network error. */
        internal suspend fun <T> withNetworkRetry(
            attempts: Int = CHECK_ATTEMPTS,
            backoffMs: Long = RETRY_BACKOFF_MS,
            block: () -> T,
        ): T {
            var attempt = 1
            while (true) {
                try {
                    return block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    if (!isTransient(e) || attempt >= attempts) throw e
                    attempt++
                    delay(backoffMs)
                }
            }
        }
    }
}

internal class CheckHttpException(val code: Int) : IOException()
internal class DownloadHttpException(val code: Int) : IOException()
internal class NoCompatibleApkException : IOException()
internal class InvalidReleaseResponseException : IOException()
internal class EmptyDownloadException : IOException()

/**
 * Which GitHub release is this brand's update. The rules are unchanged, only extracted so they can be
 * tested: the newest non-draft release (pre-releases only when includePrereleases) whose tag is the
 * brand prefix immediately followed by an X.Y.Z version, with an APK named for the brand and ABI.
 */
internal object ReleaseSelection {
    private const val DIGEST_PREFIX = "sha256:"
    private val SHA256_HEX = Regex("[0-9a-f]{64}")

    fun select(
        body: String,
        tagPrefix: String,
        includePrereleases: Boolean,
        apkPrefix: String,
        wantX86: Boolean,
    ): UpdateManager.UpdateInfo =
        selectOrNull(body, tagPrefix, includePrereleases, apkPrefix, wantX86) ?: throw NoCompatibleApkException()

    /**
     * This brand's newest release in [body] (one page of the feed), or null when the page holds none of its
     * releases (UPD-003: the caller then reads the next page). A matching release without a usable APK still fails.
     */
    fun selectOrNull(
        body: String,
        tagPrefix: String,
        includePrereleases: Boolean,
        apkPrefix: String,
        wantX86: Boolean,
    ): UpdateManager.UpdateInfo? {
        if (body.isBlank()) throw InvalidReleaseResponseException()
        val releases = runCatching { org.json.JSONArray(body) }.getOrElse { throw InvalidReleaseResponseException() }

        var targetRelease: JSONObject? = null
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            val tag = rel.optString("tag_name")
            if (rel.optBoolean("draft")) continue
            if (rel.optBoolean("prerelease") && !includePrereleases) continue
            val brandVersion = tag.removePrefix(tagPrefix)
            // Strict brand isolation: tag must start with our prefix AND the very next
            // character must be a digit (prevents 'v' from matching '5star-v').
            if (tag.startsWith(tagPrefix) && brandVersion.firstOrNull()?.isDigit() == true &&
                VersionScheme.isValid(brandVersion) // UPD-005: X.Y.Z with Y and Z in 0..99
            ) {
                targetRelease = rel
                break
            }
        }

        val o = targetRelease ?: return null
        val version = o.optString("tag_name").removePrefix(tagPrefix).removePrefix("v").takeIf { it.isNotBlank() }
            ?: throw InvalidReleaseResponseException()
        val notes = o.optString("body").take(16_000)
        val assets = o.optJSONArray("assets") ?: throw InvalidReleaseResponseException()
        val asset = (0 until assets.length())
            .asSequence()
            .mapNotNull { assets.optJSONObject(it) }
            .mapNotNull { asset ->
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!name.endsWith(".apk") || url.isBlank()) return@mapNotNull null
                if (!name.startsWith(apkPrefix, ignoreCase = true)) return@mapNotNull null
                val isX86 = name.contains("x86_64", ignoreCase = true)
                if (isX86 == wantX86) asset else null
            }
            .firstOrNull()
            ?: throw NoCompatibleApkException()
        val apkUrl = asset.optString("browser_download_url")
        // UPD-001: untrusted metadata — the asset must be an HTTPS GitHub release download.
        if (!UpdateUrlPolicy.isTrusted(apkUrl)) throw InvalidReleaseResponseException()
        val size = asset.optLong("size", 0L).takeIf { it > 0 }
        val sha256 = asset.optString("digest").takeIf { it.startsWith(DIGEST_PREFIX, ignoreCase = true) }
            ?.substring(DIGEST_PREFIX.length)?.lowercase()?.takeIf { SHA256_HEX.matches(it) }
        return UpdateManager.UpdateInfo(version, notes, apkUrl, size, sha256)
    }

    /** Numeric segment-wise compare: "1.10.0" > "1.9.3"; non-numeric junk compares as 0. */
    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val l = local.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }
}
