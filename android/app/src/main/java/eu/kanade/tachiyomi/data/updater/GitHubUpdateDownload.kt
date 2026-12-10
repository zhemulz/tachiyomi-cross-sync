package eu.kanade.tachiyomi.data.updater

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal const val TACHIYOMI_RELEASE_REPOSITORY = "zhemulz/tachiyomi-cross-sync"

internal class GitHubUpdateDownload(private val client: OkHttpClient) {
    fun download(assetId: Long, browserUrl: String, size: Long, digest: String, target: File) {
        val candidates = buildList {
            if (assetId > 0) {
                add(
                    Request.Builder()
                        .url("https://api.github.com/repos/$TACHIYOMI_RELEASE_REPOSITORY/releases/assets/$assetId")
                        .header("Accept", "application/octet-stream")
                        .build(),
                )
            }
            add(Request.Builder().url(browserUrl).build())
        }
        var failure: IOException? = null
        for (request in candidates) {
            try {
                writeVerified(request, target, size, digest)
                return
            } catch (e: IOException) {
                failure = e
            }
        }
        throw IOException(
            "安装包下载失败，请检查 release-assets.githubusercontent.com，或对 api.github.com 和 github.com 启用代理",
            failure,
        )
    }

    private fun writeVerified(request: Request, target: File, size: Long, expectedDigest: String) {
        val hash = MessageDigest.getInstance("SHA-256")
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful || !response.request.url.isHttps ||
                response.body.contentType()?.subtype?.contains("json") == true
            ) {
                throw IOException("GitHub 未返回安装包（HTTP ${response.code}）")
            }
            response.body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        received += count
                        check(received <= size) { "安装包大小不符" }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    if (received != size) throw IOException("安装包下载不完整")
                }
            }
        }
        val actual = hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        check(expectedDigest == "sha256:$actual") { "安装包校验失败" }
    }
}
