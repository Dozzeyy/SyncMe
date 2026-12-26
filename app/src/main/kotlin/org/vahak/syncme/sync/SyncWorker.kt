/*
 * SyncMe
 * Copyright (C) 2026 Bhuvan (app.upstream242@passmail.com)
 * SPDX-License-Identifier: GPL-3.0-or-later

 This program is free software; you can redistribute it and/or modify
 it under the terms of the GNU General Public License as published by
 the Free Software Foundation; either version 3 of the License, or
 (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.
 */

package org.vahak.syncme.sync

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import org.vahak.syncme.SyncMeApplication
import org.vahak.syncme.backup.LocalExporter
import org.vahak.syncme.crypto.CredentialMigrationManager
import org.vahak.syncme.crypto.SecureStorage
import org.vahak.syncme.crypto.StorageResult
import org.vahak.syncme.data.AppDatabase
import org.vahak.syncme.data.SyncLog
import org.vahak.syncme.data.SyncTask
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val database: AppDatabase,
    private val webDavClient: WebDavClient,
    private val localExporter: LocalExporter,
    private val secureStorage: SecureStorage,
    private val credentialMigrationManager: CredentialMigrationManager
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getLong("task_id", -1L)
        if (taskId == -1L) return Result.failure()

        
        return SyncRunLock.runIfIdle(taskId) { runTask(taskId) } ?: Result.success()
    }

    private suspend fun runTask(taskId: Long): Result {
        val taskDao = database.syncTaskDao()
        val configDao = database.webDavConfigDao()
        val logDao = database.syncLogDao()
        val syncedFileStateDao = database.syncedFileStateDao()

        val task = taskDao.getById(taskId) ?: return Result.failure()
        val nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))

        val passphraseRes = if (task.isEncrypted) secureStorage.getTaskPassphraseResult(task.id) else null
        val passphrase = when (passphraseRes) {
            null -> null
            is StorageResult.Success -> passphraseRes.data
            is StorageResult.MissingSecret -> {
                val errorMsg = "Encryption is enabled, but passphrase is missing."
                taskDao.update(task.copy(lastSyncStatus = SyncTask.STATUS_FAILED, lastSyncError = errorMsg))
                logDao.insert(SyncLog(taskId = task.id, timestamp = nowStr, status = SyncTask.STATUS_FAILED, message = errorMsg))
                sendNotification(task.id, "SyncMe: ${task.name} Failed", errorMsg, isError = true)
                return Result.failure()
            }
            is StorageResult.StorageUnavailable -> {
                val errorMsg = "Encryption is enabled, but Android KeyStore is unavailable on this device."
                taskDao.update(task.copy(lastSyncStatus = SyncTask.STATUS_FAILED, lastSyncError = errorMsg))
                logDao.insert(SyncLog(taskId = task.id, timestamp = nowStr, status = SyncTask.STATUS_FAILED, message = errorMsg))
                sendNotification(task.id, "SyncMe: ${task.name} Failed", errorMsg, isError = true)
                return Result.failure()
            }
        }

        taskDao.update(task.copy(lastSyncStatus = SyncTask.STATUS_IN_PROGRESS))

        try {
            val uri = Uri.parse(task.localUri)
            applicationContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {}

        val syncResult = if (task.isLocalToDevice) {
            localExporter.restoreDeviceDataFromLocal(
                context = applicationContext,
                task = task,
                passphrase = passphrase
            )
        } else if (task.destinationMode == SyncTask.DESTINATION_LOCAL) {
            localExporter.exportToLocalFolder(
                context = applicationContext,
                task = task,
                passphrase = passphrase
            )
        } else {
            val webDavId = task.webDavConfigId ?: return Result.failure()
            val rawConfig = configDao.getById(webDavId)
                ?: return Result.failure()
            
            val securePasswordRes = credentialMigrationManager.getWebDavPasswordResult(rawConfig.id)
            if (securePasswordRes !is StorageResult.Success) {
                val errorMsg = "WebDAV password missing or secure storage error. Please re-enter your password in WebDAV Settings."
                taskDao.update(task.copy(lastSyncStatus = SyncTask.STATUS_FAILED, lastSyncError = errorMsg))
                logDao.insert(SyncLog(taskId = task.id, timestamp = nowStr, status = SyncTask.STATUS_FAILED, message = errorMsg))
                sendNotification(task.id, "SyncMe: ${task.name} Failed", errorMsg, isError = true)
                return Result.failure()
            }
            val config = rawConfig.copy(password = securePasswordRes.data)

            when {
                task.isRemoteToDevice -> {
                    webDavClient.restoreDeviceDataFromRemote(
                        context = applicationContext,
                        config = config,
                        taskId = task.id,
                        sourceType = task.sourceType,
                        isEncrypted = task.isEncrypted,
                        passphrase = passphrase,
                        syncedFileStateDao = syncedFileStateDao
                    )
                }
                task.syncDirection == SyncTask.DIRECTION_REMOTE_TO_LOCAL -> {
                    webDavClient.downloadRemoteToLocalFolder(
                        context = applicationContext,
                        config = config,
                        taskId = task.id,
                        folderUriStr = task.localUri,
                        isEncrypted = task.isEncrypted,
                        passphrase = passphrase,
                        syncedFileStateDao = syncedFileStateDao,
                        task = task
                    )
                }
                task.sourceType == SyncTask.SOURCE_CONTACTS ||
                task.sourceType == SyncTask.SOURCE_MESSAGES ||
                task.sourceType == SyncTask.SOURCE_CALL_LOGS -> {
                    webDavClient.syncDeviceDataBackup(
                        context = applicationContext,
                        config = config,
                        taskId = task.id,
                        sourceType = task.sourceType,
                        isEncrypted = task.isEncrypted,
                        passphrase = passphrase
                    )
                }
                task.isSingleFile -> {
                    webDavClient.syncSingleFile(
                        context = applicationContext,
                        config = config,
                        taskId = task.id,
                        fileUriStr = task.localUri,
                        isEncrypted = task.isEncrypted,
                        passphrase = passphrase,
                        syncedFileStateDao = syncedFileStateDao,
                        task = task
                    )
                }
                task.syncDirection == SyncTask.DIRECTION_BIDIRECTIONAL -> {
                    webDavClient.bidirectionalSyncWebDav(
                        context = applicationContext,
                        config = config,
                        task = task,
                        passphrase = passphrase,
                        syncedFileStateDao = syncedFileStateDao
                    )
                }
                else -> {
                    webDavClient.syncFolder(
                        context = applicationContext,
                        config = config,
                        taskId = task.id,
                        folderUriStr = task.localUri,
                        isEncrypted = task.isEncrypted,
                        passphrase = passphrase,
                        syncedFileStateDao = syncedFileStateDao,
                        task = task
                    )
                }
            }
        }

        return if (syncResult.success) {
            val successMsg = SyncSummary.success(task, syncResult)

            val updatedTask = task.copy(
                lastSyncTime = nowStr,
                lastSyncStatus = SyncSummary.status(syncResult),
                lastSyncError = syncResult.errorMessage?.takeIf { it.isNotBlank() }?.let { sanitizeError(it) }
            )
            taskDao.update(updatedTask)
            logDao.insert(
                SyncLog(
                    taskId = task.id,
                    timestamp = nowStr,
                    status = SyncSummary.status(syncResult),
                    message = successMsg,
                    bytesTransferred = syncResult.totalBytes
                )
            )

            sendNotification(
                taskId = task.id,
                title = if (syncResult.hasErrors) "SyncMe: ${task.name} completed with errors" else "SyncMe: ${task.name} Successful",
                message = successMsg,
                isError = syncResult.hasErrors
            )
            Result.success()
        } else {
            val errorMsg = sanitizeError(syncResult.errorMessage)
            val updatedTask = task.copy(
                lastSyncTime = nowStr,
                lastSyncStatus = SyncTask.STATUS_FAILED,
                lastSyncError = errorMsg
            )
            taskDao.update(updatedTask)
            logDao.insert(
                SyncLog(
                    taskId = task.id,
                    timestamp = nowStr,
                    status = SyncTask.STATUS_FAILED,
                    message = errorMsg
                )
            )

            sendNotification(
                taskId = task.id,
                title = "SyncMe: ${task.name} Failed",
                message = errorMsg,
                isError = true
            )
            Result.failure()
        }
    }

    private fun sanitizeError(raw: String?): String = org.vahak.syncme.sync.ErrorSanitizer.sanitize(raw)

    private fun sendNotification(taskId: Long, title: String, message: String, isError: Boolean) {
        org.vahak.syncme.sync.SyncNotifier.notify(applicationContext, taskId, title, message, isError)
    }
}
