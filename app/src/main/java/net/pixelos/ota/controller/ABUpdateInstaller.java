/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package net.pixelos.ota.controller;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.PowerManager;
import android.os.ServiceSpecificException;
import android.os.UpdateEngine;
import android.os.UpdateEngineCallback;
import android.text.TextUtils;
import android.util.Log;

import androidx.preference.PreferenceManager;

import net.pixelos.ota.UpdaterApplication;
import net.pixelos.ota.data.Update;
import net.pixelos.ota.data.UpdateStatus;
import net.pixelos.ota.data.UserPreferencesRepository;
import net.pixelos.ota.download.SingleRangeHttpFetcher;
import net.pixelos.ota.misc.Constants;
import net.pixelos.ota.misc.Utils;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

class ABUpdateInstaller {

    private static final String TAG = "ABUpdateInstaller";

    private static final String PREF_INSTALLING_AB_ID = "installing_ab_id";
    private static final String PREF_INSTALLING_SUSPENDED_AB_ID = "installing_suspended_ab_id";

    private static ABUpdateInstaller sInstance = null;

    private final UpdaterController mUpdaterController;
    private final UserPreferencesRepository mUserPreferencesRepository;
    private final Context mContext;
    private final PowerManager.WakeLock mWakeLock;
    private String mDownloadId;

    private final UpdateEngine mUpdateEngine;
    private boolean mBound;

    private boolean mFinalizing;
    private int mProgress;

    private final UpdateEngineCallback mUpdateEngineCallback = new UpdateEngineCallback() {

        @Override
        public void onStatusUpdate(int status, float percent) {
            Update update = mUpdaterController.getUpdate(mDownloadId);
            if (update == null) {
                // We read the id from a preference, the update could no longer exist
                installationDone(status == UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT);
                return;
            }

            switch (status) {
                case UpdateEngine.UpdateStatusConstants.DOWNLOADING:
                case UpdateEngine.UpdateStatusConstants.FINALIZING: {
                    if (update.getStatus() != UpdateStatus.INSTALLING) {
                        update = update.withStatus(UpdateStatus.INSTALLING);
                        mUpdaterController.setUpdate(mDownloadId, update);
                        mUpdaterController.notifyUpdateChange(mDownloadId);
                    }
                    mProgress = Math.round(percent * 100);
                    mFinalizing = status == UpdateEngine.UpdateStatusConstants.FINALIZING;
                    update = update.toBuilder()
                            .setInstallProgress(mProgress)
                            .setFinalizing(mFinalizing)
                            .build();
                    mUpdaterController.setUpdate(mDownloadId, update);
                    mUpdaterController.notifyInstallProgress(mDownloadId);
                }
                break;

                case UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT: {
                    installationDone(true);
                    update = update.toBuilder()
                            .setInstallProgress(0)
                            .setStatus(UpdateStatus.UPDATED_NEED_REBOOT)
                            .build();
                    mUpdaterController.setUpdate(mDownloadId, update);
                    mUpdaterController.notifyUpdateChange(mDownloadId);
                }
                break;

                case UpdateEngine.UpdateStatusConstants.IDLE: {
                    // The service was restarted because we thought we were installing an
                    // update, but we aren't, so clear everything.
                    installationDone(false);
                }
                break;
            }
        }

        @Override
        public void onPayloadApplicationComplete(int errorCode) {
            if (errorCode != UpdateEngine.ErrorCodeConstants.SUCCESS) {
                installationDone(false);
                mUpdaterController.markInstallationFailed(mDownloadId);
                mUpdaterController.notifyUpdateChange(mDownloadId);
            } else {
                releaseWakeLock();
            }
        }
    };

    static synchronized boolean isInstallingUpdate(Context context) {
        SharedPreferences pref = PreferenceManager.getDefaultSharedPreferences(context);
        return pref.getString(ABUpdateInstaller.PREF_INSTALLING_AB_ID, null) != null ||
                pref.getString(Constants.PREF_NEEDS_REBOOT_ID, null) != null;
    }

    static synchronized boolean isInstallingUpdate(Context context, String downloadId) {
        SharedPreferences pref = PreferenceManager.getDefaultSharedPreferences(context);
        return downloadId.equals(pref.getString(ABUpdateInstaller.PREF_INSTALLING_AB_ID, null)) ||
                TextUtils.equals(pref.getString(Constants.PREF_NEEDS_REBOOT_ID, null), downloadId);
    }

    static synchronized boolean isInstallingUpdateSuspended(Context context) {
        SharedPreferences pref = PreferenceManager.getDefaultSharedPreferences(context);
        return pref.getString(ABUpdateInstaller.PREF_INSTALLING_SUSPENDED_AB_ID, null) != null;
    }

    static synchronized boolean isWaitingForReboot(Context context, String downloadId) {
        String waitingId = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(Constants.PREF_NEEDS_REBOOT_ID, null);
        return TextUtils.equals(waitingId, downloadId);
    }

    private boolean shouldEnablePerformanceMode(boolean userPreferenceEnabled) {
        return ((UpdaterApplication) mContext).getBatteryMonitor()
                .getCurrentBatteryState().isAcCharging()
                || userPreferenceEnabled;
    }

    private void applyPerformanceMode(boolean enable) {
        try {
            mUpdateEngine.setPerformanceMode(enable);
        } catch (Throwable e) {
            Log.w(TAG, "Could not set performance mode", e);
        }
    }

    private String[] buildPayloadHeaders(String[] baseHeaders, boolean perfMode,
            boolean streaming) {
        List<String> headers = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        if (baseHeaders != null) {
            for (String raw : baseHeaders) {
                if (raw == null) {
                    continue;
                }
                String line = raw.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String key = line.substring(0, eq);
                    if (keys.add(key)) {
                        headers.add(line);
                    }
                } else {
                    headers.add(line);
                }
            }
        }
        if (streaming && !keys.contains("NETWORK_ID")) {
            ConnectivityManager cm = mContext.getSystemService(ConnectivityManager.class);
            Network activeNetwork = cm != null ? cm.getActiveNetwork() : null;
            if (activeNetwork != null) {
                headers.add("NETWORK_ID="
                        + Long.toUnsignedString(activeNetwork.getNetworkHandle()));
                keys.add("NETWORK_ID");
            }
        }
        if (perfMode) {
            if (!keys.contains("ENABLE_THREADING")) {
                headers.add("ENABLE_THREADING=1");
            }
            if (!keys.contains("BATCHED_WRITES")) {
                headers.add("BATCHED_WRITES=1");
            }
        }
        return headers.toArray(new String[0]);
    }

    @SuppressLint("WakelockTimeout")
    private void acquireWakeLock() {
        if (!mWakeLock.isHeld()) {
            mWakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (mWakeLock.isHeld()) {
            mWakeLock.release();
        }
    }

    private ABUpdateInstaller(Context context, UpdaterController updaterController,
            UserPreferencesRepository userPreferencesRepository) {
        mUpdaterController = updaterController;
        mUserPreferencesRepository = userPreferencesRepository;
        mContext = context.getApplicationContext();
        PowerManager powerManager = mContext.getSystemService(PowerManager.class);
        mWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Updater:ab_install");
        mWakeLock.setReferenceCounted(false);
        mUpdateEngine = new UpdateEngine();
    }

    static synchronized ABUpdateInstaller getInstance(Context context,
            UpdaterController updaterController,
            UserPreferencesRepository userPreferencesRepository) {
        if (sInstance == null) {
            sInstance = new ABUpdateInstaller(context, updaterController,
                    userPreferencesRepository);
        }
        return sInstance;
    }

    public void install(String downloadId) {
        if (isInstallingUpdate(mContext)) {
            Log.e(TAG, "Already installing an update");
            return;
        }

        mDownloadId = downloadId;

        File file = mUpdaterController.getUpdate(mDownloadId).getFile();
        install(file, downloadId);
    }

    public void install(File file, String downloadId) {
        if (!file.exists()) {
            Log.e(TAG, "The given update doesn't exist");
            mUpdaterController.markInstallationFailed(downloadId);
            mUpdaterController.notifyUpdateChange(downloadId);
            return;
        }

        long offset;
        String[] headerKeyValuePairs;
        try {
            ZipFile zipFile = new ZipFile(file);
            offset = Utils.getZipEntryOffset(zipFile, Constants.AB_PAYLOAD_BIN_PATH);
            ZipEntry payloadPropEntry = zipFile.getEntry(Constants.AB_PAYLOAD_PROPERTIES_PATH);
            try (InputStream is = zipFile.getInputStream(payloadPropEntry);
                 InputStreamReader isr = new InputStreamReader(is);
                 BufferedReader br = new BufferedReader(isr)) {
                List<String> lines = new ArrayList<>();
                for (String line; (line = br.readLine()) != null;) {
                    lines.add(line);
                }
                headerKeyValuePairs = new String[lines.size()];
                headerKeyValuePairs = lines.toArray(headerKeyValuePairs);
            }
            zipFile.close();
        } catch (IOException | IllegalArgumentException e) {
            Log.e(TAG, "Could not prepare " + file, e);
            mUpdaterController.markInstallationFailed(downloadId);
            mUpdaterController.notifyUpdateChange(downloadId);
            return;
        }

        String zipFileUri = "file://" + file.getAbsolutePath();
        applyUpdate(zipFileUri, offset, 0, headerKeyValuePairs);
    }

    public void installStreaming(String downloadId) {
        if (isInstallingUpdate(mContext)) {
            Log.e(TAG, "Already installing an update");
            return;
        }

        mDownloadId = downloadId;

        Update update = mUpdaterController.getUpdate(mDownloadId);
        String downloadUrl = update.getDownloadUrl();

        new Thread(() -> {
            try {
                int cleanupResult = mUpdateEngine.cleanupAppliedPayload();
                if (cleanupResult == UpdateEngine.ErrorCodeConstants.DEVICE_CORRUPTED) {
                    Log.e(TAG, "Device is corrupted, cannot apply update");
                    mUpdaterController.markInstallationFailed(downloadId);
                    mUpdaterController.notifyUpdateChange(downloadId);
                    return;
                }

                String[] headerKeyValuePairs = fetchPayloadProperties(downloadUrl,
                        update.getPayloadPropertiesOffset(),
                        update.getPayloadPropertiesSize());
                if (!preallocateStreamingSpace(update, headerKeyValuePairs)) {
                    mUpdaterController.markInstallationFailed(downloadId);
                    mUpdaterController.notifyUpdateChange(downloadId);
                    return;
                }
                applyUpdate(downloadUrl, update.getPayloadOffset(),
                        update.getPayloadSize(), headerKeyValuePairs);
            } catch (IOException | ServiceSpecificException e) {
                Log.e(TAG, "Could not prepare streaming update", e);
                mUpdaterController.markInstallationFailed(downloadId);
                mUpdaterController.notifyUpdateChange(downloadId);
            }
        }, "UpdaterStreamingInstall").start();
    }

    @SuppressLint("SetWorldReadable")
    private boolean preallocateStreamingSpace(Update update, String[] rawHeaders)
            throws IOException {
        Long metadataOffset = update.getPayloadMetadataOffset();
        Long metadataSize = update.getPayloadMetadataSize();
        if (metadataOffset == null || metadataSize == null) {
            return true;
        }
        SingleRangeHttpFetcher fetcher = new SingleRangeHttpFetcher(update.getDownloadUrl(),
                ((UpdaterApplication) mContext).getHttpClient());
        byte[] metadataBytes = fetcher.download(metadataOffset, metadataSize);
        File metadataFile = new File(Utils.getDownloadPath(mContext),
                update.getDownloadId() + ".metadata");
        try {
            try (FileOutputStream fos = new FileOutputStream(metadataFile)) {
                fos.write(metadataBytes);
            }
            metadataFile.setReadable(true, false);
            String[] cleanHeaders = buildPayloadHeaders(rawHeaders, false, false);
            UpdateEngine.AllocateSpaceResult result = mUpdateEngine.allocateSpace(
                    metadataFile.getAbsolutePath(), cleanHeaders);
            if (result.getErrorCode() == UpdateEngine.ErrorCodeConstants.NOT_ENOUGH_SPACE) {
                Log.e(TAG, "Not enough space for streaming update, required bytes="
                        + result.getFreeSpaceRequired());
                return false;
            }
            return true;
        } finally {
            metadataFile.delete();
        }
    }

    private String[] fetchPayloadProperties(String downloadUrl, long offset, long size)
            throws IOException {
        SingleRangeHttpFetcher fetcher = new SingleRangeHttpFetcher(downloadUrl,
                ((UpdaterApplication) mContext).getHttpClient());
        byte[] data = fetcher.download(offset, size);
        return new String(data, StandardCharsets.UTF_8).split("\n");
    }

    private void applyUpdate(String url, long offset, long size,
            String[] headerKeyValuePairs) {
        if (!mBound) {
            mBound = mUpdateEngine.bind(mUpdateEngineCallback);
            if (!mBound) {
                Log.e(TAG, "Could not bind");
                mUpdaterController.markInstallationFailed(mDownloadId);
                mUpdaterController.notifyUpdateChange(mDownloadId);
                return;
            }
        }

        boolean perfMode = shouldEnablePerformanceMode(
                mUserPreferencesRepository.getAbPerfModeBlocking());
        applyPerformanceMode(perfMode);

        String[] headers = buildPayloadHeaders(headerKeyValuePairs, perfMode,
                !url.startsWith("file://"));

        try {
            mUpdateEngine.applyPayload(url, offset, size, headers);
        } catch (ServiceSpecificException e) {
            if (e.errorCode == 66 /* kUpdateAlreadyInstalled */) {
                installationDone(true);
                Update update = mUpdaterController.getUpdate(mDownloadId);
                mUpdaterController.setUpdate(mDownloadId,
                        update.withStatus(UpdateStatus.UPDATED_NEED_REBOOT));
                mUpdaterController.notifyUpdateChange(mDownloadId);
                return;
            }
            throw e;
        }

        Update update = mUpdaterController.getUpdate(mDownloadId);
        mUpdaterController.setUpdate(mDownloadId,
                update.withStatus(UpdateStatus.INSTALLING));
        mUpdaterController.notifyUpdateChange(mDownloadId);

        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .putString(PREF_INSTALLING_AB_ID, mDownloadId)
                .apply();
        acquireWakeLock();
    }

    public void reconnect() {
        if (!isInstallingUpdate(mContext)) {
            Log.e(TAG, "reconnect: Not installing any update");
            return;
        }

        if (mBound) {
            return;
        }

        mDownloadId = PreferenceManager.getDefaultSharedPreferences(mContext)
                .getString(PREF_INSTALLING_AB_ID, null);

        // We will get a status notification as soon as we are connected
        mBound = mUpdateEngine.bind(mUpdateEngineCallback);
        if (!mBound) {
            Log.e(TAG, "Could not bind");
            return;
        }

        applyPerformanceMode(shouldEnablePerformanceMode(
                mUserPreferencesRepository.getAbPerfModeBlocking()));
        if (!isInstallingUpdateSuspended(mContext)) {
            acquireWakeLock();
        }
    }

    private void installationDone(boolean needsReboot) {
        releaseWakeLock();
        String id = needsReboot ? mDownloadId : null;
        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .putString(Constants.PREF_NEEDS_REBOOT_ID, id)
                .remove(PREF_INSTALLING_AB_ID)
                .apply();
    }

    public void cancel() {
        if (!isInstallingUpdate(mContext)) {
            Log.e(TAG, "cancel: Not installing any update");
            return;
        }

        if (!mBound) {
            Log.e(TAG, "Not connected to update engine");
            return;
        }

        mUpdateEngine.cancel();
        installationDone(false);

        Update update = mUpdaterController.getUpdate(mDownloadId);
        mUpdaterController.setUpdate(mDownloadId,
                update.withStatus(UpdateStatus.INSTALLATION_CANCELLED));
        mUpdaterController.notifyUpdateChange(mDownloadId);

    }

    public void suspend() {
        if (!isInstallingUpdate(mContext)) {
            Log.e(TAG, "cancel: Not installing any update");
            return;
        }

        if (!mBound) {
            Log.e(TAG, "Not connected to update engine");
            return;
        }

        mUpdateEngine.suspend();
        releaseWakeLock();

        Update update = mUpdaterController.getUpdate(mDownloadId);
        mUpdaterController.setUpdate(mDownloadId,
                update.withStatus(UpdateStatus.INSTALLATION_SUSPENDED));
        mUpdaterController.notifyUpdateChange(mDownloadId);

        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .putString(PREF_INSTALLING_SUSPENDED_AB_ID, mDownloadId)
                .apply();

    }

    public void resume() {
        if (!isInstallingUpdateSuspended(mContext)) {
            Log.e(TAG, "cancel: No update is suspended");
            return;
        }

        if (!mBound) {
            Log.e(TAG, "Not connected to update engine");
            return;
        }

        mUpdateEngine.resume();
        acquireWakeLock();

        Update update = mUpdaterController.getUpdate(mDownloadId);
        mUpdaterController.setUpdate(mDownloadId, update.toBuilder()
                .setStatus(UpdateStatus.INSTALLING)
                .setInstallProgress(mProgress)
                .setFinalizing(mFinalizing)
                .build());
        mUpdaterController.notifyUpdateChange(mDownloadId);
        mUpdaterController.notifyInstallProgress(mDownloadId);

        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .remove(PREF_INSTALLING_SUSPENDED_AB_ID)
                .apply();

    }
}
