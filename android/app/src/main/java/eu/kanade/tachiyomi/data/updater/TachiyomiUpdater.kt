package eu.kanade.tachiyomi.data.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.sync.SyncYomiWorker
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

object TachiyomiUpdater {
    private const val REPO = TACHIYOMI_RELEASE_REPOSITORY
    private const val MAX_APK = 200L * 1024 * 1024
    private val releaseVersion = BuildConfig.TACHIYOMI_RELEASE_VERSION.split('.').map(String::toInt)
    private val releaseTag = Regex("v([0-9]{1,5})\\.([0-9]{1,5})\\.([0-9]{1,5})")
    private val sha256 = Regex("sha256:[0-9a-f]{64}")
    private val lock = Mutex()
    private val client by lazy {
        Injekt.get<NetworkHelper>().client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.MINUTES)
            .followSslRedirects(false)
            .build()
    }

    private fun readRelease(): JSONObject = try {
        client.newCall(
            Request.Builder().url("https://api.github.com/repos/$REPO/releases/latest")
                .header("Accept", "application/vnd.github+json").build(),
        ).execute().use { response ->
            check(response.isSuccessful) { "读取 GitHub 更新失败（HTTP ${response.code}）" }
            JSONObject(response.body.string())
        }
    } catch (e: IOException) {
        throw IOException("无法连接 api.github.com，请检查代理分流规则", e)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("tachiyomi_app_update", Context.MODE_PRIVATE)

    fun automatic(context: Context): Boolean = prefs(context).getBoolean("automatic", false)

    fun setAutomatic(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("automatic", enabled).apply()
    }

    suspend fun update(context: Context, manual: Boolean): String? {
        val settings = prefs(context)
        if (!manual && !automatic(context)) return null
        if (!lock.tryLock()) return if (manual) "正在检查或下载更新" else null
        try {
            val manager = context.packageManager
            if (!manager.canRequestPackageInstalls()) {
                if (manual) {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                    )
                    return "允许安装后，返回并再次点「立即更新」"
                }
                return null
            }
            val now = System.currentTimeMillis()
            if (!manual && now - settings.getLong("last_check", 0) in 0 until TimeUnit.HOURS.toMillis(24)) return null
            val download = withContext(Dispatchers.IO) {
                val release = readRelease()
                val tag = release.getString("tag_name")
                val version = releaseTag.matchEntire(tag)?.groupValues?.drop(1)?.map(String::toInt)
                    ?: error("GitHub 发布版本格式无效")
                val firstDifferent = version.zip(releaseVersion).firstOrNull { it.first != it.second }
                if (firstDifferent == null || firstDifferent.first < firstDifferent.second) return@withContext null
                if (!manual && settings.getString("last_launch_tag", null) == tag) return@withContext null
                val assetName = "Tachiyomi-Sync-$tag-Android.apk"
                val assets = release.getJSONArray("assets")
                val asset = (0 until assets.length()).asSequence().map(assets::getJSONObject)
                    .firstOrNull { it.optString("name") == assetName && it.optString("state") == "uploaded" }
                    ?: error("此版本缺少 Android 安装包")
                val digest = asset.optString("digest").lowercase()
                val size = asset.optLong("size")
                val url = "https://github.com/$REPO/releases/download/$tag/$assetName"
                check(sha256.matches(digest) && size in 1..MAX_APK && url == asset.optString("browser_download_url")) {
                    "安装包校验信息不完整"
                }
                val dir = File(context.cacheDir, "tachiyomi-update").apply { mkdirs() }
                val apk = File(dir, "update.apk")
                val part = File(dir, "update.part.apk")
                try {
                    GitHubUpdateDownload(client).download(asset.optLong("id"), url, size, digest, part)
                    @Suppress("DEPRECATION")
                    val candidate = manager.getPackageArchiveInfo(part.absolutePath, PackageManager.GET_SIGNATURES)
                        ?: error("安装包无效")
                    @Suppress("DEPRECATION")
                    val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                    @Suppress("DEPRECATION")
                    check(candidate.packageName == context.packageName &&
                        !installed.signatures.isNullOrEmpty() &&
                        candidate.signatures?.toSet() == installed.signatures?.toSet() &&
                        PackageInfoCompat.getLongVersionCode(candidate) > BuildConfig.VERSION_CODE
                    ) { "安装包的包名、签名或版本不兼容" }
                    check((!apk.exists() || apk.delete()) && part.renameTo(apk)) { "无法暂存安装包" }
                    tag to apk
                } finally {
                    part.delete()
                }
            }
            settings.edit().putLong("last_check", now).apply()
            if (download == null) return if (manual) "当前已是最新版" else null
            if (BackupRestoreJob.isRunning(context) || SyncYomiWorker.syncProgress.value != null) {
                return if (manual) "数据正在恢复或同步，完成后再安装" else null
            }
            if (!manual && !automatic(context)) return null
            val (tag, apk) = download
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", apk)
            context.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
            settings.edit().putString("last_launch_tag", tag).apply()
            return if (manual) "已交给 Android 安装" else null
        } finally {
            lock.unlock()
        }
    }
}
