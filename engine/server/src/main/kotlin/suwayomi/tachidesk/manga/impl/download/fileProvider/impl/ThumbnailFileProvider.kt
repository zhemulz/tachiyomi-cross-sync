package suwayomi.tachidesk.manga.impl.download.fileProvider.impl

import suwayomi.tachidesk.manga.impl.Manga
import suwayomi.tachidesk.manga.impl.download.fileProvider.DownloadedFilesProvider
import suwayomi.tachidesk.manga.impl.download.fileProvider.FileDownload0Args
import suwayomi.tachidesk.manga.impl.download.fileProvider.RetrieveFile0Args
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.getCachedImageResponse
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.InputStream

class MissingThumbnailException : Exception("No thumbnail found")

private val applicationDirs: ApplicationDirs by injectLazy()

class ThumbnailFileProvider(
    val mangaId: Int,
) : DownloadedFilesProvider {
    private val cacheKey by lazy { Manga.thumbnailCacheKey(mangaId) }

    private fun getFilePath(): String? =
        ImageResponse.findFileNameStartingWith(applicationDirs.thumbnailDownloadsRoot, cacheKey)
            ?.takeUnless { it.endsWith(".tmp") }

    private val pathWithoutExtension: String
        get() = "${applicationDirs.thumbnailDownloadsRoot}/$cacheKey"

    fun getImageImpl(): Pair<InputStream, String> {
        val filePathWithoutExt = pathWithoutExtension
        val filePath = getFilePath()

        if (filePath.isNullOrEmpty()) {
            throw MissingThumbnailException()
        }

        return getCachedImageResponse(filePath, filePathWithoutExt)
    }

    override suspend fun getImage(): RetrieveFile0Args = RetrieveFile0Args(::getImageImpl)

    private suspend fun downloadImpl(): Boolean {
        val isExistingFile = getFilePath() != null
        if (isExistingFile) {
            return true
        }

        val (inputStream, mime) = Manga.fetchMangaThumbnail(mangaId)
        inputStream.use { image ->
            makeSureDownloadDirExists()
            val filePath = pathWithoutExtension
            ImageResponse.saveImage(filePath, image, mime)
        }

        return true
    }

    override fun download(): FileDownload0Args = FileDownload0Args(::downloadImpl)

    override suspend fun delete(): Boolean {
        val filePath = getFilePath()
        if (filePath.isNullOrEmpty()) {
            return true
        }

        return File(filePath).delete()
    }

    private fun makeSureDownloadDirExists() {
        val downloadDirPath = applicationDirs.thumbnailDownloadsRoot
        val downloadDir = File(downloadDirPath)

        if (!downloadDir.exists()) {
            downloadDir.mkdirs()
        }
    }
}
