/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-FileCopyrightText: 2020-2022 SHIFT GmbH
 * SPDX-License-Identifier: Apache-2.0
 */
package net.pixelos.ota;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.FileUtils;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import net.pixelos.ota.controller.UpdaterController;
import net.pixelos.ota.data.Update;
import net.pixelos.ota.data.UpdateStatus;
import net.pixelos.ota.misc.Utils;
import net.pixelos.ota.util.OtaMetadataParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

public class UpdateImporter {
    private static final int REQUEST_PICK = 9061;
    private static final String TAG = "UpdateImporter";
    private static final String MIME_ZIP = "application/zip";
    private static final String FILE_NAME = "localUpdate.zip";

    private final Activity activity;
    private final Callbacks callbacks;

    private Thread workingThread;
    private volatile CancellationSignal cancellationSignal;

    public UpdateImporter(Activity activity, Callbacks callbacks) {
        this.activity = activity;
        this.callbacks = callbacks;
    }

    public void stopImport() {
        CancellationSignal signal = cancellationSignal;
        if (signal != null) {
            signal.cancel();
        }
        if (workingThread != null && workingThread.isAlive()) {
            workingThread.interrupt();
            workingThread = null;
        }
    }

    public void openImportPicker() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(MIME_ZIP);
        activity.startActivityForResult(intent, REQUEST_PICK);
    }

    public boolean onResult(int requestCode, int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || requestCode != REQUEST_PICK) {
            return false;
        }

        return onPicked(data.getData());
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private boolean onPicked(Uri uri) {
        stopImport();
        callbacks.onImportStarted();

        final CancellationSignal signal = new CancellationSignal();
        cancellationSignal = signal;

        workingThread = new Thread(() -> {
            File tempFile = null;
            try {
                tempFile = importFile(uri, signal);
                signal.throwIfCanceled();
                verifyPackage(tempFile);
                signal.throwIfCanceled();

                final File outFile = new File(Utils.getDownloadPath(activity), FILE_NAME);
                if (outFile.exists()) {
                    outFile.delete();
                }
                if (!tempFile.renameTo(outFile)) {
                    throw new IOException("Failed to move imported update to " + outFile);
                }
                tempFile = outFile;

                final Update update = buildLocalUpdate(outFile);
                addUpdate(update);
                tempFile = null;
                if (cancellationSignal == signal) {
                    activity.runOnUiThread(() -> callbacks.onImportCompleted(update));
                }
            } catch (OperationCanceledException e) {
                Log.d(TAG, "Update import cancelled");
                if (tempFile != null) {
                    tempFile.delete();
                }
                if (cancellationSignal == signal) {
                    activity.runOnUiThread(() -> callbacks.onImportCompleted(null));
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to import update package", e);
                // Do not store invalid update
                if (tempFile != null) {
                    tempFile.delete();
                }
                if (cancellationSignal == signal) {
                    activity.runOnUiThread(() -> callbacks.onImportCompleted(null));
                }
            } finally {
                if (cancellationSignal == signal) {
                    cancellationSignal = null;
                }
            }
        });
        workingThread.start();
        return true;
    }

    @SuppressLint("SetWorldReadable")
    @SuppressWarnings("ResultOfMethodCallIgnored")
    private File importFile(Uri uri, CancellationSignal signal) throws IOException {
        try (ParcelFileDescriptor parcelDescriptor = activity.getContentResolver()
                .openFileDescriptor(uri, "r")) {
            if (parcelDescriptor == null) {
                throw new IOException("Failed to obtain fileDescriptor");
            }

            final File downloadDir = Utils.getDownloadPath(activity);
            final File tempFile = File.createTempFile("localUpdate-", ".tmp", downloadDir);

            try (FileInputStream iStream = new FileInputStream(
                    parcelDescriptor.getFileDescriptor());
                 FileOutputStream oStream = new FileOutputStream(tempFile)) {
                FileUtils.copy(iStream, oStream, signal, null, null);
                oStream.flush();
            } catch (IOException | RuntimeException e) {
                tempFile.delete();
                throw e;
            }

            tempFile.setReadable(true, false);

            return tempFile;
        }
    }

    private Update buildLocalUpdate(File file) throws IOException {
        final OtaMetadataParser metadata = new OtaMetadataParser(file);
        final String name = activity.getString(R.string.local_update_name);
        return new Update.Builder()
            .setName(name)
            .setFile(file)
            .setFileSize(file.length())
            .setTimestamp(metadata.getTimestamp())
            .setOsPatchLevel(metadata.getSecurityPatchLevel())
            .setOsSdkLevel(metadata.getSdkLevel())
            .setStatus(UpdateStatus.VERIFIED)
            .setVersion(name)
            .build();
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private void verifyPackage(File file) throws Exception {
        try {
            android.os.RecoverySystem.verifyPackage(file, null, null);
        } catch (Exception e) {
            if (file.exists()) {
                file.delete();
                throw new Exception("Verification failed, file has been deleted");
            } else {
                throw e;
            }
        }
    }

    private void addUpdate(Update update) {
        UpdaterController controller = UpdaterController.getInstance(activity);
        controller.addLocalUpdate(update);
    }

    public interface Callbacks {
        void onImportStarted();

        void onImportCompleted(Update update);
    }
}
