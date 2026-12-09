/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.updates.state

import net.pixelos.ota.updates.action.UpdateActions

data class UpdateItemState(
    val downloadId: String,
    val buildDate: String,
    val buildVersion: String,
    val fileSize: String,
    val progress: ProgressState?,
    val actions: UpdateActions,
    val requiresDownload: Boolean = false,
    val isStreamingInstall: Boolean = false,
)

sealed interface ProgressState {
    val caption: String

    data class Determinate(
        val percent: Float,
        override val caption: String,
        val isPaused: Boolean = false,
    ) : ProgressState

    data class Indeterminate(
        override val caption: String,
    ) : ProgressState
}
