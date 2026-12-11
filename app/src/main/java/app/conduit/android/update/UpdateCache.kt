package app.conduit.android.update

import java.io.File

/**
 * Manages temporary APK files inside `cacheDir/updates/`.
 *
 * Storing downloaded updates in the app cache allows Android to reclaim space under storage
 * pressure, and [sweepStaleFiles] proactively deletes installed, older, or incomplete files
 * so APKs never accumulate on disk.
 */
object UpdateCache {
    const val UPDATES_SUBDIR = "updates"
    private const val FILE_PREFIX = "conduit-update-"
    private const val APK_EXT = ".apk"
    private const val PART_EXT = ".part"

    fun updatesDir(cacheDir: File): File = File(cacheDir, UPDATES_SUBDIR)

    /** Canonical cache file name for [version], sanitized to safe path characters. */
    fun apkFileName(version: SemanticVersion): String {
        val safe = version.toString().replace(Regex("[^0-9A-Za-z._-]"), "_")
        return "$FILE_PREFIX$safe$APK_EXT"
    }

    /** Extracts the [SemanticVersion] embedded in a file name created by [apkFileName]. */
    fun versionFromFileName(name: String): SemanticVersion? {
        if (!name.startsWith(FILE_PREFIX) || !name.endsWith(APK_EXT)) return null
        val raw = name.removePrefix(FILE_PREFIX).removeSuffix(APK_EXT)
        return SemanticVersion.parse(raw)
    }

    /** Returns a previously downloaded, non-empty APK for [version] if still present in cache. */
    fun findCachedApk(cacheDir: File, version: SemanticVersion): File? {
        val file = File(updatesDir(cacheDir), apkFileName(version))
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    /**
     * Removes partial downloads and any cached APKs that are no longer needed.
     *
     * - Every `.part` file is removed (unless [keepFileName] explicitly matches).
     * - Any APK whose version is `<= installedVersion`, or whose name cannot be parsed, is removed.
     * - If [keepFileName] is non-null, every other file in `updates/` is removed.
     * - Even when [keepFileName] is null, only the single newest APK strictly greater than
     *   [installedVersion] is kept so older downloads are always cleaned up.
     */
    fun sweepStaleFiles(
        cacheDir: File,
        installedVersion: SemanticVersion?,
        keepFileName: String? = null,
    ) {
        val dir = updatesDir(cacheDir)
        if (!dir.isDirectory) return
        val children = dir.listFiles() ?: return

        if (keepFileName != null) {
            children.forEach { file ->
                if (file.name != keepFileName) file.deleteRecursively()
            }
            return
        }

        // Keep at most the single newest APK strictly greater than the installed version.
        var newestFile: File? = null
        var newestVersion: SemanticVersion? = null
        val stale = mutableListOf<File>()

        for (file in children) {
            if (!file.isFile || file.name.endsWith(PART_EXT) || file.length() <= 0L) {
                stale += file
                continue
            }
            val parsed = versionFromFileName(file.name)
            if (parsed == null) {
                stale += file
                continue
            }
            if (installedVersion != null && !UpdatePolicy.isNewer(installedVersion, parsed)) {
                stale += file
                continue
            }
            val currentBest = newestVersion
            if (currentBest == null || parsed > currentBest) {
                newestFile?.let { stale += it }
                newestFile = file
                newestVersion = parsed
            } else {
                stale += file
            }
        }

        stale.forEach { it.deleteRecursively() }
    }

    /** Deletes every file in `cacheDir/updates/`. */
    fun clearAll(cacheDir: File) {
        val dir = updatesDir(cacheDir)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { it.deleteRecursively() }
    }
}
