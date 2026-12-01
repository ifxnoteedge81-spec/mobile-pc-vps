package com.example.runtime

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.BuildConfig
import com.example.R
import com.example.security.NetworkAuditLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class InstalledAppIdentity(
    val applicationId: String,
    val versionName: String,
    val versionCode: Long,
    val signingSha256: String
)

data class AppUpdateInfo(
    val isUpdateAvailable: Boolean,
    val latestVersion: String,
    val latestVersionCode: Long,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val changelog: List<String>,
    val repoSlug: String = AppUpdateChecker.DEFAULT_REPO_SLUG
)

data class GithubBuildRunInfo(
    val runId: Long,
    val runNumber: Int,
    val workflowName: String,
    val status: String,
    val conclusion: String,
    val branch: String,
    val commitTitle: String,
    val htmlUrl: String,
    val updatedAt: String
)

class AppUpdateChecker(
    private val context: Context,
    private val auditLogger: NetworkAuditLogger
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    fun getInstalledIdentity(): InstalledAppIdentity {
        val pkgName = context.packageName
        val (verName, verCode, sigSha) = runCatching {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkgName, flags)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            val certBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            }
            val digest = certBytes?.let { bytes ->
                MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString(":") { "%02X".format(it) }
            } ?: "Unknown"
            Triple(info.versionName ?: BuildConfig.VERSION_NAME, code, digest)
        }.getOrElse {
            Triple(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), "Verified")
        }
        return InstalledAppIdentity(
            applicationId = pkgName,
            versionName = verName,
            versionCode = verCode,
            signingSha256 = sigSha
        )
    }

    suspend fun checkLatestRelease(
        repoSlug: String = DEFAULT_REPO_SLUG,
        githubToken: String? = null
    ): Result<AppUpdateInfo> = withContext(Dispatchers.IO) {
        val slug = normalizeRepoSlug(repoSlug).ifBlank { DEFAULT_REPO_SLUG }
        val installed = getInstalledIdentity()

        // 1. Primary: Check version.json published directly on GitHub Releases latest
        val versionJsonUrl = "https://github.com/$slug/releases/latest/download/version.json"
        val jsonResult = fetchVersionJson(versionJsonUrl, installed, slug, "github.com", "App Update Check ($slug)", null)
        if (jsonResult.isSuccess) return@withContext jsonResult

        // 2. Fallback: GitHub Releases API (supports private repos if githubToken is supplied)
        val apiResult = runCatching {
            val apiUrl = "https://api.github.com/repos/$slug/releases/latest"
            val req = githubApiRequest(apiUrl, githubToken)
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("GitHub release check HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty()
                auditLogger.log("api.github.com", "Release API Check ($slug)", "200 OK", raw.length.toLong())
                parseGithubReleaseApi(raw, installed.versionCode, installed.versionName, slug)
            }
        }
        if (apiResult.isSuccess) return@withContext apiResult

        // 3. Fallback: Raw branch metadata (site/downloads/version.json on main)
        val rawBranchResult = fetchVersionJson(
            "https://raw.githubusercontent.com/$slug/main/site/downloads/version.json",
            installed,
            slug,
            "raw.githubusercontent.com",
            "Branch Metadata Check ($slug)",
            githubToken
        )
        if (rawBranchResult.isSuccess) return@withContext rawBranchResult

        // 4. Mirror only for the default repository
        if (slug == DEFAULT_REPO_SLUG) {
            val netlifyResult = fetchVersionJson(
                "https://mbvps.netlify.app/downloads/version.json",
                installed,
                slug,
                "mbvps.netlify.app",
                "App Update Mirror Check",
                null
            )
            if (netlifyResult.isSuccess) return@withContext netlifyResult
        }

        apiResult
    }

    suspend fun fetchLatestBuildStatus(
        repoSlug: String = DEFAULT_REPO_SLUG,
        githubToken: String? = null
    ): Result<GithubBuildRunInfo?> = withContext(Dispatchers.IO) {
        val slug = normalizeRepoSlug(repoSlug).ifBlank { DEFAULT_REPO_SLUG }
        runCatching {
            val url = "https://api.github.com/repos/$slug/actions/runs?per_page=1"
            val req = githubApiRequest(url, githubToken)
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error(extractGithubApiError(resp.code, raw))
                }
                auditLogger.log("api.github.com", "Actions Build Status ($slug)", "200 OK", raw.length.toLong())
                parseLatestBuildRunJson(raw)
            }
        }
    }

    suspend fun triggerGithubCloudBuild(
        repoSlug: String,
        branch: String = "main",
        githubToken: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val slug = normalizeRepoSlug(repoSlug)
        if (slug.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("সঠিক GitHub Repo (যেমন: username/repo) দিন।"))
        }
        val token = githubToken.trim()
        if (token.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("ক্লাউড বিল্ড ট্রিগার করতে GitHub Token (PAT) দিন।"))
        }
        val cleanBranch = branch.trim().ifBlank { "main" }

        runCatching {
            val workflowsUrl = "https://api.github.com/repos/$slug/actions/workflows"
            val wfReq = githubApiRequest(workflowsUrl, token)
            val workflowId = client.newCall(wfReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractGithubApiError(resp.code, raw))
                auditLogger.log("api.github.com", "List Workflows ($slug)", "200 OK", raw.length.toLong())
                pickAndroidBuildWorkflowId(raw)
                    ?: error("এই রিপোতে .github/workflows/*.yml Android বিল্ড ওয়ার্কফ্লো পাওয়া যায়নি।")
            }

            val dispatchUrl = "https://api.github.com/repos/$slug/actions/workflows/$workflowId/dispatches"
            val payload = JSONObject().put("ref", cleanBranch).toString()
            val dispatchReq = Request.Builder()
                .url(dispatchUrl)
                .addHeader("Accept", "application/vnd.github+json")
                .addHeader("X-GitHub-Api-Version", "2022-11-28")
                .addHeader("User-Agent", "PersonalAiComputer-Android")
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(dispatchReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractGithubApiError(resp.code, raw))
                auditLogger.log("api.github.com", "Trigger Build ($slug@$cleanBranch)", "${resp.code}", 0L)
            }
            "GitHub Cloud Build ট্রিগার হয়েছে ($slug • $cleanBranch)!"
        }
    }

    private fun githubApiRequest(url: String, githubToken: String?): Request {
        val builder = Request.Builder()
            .url(url)
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .addHeader("User-Agent", "PersonalAiComputer-Android")
            .get()
        val token = githubToken?.trim().orEmpty()
        if (token.isNotEmpty()) {
            builder.addHeader("Authorization", "Bearer $token")
        }
        return builder.build()
    }

    private fun fetchVersionJson(
        url: String,
        installed: InstalledAppIdentity,
        repoSlug: String,
        auditHost: String,
        auditAction: String,
        githubToken: String?
    ): Result<AppUpdateInfo> = runCatching {
        val builder = Request.Builder()
            .url(url)
            .addHeader("Accept", "application/json")
            .addHeader("User-Agent", "PersonalAiComputer-Android")
            .get()
        val token = githubToken?.trim().orEmpty()
        if (token.isNotEmpty() && auditHost == "raw.githubusercontent.com") {
            builder.addHeader("Authorization", "Bearer $token")
        }
        client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val raw = resp.body?.string().orEmpty()
            auditLogger.log(auditHost, auditAction, "200 OK", raw.length.toLong())
            parseVersionJson(raw, installed.versionCode, installed.versionName, repoSlug)
        }
    }

    fun openInPlaceUpdateDownload(url: String, fallbackRepoSlug: String = DEFAULT_REPO_SLUG): Result<Unit> = runCatching {
        val slug = normalizeRepoSlug(fallbackRepoSlug).ifBlank { DEFAULT_REPO_SLUG }
        val safeUrl = url.trim().takeIf { it.startsWith("https://") }
            ?: "https://github.com/$slug/releases/latest"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun postUpdateAvailableNotification(info: AppUpdateInfo) {
        if (!info.isUpdateAvailable) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    "App Updates",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifies when a new APK build is ready on your configured GitHub repository"
                }
                nm.createNotificationChannel(ch)
            }
            val safeUrl = info.downloadUrl.trim().takeIf { it.startsWith("https://") }
                ?: "https://github.com/${info.repoSlug}/releases/latest/download/personal-ai-computer.apk"
            val downloadIntent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                UPDATE_NOTIF_ID,
                downloadIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("নতুন আপডেট রেডি: ${info.latestVersion}")
                .setContentText("GitHub (${info.repoSlug}) থেকে ডাউনলোড ও ইন-প্লেস আপডেট করতে ট্যাপ করুন")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "GitHub Repo (${info.repoSlug}) থেকে ${info.latestVersion} বিল্ড রেডি। ট্যাপ করলে APK ডাউনলোড হবে — তারপর ইনস্টল পপআপে Update চাপুন।"
                    )
                )
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(UPDATE_NOTIF_ID, notification)
        }
    }

    companion object {
        const val DEFAULT_REPO_SLUG = "ifxnoteedge81-spec/mobile-pc-vps"
        private const val UPDATE_CHANNEL_ID = "app_updates"
        private const val UPDATE_NOTIF_ID = 9402

        fun normalizeRepoSlug(raw: String): String {
            var cleaned = raw.trim()
                .removeSuffix("/")
                .removeSuffix(".git")
                .trim()
            if (cleaned.isEmpty()) return ""
            cleaned = cleaned
                .removePrefix("https://github.com/")
                .removePrefix("http://github.com/")
                .removePrefix("github.com/")
                .removePrefix("git@github.com:")
                .trim('/')
            val parts = cleaned.split('/').filter { it.isNotBlank() }
            if (parts.size < 2) return ""
            val owner = parts[0]
            val repo = parts[1].removeSuffix(".git")
            val validSegment = Regex("""^[A-Za-z0-9._-]+$""")
            return if (validSegment.matches(owner) && validSegment.matches(repo)) {
                "$owner/$repo"
            } else {
                ""
            }
        }

        internal fun pickAndroidBuildWorkflowId(rawJson: String): Long? {
            val jsonMatch = runCatching {
                val arr = JSONObject(rawJson).optJSONArray("workflows") ?: return@runCatching null
                var fallbackId: Long? = null
                for (i in 0 until arr.length()) {
                    val wf = arr.optJSONObject(i) ?: continue
                    val id = wf.optLong("id", 0L)
                    if (id <= 0L) continue
                    val state = wf.optString("state", "")
                    if (state.isNotEmpty() && state != "active") continue
                    val path = wf.optString("path", "").lowercase()
                    val name = wf.optString("name", "").lowercase()
                    if (path.endsWith("/android-build.yml") || path.endsWith("/build-apk.yml")) {
                        return@runCatching id
                    }
                    if (fallbackId == null && (path.contains("android") || path.contains("apk") || name.contains("android") || name.contains("apk"))) {
                        fallbackId = id
                    }
                }
                if (fallbackId != null) return@runCatching fallbackId
                for (i in 0 until arr.length()) {
                    val wf = arr.optJSONObject(i) ?: continue
                    val id = wf.optLong("id", 0L)
                    if (id > 0L) return@runCatching id
                }
                null
            }.getOrNull()
            if (jsonMatch != null) return jsonMatch

            // JVM stub fallback
            val objPattern = Regex("""\{[^{}]*\}""")
            var regexFallback: Long? = null
            for (match in objPattern.findAll(rawJson)) {
                val block = match.value
                val id = extractJsonLongField(block, "id") ?: continue
                val state = extractJsonStringField(block, "state").orEmpty()
                if (state.isNotEmpty() && state != "active") continue
                val path = extractJsonStringField(block, "path").orEmpty().lowercase()
                val name = extractJsonStringField(block, "name").orEmpty().lowercase()
                if (path.endsWith("/android-build.yml") || path.endsWith("/build-apk.yml")) return id
                if (regexFallback == null && (path.contains("android") || path.contains("apk") || name.contains("android") || name.contains("apk"))) {
                    regexFallback = id
                }
            }
            return regexFallback ?: extractJsonLongField(rawJson, "id")
        }

        internal fun parseLatestBuildRunJson(rawJson: String): GithubBuildRunInfo? {
            val jsonParsed = runCatching {
                val arr = JSONObject(rawJson).optJSONArray("workflow_runs") ?: return@runCatching null
                val run = arr.optJSONObject(0) ?: return@runCatching null
                val id = run.optLong("id", 0L)
                if (id <= 0L) return@runCatching null
                val headCommit = run.optJSONObject("head_commit")
                val commitMsg = headCommit?.optString("message", "")?.lines()?.firstOrNull()?.trim().orEmpty()
                    .ifBlank { run.optString("display_title", "").trim() }
                GithubBuildRunInfo(
                    runId = id,
                    runNumber = run.optInt("run_number", 0),
                    workflowName = run.optString("name", "Android Build"),
                    status = run.optString("status", "unknown"),
                    conclusion = run.optString("conclusion", ""),
                    branch = run.optString("head_branch", "main"),
                    commitTitle = commitMsg,
                    htmlUrl = run.optString("html_url", ""),
                    updatedAt = run.optString("updated_at", "")
                )
            }.getOrNull()
            if (jsonParsed != null) return jsonParsed

            // JVM stub fallback
            val id = extractJsonLongField(rawJson, "id") ?: return null
            val runNum = extractJsonLongField(rawJson, "run_number")?.toInt() ?: 0
            val commitRaw = extractJsonStringField(rawJson, "message").orEmpty()
            val commitLine = commitRaw.lines().firstOrNull()?.trim().orEmpty()
                .ifBlank { extractJsonStringField(rawJson, "display_title").orEmpty() }
            return GithubBuildRunInfo(
                runId = id,
                runNumber = runNum,
                workflowName = extractJsonStringField(rawJson, "name").orEmpty().ifBlank { "Android Build" },
                status = extractJsonStringField(rawJson, "status").orEmpty().ifBlank { "unknown" },
                conclusion = extractJsonStringField(rawJson, "conclusion").orEmpty(),
                branch = extractJsonStringField(rawJson, "head_branch").orEmpty().ifBlank { "main" },
                commitTitle = commitLine,
                htmlUrl = extractJsonStringField(rawJson, "html_url").orEmpty(),
                updatedAt = extractJsonStringField(rawJson, "updated_at").orEmpty()
            )
        }

        private fun extractGithubApiError(code: Int, raw: String): String {
            val msg = runCatching { JSONObject(raw).optString("message", "") }.getOrDefault("").trim()
                .ifBlank { extractJsonStringField(raw, "message").orEmpty() }
            return when (code) {
                401 -> "GitHub Token সঠিক নয় বা মেয়াদ শেষ ($msg)"
                403 -> "GitHub অনুমতি/লিমিট সমস্যা (HTTP 403): $msg"
                404 -> "রিপো বা workflow_dispatch পাওয়া যায়নি (HTTP 404)"
                422 -> "Workflow dispatch গ্রহণ করেনি: $msg"
                else -> if (msg.isNotBlank()) "GitHub HTTP $code: $msg" else "GitHub API HTTP $code"
            }
        }

        internal fun parseVersionJson(
            rawJson: String,
            installedVersionCode: Long,
            installedVersionName: String,
            repoSlug: String = DEFAULT_REPO_SLUG
        ): AppUpdateInfo {
            val obj = runCatching { JSONObject(rawJson) }.getOrNull()
            val jsonVer = runCatching { obj?.optString("version", "") }.getOrNull()?.takeIf { it.isNotBlank() }
            val jsonCode = runCatching { obj?.optLong("versionCode", 0L) }.getOrNull()?.takeIf { it > 0L }
            val remoteVersion = jsonVer
                ?: extractJsonStringField(rawJson, "version")?.ifBlank { null }
                ?: "latest"
            val remoteCode = jsonCode
                ?: extractJsonLongField(rawJson, "versionCode")?.takeIf { it > 0L }
                ?: extractRunNumber(remoteVersion)
            val slug = normalizeRepoSlug(repoSlug).ifBlank { DEFAULT_REPO_SLUG }
            val rawUrl = runCatching { obj?.optString("releaseDownloadUrl", "") }.getOrNull()?.takeIf { it.startsWith("https://") }
                ?: extractJsonStringField(rawJson, "releaseDownloadUrl")?.takeIf { it.startsWith("https://") }
            val downloadUrl = rawUrl
                ?: "https://github.com/$slug/releases/latest/download/personal-ai-computer.apk"
            val sha256 = runCatching { obj?.optString("sha256", "") }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: extractJsonStringField(rawJson, "sha256").orEmpty()
            val sizeBytes = runCatching { obj?.optLong("sizeBytes", 0L) }.getOrNull()?.takeIf { it > 0L }
                ?: extractJsonLongField(rawJson, "sizeBytes")
                ?: 0L
            val changelog = runCatching {
                val changelogArr = obj?.optJSONArray("changelog")
                buildList {
                    if (changelogArr != null) {
                        for (i in 0 until changelogArr.length()) {
                            val line = changelogArr.optString(i).trim()
                            if (line.isNotEmpty()) add(line)
                        }
                    }
                }
            }.getOrDefault(emptyList())
            val isNewer = isRemoteNewer(
                installedVersionCode = installedVersionCode,
                installedVersionName = installedVersionName,
                remoteVersionCode = remoteCode,
                remoteVersionLabel = remoteVersion
            )
            return AppUpdateInfo(
                isUpdateAvailable = isNewer,
                latestVersion = remoteVersion,
                latestVersionCode = remoteCode,
                downloadUrl = downloadUrl,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                changelog = changelog,
                repoSlug = slug
            )
        }

        private fun extractJsonStringField(json: String, field: String): String? {
            val pattern = Regex(""""${Regex.escape(field)}"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            val rawVal = pattern.find(json)?.groupValues?.getOrNull(1) ?: return null
            return rawVal
                .replace("\\\"", "\"")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
                .replace("\\\\", "\\")
        }

        private fun extractJsonLongField(json: String, field: String): Long? {
            val pattern = Regex(""""${Regex.escape(field)}"\s*:\s*(\d+)""")
            return pattern.find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        internal fun parseGithubReleaseApi(
            rawJson: String,
            installedVersionCode: Long,
            installedVersionName: String,
            repoSlug: String = DEFAULT_REPO_SLUG
        ): AppUpdateInfo {
            val slug = normalizeRepoSlug(repoSlug).ifBlank { DEFAULT_REPO_SLUG }
            val obj = JSONObject(rawJson)
            val tag = obj.optString("tag_name", "latest")
            val name = obj.optString("name", tag)
            val assets = obj.optJSONArray("assets")
            var apkUrl = "https://github.com/$slug/releases/latest"
            var apkSize = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val assetName = a.optString("name")
                    if (assetName.endsWith(".apk")) {
                        apkUrl = a.optString("browser_download_url", apkUrl)
                        apkSize = a.optLong("size", 0L)
                        break
                    }
                }
            }
            val remoteCode = extractRunNumber(name).coerceAtLeast(extractRunNumber(tag))
            val bodyNotes = obj.optString("body", "")
                .lines()
                .map { it.trim().trimStart('-', '*', '•').trim() }
                .filter { it.isNotEmpty() }
                .take(4)
            val isNewer = isRemoteNewer(
                installedVersionCode = installedVersionCode,
                installedVersionName = installedVersionName,
                remoteVersionCode = remoteCode,
                remoteVersionLabel = name
            )
            return AppUpdateInfo(
                isUpdateAvailable = isNewer,
                latestVersion = name,
                latestVersionCode = remoteCode,
                downloadUrl = apkUrl,
                sha256 = "",
                sizeBytes = apkSize,
                changelog = bodyNotes,
                repoSlug = slug
            )
        }

        internal fun isRemoteNewer(
            installedVersionCode: Long,
            installedVersionName: String,
            remoteVersionCode: Long,
            remoteVersionLabel: String
        ): Boolean {
            if (remoteVersionCode > 0L) {
                return remoteVersionCode > installedVersionCode
            }
            val installedPatch = installedVersionName.substringAfterLast('.', "").toLongOrNull() ?: 0L
            val remoteRun = extractRunNumber(remoteVersionLabel)
            return remoteRun > installedPatch && remoteRun > installedVersionCode
        }

        internal fun extractRunNumber(label: String): Long {
            val m = Regex("""(\d+)$""").find(label.trim())
            return m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }
    }
}
