/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package net.pixelos.ota.controller;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.ServiceManager;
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
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

class ABUpdateInstaller {

    private static final String TAG = "ABUpdateInstaller";

    private static final String UPDATE_ENGINE_SERVICE = "android.os.UpdateEngineService";

    private static final String PREF_INSTALLING_AB_ID = "installing_ab_id";
    private static final String PREF_INSTALLING_AB_STREAMING = "installing_ab_streaming";
    private static final String PREF_INSTALLING_SUSPENDED_AB_ID = "installing_suspended_ab_id";

    private static ABUpdateInstaller sInstance = null;
    private static volatile String sPreparingId = null;

    private final UpdaterController mUpdaterController;
    private final UserPreferencesRepository mUserPreferencesRepository;
    private final Context mContext;
    private final PowerManager.WakeLock mWakeLock;
    private volatile String mDownloadId;

    private final Object mEngineLock = new Object();
    private UpdateEngine mUpdateEngine;
    private IBinder mEngineBinder;
    private boolean mBound;
    private volatile boolean mHasSeenActiveStatus;
    private volatile boolean mCancelling;
    private volatile boolean mIsStreaming;

    private boolean mFinalizing;
    private boolean mVerifying;
    private int mProgress;

    private final UpdateEngineCallback mUpdateEngineCallback = new UpdateEngineCallback() {

        @Override
        public void onStatusUpdate(int status, float percent) {
            if (mCancelling) {
                return;
            }
            String downloadId = mDownloadId;
            if (downloadId == null) {
                return;
            }
            Update update = mUpdaterController.getUpdate(downloadId);
            if (update == null) {
                // We read the id from a preference, the update could no longer exist
                installationDone(status == UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT);
                return;
            }

            switch (status) {
                case UpdateEngine.UpdateStatusConstants.UPDATE_AVAILABLE: {
                    mHasSeenActiveStatus = true;
                }
                break;

                case UpdateEngine.UpdateStatusConstants.DOWNLOADING:
                case UpdateEngine.UpdateStatusConstants.VERIFYING:
                case UpdateEngine.UpdateStatusConstants.FINALIZING: {
                    mHasSeenActiveStatus = true;
                    // Binding replays the last active phase even while processing is suspended.
                    UpdateStatus phase = isInstallingUpdateSuspended(mContext)
                            ? UpdateStatus.INSTALLATION_SUSPENDED : UpdateStatus.INSTALLING;
                    boolean statusChanged = update.getStatus() != phase;
                    mProgress = Math.round(percent * 100);
                    mVerifying = status == UpdateEngine.UpdateStatusConstants.VERIFYING;
                    mFinalizing = status == UpdateEngine.UpdateStatusConstants.FINALIZING;
                    update = update.toBuilder()
                            .setStatus(phase)
                            .setInstallProgress(mProgress)
                            .setVerifying(mVerifying)
                            .setFinalizing(mFinalizing)
                            .build();
                    mUpdaterController.setUpdate(downloadId, update);
                    if (statusChanged) {
                        mUpdaterController.notifyUpdateChange(downloadId);
                    }
                    if (phase == UpdateStatus.INSTALLING) {
                        mUpdaterController.notifyInstallProgress(downloadId);
                    }
                }
                break;

                case UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT: {
                    installationDone(true);
                    update = update.toBuilder()
                            .setInstallProgress(0)
                            .setVerifying(false)
                            .setFinalizing(false)
                            .setStatus(UpdateStatus.UPDATED_NEED_REBOOT)
                            .build();
                    mUpdaterController.setUpdate(downloadId, update);
                    mUpdaterController.notifyUpdateChange(downloadId);
                }
                break;

                case UpdateEngine.UpdateStatusConstants.IDLE: {
                    // Ignore the initial IDLE pushed by bind() before applyPayload() runs.
                    if (!mHasSeenActiveStatus) {
                        break;
                    }
                    // The service was restarted because we thought we were installing an
                    // update, but we aren't, so clear everything.
                    installationDone(false);
                }
                break;
            }
        }

        @Override
        public void onPayloadApplicationComplete(int errorCode) {
            if (mCancelling) {
                return;
            }
            if (errorCode != UpdateEngine.ErrorCodeConstants.SUCCESS) {
                boolean wasStreaming = mIsStreaming;
                installationDone(false);
                String downloadId = mDownloadId;
                if (downloadId != null) {
                    if (errorCode == UpdateEngine.ErrorCodeConstants.NOT_ENOUGH_SPACE) {
                        mUpdaterController.markNotEnoughSpace(downloadId);
                        return;
                    }
                    if (wasStreaming && isStreamingDownloadError(errorCode)
                            && mUpdaterController.fallbackToFullDownload(downloadId)) {
                        return;
                    }
                    mUpdaterController.markInstallationFailed(downloadId);
                }
            } else {
                setInstallActive(false);
            }
        }
    };

    static boolean isPreparing() {
        return sPreparingId != null;
    }

    static synchronized boolean isInstallingUpdate(Context context) {
        SharedPreferences pref = PreferenceManager.getDefaultSharedPreferences(context);
        return sPreparingId != null ||
                pref.getString(ABUpdateInstaller.PREF_INSTALLING_AB_ID, null) != null ||
                pref.getString(Constants.PREF_NEEDS_REBOOT_ID, null) != null;
    }

    static synchronized boolean isInstallingUpdate(Context context, String downloadId) {
        SharedPreferences pref = PreferenceManager.getDefaultSharedPreferences(context);
        return TextUtils.equals(sPreparingId, downloadId) ||
                downloadId.equals(pref.getString(ABUpdateInstaller.PREF_INSTALLING_AB_ID, null)) ||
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
        UpdateEngine engine = getEngine();
        if (engine == null) {
            return;
        }
        try {
            engine.setPerformanceMode(enable);
        } catch (Throwable e) {
            Log.w(TAG, "Could not set performance mode", e);
        }
    }

    private String[] buildPayloadHeaders(String[] payloadProperties, boolean perfMode) {
        List<String> headers = new ArrayList<>(Arrays.asList(payloadProperties));
        if (perfMode) {
            headers.add("ENABLE_THREADING=1");
            headers.add("BATCHED_WRITES=1");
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

    private void setInstallActive(boolean active) {
        if (active) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
        ((UpdaterApplication) mContext).getBatteryMonitor().setInstallActive(active);
    }

    static boolean isDeadEngine(RuntimeException e) {
        return e.getCause() instanceof DeadObjectException;
    }

    private static boolean isStreamingDownloadError(int errorCode) {
        switch (errorCode) {
            case UpdateEngine.ErrorCodeConstants.DOWNLOAD_TRANSFER_ERROR:
            case UpdateEngine.ErrorCodeConstants.PAYLOAD_HASH_MISMATCH_ERROR:
            case UpdateEngine.ErrorCodeConstants.PAYLOAD_SIZE_MISMATCH_ERROR:
            case UpdateEngine.ErrorCodeConstants.DOWNLOAD_PAYLOAD_VERIFICATION_ERROR:
            case 20: // kDownloadStateInitializationError
            case 21: // kDownloadInvalidMetadataMagicString
            case 23: // kDownloadManifestParseError
            case 24: // kDownloadMetadataSignatureError
            case 25: // kDownloadMetadataSignatureVerificationError
            case 26: // kDownloadMetadataSignatureMismatch
            case 27: // kDownloadOperationHashVerificationError
            case 29: // kDownloadOperationHashMismatch
            case 32: // kDownloadInvalidMetadataSize
            case 39: // kDownloadMetadataSignatureMissingError
                return true;
            default:
                return false;
        }
    }

    private UpdateEngine getEngine() {
        synchronized (mEngineLock) {
            if (mUpdateEngine == null) {
                try {
                    IBinder binder = ServiceManager.getServiceOrThrow(UPDATE_ENGINE_SERVICE);
                    binder.linkToDeath(() -> onEngineDied(binder), 0);
                    mUpdateEngine = new UpdateEngine();
                    mEngineBinder = binder;
                } catch (ServiceManager.ServiceNotFoundException | RemoteException
                        | IllegalStateException e) {
                    Log.e(TAG, "update_engine service unavailable", e);
                    return null;
                }
            }
            return mUpdateEngine;
        }
    }

    private void resetEngine() {
        synchronized (mEngineLock) {
            mBound = false;
            mUpdateEngine = null;
            mEngineBinder = null;
        }
    }

    private void onEngineDied(IBinder binder) {
        synchronized (mEngineLock) {
            // A failed call can report the death first, and the engine may be a new one by now.
            if (binder != mEngineBinder) {
                return;
            }
            resetEngine();
        }
        if (mCancelling) {
            return;
        }

        String installingId = PreferenceManager.getDefaultSharedPreferences(mContext)
                .getString(PREF_INSTALLING_AB_ID, null);
        if (installingId == null) {
            return;
        }
        Log.e(TAG, "update_engine died during install");
        installationDone(false);
        mUpdaterController.markInstallationFailed(installingId);
    }

    private boolean bindEngine() {
        synchronized (mEngineLock) {
            if (mBound) {
                return true;
            }
            UpdateEngine engine = getEngine();
            if (engine == null) {
                return false;
            }
            try {
                mBound = engine.bind(mUpdateEngineCallback);
                return mBound;
            } catch (RuntimeException e) {
                if (!isDeadEngine(e)) {
                    throw e;
                }
                Log.w(TAG, "update_engine died, reconnecting", e);
                resetEngine();
                engine = getEngine();
                if (engine == null) {
                    return false;
                }
                mBound = engine.bind(mUpdateEngineCallback);
                return mBound;
            }
        }
    }

    private void unbindEngine() {
        synchronized (mEngineLock) {
            if (!mBound) {
                return;
            }
            try {
                mUpdateEngine.unbind();
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not unbind from update_engine", e);
            }
            mBound = false;
        }
    }

    private UpdateEngine getBoundEngine() {
        synchronized (mEngineLock) {
            if (!mBound) {
                Log.e(TAG, "Not connected to update engine");
                return null;
            }
            return mUpdateEngine;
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

    private void startPreparing(String downloadId) {
        sPreparingId = downloadId;
        Update update = mUpdaterController.getUpdate(downloadId);
        if (update != null) {
            mUpdaterController.setUpdate(downloadId, update.toBuilder()
                    .setStatus(UpdateStatus.STARTING)
                    .setInstallProgress(0)
                    .setVerifying(false)
                    .setFinalizing(false)
                    .build());
            mUpdaterController.notifyUpdateChange(downloadId);
        }
    }

    private void clearPreparing(String downloadId) {
        if (TextUtils.equals(sPreparingId, downloadId)) {
            sPreparingId = null;
        }
    }

    private void failPreparing(String downloadId) {
        clearPreparing(downloadId);
        mUpdaterController.markInstallationFailed(downloadId);
    }

    public void install(File file, String downloadId) {
        if (!file.exists()) {
            Log.e(TAG, "The given update doesn't exist");
            mUpdaterController.markInstallationFailed(downloadId);
            return;
        }

        startPreparing(downloadId);
        try {
            long offset;
            String[] headerKeyValuePairs;
            try (ZipFile zipFile = new ZipFile(file)) {
                offset = Utils.getZipEntryOffset(zipFile, Constants.AB_PAYLOAD_BIN_PATH);
                ZipEntry payloadPropEntry = zipFile.getEntry(Constants.AB_PAYLOAD_PROPERTIES_PATH);
                if (payloadPropEntry == null) {
                    throw new IOException("Missing " + Constants.AB_PAYLOAD_PROPERTIES_PATH);
                }
                try (InputStream is = zipFile.getInputStream(payloadPropEntry);
                     InputStreamReader isr = new InputStreamReader(is);
                     BufferedReader br = new BufferedReader(isr)) {
                    List<String> lines = new ArrayList<>();
                    for (String line; (line = br.readLine()) != null;) {
                        lines.add(line);
                    }
                    headerKeyValuePairs = lines.toArray(new String[0]);
                }
            } catch (IOException | IllegalArgumentException e) {
                Log.e(TAG, "Could not prepare " + file, e);
                failPreparing(downloadId);
                return;
            }

            String zipFileUri = "file://" + file.getAbsolutePath();
            applyUpdate(zipFileUri, offset, 0, headerKeyValuePairs);
        } finally {
            clearPreparing(downloadId);
        }
    }

    public void installStreaming(String downloadId) {
        if (isInstallingUpdate(mContext)) {
            Log.e(TAG, "Already installing an update");
            return;
        }

        mDownloadId = downloadId;

        Update update = mUpdaterController.getUpdate(mDownloadId);
        String downloadUrl = update.getDownloadUrl();

        startPreparing(downloadId);
        try {
            int cleanupResult = cleanupAppliedPayloadWithRetry();
            if (cleanupResult == UpdateEngine.ErrorCodeConstants.DEVICE_CORRUPTED) {
                Log.e(TAG, "Device is corrupted, cannot apply update");
                failPreparing(downloadId);
                return;
            }

            String[] headerKeyValuePairs = fetchPayloadProperties(downloadUrl,
                    update.getPayloadPropertiesOffset(),
                    update.getPayloadPropertiesSize());
            if (!preallocateStreamingSpace(update, headerKeyValuePairs)) {
                clearPreparing(downloadId);
                mUpdaterController.markNotEnoughSpace(downloadId);
                return;
            }
            applyUpdate(downloadUrl, update.getPayloadOffset(),
                    update.getPayloadSize(), headerKeyValuePairs);
        } catch (IOException e) {
            Log.e(TAG, "Could not prepare streaming update", e);
            clearPreparing(downloadId);
            if (!mUpdaterController.fallbackToFullDownload(downloadId)) {
                mUpdaterController.markInstallationFailed(downloadId);
            }
        } finally {
            clearPreparing(downloadId);
        }
    }

    private int cleanupAppliedPayloadWithRetry() {
        UpdateEngine engine = getEngine();
        if (engine == null) {
            return UpdateEngine.ErrorCodeConstants.ERROR;
        }
        try {
            return engine.cleanupAppliedPayload();
        } catch (RuntimeException e) {
            if (!isDeadEngine(e)) {
                throw e;
            }
            Log.w(TAG, "update_engine died during cleanup, reconnecting", e);
            resetEngine();
            engine = getEngine();
            if (engine == null) {
                return UpdateEngine.ErrorCodeConstants.ERROR;
            }
            return engine.cleanupAppliedPayload();
        }
    }

    @SuppressLint("SetWorldReadable")
    private boolean preallocateStreamingSpace(Update update, String[] payloadProperties)
            throws IOException {
        Long metadataOffset = update.getPayloadMetadataOffset();
        Long metadataSize = update.getPayloadMetadataSize();
        if (metadataOffset == null || metadataSize == null) {
            return true;
        }
        UpdateEngine engine = getEngine();
        if (engine == null) {
            return true;
        }
        SingleRangeHttpFetcher fetcher = new SingleRangeHttpFetcher(update.getDownloadUrl(),
                ((UpdaterApplication) mContext).getHttpClient());
        byte[] metadataBytes = fetcher.download(metadataOffset, metadataSize);
        File metadataFile = new File(Utils.getDownloadPath(mContext),
                update.getDownloadId() + ".metadata");
        try {
            Files.write(metadataFile.toPath(), metadataBytes);
            metadataFile.setReadable(true, false);
            UpdateEngine.AllocateSpaceResult result = engine.allocateSpace(
                    metadataFile.getAbsolutePath(), payloadProperties);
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
        mHasSeenActiveStatus = false;
        mCancelling = false;
        if (!bindEngine()) {
            Log.e(TAG, "Could not bind");
            failPreparing(mDownloadId);
            return;
        }

        boolean perfMode = shouldEnablePerformanceMode(
                mUserPreferencesRepository.getAbPerfModeBlocking());
        applyPerformanceMode(perfMode);

        boolean streaming = !url.startsWith("file://");
        String[] headers = buildPayloadHeaders(headerKeyValuePairs, perfMode);

        Update update = mUpdaterController.getUpdate(mDownloadId);
        if (update != null) {
            mUpdaterController.setUpdate(mDownloadId,
                    update.withStatus(UpdateStatus.INSTALLING));
        }
        mIsStreaming = streaming;
        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .putString(PREF_INSTALLING_AB_ID, mDownloadId)
                .putBoolean(PREF_INSTALLING_AB_STREAMING, streaming)
                .apply();
        setInstallActive(true);

        try {
            UpdateEngine engine = getBoundEngine();
            if (engine == null) {
                throw new IllegalStateException("update_engine service unavailable");
            }
            engine.applyPayload(url, offset, size, headers);
        } catch (ServiceSpecificException e) {
            if (e.errorCode == 66 /* kUpdateAlreadyInstalled */) {
                installationDone(true);
                Update current = mUpdaterController.getUpdate(mDownloadId);
                if (current != null) {
                    mUpdaterController.setUpdate(mDownloadId,
                            current.withStatus(UpdateStatus.UPDATED_NEED_REBOOT));
                    mUpdaterController.notifyUpdateChange(mDownloadId);
                }
                return;
            }
            installationDone(false);
            throw e;
        } catch (RuntimeException e) {
            if (isDeadEngine(e)) {
                resetEngine();
            }
            installationDone(false);
            throw e;
        }

        mUpdaterController.notifyUpdateChange(mDownloadId);
    }

    public void reconnect() {
        if (!isInstallingUpdate(mContext)) {
            Log.e(TAG, "reconnect: Not installing any update");
            return;
        }

        synchronized (mEngineLock) {
            if (mBound) {
                return;
            }
        }

        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(mContext);
        String installingId = prefs.getString(PREF_INSTALLING_AB_ID, null);
        if (installingId == null) {
            // Update already finished and is waiting for reboot.
            return;
        }
        mDownloadId = installingId;
        mIsStreaming = prefs.getBoolean(PREF_INSTALLING_AB_STREAMING, false);

        applyPerformanceMode(shouldEnablePerformanceMode(
                mUserPreferencesRepository.getAbPerfModeBlocking()));
        boolean suspended = isInstallingUpdateSuspended(mContext);
        if (!suspended) {
            setInstallActive(true);
        }

        mHasSeenActiveStatus = true;
        mCancelling = false;
        // We will get a status notification as soon as we are connected
        if (!bindEngine()) {
            Log.e(TAG, "Could not bind");
            if (!suspended) {
                setInstallActive(false);
            }
        }
    }

    private void installationDone(boolean needsReboot) {
        mIsStreaming = false;
        setInstallActive(false);
        unbindEngine();
        String id = needsReboot ? mDownloadId : null;
        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .putString(Constants.PREF_NEEDS_REBOOT_ID, id)
                .remove(PREF_INSTALLING_AB_ID)
                .remove(PREF_INSTALLING_AB_STREAMING)
                .remove(PREF_INSTALLING_SUSPENDED_AB_ID)
                .apply();
    }

    public void cancel() {
        if (!isInstallingUpdate(mContext)) {
            Log.e(TAG, "cancel: Not installing any update");
            return;
        }

        UpdateEngine engine = getBoundEngine();
        if (engine == null) {
            return;
        }

        mCancelling = true;
        unbindEngine();
        try {
            engine.cancel();
        } catch (RuntimeException e) {
            if (!isDeadEngine(e)) {
                throw e;
            }
            Log.w(TAG, "update_engine died during cancel", e);
            resetEngine();
        }
        installationDone(false);

        Update update = mUpdaterController.getUpdate(mDownloadId);
        if (update != null) {
            mUpdaterController.setUpdate(mDownloadId,
                    update.withStatus(UpdateStatus.INSTALLATION_CANCELLED));
            mUpdaterController.notifyUpdateChange(mDownloadId);
        }
    }

    public void suspend() {
        if (!isInstallingUpdate(mContext)) {
            Log.e(TAG, "cancel: Not installing any update");
            return;
        }

        UpdateEngine engine = getBoundEngine();
        if (engine == null) {
            return;
        }

        try {
            engine.suspend();
        } catch (RuntimeException e) {
            if (!isDeadEngine(e)) {
                throw e;
            }
            // onEngineDied() marks the install as failed.
            Log.w(TAG, "update_engine died during suspend", e);
            return;
        }
        setInstallActive(false);

        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .putString(PREF_INSTALLING_SUSPENDED_AB_ID, mDownloadId)
                .apply();

        Update update = mUpdaterController.getUpdate(mDownloadId);
        if (update != null) {
            mUpdaterController.setUpdate(mDownloadId,
                    update.withStatus(UpdateStatus.INSTALLATION_SUSPENDED));
            mUpdaterController.notifyUpdateChange(mDownloadId);
        }
    }

    public void resume() {
        if (!isInstallingUpdateSuspended(mContext)) {
            Log.e(TAG, "cancel: No update is suspended");
            return;
        }

        UpdateEngine engine = getBoundEngine();
        if (engine == null) {
            return;
        }

        try {
            engine.resume();
        } catch (RuntimeException e) {
            if (!isDeadEngine(e)) {
                throw e;
            }
            // onEngineDied() marks the install as failed.
            Log.w(TAG, "update_engine died during resume", e);
            return;
        }
        setInstallActive(true);

        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .remove(PREF_INSTALLING_SUSPENDED_AB_ID)
                .apply();

        Update update = mUpdaterController.getUpdate(mDownloadId);
        if (update != null) {
            mUpdaterController.setUpdate(mDownloadId, update.toBuilder()
                    .setStatus(UpdateStatus.INSTALLING)
                    .setInstallProgress(mProgress)
                    .setVerifying(mVerifying)
                    .setFinalizing(mFinalizing)
                    .build());
            mUpdaterController.notifyUpdateChange(mDownloadId);
            mUpdaterController.notifyInstallProgress(mDownloadId);
        }
    }
}
