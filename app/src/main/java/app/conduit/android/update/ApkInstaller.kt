package app.conduit.android.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import app.conduit.android.data.tr
import java.io.File

/** Outcome of inspecting a downloaded APK with [PackageManager.getPackageArchiveInfo]. */
sealed interface ApkValidationResult {
    data object Valid : ApkValidationResult
    data class Invalid(val reason: String) : ApkValidationResult
}

/**
 * Android package-installer boundary for self-updating from GitHub Releases.
 *
 * Kept thin and isolated inside `app.conduit.android.update` so it can be replaced with a no-op
 * in a future Google Play flavor without touching UI or core logic.
 */
object ApkInstaller {
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    /** Whether Android currently allows Conduit to launch APK installations (`API 26+`). */
    fun canRequestPackageInstalls(context: Context): Boolean = runCatching {
        context.packageManager.canRequestPackageInstalls()
    }.getOrDefault(false)

    /** Opens the system "Install unknown apps" toggle directly for Conduit. */
    fun openInstallPermissionSettings(context: Context): Boolean = runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    /**
     * Validates that [apkFile] is a parseable APK matching this app's package name and
     * carrying a versionCode that is not a downgrade.
     */
    fun verifyApkArchive(context: Context, apkFile: File): ApkValidationResult {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return ApkValidationResult.Invalid(tr("Downloaded update file is missing or empty."))
        }
        val pm = context.packageManager
        val archiveInfo = readArchiveInfo(pm, apkFile)
            ?: return ApkValidationResult.Invalid(tr("Downloaded file is not a valid Android package."))

        if (archiveInfo.packageName != context.packageName) {
            return ApkValidationResult.Invalid(tr("Update package ID does not match Conduit."))
        }

        val installedVersionCode = installedVersionCode(context)
        val candidateVersionCode = versionCodeOf(archiveInfo)
        if (installedVersionCode > 0L && candidateVersionCode > 0L && candidateVersionCode < installedVersionCode) {
            return ApkValidationResult.Invalid(tr("Downloaded APK has an older version code than the installed app."))
        }

        return ApkValidationResult.Valid
    }

    /** Builds the `ACTION_VIEW` intent to hand [apkFile] to Android's package installer via [FileProvider]. */
    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Hands [apkFile] to Android's package installer via [FileProvider]. */
    fun launchInstall(context: Context, apkFile: File): Boolean = runCatching {
        context.startActivity(createInstallIntent(context, apkFile))
        true
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun readArchiveInfo(pm: PackageManager, apkFile: File): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun installedVersionCode(context: Context): Long = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        versionCodeOf(info)
    }.getOrDefault(0L)

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
}
