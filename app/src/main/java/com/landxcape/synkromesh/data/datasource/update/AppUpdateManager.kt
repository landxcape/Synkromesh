package com.landxcape.synkromesh.data.datasource.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.landxcape.synkromesh.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String
)

data class AppUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val isUpdateAvailable: Boolean,
    val assetName: String,
    val checksumsUrl: String? = null
)

@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context
) {

    suspend fun checkForUpdate(): Result<AppUpdateInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL("https://api.github.com/repos/landxcape/Synkromesh/releases/latest")
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Accept", "application/vnd.github.v3+json")
                setRequestProperty("User-Agent", "Synkromesh-Android/${BuildConfig.VERSION_NAME}")
            }

            val responseBody = try {
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IllegalStateException("GitHub API returned HTTP $responseCode")
                }
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }

            val json = JSONObject(responseBody)
            val tagName = json.optString("tag_name", "")
            val releaseNotes = json.optString("body", "")

            val assetsArray = json.optJSONArray("assets")
            val assets = mutableListOf<ReleaseAsset>()
            var checksumsUrl: String? = null
            if (assetsArray != null) {
                for (i in 0 until assetsArray.length()) {
                    val assetObj = assetsArray.getJSONObject(i)
                    val name = assetObj.optString("name", "")
                    val downloadUrl = assetObj.optString("browser_download_url", "")
                    if (name.equals("SHA256SUMS.txt", ignoreCase = true) && isAllowedHttpsUrl(downloadUrl)) {
                        checksumsUrl = downloadUrl
                    } else if (name.endsWith(".apk", ignoreCase = true) && isAllowedHttpsUrl(downloadUrl)) {
                        assets.add(ReleaseAsset(name, downloadUrl))
                    }
                }
            }

            val supportedAbis = Build.SUPPORTED_ABIS.toList()
            val selectedAsset = selectBestAsset(assets, supportedAbis)
                ?: throw IllegalStateException("No compatible APK release asset found in latest release")

            val currentVersion = BuildConfig.VERSION_NAME
            val updateAvailable = isUpdateAvailable(currentVersion, tagName)

            AppUpdateInfo(
                currentVersion = currentVersion,
                latestVersion = tagName.removePrefix("v").trim(),
                releaseNotes = releaseNotes,
                downloadUrl = selectedAsset.downloadUrl,
                isUpdateAvailable = updateAvailable,
                assetName = selectedAsset.name,
                checksumsUrl = checksumsUrl
            )
        }
    }

    suspend fun downloadUpdate(
        downloadUrl: String,
        expectedAssetName: String? = null,
        checksumsUrl: String? = null,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(isAllowedHttpsUrl(downloadUrl)) {
                "Blocked untrusted update URL"
            }

            val updatesDir = File(context.cacheDir, "updates").apply {
                if (!exists()) mkdirs()
            }
            val partFile = File(updatesDir, "synkromesh-update.apk.part")
            val apkFile = File(updatesDir, "synkromesh-update.apk")
            if (partFile.exists()) partFile.delete()
            if (apkFile.exists()) apkFile.delete()

            val finalConnection = openFollowingAllowedRedirects(downloadUrl, "application/octet-stream")
            try {
                val contentLength = finalConnection.contentLengthLong
                var totalBytesRead = 0L
                var lastReportedProgress = -1

                finalConnection.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(32768)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            totalBytesRead += bytesRead
                            if (contentLength > 0) {
                                val progress = ((totalBytesRead * 100) / contentLength).toInt().coerceIn(0, 100)
                                if (progress == 100 || progress - lastReportedProgress >= 2) {
                                    lastReportedProgress = progress
                                    onProgress(progress)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            } finally {
                finalConnection.disconnect()
            }

            if (!partFile.exists() || partFile.length() < 100_000L) {
                partFile.delete()
                throw IllegalStateException("Downloaded APK is corrupted or incomplete (${partFile.length()} bytes)")
            }

            if (!checksumsUrl.isNullOrBlank() && !expectedAssetName.isNullOrBlank()) {
                val expectedSha = fetchExpectedSha256(checksumsUrl, expectedAssetName)
                    ?: run {
                        partFile.delete()
                        throw IllegalStateException("Release checksum missing for $expectedAssetName")
                    }
                val actualSha = computeSha256(partFile)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    partFile.delete()
                    throw IllegalStateException("Downloaded APK failed SHA-256 integrity verification")
                }
            }

            val archiveInfo = context.packageManager.getPackageArchiveInfo(partFile.absolutePath, 0)
            if (archiveInfo == null || archiveInfo.packageName != context.packageName) {
                partFile.delete()
                throw IllegalStateException("Downloaded APK package mismatch or unreadable archive")
            }

            if (!partFile.renameTo(apkFile)) {
                partFile.copyTo(apkFile, overwrite = true)
                partFile.delete()
            }

            onProgress(100)
            apkFile
        }
    }

    private fun openFollowingAllowedRedirects(startUrl: String, accept: String): HttpURLConnection {
        var currentUrl = startUrl
        var redirectHops = 0
        while (redirectHops < 5) {
            if (!isAllowedHttpsUrl(currentUrl)) {
                throw IllegalStateException("Blocked redirect to untrusted or non-HTTPS URL")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Synkromesh-Android/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", accept)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirected with HTTP $code but missing Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirectHops++
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                throw IllegalStateException("HTTP server returned error $code")
            }
        }
        throw IllegalStateException("Exceeded maximum redirect hops while downloading update")
    }

    private fun fetchExpectedSha256(checksumsUrl: String, assetName: String): String? {
        val conn = openFollowingAllowedRedirects(checksumsUrl, "text/plain")
        val body = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return parseSha256ForAsset(body, assetName)
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32768)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun launchInstaller(apkFile: File): Result<Unit> {
        return runCatching {
            if (!apkFile.exists() || apkFile.length() == 0L) {
                throw IllegalStateException("APK file is missing or empty")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (settingsIntent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(settingsIntent)
                    }
                    throw IllegalStateException("Please enable 'Allow from this source' for Synkromesh and tap INSTALL UPDATE")
                }
            }

            val authority = "${context.packageName}.fileprovider"
            val contentUri = FileProvider.getUriForFile(context, authority, apkFile)

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            if (installIntent.resolveActivity(context.packageManager) == null) {
                throw IllegalStateException("No package installer activity found on this device")
            }
            context.startActivity(installIntent)
            Unit
        }
    }

    companion object {
        private val ALLOWED_HOSTS = setOf(
            "api.github.com",
            "github.com"
        )

        fun isAllowedHttpsUrl(rawUrl: String): Boolean {
            return try {
                val url = URL(rawUrl)
                if (!url.protocol.equals("https", ignoreCase = true)) return false
                val host = url.host.lowercase()
                host in ALLOWED_HOSTS || host.endsWith(".githubusercontent.com")
            } catch (_: Exception) {
                false
            }
        }

        fun parseSha256ForAsset(checksumsContent: String, assetName: String): String? {
            return checksumsContent.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .firstNotNullOfOrNull { line ->
                    val parts = line.split(Regex("\\s+"), limit = 2)
                    if (parts.size == 2) {
                        val hash = parts[0]
                        val name = parts[1].removePrefix("*").trim()
                        if (name == assetName && hash.length == 64 && hash.all { it.isLetterOrDigit() }) {
                            hash.lowercase()
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
        }

        fun isUpdateAvailable(currentVersion: String, latestTag: String): Boolean {
            val currentClean = currentVersion.removePrefix("v").trim()
            val latestClean = latestTag.removePrefix("v").trim()

            if (latestClean.isBlank() || currentClean.isBlank()) return false

            val currentTokens = currentClean.split('.').mapNotNull { it.takeWhile { c -> c.isDigit() }.toIntOrNull() }
            val latestTokens = latestClean.split('.').mapNotNull { it.takeWhile { c -> c.isDigit() }.toIntOrNull() }

            val maxParts = maxOf(currentTokens.size, latestTokens.size)
            for (i in 0 until maxParts) {
                val currentPart = currentTokens.getOrElse(i) { 0 }
                val latestPart = latestTokens.getOrElse(i) { 0 }
                if (latestPart > currentPart) return true
                if (latestPart < currentPart) return false
            }

            return false
        }

        fun selectBestAsset(assets: List<ReleaseAsset>, supportedAbis: List<String>): ReleaseAsset? {
            for (abi in supportedAbis) {
                val pattern = Regex("(^|-)${Regex.escape(abi)}(-|\\.apk$|$)", RegexOption.IGNORE_CASE)
                val match = assets.firstOrNull { pattern.containsMatchIn(it.name) }
                if (match != null) return match
            }
            return assets.firstOrNull {
                Regex("(^|-)universal(-|\\.apk$|$)", RegexOption.IGNORE_CASE).containsMatchIn(it.name)
            }
        }
    }
}
