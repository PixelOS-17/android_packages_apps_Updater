/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.data.source.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import net.pixelos.ota.data.Update
import net.pixelos.ota.data.UpdateStatus

class UpdatesLocalDataSource(private val updateDao: UpdateDao) {
    fun getUpdates(): List<Update> = updateDao.getUpdates().map { it.toUpdate() }

    fun observeUpdates(): Flow<List<Update>> =
        updateDao.observeUpdates().map { it.map(UpdateEntity::toUpdate) }

    fun addUpdate(update: Update) {
        updateDao.insertOrReplace(update.toEntity())
    }

    fun removeUpdate(downloadId: String) = updateDao.delete(downloadId)

    fun syncUpdates(toUpsert: List<Update>, toDeleteIds: List<String>) {
        updateDao.syncUpdates(toUpsert.map(Update::toEntity), toDeleteIds)
    }

    fun changeStatus(downloadId: String, status: UpdateStatus) =
        updateDao.changeStatus(downloadId, status.persistentStatus)
}
