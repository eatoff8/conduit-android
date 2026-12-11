package app.conduit.android.update

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

/** Result of checking GitHub Releases for the latest installable build. */
sealed interface ReleaseFetchResult {
    /** A release list/latest response was returned; [release] is null if none contains a valid APK. */
    data class Fetched(val release: AppRelease?, val etag: String?) : ReleaseFetchResult

    /** GitHub returned `304 Not Modified` for the cached ETag. */
    data object NotModified : ReleaseFetchResult

    /** Network, HTTP, or parsing failure. */
    data class Failed(val message: String) : ReleaseFetchResult
}

/**
 * Pure JVM GitHub Releases client backed by OkHttp and `kotlinx.serialization`.
 *
 * Uses a clean [OkHttpClient] (no dashboard auth or Cloudflare Access interceptors), enforces
 * HTTPS-only GitHub hosts for asset downloads, and verifies downloaded APKs against SHA-256
 * digests before moving them into place.
 */
class GitHubReleaseClient(
    private val http: OkHttpClient,
    val repo: String = UpdatePolicy.DEFAULT_REPO,
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val userAgent: String = "Conduit-Android",
    /** Only for unit tests talking to local `MockWebServer`; production always enforces GitHub HTTPS hosts. */
    private val enforceGitHubHosts: Boolean = true,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Fetches the newest release for [channel].
     *
     * - [UpdateChannel.STABLE] queries `/releases/latest` (non-draft, non-prerelease).
     * - [UpdateChannel.PRERELEASE] queries `/releases?per_page=20` and picks the highest SemVer
     *   non-draft release (so newer stable releases are never hidden behind older pre-releases).
     */
    suspend fun fetchLatestRelease(
        channel: UpdateChannel,
        etag: String? = null,
    ): ReleaseFetchResult = withContext(Dispatchers.IO) {
        val base = apiBaseUrl.trimEnd('/')
        val url = when (channel) {
            UpdateChannel.STABLE -> "$base/repos/$repo/releases/latest"
            UpdateChannel.PRERELEASE -> "$base/repos/$repo/releases?per_page=20"
        }

        val requestBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", userAgent)
        if (!etag.isNullOrBlank()) {
            requestBuilder.header("If-None-Match", etag)
        }

        try {
            http.newCall(requestBuilder.build()).execute().use { response ->
                when (response.code) {
                    304 -> ReleaseFetchResult.NotModified
                    404 -> ReleaseFetchResult.Fetched(release = null, etag = null)
                    403, 429 -> ReleaseFetchResult.Failed(tr("GitHub rate limit reached. Try again later."))
                    in 200..299 -> {
                        val body = response.body?.string().orEmpty()
                        val newEtag = response.header("ETag")
                        val parsed = when (channel) {
                            UpdateChannel.STABLE -> {
                                val dto = json.decodeFromString<GitHubReleaseDto>(body)
                                dto.toAppRelease(enforceGitHubHosts)?.takeIf { !it.isPrerelease }
                            }

                            UpdateChannel.PRERELEASE -> {
                                val list = json.decodeFromString<List<GitHubReleaseDto>>(body)
                                list
                                    .asSequence()
                                    .filter { !it.draft }
                                    .mapNotNull { it.toAppRelease(enforceGitHubHosts) }
                                    .maxByOrNull { it.version }
                            }
                        }
                        ReleaseFetchResult.Fetched(release = parsed, etag = newEtag)
                    }

                    else -> ReleaseFetchResult.Failed(trf("GitHub returned HTTP %s", response.code))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReleaseFetchResult.Failed(e.message?.takeIf { it.isNotBlank() } ?: tr("Could not reach GitHub"))
        }
    }

    /**
     * Resolves the expected SHA-256 digest for [release]'s APK from the GitHub asset `digest`
     * metadata and/or the attached `checksums-sha256.txt` asset.
     *
     * Throws [SecurityException] if both sources are present and disagree, or if a checksum file
     * exists on the release but fails verification.
     */
    suspend fun resolveExpectedSha256(release: AppRelease): String? = withContext(Dispatchers.IO) {
        val assetDigest = release.apkAsset.sha256Digest
        val checksumAsset = release.checksumAsset
        val fileDigest = if (checksumAsset != null) {
            validateDownloadUrl(checksumAsset.downloadUrl)
            val request = Request.Builder()
                .url(checksumAsset.downloadUrl)
                .header("User-Agent", userAgent)
                .build()
            val text = http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException(trf("Could not download checksums file (HTTP %s)", response.code))
                }
                response.body?.string().orEmpty()
            }
            UpdateChecksums.parseChecksumsFile(text, release.apkAsset.name)
                ?: throw SecurityException(trf("Checksum for %s missing from %s", release.apkAsset.name, checksumAsset.name))
        } else {
            null
        }

        if (assetDigest != null && fileDigest != null && !assetDigest.equals(fileDigest, ignoreCase = true)) {
            throw SecurityException(tr("Release checksum mismatch between GitHub metadata and checksums file"))
        }
        fileDigest ?: assetDigest
    }

    /**
     * Streams [release]'s APK into [cacheDir]/updates, verifies its SHA-256 digest if available,
     * and atomically renames it into place. Removes any older cached APKs and cleans up partial
     * files on error or cancellation.
     */
    suspend fun downloadApk(
        release: AppRelease,
        cacheDir: File,
        expectedSha256: String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        val url = release.apkAsset.downloadUrl
        validateDownloadUrl(url)

        val updatesDir = UpdateCache.updatesDir(cacheDir)
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw IOException(tr("Could not create updates cache directory"))
        }

        val finalFile = File(updatesDir, UpdateCache.apkFileName(release.version))
        val partFile = File(updatesDir, "${finalFile.name}.part")
        // Clear previous APKs/partials before downloading so old updates don't linger.
        UpdateCache.clearAll(cacheDir)

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .build()

        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException(trf("APK download failed (HTTP %s)", response.code))
                }
                if (enforceGitHubHosts && !UpdateUrlPolicy.isAllowedDownloadUrl(response.request.url.toString())) {
                    throw SecurityException(tr("Blocked redirect to untrusted host while downloading update"))
                }
                val body = response.body ?: throw IOException(tr("Empty download body"))
                val totalBytes = body.contentLength().takeIf { it > 0L } ?: release.apkAsset.sizeBytes
                val digest = MessageDigest.getInstance("SHA-256")

                var downloaded = 0L
                var lastReported = 0L
                onProgress(0L, totalBytes)

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReported >= PROGRESS_EMIT_STEP_BYTES || downloaded == totalBytes) {
                                lastReported = downloaded
                                onProgress(downloaded, totalBytes)
                            }
                        }
                        output.flush()
                    }
                }

                if (downloaded <= 0L) {
                    throw IOException(tr("Downloaded APK is empty"))
                }

                val actualSha256 = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
                if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    throw SecurityException(tr("Downloaded APK failed SHA-256 integrity verification"))
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                onProgress(downloaded, totalBytes.coerceAtLeast(downloaded))
                finalFile
            }
        } catch (t: Throwable) {
            partFile.delete()
            if (t is CancellationException) throw t
            throw t
        }
    }

    private fun validateDownloadUrl(url: String) {
        if (enforceGitHubHosts && !UpdateUrlPolicy.isAllowedDownloadUrl(url)) {
            throw SecurityException(tr("Blocked untrusted update URL"))
        }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.github.com"
        private const val PROGRESS_EMIT_STEP_BYTES = 64L * 1024L
    }
}

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<GitHubAssetDto> = emptyList(),
) {
    fun toAppRelease(enforceGitHubHosts: Boolean): AppRelease? {
        if (draft) return null
        val version = SemanticVersion.parse(tagName) ?: return null
        val apkCandidates = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) &&
                it.browserDownloadUrl.isNotBlank() &&
                (!enforceGitHubHosts || UpdateUrlPolicy.isAllowedDownloadUrl(it.browserDownloadUrl))
        }
        val apkDto = apkCandidates.firstOrNull { it.name.contains("conduit", ignoreCase = true) }
            ?: apkCandidates.firstOrNull()
            ?: return null

        val checksumDto = assets.firstOrNull {
            it.name.equals("checksums-sha256.txt", ignoreCase = true) &&
                it.browserDownloadUrl.isNotBlank() &&
                (!enforceGitHubHosts || UpdateUrlPolicy.isAllowedDownloadUrl(it.browserDownloadUrl))
        }

        return AppRelease(
            tagName = tagName,
            versionName = version.toString(),
            version = version,
            title = name?.takeIf { it.isNotBlank() } ?: tagName,
            notes = body.orEmpty().trim(),
            htmlUrl = htmlUrl,
            isPrerelease = prerelease || version.isPrerelease,
            publishedAt = publishedAt,
            apkAsset = ReleaseAsset(
                name = apkDto.name,
                downloadUrl = apkDto.browserDownloadUrl,
                sizeBytes = apkDto.size,
                sha256Digest = UpdateChecksums.parseDigestHeader(apkDto.digest),
            ),
            checksumAsset = checksumDto?.let {
                ReleaseAsset(
                    name = it.name,
                    downloadUrl = it.browserDownloadUrl,
                    sizeBytes = it.size,
                    sha256Digest = UpdateChecksums.parseDigestHeader(it.digest),
                )
            },
        )
    }
}

@Serializable
private data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
    val digest: String? = null,
)
