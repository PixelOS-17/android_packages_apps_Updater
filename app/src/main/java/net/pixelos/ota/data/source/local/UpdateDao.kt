/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.data.source.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * DAO for the updates table.
 */
@Dao
interface UpdateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertOrReplace(update: UpdateEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertOrReplaceAll(updates: List<UpdateEntity>)

    @Query("DELETE FROM updates WHERE download_id = :downloadId")
    fun delete(downloadId: String)

    @Query("DELETE FROM updates WHERE download_id IN (:downloadIds)")
    fun deleteByIds(downloadIds: List<String>)

    @Transaction
    fun syncUpdates(toUpsert: List<UpdateEntity>, toDeleteIds: List<String>) {
        if (toUpsert.isNotEmpty()) {
            insertOrReplaceAll(toUpsert)
        }
        if (toDeleteIds.isNotEmpty()) {
            deleteByIds(toDeleteIds)
        }
    }

    @Query("UPDATE updates SET status = :status WHERE download_id = :downloadId")
    fun changeStatus(downloadId: String, status: Int)

    @Query("SELECT * FROM updates ORDER BY timestamp DESC")
    fun getUpdates(): List<UpdateEntity>

    @Query("SELECT * FROM updates ORDER BY timestamp DESC")
    fun observeUpdates(): Flow<List<UpdateEntity>>
}
