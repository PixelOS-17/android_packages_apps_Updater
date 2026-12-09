/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.updates.state

import net.pixelos.ota.controller.UpdaterController
import net.pixelos.ota.data.Update
import net.pixelos.ota.data.UpdateStatus
import net.pixelos.ota.deviceinfo.DeviceInfoUtils
import net.pixelos.ota.util.InstallUtils

enum class UpdateOperationPhase {
    IDLE,
    DOWNLOADING,
    DOWNLOAD_PAUSED,
    DOWNLOAD_ERROR,
    VERIFYING,
    VERIFICATION_FAILED,
    VERIFIED,
    PREPARING_INSTALL,
    INSTALLING_RECOVERY,
    INSTALLING,
    INSTALLING_VERIFYING,
    FINALIZING,
    INSTALLATION_SUSPENDED,
    INSTALLATION_FAILED,
    WAITING_FOR_REBOOT,
}

data class UpdateOperationState(
    val phase: UpdateOperationPhase,
    val isBusy: Boolean,
    val isFullyDownloaded: Boolean,
    val installBlockedReason: InstallUtils.BlockedReason,
    val canInstall: Boolean,
    val canExport: Boolean,
    val canDelete: Boolean,
) {
    val isDownloading: Boolean
        get() = phase == UpdateOperationPhase.DOWNLOADING

    val isDownloadPaused: Boolean
        get() = phase == UpdateOperationPhase.DOWNLOAD_PAUSED ||
                phase == UpdateOperationPhase.DOWNLOAD_ERROR

    val isVerifying: Boolean
        get() = phase == UpdateOperationPhase.VERIFYING

    val isPreparingInstall: Boolean
        get() = phase == UpdateOperationPhase.PREPARING_INSTALL

    val isInstallingVerifying: Boolean
        get() = phase == UpdateOperationPhase.INSTALLING_VERIFYING

    val isInstalling: Boolean
        get() = when (phase) {
            UpdateOperationPhase.PREPARING_INSTALL,
            UpdateOperationPhase.INSTALLING_RECOVERY,
            UpdateOperationPhase.INSTALLING,
            UpdateOperationPhase.INSTALLING_VERIFYING,
            UpdateOperationPhase.FINALIZING,
            UpdateOperationPhase.INSTALLATION_SUSPENDED -> true

            else -> false
        }

    val isFinalizing: Boolean
        get() = phase == UpdateOperationPhase.FINALIZING

    val requiresManualInstall: Boolean
        get() = installBlockedReason == InstallUtils.BlockedReason.VERSION_UNSUPPORTED

    companion object {
        fun from(controller: UpdaterController, update: Update): UpdateOperationState {
            val downloadId = update.downloadId
            val status = update.status
            val phase = when {
                controller.isDownloading(downloadId) -> UpdateOperationPhase.DOWNLOADING
                status == UpdateStatus.PAUSED -> UpdateOperationPhase.DOWNLOAD_PAUSED
                status == UpdateStatus.PAUSED_ERROR -> UpdateOperationPhase.DOWNLOAD_ERROR

                controller.isVerifyingUpdate(downloadId) -> UpdateOperationPhase.VERIFYING
                status == UpdateStatus.VERIFICATION_FAILED -> UpdateOperationPhase.VERIFICATION_FAILED
                status == UpdateStatus.VERIFIED -> UpdateOperationPhase.VERIFIED
                status == UpdateStatus.INSTALLATION_CANCELLED && update.hasVerifiedPackage() ->
                    UpdateOperationPhase.VERIFIED

                controller.isWaitingForReboot(downloadId) -> UpdateOperationPhase.WAITING_FOR_REBOOT

                controller.isInstallingUpdate(downloadId) ->
                    when {
                        !DeviceInfoUtils.isABDevice -> UpdateOperationPhase.INSTALLING_RECOVERY
                        status == UpdateStatus.STARTING -> UpdateOperationPhase.PREPARING_INSTALL
                        status == UpdateStatus.INSTALLATION_SUSPENDED -> UpdateOperationPhase.INSTALLATION_SUSPENDED
                        update.isVerifying -> UpdateOperationPhase.INSTALLING_VERIFYING
                        update.isFinalizing -> UpdateOperationPhase.FINALIZING
                        else -> UpdateOperationPhase.INSTALLING
                    }

                status == UpdateStatus.INSTALLATION_SUSPENDED -> UpdateOperationPhase.INSTALLATION_SUSPENDED
                status == UpdateStatus.INSTALLATION_FAILED ||
                        status == UpdateStatus.NOT_ENOUGH_SPACE -> UpdateOperationPhase.INSTALLATION_FAILED

                else -> UpdateOperationPhase.IDLE
            }
            val hasFailedVerifiedPackage = phase == UpdateOperationPhase.INSTALLATION_FAILED &&
                    update.hasVerifiedPackage()
            val canDelete = phase == UpdateOperationPhase.VERIFIED ||
                    phase == UpdateOperationPhase.VERIFICATION_FAILED ||
                    hasFailedVerifiedPackage
            val installBlockedReason = InstallUtils.getBlockedReason(update)
            val isLocal = downloadId == Update.LOCAL_ID
            val isFullyDownloaded = controller.isFullyDownloaded(update)

            val canExport = !isLocal && isFullyDownloaded &&
                    (phase == UpdateOperationPhase.VERIFIED ||
                            hasFailedVerifiedPackage ||
                            phase == UpdateOperationPhase.WAITING_FOR_REBOOT)

            return UpdateOperationState(
                phase = phase,
                isBusy = controller.isBusy,
                isFullyDownloaded = isLocal || isFullyDownloaded,
                installBlockedReason = installBlockedReason,
                canInstall = installBlockedReason == InstallUtils.BlockedReason.NONE,
                canExport = canExport,
                canDelete = canDelete,
            )
        }
    }
}
