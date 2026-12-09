/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.updates.state

import android.content.Context
import android.os.Build
import android.text.format.Formatter
import net.pixelos.ota.R
import net.pixelos.ota.controller.UpdaterController
import net.pixelos.ota.data.Update
import net.pixelos.ota.data.UpdateStatus
import net.pixelos.ota.deviceinfo.DeviceInfoUtils
import net.pixelos.ota.updates.action.UpdateAction
import net.pixelos.ota.updates.action.UpdateActionType
import net.pixelos.ota.updates.action.UpdateActions
import net.pixelos.ota.util.InstallUtils
import net.pixelos.ota.util.NetworkMonitor.NetworkState
import net.pixelos.ota.util.StringUtil
import java.text.NumberFormat

class UpdateItemStateMapper(
    private val context: Context,
    private val updaterController: UpdaterController,
    private val streamUpdatesEnabled: Boolean,
) {

    fun map(update: Update, networkState: NetworkState): UpdateItemState {
        val state = UpdateOperationState.from(updaterController, update)
        val canStreamUpdate = InstallUtils.canStreamUpdate(
            update,
            streamUpdatesEnabled && !updaterController.isStreamingFallback(update.downloadId),
        )

        val progress = when {
            state.isDownloading -> {
                if (update.status == UpdateStatus.STARTING) {
                    ProgressState.Indeterminate(
                        caption = context.getString(R.string.download_starting_notification),
                    )
                } else {
                    val eta = update.eta.takeIf { it > 0 }
                        ?.let { StringUtil.formatETA(context, it * 1000).toString() }
                        ?: ""
                    val caption = listOf(downloadedSize(update), eta)
                        .filter { it.isNotEmpty() }
                        .joinToString(" • ")
                    ProgressState.Determinate(
                        percent = update.progress.toFloat(),
                        caption = caption,
                    )
                }
            }

            state.isDownloadPaused -> ProgressState.Determinate(
                percent = update.progress.toFloat(),
                caption = downloadedSize(update),
                isPaused = true,
            )

            state.isVerifying -> ProgressState.Indeterminate(
                caption = context.getString(R.string.list_verifying_update),
            )

            state.isPreparingInstall -> ProgressState.Indeterminate(
                caption = context.getString(R.string.preparing_update_title),
            )

            state.phase == UpdateOperationPhase.INSTALLING_RECOVERY -> ProgressState.Indeterminate(
                caption = context.getString(R.string.dialog_prepare_zip_message),
            )

            state.phase == UpdateOperationPhase.INSTALLATION_SUSPENDED -> ProgressState.Determinate(
                percent = update.installProgress.toFloat(),
                caption = context.getString(
                    R.string.installation_paused_progress_caption,
                    formatPercent(update.installProgress),
                ),
                isPaused = true,
            )

            state.isInstallingVerifying -> if (update.installProgress > 0) {
                ProgressState.Determinate(
                    percent = update.installProgress.toFloat(),
                    caption = context.getString(
                        R.string.verifying_progress_caption,
                        formatPercent(update.installProgress),
                    ),
                )
            } else {
                ProgressState.Indeterminate(
                    caption = context.getString(R.string.list_verifying_update),
                )
            }

            state.isFinalizing -> if (update.installProgress > 0) {
                ProgressState.Determinate(
                    percent = update.installProgress.toFloat(),
                    caption = context.getString(
                        R.string.finalizing_progress_caption,
                        formatPercent(update.installProgress),
                    ),
                )
            } else {
                ProgressState.Indeterminate(
                    caption = context.getString(R.string.finalizing_package),
                )
            }

            state.isInstalling -> {
                val streaming = !state.isFullyDownloaded
                if (update.installProgress > 0) {
                    ProgressState.Determinate(
                        percent = update.installProgress.toFloat(),
                        caption = context.getString(
                            if (streaming) {
                                R.string.streaming_progress_caption
                            } else {
                                R.string.installing_progress_caption
                            },
                            formatPercent(update.installProgress),
                        ),
                    )
                } else {
                    ProgressState.Indeterminate(
                        caption = context.getString(
                            if (streaming) {
                                R.string.downloading_installing_caption
                            } else {
                                R.string.installing_update
                            },
                        ),
                    )
                }
            }

            else -> null
        }

        val buttonActions = when (state.phase) {
            UpdateOperationPhase.DOWNLOADING -> if (update.status == UpdateStatus.STARTING) {
                ActionButtons()
            } else {
                ActionButtons(
                    primary = action(UpdateActionType.PAUSE_DOWNLOAD),
                    secondary = action(UpdateActionType.CANCEL_DOWNLOAD),
                )
            }

            UpdateOperationPhase.DOWNLOAD_PAUSED,
            UpdateOperationPhase.DOWNLOAD_ERROR -> ActionButtons(
                primary = action(
                    type = UpdateActionType.RESUME_DOWNLOAD,
                    enabled = networkState.isOnline,
                ),
                secondary = action(UpdateActionType.CANCEL_DOWNLOAD),
            )

            UpdateOperationPhase.VERIFYING,
            UpdateOperationPhase.PREPARING_INSTALL -> ActionButtons()

            UpdateOperationPhase.VERIFIED -> ActionButtons(
                primary = when {
                    state.requiresManualInstall -> action(
                        type = UpdateActionType.SHOW_INFO,
                    )

                    state.canInstall -> action(
                        type = UpdateActionType.START_INSTALL,
                        enabled = !state.isBusy,
                    )

                    state.canDelete -> action(
                        type = UpdateActionType.DELETE,
                        enabled = !state.isBusy,
                    )

                    else -> action(
                        type = UpdateActionType.SHOW_INFO,
                        enabled = !state.isBusy,
                    )
                },
            )

            UpdateOperationPhase.INSTALLING_RECOVERY -> ActionButtons(
                primary = action(UpdateActionType.CANCEL_INSTALL),
            )

            UpdateOperationPhase.INSTALLING,
            UpdateOperationPhase.INSTALLING_VERIFYING,
            UpdateOperationPhase.FINALIZING -> ActionButtons(
                primary = action(UpdateActionType.PAUSE_INSTALL),
                secondary = action(UpdateActionType.CANCEL_INSTALL),
            )

            UpdateOperationPhase.INSTALLATION_SUSPENDED -> ActionButtons(
                primary = action(UpdateActionType.RESUME_INSTALL),
                secondary = action(UpdateActionType.CANCEL_INSTALL),
            )

            UpdateOperationPhase.WAITING_FOR_REBOOT -> ActionButtons(
                primary = action(UpdateActionType.REBOOT),
            )

            else -> ActionButtons(
                primary = when {
                    state.requiresManualInstall -> action(
                        type = UpdateActionType.SHOW_INFO,
                    )

                    !state.canInstall -> action(
                        type = UpdateActionType.SHOW_INFO,
                        enabled = !state.isBusy,
                    )

                    canStreamUpdate -> action(
                        type = UpdateActionType.START_INSTALL,
                        enabled = networkState.isOnline && !state.isBusy,
                    )

                    else -> action(
                        type = UpdateActionType.START_DOWNLOAD,
                        enabled = networkState.isOnline && update.downloadUrl != null,
                    )
                },
            )
        }
        val actions = UpdateActions(
            primary = buttonActions.primary,
            secondary = buttonActions.secondary,
            overflow = buildList {
                if (state.canExport) {
                    val exportEnabled = state.phase == UpdateOperationPhase.WAITING_FOR_REBOOT ||
                            !state.isBusy
                    add(action(UpdateActionType.EXPORT, enabled = exportEnabled))
                }
                if (state.canDelete) {
                    add(action(type = UpdateActionType.DELETE, enabled = !state.isBusy))
                }
            },
        )
        val isStreamingInstall = canStreamUpdate &&
                buttonActions.primary?.type == UpdateActionType.START_INSTALL
        val requiresDownload = progress == null && !state.isFullyDownloaded &&
                (buttonActions.primary?.type == UpdateActionType.START_DOWNLOAD ||
                        isStreamingInstall)

        return UpdateItemState(
            downloadId = update.downloadId,
            isLocal = state.isFullyDownloaded,
            buildDate = StringUtil.formatBuildDate(context, update.timestamp),
            buildVersion = context.getString(
                R.string.list_build_version,
                update.version,
            ),
            status = state.titleRes?.let { context.getString(it) } ?: "",
            fileSize = Formatter.formatShortFileSize(context, update.fileSize),
            androidUpdateInfo = when {
                update.osSdkLevel > DeviceInfoUtils.sdkLevel ->
                    context.getString(R.string.list_major_android_upgrade)
                update.osSdkLevel == DeviceInfoUtils.sdkLevel ->
                    context.getString(
                        R.string.header_android_version,
                        Build.VERSION.RELEASE_OR_PREVIEW_DISPLAY,
                    )
                else -> ""
            },
            securityUpdate = update.osPatchLevel?.let {
                StringUtil.formatSecurityPatch(context, it)
            } ?: "",
            installNote = when (state.installBlockedReason) {
                InstallUtils.BlockedReason.DOWNGRADE -> R.string.list_downgrade_blocked
                InstallUtils.BlockedReason.VERSION_UNSUPPORTED -> R.string.list_major_upgrade_recovery_install
                InstallUtils.BlockedReason.NONE -> R.string.list_full_install
            },
            progress = progress,
            actions = actions,
            requiresDownload = requiresDownload,
            isStreamingInstall = isStreamingInstall,
        )
    }

    private fun formatPercent(progress: Int): String =
        NumberFormat.getPercentInstance().format(progress / 100f)

    private fun downloadedSize(update: Update): String {
        val downloaded = Formatter.formatShortFileSize(context, update.file?.length() ?: 0L)
        val total = Formatter.formatShortFileSize(context, update.fileSize)

        return context.getString(R.string.list_download_progress_newer, downloaded, total)
    }

    private data class ActionButtons(
        val primary: UpdateAction? = null,
        val secondary: UpdateAction? = null,
    )

    private fun action(
        type: UpdateActionType,
        enabled: Boolean = true,
    ) = UpdateAction(
        type = type,
        enabled = enabled,
    )
}
