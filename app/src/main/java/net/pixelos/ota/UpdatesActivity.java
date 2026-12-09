/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package net.pixelos.ota;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModelProvider;

import net.pixelos.ota.controller.UpdaterController;
import net.pixelos.ota.controller.UpdaterService;
import net.pixelos.ota.data.Update;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class UpdatesActivity extends UpdatesScaffoldActivity implements UpdateImporter.Callbacks {

    private UpdaterService mUpdaterService;
    private BroadcastReceiver mBroadcastReceiver;

    private UpdatesViewModel mViewModel;

    private Update mToBeExported = null;
    private final ActivityResultLauncher<Intent> mExportUpdate = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == Activity.RESULT_OK) {
                    Intent intent = result.getData();
                    if (intent != null) {
                        Uri uri = intent.getData();
                        exportUpdate(uri);
                    }
                }
            });

    private UpdateImporter mUpdateImporter;
    private boolean mImportCancelled = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setupCompose();

        mUpdateImporter = new UpdateImporter(this, this);

        mBroadcastReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                notifyControllerStateChanged();
            }
        };

        mViewModel = new ViewModelProvider(this).get(UpdatesViewModel.class);

        mViewModel.getUiStateLive().observe(this, state -> {
            if (mUpdaterService != null) {
                syncControllerUpdates(state.getUpdates());
            }
        });

    }

    @Override
    public void onStart() {
        super.onStart();
        Intent intent = new Intent(this, UpdaterService.class);
        startService(intent);
        bindService(intent, mConnection, Context.BIND_AUTO_CREATE);

        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(UpdaterController.ACTION_UPDATE_STATUS);
        intentFilter.addAction(UpdaterController.ACTION_DOWNLOAD_PROGRESS);
        intentFilter.addAction(UpdaterController.ACTION_INSTALL_PROGRESS);
        intentFilter.addAction(UpdaterController.ACTION_UPDATE_REMOVED);
        registerReceiver(mBroadcastReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onDestroy() {
        if (getImportDialogVisible()) {
            mImportCancelled = true;
            mUpdateImporter.stopImport();
        }

        super.onDestroy();
    }

    @Override
    public void onStop() {
        unregisterReceiver(mBroadcastReceiver);
        if (mUpdaterService != null) {
            unbindService(mConnection);
        }
        super.onStop();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (!mUpdateImporter.onResult(requestCode, resultCode, data)) {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onRefreshClick() {
        mViewModel.fetchUpdates();
    }

    @Override
    public void onLocalUpdateClick() {
        mUpdateImporter.openImportPicker();
    }

    @Override
    public void onCancelImportClick() {
        mImportCancelled = true;
        setImportDialogVisible(false);
        mUpdateImporter.stopImport();
    }

    @Override
    public void onImportStarted() {
        mImportCancelled = false;
        setImportDialogVisible(true);
    }

    @Override
    public void onImportCompleted(Update update) {
        setImportDialogVisible(false);

        if (update != null) {
            notifyControllerStateChanged();
        } else if (!mImportCancelled) {
            setImportFailureDialogVisible(true);
        }
    }

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName className,
                IBinder service) {
            UpdaterService.LocalBinder binder = (UpdaterService.LocalBinder) service;
            mUpdaterService = binder.getService();
            setUpdaterController(mUpdaterService.getUpdaterController());
            syncControllerUpdates(
                    Objects.requireNonNull(mViewModel.getUiState().getValue()).getUpdates());
        }

        @Override
        public void onServiceDisconnected(ComponentName componentName) {
            setUpdaterController(null);
            mUpdaterService = null;
        }
    };

    private void syncControllerUpdates(List<Update> updates) {
        UpdaterController controller = mUpdaterService.getUpdaterController();
        List<String> onlineUpdateIds = new ArrayList<>();
        for (Update update : updates) {
            boolean availableOnline = !Update.LOCAL_ID.equals(update.getDownloadId());
            controller.addUpdate(update, availableOnline);
            if (availableOnline) {
                onlineUpdateIds.add(update.getDownloadId());
            }
        }

        controller.setUpdatesAvailableOnline(onlineUpdateIds, true);
    }

    @Override
    public void exportUpdate(Update update) {
        mToBeExported = update;

        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, update.getName());

        mExportUpdate.launch(intent);
    }

    private void exportUpdate(Uri uri) {
        Intent intent = new Intent(this, ExportUpdateService.class);
        intent.setAction(ExportUpdateService.ACTION_START_EXPORTING);
        intent.putExtra(ExportUpdateService.EXTRA_SOURCE_FILE, mToBeExported.getFile());
        intent.putExtra(ExportUpdateService.EXTRA_DEST_URI, uri);
        startService(intent);
    }
}
