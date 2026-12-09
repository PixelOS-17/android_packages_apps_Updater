/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-FileCopyrightText: 2020-2022 SHIFT GmbH
 * SPDX-License-Identifier: Apache-2.0
 */
package net.pixelos.ota;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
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
    private static final String TEMP_PREFIX = "localUpdate-";
    private static final String TEMP_SUFFIX = ".tmp";

    private final Context context;

    private Callbacks callbacks;
    private Thread workingThread;
    private CancellationSignal cancellationSignal;

    public UpdateImporter(Context context) {
        this.context = context;
    }

    public void setCallbacks(Callbacks callbacks) {
        this.callbacks = callbacks;
    }

    public boolean isImporting() {
        return cancellationSignal != null;
    }

    public void stopImport() {
        if (cancellationSignal != null) {
            cancellationSignal.cancel();
            cancellationSignal = null;
        }
        if (workingThread != null && workingThread.isAlive()) {
            workingThread.interrupt();
            workingThread = null;
        }
    }

    public void openImportPicker(Activity activity) {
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

    private boolean onPicked(Uri uri) {
        stopImport();
        callbacks.onImportStarted();

        final CancellationSignal signal = new CancellationSignal();
        cancellationSignal = signal;

        workingThread = new Thread(() -> {
            final Update update = importUpdate(uri, signal);
            context.getMainExecutor().execute(() -> {
                if (!signal.isCanceled()) {
                    cancellationSignal = null;
                    callbacks.onImportCompleted(update);
                }
            });
        });
        workingThread.start();
        return true;
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private Update importUpdate(Uri uri, CancellationSignal signal) {
        File importedFile = null;
        try {
            importedFile = importFile(uri, signal);
            verifyPackage(importedFile);
            signal.throwIfCanceled();

            final File outFile = new File(Utils.getDownloadPath(context), FILE_NAME);
            if (!importedFile.renameTo(outFile)) {
                throw new IOException("Failed to move imported update to " + outFile);
            }
            importedFile = outFile;

            final Update update = buildLocalUpdate(outFile);
            addUpdate(update);
            return update;
        } catch (OperationCanceledException e) {
            Log.d(TAG, "Update import cancelled");
        } catch (Exception e) {
            Log.e(TAG, "Failed to import update package", e);
        }
        // Do not store invalid update
        if (importedFile != null) {
            importedFile.delete();
        }
        return null;
    }

    @SuppressLint("SetWorldReadable")
    @SuppressWarnings("ResultOfMethodCallIgnored")
    private File importFile(Uri uri, CancellationSignal signal) throws IOException {
        try (ParcelFileDescriptor parcelDescriptor = context.getContentResolver()
                .openFileDescriptor(uri, "r")) {
            if (parcelDescriptor == null) {
                throw new IOException("Failed to obtain fileDescriptor");
            }

            final File downloadDir = Utils.getDownloadPath(context);
            // An import that was killed midway leaves its copy behind.
            final File[] leftovers = downloadDir.listFiles(
                    (dir, name) -> name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX));
            if (leftovers != null) {
                for (File leftover : leftovers) {
                    leftover.delete();
                }
            }
            final File tempFile = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, downloadDir);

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
        final String name = context.getString(R.string.local_update_name);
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
        UpdaterController controller = UpdaterController.getInstance(context);
        controller.addLocalUpdate(update);
    }

    public interface Callbacks {
        void onImportStarted();

        void onImportCompleted(Update update);
    }
}
