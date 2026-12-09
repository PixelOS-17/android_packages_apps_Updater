/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.updates.action

import android.app.Activity
import android.content.Intent
import android.os.PowerManager
import androidx.compose.ui.text.AnnotatedString
import net.pixelos.ota.R
import net.pixelos.ota.UpdaterApplication
import net.pixelos.ota.controller.UpdaterController
import net.pixelos.ota.controller.UpdaterService
import net.pixelos.ota.data.Update
import net.pixelos.ota.deviceinfo.DeviceInfoUtils
import net.pixelos.ota.misc.Utils
import net.pixelos.ota.util.BatteryMonitor.BatteryState
import net.pixelos.ota.util.InstallUtils
import net.pixelos.ota.util.StringUtil
import java.time.format.FormatStyle

class UpdateActionHandler(
    private val activity: Activity,
    private val updaterController: UpdaterController,
    private val isStreamUpdatesEnabled: () -> Boolean,
    private val shouldWarnMeteredNetwork: () -> Boolean,
    private val exportUpdate: (Update) -> Unit,
    private val showDialog: (AlertDialogState) -> Unit,
) {

    private val application = activity.application as UpdaterApplication
    private val batteryMonitor = application.batteryMonitor
    private val networkMonitor = application.networkMonitor

    fun perform(action: UpdateAction, update: Update) {
        val downloadId = update.downloadId
        when (action.type) {
            UpdateActionType.START_DOWNLOAD -> {
                if (DeviceInfoUtils.isABDevice && !checkInstallPreconditions(update)) {
                    return
                }
                runWithActiveDownloadWarning(update) {
                    runDownloadWithMeteredWarning {
                        if (DeviceInfoUtils.isABDevice) {
                            showInstallConfirmation(update) {
                                updaterController.startDownload(downloadId)
                            }
                        } else {
                            updaterController.startDownload(downloadId)
                        }
                    }
                }
            }

            UpdateActionType.PAUSE_DOWNLOAD -> updaterController.pauseDownload(downloadId)
            UpdateActionType.RESUME_DOWNLOAD -> runWithActiveDownloadWarning(update) {
                if (updaterController.isFullyDownloaded(update)) {
                    updaterController.resumeDownload(downloadId)
                } else {
                    runDownloadWithMeteredWarning {
                        updaterController.resumeDownload(downloadId)
                    }
                }
            }

            UpdateActionType.CANCEL_DOWNLOAD -> showConfirmDialog(
                title = activity.getString(R.string.confirm_cancel_dialog_title),
                message = activity.getString(R.string.confirm_cancel_dialog_message),
                onConfirm = { updaterController.cancelDownload(downloadId) },
            )

            UpdateActionType.START_INSTALL -> {
                if (!checkInstallPreconditions(update)) {
                    return
                }

                val confirmInstall = { showInstallConfirmation(update) }
                val canStream = InstallUtils.canStreamUpdate(
                    update,
                    isStreamUpdatesEnabled() && !updaterController.isStreamingFallback(downloadId),
                )
                if (canStream) {
                    runDownloadWithMeteredWarning(confirmInstall)
                } else {
                    confirmInstall()
                }
            }

            UpdateActionType.PAUSE_INSTALL -> startInstallService(
                UpdaterService.ACTION_INSTALL_SUSPEND
            )

            UpdateActionType.RESUME_INSTALL -> startInstallService(
                UpdaterService.ACTION_INSTALL_RESUME
            )

            UpdateActionType.CANCEL_INSTALL -> showConfirmDialog(
                title = activity.getString(R.string.cancel_installation_dialog_title),
                message = activity.getString(R.string.cancel_installation_dialog_message),
                onConfirm = { startInstallService(UpdaterService.ACTION_INSTALL_STOP) },
            )

            UpdateActionType.SHOW_INFO -> {
                val reason = InstallUtils.getBlockedReason(update)
                val title: String
                val message: AnnotatedString

                when (reason) {
                    InstallUtils.BlockedReason.DOWNGRADE -> {
                        title = activity.getString(R.string.blocked_update_dialog_title_downgrade)
                        message =
                            AnnotatedString(activity.getString(R.string.blocked_update_dialog_message_downgrade))
                    }

                    InstallUtils.BlockedReason.VERSION_UNSUPPORTED -> {
                        title = activity.getString(R.string.blocked_update_dialog_title)
                        message = AnnotatedString(
                            activity.getString(R.string.blocked_update_dialog_message)
                        )
                    }

                    InstallUtils.BlockedReason.NONE -> return
                }

                showDialog(
                    AlertDialogState(
                        title = title,
                        text = message,
                    )
                )
            }

            UpdateActionType.DELETE -> showConfirmDialog(
                title = activity.getString(R.string.confirm_delete_dialog_title),
                message = activity.getString(R.string.confirm_delete_dialog_message),
                onConfirm = { updaterController.deleteUpdate(downloadId) },
            )

            UpdateActionType.EXPORT -> exportUpdate(update)

            UpdateActionType.REBOOT ->
                activity.getSystemService(PowerManager::class.java).reboot(null)
        }
    }

    private fun runWithActiveDownloadWarning(update: Update, downloadAction: () -> Unit) {
        if (!updaterController.hasActiveDownloads() ||
            updaterController.isDownloading(update.downloadId)
        ) {
            downloadAction()
            return
        }

        showConfirmDialog(
            title = activity.getString(R.string.download_switch_confirm_title),
            message = activity.getString(R.string.download_switch_confirm_message),
            onConfirm = downloadAction,
        )
    }

    private fun runDownloadWithMeteredWarning(downloadAction: () -> Unit) {
        if (!(networkMonitor.currentNetworkState.isMetered && shouldWarnMeteredNetwork())) {
            downloadAction()
            return
        }

        showConfirmDialog(
            title = activity.getString(R.string.update_over_metered_network_title),
            message = activity.getString(R.string.update_over_metered_network_message),
            onConfirm = downloadAction,
        )
    }

    private fun checkInstallPreconditions(update: Update): Boolean {
        if (!InstallUtils.canInstall(update)) {
            return false
        }

        if (!batteryMonitor.currentBatteryState.isLevelOk) {
            showDialog(
                AlertDialogState(
                    title = activity.getString(R.string.dialog_battery_low_title),
                    text = AnnotatedString(
                        activity.getString(
                            R.string.dialog_battery_low_message_pct,
                            BatteryState.MIN_BATT_PCT_DISCHARGING,
                            BatteryState.MIN_BATT_PCT_CHARGING,
                        )
                    ),
                )
            )
            return false
        }

        if (InstallUtils.isScratchMounted()) {
            showDialog(
                AlertDialogState(
                    title = activity.getString(R.string.dialog_scratch_mounted_title),
                    text = AnnotatedString(
                        activity.getString(
                            R.string.dialog_scratch_mounted_message,
                        )
                    ),
                )
            )
            return false
        }

        return true
    }

    private fun showInstallConfirmation(
        update: Update,
        onConfirm: () -> Unit = { Utils.triggerUpdate(activity, update.downloadId) },
    ) {
        val messageRes = if (DeviceInfoUtils.isABDevice) {
            R.string.apply_update_dialog_message_ab
        } else {
            R.string.apply_update_dialog_message
        }
        val buildDate = StringUtil.getDateLocalizedUTC(
            activity,
            FormatStyle.MEDIUM,
            update.timestamp,
        )
        val buildInfoText = activity.getString(
            R.string.list_build_version_date,
            update.version,
            buildDate,
        )
        showDialog(
            AlertDialogState(
                title = activity.getString(R.string.apply_update_dialog_title),
                text = AnnotatedString(
                    activity.getString(
                        messageRes,
                        buildInfoText,
                        activity.getString(android.R.string.ok),
                    )
                ),
                onConfirm = onConfirm,
                showDismiss = true,
            )
        )
    }

    private fun startInstallService(intentAction: String) {
        activity.startService(
            Intent(activity, UpdaterService::class.java).setAction(intentAction)
        )
    }

    private fun showConfirmDialog(
        title: String,
        message: CharSequence,
        onConfirm: () -> Unit = {},
    ) {
        showDialog(
            AlertDialogState(
                title = title,
                text = AnnotatedString(message.toString()),
                onConfirm = onConfirm,
                showDismiss = true,
            )
        )
    }
}
