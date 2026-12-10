package eu.kanade.tachiyomi.data.updater

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class GitHubUpdateDownloadTest {
    private val browser = "https://github.com/$TACHIYOMI_RELEASE_REPOSITORY/releases/download/v0.3.2/test.apk"
    private val bytes = "apk fixture".toByteArray()
    private val digest = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun `official asset API is preferred and verified`() {
        val target = Files.createTempFile("update-test", ".apk").toFile()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("api.github.com", request.url.host)
            assertEquals("/repos/$TACHIYOMI_RELEASE_REPOSITORY/releases/assets/45", request.url.encodedPath)
            assertEquals("application/octet-stream", request.header("Accept"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody()).build()
        }.build()
        try {
            GitHubUpdateDownload(client).download(45, browser, bytes.size.toLong(), digest, target)
            assertEquals("apk fixture", target.readText())
        } finally {
            target.delete()
        }
    }

    @Test
    fun `a blocked API asset falls back to the official release link`() {
        val target = Files.createTempFile("update-test", ".apk").toFile()
        val hosts = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            hosts += request.url.host
            if (request.url.host == "api.github.com") throw IOException("blocked")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody()).build()
        }.build()
        try {
            GitHubUpdateDownload(client).download(45, browser, bytes.size.toLong(), digest, target)
            assertEquals(listOf("api.github.com", "github.com"), hosts)
        } finally {
            target.delete()
        }
    }

    @Test
    fun `a tampered package is rejected before installation`() {
        val target = Files.createTempFile("update-test", ".apk").toFile()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody()).build()
        }.build()
        try {
            assertThrows(IllegalStateException::class.java) {
                GitHubUpdateDownload(client).download(45, browser, bytes.size.toLong(), "sha256:" + "0".repeat(64), target)
            }
        } finally {
            target.delete()
        }
    }
}
