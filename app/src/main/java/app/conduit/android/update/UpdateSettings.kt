package app.conduit.android.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistence layer for app update preferences and conditional-GET cache metadata.
 *
 * Stored in `conduit_device` (excluded from cloud backup via `allowBackup="false"` and
 * `data_extraction_rules.xml`), mirroring [app.conduit.android.data.ChatDeviceSettings].
 */
class UpdateSettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _values = MutableStateFlow(readValues())
    val values: StateFlow<UpdateSettingsValues> = _values.asStateFlow()

    private fun readValues(): UpdateSettingsValues {
        val autoPref = if (prefs.contains(KEY_AUTO_UPDATE)) {
            prefs.getBoolean(KEY_AUTO_UPDATE, true)
        } else {
            null
        }
        val wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true)
        val channel = UpdateChannel.fromStored(prefs.getString(KEY_CHANNEL, null))
        return UpdateSettingsValues(
            autoUpdatePreference = autoPref,
            wifiOnly = wifiOnly,
            channel = channel,
        )
    }

    fun setAutoUpdateEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_UPDATE, enabled) }
        _values.value = _values.value.copy(autoUpdatePreference = enabled)
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        prefs.edit { putBoolean(KEY_WIFI_ONLY, wifiOnly) }
        _values.value = _values.value.copy(wifiOnly = wifiOnly)
    }

    fun setChannel(channel: UpdateChannel) {
        prefs.edit { putString(KEY_CHANNEL, channel.storageKey) }
        _values.value = _values.value.copy(channel = channel)
    }

    fun lastCheckedAtMillis(): Long = prefs.getLong(KEY_LAST_CHECKED_AT, 0L)

    fun setLastCheckedAtMillis(timestampMillis: Long) {
        prefs.edit { putLong(KEY_LAST_CHECKED_AT, timestampMillis) }
    }

    fun cachedEtag(channel: UpdateChannel): String? =
        prefs.getString(etagKey(channel), null)

    fun cachedRelease(channel: UpdateChannel): AppRelease? {
        val raw = prefs.getString(cachedReleaseKey(channel), null) ?: return null
        return runCatching {
            json.decodeFromString<CachedReleaseDto>(raw).toAppRelease()
        }.getOrNull()
    }

    fun saveChannelCache(channel: UpdateChannel, etag: String?, release: AppRelease?) {
        prefs.edit {
            if (etag.isNullOrBlank()) {
                remove(etagKey(channel))
            } else {
                putString(etagKey(channel), etag)
            }
            if (release == null) {
                remove(cachedReleaseKey(channel))
            } else {
                putString(cachedReleaseKey(channel), json.encodeToString(CachedReleaseDto.from(release)))
            }
        }
    }

    private fun etagKey(channel: UpdateChannel) = "$KEY_ETAG_PREFIX.${channel.storageKey}"
    private fun cachedReleaseKey(channel: UpdateChannel) = "$KEY_CACHED_RELEASE_PREFIX.${channel.storageKey}"

    companion object {
        private const val PREFS_NAME = "conduit_device"
        private const val KEY_AUTO_UPDATE = "conduit.update.autoEnabled"
        private const val KEY_WIFI_ONLY = "conduit.update.wifiOnly"
        private const val KEY_CHANNEL = "conduit.update.channel"
        private const val KEY_LAST_CHECKED_AT = "conduit.update.lastCheckedAt"
        private const val KEY_ETAG_PREFIX = "conduit.update.etag"
        private const val KEY_CACHED_RELEASE_PREFIX = "conduit.update.cachedRelease"
    }
}

@Serializable
private data class CachedAssetDto(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256Digest: String? = null,
) {
    fun toModel() = ReleaseAsset(
        name = name,
        downloadUrl = downloadUrl,
        sizeBytes = sizeBytes,
        sha256Digest = sha256Digest,
    )

    companion object {
        fun from(asset: ReleaseAsset) = CachedAssetDto(
            name = asset.name,
            downloadUrl = asset.downloadUrl,
            sizeBytes = asset.sizeBytes,
            sha256Digest = asset.sha256Digest,
        )
    }
}

@Serializable
private data class CachedReleaseDto(
    val tagName: String,
    val versionName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val isPrerelease: Boolean,
    val publishedAt: String? = null,
    val apkAsset: CachedAssetDto,
    val checksumAsset: CachedAssetDto? = null,
) {
    fun toAppRelease(): AppRelease? {
        val version = SemanticVersion.parse(tagName) ?: SemanticVersion.parse(versionName) ?: return null
        return AppRelease(
            tagName = tagName,
            versionName = versionName,
            version = version,
            title = title,
            notes = notes,
            htmlUrl = htmlUrl,
            isPrerelease = isPrerelease,
            publishedAt = publishedAt,
            apkAsset = apkAsset.toModel(),
            checksumAsset = checksumAsset?.toModel(),
        )
    }

    companion object {
        fun from(release: AppRelease) = CachedReleaseDto(
            tagName = release.tagName,
            versionName = release.versionName,
            title = release.title,
            notes = release.notes,
            htmlUrl = release.htmlUrl,
            isPrerelease = release.isPrerelease,
            publishedAt = release.publishedAt,
            apkAsset = CachedAssetDto.from(release.apkAsset),
            checksumAsset = release.checksumAsset?.let { CachedAssetDto.from(it) },
        )
    }
}
