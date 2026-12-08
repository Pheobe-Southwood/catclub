package com.github.kr328.clash.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.design.dialog.withModelProgressBar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

object Updater {
    private const val GITHUB_API_LATEST = "https://api.github.com/repos/Pheobe-Southwood/catclub/releases/latest"

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val downloadUrl: String,
        val fileName: String,
        val body: String,
    )

    suspend fun checkUpdate(context: Context, currentVersionName: String): ReleaseInfo? {
        return withContext(Dispatchers.IO) {
            val url = URL(GITHUB_API_LATEST)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 15000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github.v3+json")
                setRequestProperty("User-Agent", "CatClub-Android")
            }

            try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    Log.w("Check update failed with HTTP status ${conn.responseCode}")
                    return@withContext null
                }

                val response = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)
                val tagName = json.optString("tag_name", "").trim()
                val body = json.optString("body", "")

                val cleanRemote = tagName.removePrefix("v").trim()
                val cleanCurrent = currentVersionName.removePrefix("v").trim()

                if (cleanRemote.isEmpty() || isRemoteNewer(cleanCurrent, cleanRemote).not()) {
                    return@withContext null
                }

                val assets = json.optJSONArray("assets") ?: return@withContext null
                var matchedUrl: String? = null
                var matchedName: String? = null

                val supportedAbis = Build.SUPPORTED_ABIS.toList()

                // Try finding ABI specific apk or universal apk
                var bestScore = -1
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    val downloadUrl = asset.optString("browser_download_url", "")
                    if (!name.endsWith(".apk", ignoreCase = true)) continue

                    val score = evaluateApkMatch(name, supportedAbis)
                    if (score > bestScore) {
                        bestScore = score
                        matchedUrl = downloadUrl
                        matchedName = name
                    }
                }

                if (matchedUrl != null && matchedName != null) {
                    ReleaseInfo(
                        tagName = tagName,
                        versionName = cleanRemote,
                        downloadUrl = matchedUrl,
                        fileName = matchedName,
                        body = body,
                    )
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun evaluateApkMatch(fileName: String, supportedAbis: List<String>): Int {
        val lower = fileName.lowercase()
        for (i in supportedAbis.indices) {
            val abi = supportedAbis[i].lowercase()
            val simplifiedAbi = when {
                abi.contains("arm64") -> "arm64-v8a"
                abi.contains("armeabi-v7a") || abi.contains("armv7") -> "armeabi-v7a"
                abi.contains("x86_64") -> "x86_64"
                abi.contains("x86") -> "x86"
                else -> abi
            }
            if (lower.contains(simplifiedAbi)) {
                return 1000 - i * 10
            }
        }
        if (lower.contains("universal")) {
            return 500
        }
        return 100
    }

    private fun isRemoteNewer(current: String, remote: String): Boolean {
        val (curCfma, curTs) = parseCombinedVersion(current)
        val (remCfma, remTs) = parseCombinedVersion(remote)

        val cfmaCmp = compareNumericTuples(curCfma, remCfma)
        if (cfmaCmp != 0) return cfmaCmp > 0

        if (curTs.isEmpty() && remTs.isNotEmpty()) return true
        if (curTs.isNotEmpty() && remTs.isEmpty()) return false
        return compareNumericTuples(curTs, remTs) > 0
    }

    private fun parseCombinedVersion(raw: String): Pair<List<Int>, List<Int>> {
        val cleaned = raw
            .trim()
            .removePrefix("v")
            .removePrefix("V")
            .replace(Regex("\\.(Release|Alpha|debug)$", RegexOption.IGNORE_CASE), "")
        val idx = cleaned.indexOf("-ts", ignoreCase = true)
        return if (idx >= 0) {
            val cfma = parseNumericTuple(cleaned.substring(0, idx))
            val ts = parseNumericTuple(cleaned.substring(idx + 3))
            cfma to ts
        } else {
            parseNumericTuple(cleaned) to emptyList()
        }
    }

    private fun parseNumericTuple(part: String): List<Int> {
        return part.split(".", "-", "+")
            .mapNotNull { segment ->
                val digits = segment.takeWhile { it.isDigit() }
                digits.toIntOrNull()
            }
    }

    private fun compareNumericTuples(current: List<Int>, remote: List<Int>): Int {
        val maxLen = maxOf(current.size, remote.size)
        for (i in 0 until maxLen) {
            val c = current.getOrElse(i) { 0 }
            val r = remote.getOrElse(i) { 0 }
            if (r != c) return r.compareTo(c)
        }
        return 0
    }

    suspend fun promptUpdateDialog(context: Context, release: ReleaseInfo): Boolean {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val builder = MaterialAlertDialogBuilder(context)
                    .setTitle(context.getString(com.github.kr328.clash.design.R.string.new_version_available, release.tagName))
                    .setMessage(release.body.ifBlank { release.fileName })
                    .setPositiveButton(com.github.kr328.clash.design.R.string.download_and_install) { _, _ ->
                        continuation.resume(true)
                    }
                    .setNegativeButton(com.github.kr328.clash.design.R.string.cancel) { _, _ ->
                        continuation.resume(false)
                    }
                    .setOnCancelListener {
                        continuation.resume(false)
                    }
                builder.show()
            }
        }
    }

    suspend fun downloadAndInstallApk(context: Context, release: ReleaseInfo) {
        val destFile = File(File(context.cacheDir, "apk"), release.fileName)
        destFile.parentFile?.mkdirs()

        context.withModelProgressBar {
            configure {
                isIndeterminate = true
                text = context.getString(
                    com.github.kr328.clash.design.R.string.downloading_update,
                    release.tagName
                )
            }
            withContext(Dispatchers.IO) {
                var conn: HttpURLConnection? = null
                try {
                    var currentUrl = release.downloadUrl
                    while (true) {
                        val url = URL(currentUrl)
                        val connection = (url.openConnection() as HttpURLConnection).apply {
                            connectTimeout = 20000
                            readTimeout = 20000
                            instanceFollowRedirects = false
                            setRequestProperty("User-Agent", "CatClub-Android")
                        }
                        val status = connection.responseCode
                        if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                            status == HttpURLConnection.HTTP_MOVED_PERM ||
                            status == 307 || status == 308
                        ) {
                            val newUrl = connection.getHeaderField("Location")
                            connection.disconnect()
                            if (newUrl.isNullOrBlank()) {
                                error("Redirect response ($status) missing Location header")
                            }
                            currentUrl = newUrl
                            continue
                        }
                        conn = connection
                        break
                    }

                    val totalLength = conn?.contentLength?.toLong() ?: -1L
                    var lastPct = -1
                    conn?.inputStream?.use { input ->
                        FileOutputStream(destFile).use { output ->
                            val buffer = ByteArray(8192)
                            var read: Int
                            var downloaded = 0L

                            while (input.read(buffer).also { read = it } != -1) {
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (totalLength > 0) {
                                    val pct = ((downloaded * 100) / totalLength).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        configure {
                                            isIndeterminate = false
                                            max = 100
                                            progress = pct
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn?.disconnect()
                }
            }
        }

        installApk(context, destFile)
    }

    fun installApk(context: Context, file: File) {
        val authority = "${context.packageName}.fileprovider"
        val apkUri: Uri = FileProvider.getUriForFile(context, authority, file)

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
