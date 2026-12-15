package io.homeassistant.companion.android.settings.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

private const val GITHUB_RELEASES_API_URL =
    "https://api.github.com/repos/Yunlliang/homeassistant-cn/releases/latest"
internal const val GITHUB_RELEASES_PAGE_URL =
    "https://github.com/Yunlliang/homeassistant-cn/releases"
private const val USER_AGENT = "HomeAssistant-CN-Android"
private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
private const val APK_CACHE_DIR = "apk_updates"
private const val BUFFER_SIZE = 16 * 1024
private const val CONNECT_TIMEOUT_SECONDS = 15L
private const val READ_TIMEOUT_SECONDS = 60L

internal data class AppReleaseInfo(
    val tagName: String,
    val htmlUrl: String,
    val notes: String,
    val apkUrl: String,
    val apkFileName: String,
)

internal sealed interface AppUpdateCheckResult {
    data class UpdateAvailable(val release: AppReleaseInfo) : AppUpdateCheckResult
    data class UpToDate(val latestVersion: String) : AppUpdateCheckResult
    data class Error(val message: String) : AppUpdateCheckResult
}

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("html_url") val htmlUrl: String = GITHUB_RELEASES_PAGE_URL,
    val body: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
private data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
)

/**
 * Checks GitHub Releases on `Yunlliang/homeassistant-cn`, downloads the latest signed APK,
 * and launches the Android package installer.
 */
internal object AppUpdateManager {

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun checkForUpdate(currentVersionName: String): AppUpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(GITHUB_RELEASES_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", USER_AGENT)
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext AppUpdateCheckResult.Error("HTTP ${response.code}")
                }
                val bodyString = response.body.string()
                val dto = json.decodeFromString<GitHubReleaseDto>(bodyString)
                val latestTag = dto.tagName.trim()
                if (latestTag.isEmpty()) {
                    return@withContext AppUpdateCheckResult.Error("Empty release tag")
                }

                val currentCore = normalizeVersion(currentVersionName)
                if (compareVersions(latestTag, currentCore) <= 0) {
                    return@withContext AppUpdateCheckResult.UpToDate(latestTag)
                }

                val apkAsset = dto.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
                    ?: return@withContext AppUpdateCheckResult.Error("No APK found in release $latestTag")

                AppUpdateCheckResult.UpdateAvailable(
                    AppReleaseInfo(
                        tagName = latestTag,
                        htmlUrl = dto.htmlUrl.ifBlank { GITHUB_RELEASES_PAGE_URL },
                        notes = dto.body.trim(),
                        apkUrl = apkAsset.browserDownloadUrl,
                        apkFileName = apkAsset.name.substringAfterLast('/'),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to check for updates from GitHub Releases")
            AppUpdateCheckResult.Error(e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    suspend fun downloadApk(
        context: Context,
        release: AppReleaseInfo,
        onProgress: (percent: Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val updateDir = File(context.cacheDir, APK_CACHE_DIR).apply { mkdirs() }
        updateDir.listFiles()?.forEach { it.delete() }

        val tempFile = File(updateDir, "${release.apkFileName}.tmp")
        val targetFile = File(updateDir, release.apkFileName)

        val request = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body
            val totalBytes = body.contentLength()
            var downloadedBytes = 0L
            var lastReportedPercent = -1

            body.byteStream().use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        val percent = if (totalBytes > 0L) {
                            ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        if (percent != lastReportedPercent) {
                            lastReportedPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
        }

        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
        targetFile
    }

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun createUnknownSourcesSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = "package:${context.packageName}".toUri()
        }

    fun createInstallApkIntent(context: Context, apkFile: File): Intent {
        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    internal fun normalizeVersion(versionName: String): String =
        versionName.trim().removePrefix("v").substringBefore("-").substringBefore("+")

    internal fun compareVersions(candidate: String, current: String): Int {
        val candidateParts = normalizeVersion(candidate).split('.').map { it.toIntOrNull() ?: 0 }
        val currentParts = normalizeVersion(current).split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(candidateParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val a = candidateParts.getOrElse(i) { 0 }
            val b = currentParts.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }
}
