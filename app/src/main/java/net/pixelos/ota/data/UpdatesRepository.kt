/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.data

import android.content.Context
import android.os.Build
import android.os.UpdateEngine
import android.ota.nano.OtaPackageMetadata.OtaMetadata
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import net.pixelos.ota.data.source.local.UpdatesLocalDataSource
import net.pixelos.ota.data.source.network.NetworkUpdate
import net.pixelos.ota.data.source.network.UpdatesNetworkDataSource
import net.pixelos.ota.data.source.network.parsePackageFileRanges
import net.pixelos.ota.data.source.network.toIncrementalUpdate
import net.pixelos.ota.data.source.network.toUpdate
import net.pixelos.ota.deviceinfo.DeviceInfoUtils
import net.pixelos.ota.download.SingleRangeHttpFetcher
import net.pixelos.ota.misc.Constants
import net.pixelos.ota.misc.Utils
import net.pixelos.ota.notifications.NotificationHelper
import net.pixelos.ota.util.NetworkMonitor
import okhttp3.OkHttpClient
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

private const val TAG = "UpdatesRepository"

class UpdatesRepository(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val networkMonitor: NetworkMonitor,
    private val notificationHelper: NotificationHelper,
    private val networkDataSource: UpdatesNetworkDataSource,
    private val localDataSource: UpdatesLocalDataSource,
    private val userPreferencesRepository: UserPreferencesRepository,
) {
    fun observeLocalUpdates(): Flow<List<Update>> = localDataSource.observeUpdates()

    /**
     * Fetches available updates from the server, syncs the local database, and posts a
     * notification if new updates are found. Callers observe [observeLocalUpdates] for results —
     * Room only emits when the stored data actually changes.
     *
     * @return the timestamp of the fetch, or null if skipped due to no network.
     * @throws IOException on network or HTTP errors.
     * @throws SerializationException if the response cannot be parsed.
     */
    suspend fun fetchUpdates(): Long? {
        if (!networkMonitor.currentNetworkState.isOnline) return null

        val networkUpdates = withContext(Dispatchers.IO) {
            val network = networkDataSource.fetchUpdates()
                .filter { filterUpdates(it.toUpdate()) }
            val applicable = network.filter { isIncrementalApplicable(it) }
            persistIncrementalLinks(applicable)
            network.flatMap { update ->
                val incremental = update.toIncrementalUpdate()
                    ?.takeIf { update in applicable && filterUpdates(it) }
                listOfNotNull(update.toUpdate(), incremental)
            }
        }

        val networkIds = networkUpdates.map { it.downloadId }.toSet()

        val localUpdates = withContext(Dispatchers.IO) {
            localDataSource.getUpdates()
        }.associateBy { it.downloadId }

        if (localUpdates.isNotEmpty() && networkUpdates.any { it.downloadId !in localUpdates }) {
            notificationHelper.showNewUpdatesNotification()
        }

        withContext(Dispatchers.IO) {
            // Merge local state into each network update and sync in one transaction so
            // Room's observeUpdates() Flow emits once.
            val toUpsert = networkUpdates.map { networkUpdate ->
                val local = localUpdates[networkUpdate.downloadId]
                if (local != null && local.status.persistentStatus > 0) {
                    networkUpdate.copy(status = local.status, file = local.file)
                } else {
                    networkUpdate
                }
            }

            // Delete temp files and DB entries for updates no longer advertised by the server.
            val staleUpdates = localUpdates.values.filter {
                it.downloadId !in networkIds && it.downloadId != Update.LOCAL_ID &&
                        it.downloadUrl != null
            }
            staleUpdates.forEach { it.file?.delete() }
            localDataSource.syncUpdates(toUpsert, staleUpdates.map { it.downloadId })
        }

        return System.currentTimeMillis()
    }

    /**
     * Removes stored updates that are not newer than the running build. Their packages are only
     * deleted when auto-delete is on.
     */
    suspend fun pruneInstalledUpdates() {
        if (DeviceInfoUtils.isDowngradingAllowed) return

        val deletePackages = userPreferencesRepository.getAutoDelete()
        withContext(Dispatchers.IO) {
            val installed = localDataSource.getUpdates()
                .filter { it.timestamp <= DeviceInfoUtils.buildDateTimestamp }
            if (installed.isEmpty()) return@withContext
            installed.forEach {
                Log.d(TAG, "${it.name} is already installed, removing")
                if (deletePackages) it.file?.delete()
            }
            localDataSource.syncUpdates(emptyList(), installed.map { it.downloadId })
        }
    }

    private fun persistIncrementalLinks(network: List<NetworkUpdate>) {
        val links = JSONObject()
        network.forEach { update ->
            update.incremental?.firstOrNull()?.let { delta ->
                links.put(update.files[0].sha256, delta.url)
            }
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(Constants.PREF_INCREMENTAL_LINKS, links.toString()).apply()
    }

    /**
     * Checks that the incremental applies to the running build: metadata.pb is checked first when
     * listed, and update_engine verifies A/B payloads. Definite results are cached per build
     * fingerprint so repeated checks skip network and IPC work.
     */
    private fun isIncrementalApplicable(update: NetworkUpdate): Boolean {
        val delta = update.incremental?.firstOrNull() ?: return false
        getCachedIncrementalResult(delta.sha256)?.let { return it }

        val ranges = delta.otaPropertyFiles?.parsePackageFileRanges(delta.size) ?: return false
        val fetcher = SingleRangeHttpFetcher(delta.url, httpClient)
        return try {
            ranges[Constants.OTA_METADATA_PB_PATH]?.let { range ->
                val metadata = OtaMetadata.parseFrom(fetcher.download(range.offset, range.size))
                val preBuilds = metadata.precondition?.build
                if (!DeviceInfoUtils.isABDevice) {
                    val applicable = preBuilds != null && Build.FINGERPRINT in preBuilds
                    cacheIncrementalResult(delta.sha256, applicable)
                    return applicable
                }
                if (!preBuilds.isNullOrEmpty() && Build.FINGERPRINT !in preBuilds) {
                    cacheIncrementalResult(delta.sha256, false)
                    return false
                }
            }

            if (!DeviceInfoUtils.isABDevice) {
                return false
            }

            val range = ranges[Constants.AB_PAYLOAD_METADATA_PATH] ?: return false
            val metadata = File(Utils.getDownloadPath(context), "${delta.sha256}.metadata")
            try {
                metadata.writeBytes(fetcher.download(range.offset, range.size))
                metadata.setReadable(true, false)
                val applicable = UpdateEngine().verifyPayloadMetadata(metadata.path)
                cacheIncrementalResult(delta.sha256, applicable)
                applicable
            } finally {
                metadata.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "${delta.filename} can't be applied to this build", e)
            false
        }
    }

    private fun getCachedIncrementalResult(sha256: String): Boolean? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.getString(PREF_INCREMENTAL_CHECK_FINGERPRINT, null) != Build.FINGERPRINT) {
            return null
        }
        val raw = prefs.getString(PREF_INCREMENTAL_CHECK_RESULTS, null) ?: return null
        return try {
            val results = JSONObject(raw)
            if (results.has(sha256)) results.getBoolean(sha256) else null
        } catch (e: JSONException) {
            null
        }
    }

    private fun cacheIncrementalResult(sha256: String, applicable: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val results = if (prefs.getString(PREF_INCREMENTAL_CHECK_FINGERPRINT, null) == Build.FINGERPRINT) {
            try {
                JSONObject(prefs.getString(PREF_INCREMENTAL_CHECK_RESULTS, "{}") ?: "{}")
            } catch (e: JSONException) {
                JSONObject()
            }
        } else {
            JSONObject()
        }
        results.put(sha256, applicable)
        prefs.edit()
            .putString(PREF_INCREMENTAL_CHECK_FINGERPRINT, Build.FINGERPRINT)
            .putString(PREF_INCREMENTAL_CHECK_RESULTS, results.toString())
            .apply()
    }

    private fun filterUpdates(update: Update): Boolean {
        val isCurrentBuild = update.timestamp == DeviceInfoUtils.buildDateTimestamp
        val isOlderBuild = update.timestamp < DeviceInfoUtils.buildDateTimestamp

        if (!DeviceInfoUtils.isDowngradingAllowed && (isOlderBuild || isCurrentBuild)) {
            Log.d(TAG, "${update.name} is not newer than the current build")
            return false
        }

        if (update.osSdkLevel < DeviceInfoUtils.sdkLevel) {
            Log.d(TAG, "${update.name} is older than current Android version")
            return false
        }

        return true
    }

    private companion object {
        const val PREF_INCREMENTAL_CHECK_FINGERPRINT = "incremental_check_fingerprint"
        const val PREF_INCREMENTAL_CHECK_RESULTS = "incremental_check_results"
    }
}
