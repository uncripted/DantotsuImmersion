package ani.dantotsu.others

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.fragment.app.FragmentActivity
import ani.dantotsu.BuildConfig
import ani.dantotsu.Mapper
import ani.dantotsu.R
import ani.dantotsu.buildMarkwon
import ani.dantotsu.client
import ani.dantotsu.connections.comments.CommentsAPI
import ani.dantotsu.currContext
import ani.dantotsu.decodeBase64ToString
import ani.dantotsu.logError
import ani.dantotsu.openLinkInBrowser
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.snackString
import ani.dantotsu.toast
import ani.dantotsu.tryWithSuspend
import ani.dantotsu.util.Logger
import ani.dantotsu.util.customAlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale

object AppUpdater {
    private val fallbackStableUrl: String
        get() = "aHR0cHM6Ly9hcGkuZGFudG90c3UuYXBwL3VwZGF0ZXMvc3RhYmxl".decodeBase64ToString()
    private val fallbackBetaUrl: String
        get() = "aHR0cHM6Ly9hcGkuZGFudG90c3UuYXBwL3VwZGF0ZXMvYmV0YQ==".decodeBase64ToString()

    @Serializable
    data class FallbackResponse(
        val version: String,
        val changelog: String,
        val downloadUrl: String? = null
    )

    private suspend fun fetchFromGithub(repo: String, isDebug: Boolean): Pair<String, String> {
        return if (isDebug) {
            val res = client.get("https://api.github.com/repos/$repo/releases")
                .parsed<JsonArray>().map {
                    Mapper.json.decodeFromJsonElement<GithubResponse>(it)
                }
            val r = res.filter { it.prerelease }.filter { !it.tagName.contains("fdroid") }
                .maxByOrNull {
                    it.timeStamp()
                } ?: throw Exception("No Pre Release Found")
            val v = r.tagName.substringAfter("v", "")
            (r.body ?: "") to v.ifEmpty { throw Exception("Weird Version : ${r.tagName}") }
        } else {
            val res = client.get("https://raw.githubusercontent.com/$repo/main/stable.md").text
            res to res.substringAfter("# ").substringBefore("\n")
        }
    }

    private suspend fun fetchFromFallback(isDebug: Boolean): Pair<String, String> {
        val url = if (isDebug) fallbackBetaUrl else fallbackStableUrl
        val response = CommentsAPI.requestBuilder().get(url).parsed<FallbackResponse>()
        return response.changelog to response.version
    }

    private suspend fun fetchApkUrlFromGithub(repo: String, version: String): String? {
        val apks = client.get("https://api.github.com/repos/$repo/releases/tags/v$version")
            .parsed<GithubResponse>().assets?.filter {
                it.browserDownloadURL.endsWith(".apk")
            }
        return apks?.firstOrNull()?.browserDownloadURL
    }

    private suspend fun fetchApkUrlFromFallback(version: String, isDebug: Boolean): String? {
        val url = if (isDebug) fallbackBetaUrl else fallbackStableUrl
        return CommentsAPI.requestBuilder().get("$url/$version").parsed<FallbackResponse>().downloadUrl
    }

    // Custom updater repo pointed at this fork so upstream Dantotsu releases don't prompt to overwrite it.
    private const val UPDATER_REPO = "uncripted/DantotsuImmersion"

    private suspend fun fetchFromCustomUpdater(repo: String = UPDATER_REPO): Pair<String, String>? {
        return try {
            val res = client.get("https://api.github.com/repos/$repo/releases/latest")
            if (res.code == 200) {
                val release = Mapper.json.decodeFromString<GithubResponse>(res.text)
                val v = release.tagName.removePrefix("v").trim()
                (release.body ?: "") to v.ifEmpty { release.tagName }
            } else null
        } catch (e: Exception) {
            Logger.log("Custom updater check failed: ${e.message}")
            null
        }
    }

    private suspend fun fetchApkUrlFromCustomUpdater(repo: String = UPDATER_REPO, version: String): String? {
        val tagParam = if (version.startsWith("v")) version else "v$version"
        val assets = try {
            client.get("https://api.github.com/repos/$repo/releases/tags/$tagParam")
                .parsed<GithubResponse>().assets?.filter {
                    it.browserDownloadURL.endsWith(".apk")
                }
        } catch (e: Exception) {
            try {
                client.get("https://api.github.com/repos/$repo/releases/tags/$version")
                    .parsed<GithubResponse>().assets?.filter {
                        it.browserDownloadURL.endsWith(".apk")
                    }
            } catch (e2: Exception) {
                null
            }
        } ?: return null

        val supportedAbis = android.os.Build.SUPPORTED_ABIS ?: emptyArray()
        for (abi in supportedAbis) {
            val normalizedAbi = abi.lowercase()
            val match = assets.firstOrNull { asset ->
                val name = asset.browserDownloadURL.lowercase()
                name.contains("-$normalizedAbi-") || name.contains("-$normalizedAbi.") || name.contains("_$normalizedAbi")
            }
            if (match != null) {
                Logger.log("Selected APK matching ABI $normalizedAbi: ${match.browserDownloadURL}")
                return match.browserDownloadURL
            }
        }

        val universal = assets.firstOrNull { it.browserDownloadURL.contains("universal", ignoreCase = true) }
        if (universal != null) {
            Logger.log("Selected Universal APK: ${universal.browserDownloadURL}")
            return universal.browserDownloadURL
        }

        return assets.firstOrNull()?.browserDownloadURL
    }

    suspend fun check(activity: FragmentActivity, post: Boolean = false) {
        if (post) snackString(currContext()?.getString(R.string.checking_for_update))
        val repo = activity.getString(R.string.repo)
        tryWithSuspend {
            val (md, version, isCustom) = fetchUpdateInfo(repo) ?: return@tryWithSuspend
            Logger.log("Git Version : $version")
            val dontShow = PrefManager.getCustomVal("dont_ask_for_update_$version", false)
            val shouldUpdate = if (isCustom) {
                isOutdated(version, BuildConfig.VERSION_NAME)
            } else {
                version > BuildConfig.VERSION_NAME
            }

            if (shouldUpdate && !dontShow && !activity.isDestroyed) {
                showUpdateDialog(activity, version, md, isCustom, repo)
            } else {
                if (post) snackString(currContext()?.getString(R.string.no_update_found))
            }
        }
    }

    private fun isOutdated(latestTag: String, currentVersion: String): Boolean =
        ani.dantotsu.util.VersionUtil.isOutdated(latestTag, currentVersion)


    //Blatantly kanged from https://github.com/LagradOst/CloudStream-3/blob/master/app/src/main/java/com/lagradost/cloudstream3/utils/InAppUpdater.kt
    private fun Activity.downloadUpdate(version: String, url: String) {
        toast(getString(R.string.downloading_update, version))

        val downloadManager = this.getSystemService<DownloadManager>()!!

        val request = DownloadManager.Request(Uri.parse(url))
            .setMimeType("application/vnd.android.package-archive")
            .setTitle("Downloading DantotsuImmersion $version")
            .setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS,
                "DantotsuImmersion-$version.apk"
            )
            .setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI or DownloadManager.Request.NETWORK_MOBILE)
            .setAllowedOverRoaming(true)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)

        val id = try {
            downloadManager.enqueue(request)
        } catch (e: Exception) {
            logError(e)
            -1
        }
        if (id == -1L) return
        val receiver = object : BroadcastReceiver() {
            @SuppressLint("Range")
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    val downloadId = intent?.getLongExtra(
                        DownloadManager.EXTRA_DOWNLOAD_ID, -1L
                    ) ?: -1L
                    if (downloadId != id) return
                    runCatching { unregisterReceiver(this) }
                    downloadManager.getUriForDownloadedFile(downloadId)?.let {
                        installUpdate(this@downloadUpdate, it)
                    }
                } catch (e: Exception) {
                    logError(e)
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    /**
     * Android only updates an app with an APK signed by the same key. Builds made before the
     * fork had a fixed release key were each signed with a random CI key, so the system
     * installer just failed with "App not installed". Check first and say what to do.
     */
    private fun installUpdate(activity: Activity, uri: Uri) {
        MainScope().launch(Dispatchers.IO) {
            // Copying the APK to read its signature takes a moment, so keep it off the main thread.
            val sameKey = runCatching { hasSameSigner(activity, uri) }
                .onFailure { logError(it) }
                .getOrNull()
            activity.runOnUiThread {
                if (sameKey != false || activity.isFinishing || activity.isDestroyed) {
                    openApk(activity, uri)
                    return@runOnUiThread
                }
                activity.customAlertDialog().apply {
                    setTitle(activity.getString(R.string.update_signature_mismatch_title))
                    setMessage(activity.getString(R.string.update_signature_mismatch_message))
                    setPosButton(activity.getString(R.string.uninstall)) {
                        runCatching {
                            activity.startActivity(
                                Intent(Intent.ACTION_DELETE, Uri.parse("package:${activity.packageName}"))
                            )
                        }.onFailure { logError(it) }
                    }
                    setNegButton(activity.getString(R.string.cancel))
                    show()
                }
            }
        }
    }

    /** null when either signature can't be read (then the installer decides). */
    private fun hasSameSigner(context: Context, uri: Uri): Boolean? {
        val apk = File(context.cacheDir, "update-check.apk")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                apk.outputStream().use { input.copyTo(it) }
            } ?: return null
            val pm = context.packageManager
            val downloaded = signerDigests(
                pm.getPackageArchiveInfo(apk.absolutePath, signingFlags()) ?: return null
            )
            val installed = signerDigests(pm.getPackageInfo(context.packageName, signingFlags()))
            if (downloaded.isEmpty() || installed.isEmpty()) return null
            // Any shared certificate counts, so a key rotation (signing lineage) is not flagged.
            return downloaded.any { it in installed }
        } finally {
            apk.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let {
                if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory
            }
        } else {
            info.signatures
        }
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun openApk(context: Context, uri: Uri) {
        try {
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                setDataAndType(uri, "application/vnd.android.package-archive")
            }
            context.startActivity(installIntent)
        } catch (e: Exception) {
            logError(e)
        }
    }

    val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)

    @Serializable
    data class GithubResponse(
        @SerialName("html_url")
        val htmlUrl: String,
        @SerialName("tag_name")
        val tagName: String,
        val prerelease: Boolean,
        @SerialName("created_at")
        val createdAt: String,
        val body: String? = null,
        val assets: List<Asset>? = null
    ) {
        @Serializable
        data class Asset(
            @SerialName("browser_download_url")
            val browserDownloadURL: String
        )

        fun timeStamp(): Long {
            return dateFormat.parse(createdAt)!!.time
        }
    }
    private suspend fun fetchUpdateInfo(repo: String): Triple<String, String, Boolean>? {
        val customUpdate = fetchFromCustomUpdater() ?: return null
        return if (isOutdated(customUpdate.second, BuildConfig.VERSION_NAME)) {
            Triple(customUpdate.first, customUpdate.second, true)
        } else {
            null
        }
    }

    private fun showUpdateDialog(
        activity: FragmentActivity,
        version: String,
        md: String,
        isCustom: Boolean,
        repo: String
    ) {
        activity.runOnUiThread {
            CustomBottomDialog.newInstance().apply {
                setTitleText(
                    "${if (BuildConfig.DEBUG) "Beta " else ""}Update " + currContext()!!.getString(
                        R.string.available
                    )
                )
                addView(
                    TextView(activity).apply {
                        val markWon = try {
                            buildMarkwon(activity, false)
                        } catch (e: IllegalArgumentException) {
                            return@runOnUiThread
                        }
                        markWon.setMarkdown(this, md)
                    }
                )

                setCheck(
                    currContext()!!.getString(R.string.dont_show_again, version),
                    false
                ) { isChecked ->
                    if (isChecked) {
                        PrefManager.setCustomVal("dont_ask_for_update_$version", true)
                    }
                }
                setPositiveButton(currContext()!!.getString(R.string.lets_go)) {
                    MainScope().launch(Dispatchers.IO) {
                        try {
                            val apkUrl = resolveApkUrl(isCustom, repo, version)
                            if (apkUrl != null) {
                                activity.downloadUpdate(version, apkUrl)
                            } else {
                                val targetRepo = if (isCustom) UPDATER_REPO else repo
                                openLinkInBrowser("https://github.com/$targetRepo/releases/tag/v$version")
                            }
                        } catch (e: Exception) {
                            logError(e)
                        }
                    }
                    dismiss()
                }
                setNegativeButton(currContext()!!.getString(R.string.cope)) {
                    dismiss()
                }
                show(activity.supportFragmentManager, "dialog")
            }
        }
    }

    private suspend fun resolveApkUrl(isCustom: Boolean, repo: String, version: String): String? {
        // Strictly download APKs from this fork (never upstream Dantotsu).
        return fetchApkUrlFromCustomUpdater(UPDATER_REPO, version)
    }

}
