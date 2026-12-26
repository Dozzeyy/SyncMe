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

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.vahak.syncme.crypto.CryptoEngine
import org.vahak.syncme.crypto.EncryptedMetadata
import org.vahak.syncme.data.SyncTask
import org.vahak.syncme.data.SyncedFileState
import org.vahak.syncme.data.SyncedFileStateDao
import org.vahak.syncme.data.WebDavConfig
import java.io.File
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

data class SyncResult(
    val success: Boolean,
    val filesTransferred: Int,
    val filesSkipped: Int,
    val totalBytes: Long,
    val errorMessage: String? = null,

    val hasErrors: Boolean = false
)

private data class StagedUploadItem(
    
    val stagedFile: File?,
    val plainUri: Uri?,
    val uploadSize: Long,
    val remotePath: String,
    val relativePath: String,
    val originalFileName: String,
    val localLastModified: Long,
    val localSize: Long
)

data class RemoteFileItem(
    val href: String,
    val name: String,
    val isDirectory: Boolean,
    val lastModified: String?,
    val contentLength: Long,
    val relativePath: String = name
)


internal class ParsedListing(val files: List<RemoteFileItem>, val folders: List<RemoteFileItem>, val skipped: Int)

private class RemoteListing(val files: List<RemoteFileItem>, val problems: List<String>)

class CrossOriginUrlException(message: String) : Exception(message)


class WebDavStatusException(message: String) : Exception(message)

@Singleton
class WebDavClient @Inject constructor(
    private val cryptoEngine: CryptoEngine
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.MINUTES) 
        .followRedirects(false)
        .followSslRedirects(false)
        
        .connectionSpecs(listOf(okhttp3.ConnectionSpec.MODERN_TLS))
        .build()

    private fun clientFor(baseUrl: String, pin: String?): OkHttpClient {
        val pins = CertPins.parse(pin)
        if (pins.isEmpty()) return client
        require(CertPins.isValid(pin)) { "Invalid certificate pin format" }
        val host = formatUrl(baseUrl).toHttpUrlOrNull()?.host
            ?: throw IllegalArgumentException("Invalid base WebDAV URL")
        val pinner = okhttp3.CertificatePinner.Builder().apply { pins.forEach { add(host, it) } }.build()
        return client.newBuilder().certificatePinner(pinner).build()
    }

    fun executeWithSafeRedirects(
        baseUrl: String,
        initialRequest: Request,
        maxRedirects: Int = 5,
        pin: String? = null
    ): okhttp3.Response {
        var currentRequest = initialRequest
        var redirectCount = 0
        val http = clientFor(baseUrl, pin)

        while (true) {
            val response = http.newCall(currentRequest).execute()
            if (!response.isRedirect) return response

            redirectCount++
            if (redirectCount > maxRedirects) {
                response.close()
                throw IllegalArgumentException("Too many HTTP redirects (exceeded maximum limit of $maxRedirects)")
            }

            val locationHeader = response.header("Location")
            response.close()

            if (locationHeader.isNullOrBlank()) {
                throw IllegalArgumentException("Redirect response missing Location header")
            }

            val targetUrlStr = resolveListingHref(baseUrl, locationHeader)
            currentRequest = currentRequest.newBuilder()
                .url(targetUrlStr)
                .build()
        }
    }

    fun testConnection(config: WebDavConfig): Result<String> {
        return try {
            val targetUrlStr = resolveWebDavUrl(config.url, "")
            val httpUrl = targetUrlStr.toHttpUrlOrNull() ?: return Result.failure(Exception("Invalid URL format"))

            val request = Request.Builder()
                .url(httpUrl)
                .header("Authorization", Credentials.basic(config.username, config.password))
                .header("User-Agent", "SyncMe-Android")
                .header("Depth", "0")
                .method("PROPFIND", null)
                .build()

            executeWithSafeRedirects(config.url, request, pin = config.certificatePin).use { response ->
                
                when (response.code) {
                    207 -> Result.success("Connection successful!")
                    401, 403 -> Result.failure(WebDavStatusException("Login rejected (HTTP ${response.code}). Check the user name and password."))
                    404 -> Result.failure(WebDavStatusException("Folder not found (HTTP 404). Check the server URL."))
                    405, 501 -> Result.failure(WebDavStatusException("The server does not support WebDAV at this URL (HTTP ${response.code})."))
                    else -> Result.failure(WebDavStatusException("Unexpected answer from the server (HTTP ${response.code})."))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteRemotePath(baseUrl: String, config: WebDavConfig, remotePath: String): Boolean {
        return try {
            val targetUrl = resolveListingHref(baseUrl, remotePath)
            val request = Request.Builder()
                .url(targetUrl)
                .header("Authorization", Credentials.basic(config.username, config.password))
                .header("User-Agent", "SyncMe-Android")
                .delete()
                .build()

            executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
                response.isSuccessful || response.code == 204 || response.code == 404
            }
        } catch (_: Exception) {
            false
        }
    }

    private class NameKeyInfo(val key: SecretKey, val isNewSalt: Boolean)

    
    private fun fetchNameSaltMarker(baseUrl: String, config: WebDavConfig): ByteArray? {
        val request = Request.Builder()
            .url(resolveRemotePath(baseUrl, CryptoEngine.NAME_SALT_MARKER_FILE))
            .header("Authorization", Credentials.basic(config.username, config.password))
            .header("User-Agent", "SyncMe-Android")
            .get()
            .build()
        return executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
            when {
                response.code == 404 -> null
                response.isSuccessful -> {
                    val body = response.body ?: throw IllegalStateException("Empty name salt marker")
                    readBounded(body.byteStream(), 256)
                }
                else -> throw IllegalStateException("Could not read the name salt marker (HTTP ${response.code})")
            }
        }
    }


    private fun resolveNameKey(baseUrl: String, config: WebDavConfig, passphrase: String): NameKeyInfo {
        val markerUrl = resolveRemotePath(baseUrl, CryptoEngine.NAME_SALT_MARKER_FILE)

        fun fetch(): ByteArray? = fetchNameSaltMarker(baseUrl, config)

        fun fromMarker(bytes: ByteArray, isNew: Boolean): NameKeyInfo {
            val salt = cryptoEngine.parseNameSaltMarker(bytes)
                ?: throw IllegalStateException("The name salt marker on the server is invalid")
            return NameKeyInfo(cryptoEngine.deriveNameKey(passphrase, salt), isNew)
        }

        fetch()?.let { return fromMarker(it, false) }

        val markerBytes = cryptoEngine.encodeNameSaltMarker(cryptoEngine.generateSalt())
        val put = Request.Builder()
            .url(markerUrl)
            .header("Authorization", Credentials.basic(config.username, config.password))
            .header("User-Agent", "SyncMe-Android")
            .header("If-None-Match", "*")
            .put(markerBytes.toRequestBody("application/octet-stream".toMediaTypeOrNull()))
            .build()
        val code = executeWithSafeRedirects(baseUrl, put, pin = config.certificatePin).use { it.code }
        return when {
            code in 200..299 -> fromMarker(markerBytes, true)
            code == 412 -> fromMarker(fetch() ?: throw IllegalStateException("Name salt marker vanished"), false)
            else -> throw IllegalStateException("Could not create the name salt marker (HTTP $code)")
        }
    }

    private fun remoteContentMatches(
        baseUrl: String,
        config: WebDavConfig,
        url: String,
        expected: ByteArray,
        passphrase: String?
    ): Boolean {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", Credentials.basic(config.username, config.password))
                .header("User-Agent", "SyncMe-Android")
                .get()
                .build()
            executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                val limit = MAX_TRANSFER_BYTES + 64L * 1024
                if (body.contentLength() > limit) return false
                val remote = readBounded(body.byteStream(), limit)
                val plain = if (passphrase != null) cryptoEngine.DecryptSession(passphrase).decrypt(remote).payloadBytes else remote
                java.security.MessageDigest.isEqual(plain, expected)
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun syncDeviceDataBackup(
        context: Context,
        config: WebDavConfig,
        taskId: Long,
        sourceType: String,
        isEncrypted: Boolean = false,
        passphrase: String? = null,
        onProgress: ((String) -> Unit)? = null
    ): SyncResult {
        if (isEncrypted && passphrase.isNullOrBlank()) {
            return SyncResult(false, 0, 0, 0L, "Encryption is enabled, but the passphrase is unavailable.")
        }

        try {
            val (rawBytes, fileName) = when (sourceType) {
                SyncTask.SOURCE_CONTACTS -> Pair(org.vahak.syncme.backup.ContactsBackupReader.generateContactsVcf(context), "contacts_backup.vcf")
                SyncTask.SOURCE_MESSAGES -> Pair(org.vahak.syncme.backup.SmsBackupReader.generateSmsJson(context), "sms_messages_backup.json")
                SyncTask.SOURCE_CALL_LOGS -> Pair(org.vahak.syncme.backup.CallLogBackupReader.generateCallLogJson(context), "call_logs_backup.json")
                else -> return SyncResult(false, 0, 0, 0L, "Unsupported device backup source type")
            }

            onProgress?.invoke("Generating $fileName...")
            val baseUrl = formatUrl(config.url)

            
            val remoteFileName = if (isEncrypted) {
                cryptoEngine.encryptedName(resolveNameKey(baseUrl, config, passphrase!!).key, fileName)
            } else {
                fileName
            }

            if (remoteContentMatches(baseUrl, config, resolveRemotePath(baseUrl, remoteFileName), rawBytes, if (isEncrypted) passphrase else null)) {
                onProgress?.invoke("$fileName is unchanged; nothing to upload.")
                return SyncResult(true, 0, 1, 0L)
            }

            val uploadBytes = if (isEncrypted) {
                onProgress?.invoke("Encrypting $fileName offline...")
                val metadata = EncryptedMetadata(
                    originalName = fileName,
                    relativePath = fileName,
                    mimeType = if (fileName.endsWith(".vcf")) "text/vcard" else "application/json",
                    fileSize = rawBytes.size.toLong(),
                    lastModified = System.currentTimeMillis()
                )
                cryptoEngine.encryptContainer(passphrase!!, metadata, rawBytes)
            } else {
                rawBytes
            }

            onProgress?.invoke("Uploading $fileName to WebDAV...")
            val targetUrl = resolveRemotePath(baseUrl, remoteFileName)
            val requestBody = uploadBytes.toRequestBody("application/octet-stream".toMediaTypeOrNull())

            var lastErrorMsg = ""
            for (attempt in 1..3) {
                try {
                    val request = Request.Builder()
                        .url(targetUrl)
                        .header("Authorization", Credentials.basic(config.username, config.password))
                        .header("User-Agent", "SyncMe-Android")
                        .put(requestBody)
                        .build()

                    executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
                        if (response.isSuccessful || response.code == 201 || response.code == 204) {
                            return SyncResult(true, 1, 0, uploadBytes.size.toLong())
                        } else {
                            lastErrorMsg = "HTTP ${response.code}"
                            if (response.code == 524 || response.code >= 500) {
                                kotlinx.coroutines.delay(2000L * attempt)
                            }
                        }
                    }
                } catch (_: Exception) {
                    lastErrorMsg = "Network operation failed"
                    kotlinx.coroutines.delay(2000L * attempt)
                }
            }
            return SyncResult(false, 0, 0, 0L, lastErrorMsg)
        } catch (_: Exception) {
            return SyncResult(false, 0, 0, 0L, "Device data backup failed")
        }
    }

    suspend fun restoreDeviceDataFromRemote(
        context: Context,
        config: WebDavConfig,
        taskId: Long,
        sourceType: String,
        isEncrypted: Boolean,
        passphrase: String?,
        syncedFileStateDao: SyncedFileStateDao,
        onProgress: ((String) -> Unit)? = null
    ): SyncResult {
        if (isEncrypted && passphrase.isNullOrBlank()) {
            return SyncResult(false, 0, 0, 0L, "Encryption is enabled, but the passphrase is unavailable.")
        }
        val fileName = org.vahak.syncme.backup.DeviceBackupFiles.fileNameFor(sourceType)
            ?: return SyncResult(false, 0, 0, 0L, "Remote to Device supports contacts, messages and call logs only")
        val coroutineContext = currentCoroutineContext()

        return try {
            val baseUrl = formatUrl(config.url)
            val remoteName = if (isEncrypted) {
                val marker = fetchNameSaltMarker(baseUrl, config)
                    ?: return SyncResult(false, 0, 0, 0L, "No encrypted backup was found on the server (name-salt marker missing)")
                val salt = cryptoEngine.parseNameSaltMarker(marker)
                    ?: return SyncResult(false, 0, 0, 0L, "The name salt marker on the server is invalid")
                cryptoEngine.encryptedName(cryptoEngine.deriveNameKey(passphrase!!, salt), fileName)
            } else fileName

            onProgress?.invoke("Downloading $fileName...")
            val request = Request.Builder()
                .url(resolveRemotePath(baseUrl, remoteName))
                .header("Authorization", Credentials.basic(config.username, config.password))
                .header("User-Agent", "SyncMe-Android")
                .get()
                .build()
            val downloaded: ByteArray = executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
                when {
                    response.code == 404 -> return SyncResult(false, 0, 0, 0L, "No backup of this type was found on the server")
                    !response.isSuccessful -> return SyncResult(false, 0, 0, 0L, "Download failed (HTTP ${response.code})")
                }
                val body = response.body ?: return SyncResult(false, 0, 0, 0L, "Download failed (empty reply)")
                val limit = MAX_DOWNLOAD_BYTES + 64L * 1024
                if (body.contentLength() > limit) return SyncResult(false, 0, 0, 0L, "The backup file is larger than the permitted maximum")
                readBounded(body.byteStream(), limit, body.contentLength())
            }

            var acceptedSourceModified = 0L
            val payload: ByteArray = if (isEncrypted) {
                onProgress?.invoke("Decrypting $fileName offline...")
                val result = try {
                    cryptoEngine.DecryptSession(passphrase!!).decrypt(downloaded)
                } catch (_: Exception) {
                    return SyncResult(false, 0, 0, 0L, "Could not decrypt the backup (wrong passphrase or tampered server data)")
                }
                
                if (result.metadata.relativePath != fileName) {
                    return SyncResult(false, 0, 0, 0L, "The backup on the server does not match the expected file")
                }
                
                val known = syncedFileStateDao.getByPath(taskId, fileName)?.acceptedSourceModified ?: 0L
                if (result.metadata.lastModified < known) {
                    return SyncResult(false, 0, 0, 0L, "The backup on the server is older than the one already restored (possible rollback)")
                }
                acceptedSourceModified = result.metadata.lastModified
                result.payloadBytes
            } else downloaded

            val outcome = org.vahak.syncme.backup.DeviceDataRestorer.restore(
                context = context,
                sourceType = sourceType,
                payload = payload,
                ensureActive = { coroutineContext.ensureActive() },
                onProgress = { onProgress?.invoke(it) }
            )

            if (isEncrypted) {
                val prev = syncedFileStateDao.getByPath(taskId, fileName)
                syncedFileStateDao.insertOrUpdate(
                    SyncedFileState(
                        id = prev?.id ?: 0L,
                        taskId = taskId,
                        relativePath = fileName,
                        lastModified = acceptedSourceModified,
                        fileSize = payload.size.toLong(),
                        remoteLastModified = prev?.remoteLastModified,
                        acceptedSourceModified = maxOf(prev?.acceptedSourceModified ?: 0L, acceptedSourceModified)
                    )
                )
            }
            val note = if (outcome.invalid > 0) "${outcome.invalid} record(s) could not be restored." else null
            SyncResult(true, outcome.inserted, outcome.alreadyPresent, payload.size.toLong(), note, hasErrors = outcome.invalid > 0)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: org.vahak.syncme.backup.RestoreBlockedException) {
            SyncResult(false, 0, 0, 0L, e.message)
        } catch (e: IllegalArgumentException) {
            
            SyncResult(false, 0, 0, 0L, e.message ?: "The backup file is invalid")
        } catch (_: Exception) {
            SyncResult(false, 0, 0, 0L, "Remote to Device restore failed")
        }
    }

    suspend fun syncSingleFile(
        context: Context,
        config: WebDavConfig,
        taskId: Long,
        fileUriStr: String,
        isEncrypted: Boolean = false,
        passphrase: String? = null,
        syncedFileStateDao: SyncedFileStateDao,
        onProgress: ((String) -> Unit)? = null,
        task: SyncTask? = null
    ): SyncResult {
        if (isEncrypted && passphrase.isNullOrBlank()) {
            return SyncResult(false, 0, 0, 0L, "Encryption is enabled, but the passphrase is unavailable.")
        }

        try {
            val uri = Uri.parse(fileUriStr)
            var targetUri = uri
            var fileName = getFileNameFromUri(context, uri)

            
            val treeDoc = try { DocumentFile.fromTreeUri(context, uri) } catch (_: IllegalArgumentException) { null }
            val fileDoc = if (treeDoc != null && treeDoc.exists() && treeDoc.isDirectory) {
                val firstFile = treeDoc.listFiles().firstOrNull { it.isFile }
                    ?: return SyncResult(false, 0, 0, 0L, "No files found in selected folder")
                targetUri = firstFile.uri
                fileName = firstFile.name ?: "synced_file_${System.currentTimeMillis()}"
                firstFile
            } else {
                DocumentFile.fromSingleUri(context, uri)
            }

            if (fileName == null) fileName = "synced_file_${System.currentTimeMillis()}"

            val localLastModified = fileDoc?.lastModified() ?: 0L
            val localSize = fileDoc?.length() ?: 0L
            val relativePath = fileName

            if (task != null && task.shouldExcludeFile(fileName, localSize)) {
                onProgress?.invoke("File '$fileName' is excluded by filter criteria.")
                return SyncResult(true, 0, 1, 0L)
            }

            val baseUrl = formatUrl(config.url)
            val nameKeyInfo = if (isEncrypted) resolveNameKey(baseUrl, config, passphrase!!) else null

            val cachedState = syncedFileStateDao.getByPath(taskId, relativePath)
            
            if (nameKeyInfo?.isNewSalt != true && cachedState != null && localLastModified > 0L && cachedState.lastModified == localLastModified && cachedState.fileSize == localSize) {
                onProgress?.invoke("File '$fileName' is unmodified. Skipping.")
                return SyncResult(true, 0, 1, 0L)
            }

            onProgress?.invoke(if (isEncrypted) "Encrypting $fileName offline..." else "Preparing $fileName...")

            val inputStream = context.contentResolver.openInputStream(targetUri)
                ?: return SyncResult(false, 0, 0, 0L, "Cannot open stream for URI: $targetUri")

            if (localSize > MAX_TRANSFER_BYTES) {
                inputStream.close()
                return SyncResult(false, 0, 0, 0L, "File is larger than the ${MAX_TRANSFER_BYTES / (1024 * 1024)} MB limit")
            }
            val rawBytes = inputStream.use { readBounded(it, MAX_TRANSFER_BYTES, localSize) }

            val (uploadBytes, remoteFileName) = if (isEncrypted) {
                val activePassphrase = passphrase!!
                val metadata = EncryptedMetadata(
                    originalName = fileName,
                    relativePath = relativePath,
                    mimeType = fileDoc?.type ?: "application/octet-stream",
                    fileSize = localSize,
                    lastModified = localLastModified
                )
                val encContainer = cryptoEngine.encryptContainer(activePassphrase, metadata, rawBytes)
                val obfuscatedName = cryptoEngine.encryptedName(nameKeyInfo!!.key, relativePath)
                Pair(encContainer, obfuscatedName)
            } else {
                Pair(rawBytes, fileName)
            }

            onProgress?.invoke("Uploading $fileName to WebDAV...")
            val targetUrl = resolveRemotePath(baseUrl, remoteFileName)
            val requestBody = uploadBytes.toRequestBody("application/octet-stream".toMediaTypeOrNull())

            var lastErrorMsg = ""
            for (attempt in 1..3) {
                try {
                    val request = Request.Builder()
                        .url(targetUrl)
                        .header("Authorization", Credentials.basic(config.username, config.password))
                        .header("User-Agent", "SyncMe-Android")
                        .put(requestBody)
                        .build()

                    executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
                        if (response.isSuccessful || response.code == 201 || response.code == 204) {
                            syncedFileStateDao.insertOrUpdate(
                                SyncedFileState(
                                    taskId = taskId,
                                    relativePath = relativePath,
                                    lastModified = localLastModified,
                                    fileSize = localSize,
                                    acceptedSourceModified = maxOf(cachedState?.acceptedSourceModified ?: 0L, localLastModified)
                                )
                            )
                            return SyncResult(true, 1, 0, uploadBytes.size.toLong())
                        } else {
                            lastErrorMsg = "HTTP ${response.code}"
                            if (response.code == 524 || response.code >= 500) {
                                kotlinx.coroutines.delay(2000L * attempt)
                            }
                        }
                    }
                } catch (_: Exception) {
                    lastErrorMsg = "Network operation failed"
                    kotlinx.coroutines.delay(2000L * attempt)
                }
            }
            return SyncResult(false, 0, 0, 0L, lastErrorMsg)
        } catch (_: Exception) {
            return SyncResult(false, 0, 0, 0L, "File upload failed")
        }
    }

    suspend fun syncFolder(
        context: Context,
        config: WebDavConfig,
        taskId: Long,
        folderUriStr: String,
        isEncrypted: Boolean = false,
        passphrase: String? = null,
        syncedFileStateDao: SyncedFileStateDao,
        onProgress: ((currentFile: Int, totalFiles: Int, fileName: String) -> Unit)? = null,
        task: SyncTask? = null,
        
        checkRemoteChanges: Boolean = false
    ): SyncResult {
        if (isEncrypted && passphrase.isNullOrBlank()) {
            return SyncResult(false, 0, 0, 0L, "Encryption is enabled, but the passphrase is unavailable.")
        }

        val stagingDir = File(context.cacheDir, "enc_staging_folder_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val treeUri = Uri.parse(folderUriStr)
            val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
                ?: return SyncResult(false, 0, 0, 0L, "Invalid folder URI or access permission revoked")

            if (!rootDoc.exists() || !rootDoc.isDirectory) {
                return SyncResult(false, 0, 0, 0L, "Selected path is not a valid directory")
            }

            val allFiles = mutableListOf<Pair<DocumentFile, String>>()
            
            var unreadableEntries = 0

            fun scanTree(docDir: DocumentFile, relativePath: String) {
                val children = docDir.listFiles()
                for (child in children) {
                    val childName = child.name
                    if (childName.isNullOrEmpty()) {
                        unreadableEntries++
                        continue
                    }
                    val childPath = if (relativePath.isEmpty()) childName else "$relativePath/$childName"
                    if (child.isDirectory) {
                        scanTree(child, childPath)
                    } else if (child.isFile) {
                        allFiles.add(Pair(child, childPath))
                    } else {
                        unreadableEntries++
                    }
                }
            }

            onProgress?.invoke(0, 0, "Scanning local files...")
            scanTree(rootDoc, "")

            val totalFiles = allFiles.size
            val baseUrl = formatUrl(config.url)
            val allStates = syncedFileStateDao.getForTask(taskId).associateBy { it.relativePath }

            val nameKeyInfo: NameKeyInfo? = if (isEncrypted) {
                onProgress?.invoke(0, totalFiles, "Deriving file-name key offline...")
                resolveNameKey(baseUrl, config, passphrase!!)
            } else null
            
            val existingStatesMap = if (nameKeyInfo?.isNewSalt == true) emptyMap() else allStates

            val sessionSalt = if (isEncrypted) cryptoEngine.generateSalt() else null
            val sessionKey: SecretKey? = if (isEncrypted && sessionSalt != null) {
                onProgress?.invoke(0, totalFiles, "Deriving encryption key offline...")
                cryptoEngine.deriveKey(passphrase!!, sessionSalt)
            } else null
            val nameKey: SecretKey? = nameKeyInfo?.key

            val remoteByName: Map<String, RemoteFileItem>? = if (checkRemoteChanges) {
                onProgress?.invoke(0, totalFiles, "Checking for changes on the server...")
                var listFailure: String? = null
                val listing = listRemoteFilesOrNull(baseUrl, config, recursive = !isEncrypted) { listFailure = it }
                if (listing == null || listing.problems.isNotEmpty()) {
                    val reason = listFailure ?: listing?.problems?.firstOrNull()
                    return SyncResult(false, 0, 0, 0L, "Nothing was uploaded: the server folder could not be checked for newer files" + (reason?.let { " ($it)." } ?: "."))
                }
                listing.files.associateBy { it.relativePath }
            } else null

            val stagedItems = mutableListOf<StagedUploadItem>()
            val errors = mutableListOf<String>()
            if (unreadableEntries > 0) errors.add("$unreadableEntries local item(s) could not be read")
            var filesSkipped = 0
            var skippedUnmodified = 0
            var skippedFiltered = 0

            for ((index, item) in allFiles.withIndex()) {
                val (childDoc, relativePath) = item
                val currentNum = index + 1
                val fileName = childDoc.name ?: "unnamed"

                val localLastModified = childDoc.lastModified()
                val localSize = childDoc.length()

                if (task != null && task.shouldExcludeFile(fileName, localSize)) {
                    filesSkipped++
                    skippedFiltered++
                    onProgress?.invoke(currentNum, totalFiles, "$fileName [Skipped - Filtered]")
                    continue
                }

                val cachedState = existingStatesMap[relativePath]

                if (cachedState != null && localLastModified > 0L && cachedState.lastModified == localLastModified && cachedState.fileSize == localSize) {
                    filesSkipped++
                    skippedUnmodified++
                    onProgress?.invoke(currentNum, totalFiles, "$fileName [Skipped - Unmodified]")
                    continue
                }

                if (remoteByName != null) {
                    val remoteName = if (isEncrypted) cryptoEngine.encryptedName(nameKey!!, relativePath) else relativePath
                    val remoteItem = remoteByName[remoteName]
                    if (remoteItem != null && TwoWayConflicts.leaveToDownload(cachedState, remoteItem.lastModified, task?.conflictStrategy ?: SyncTask.STRATEGY_KEEP_BOTH)) {
                        filesSkipped++
                        onProgress?.invoke(currentNum, totalFiles, "$fileName [Changed on the server too]")
                        continue
                    }
                }

                onProgress?.invoke(currentNum, totalFiles, if (isEncrypted) "Encrypting offline ($currentNum/$totalFiles): $fileName" else "Preparing ($currentNum/$totalFiles): $fileName")

                
                if (localSize > MAX_TRANSFER_BYTES) {
                    errors.add("$fileName (larger than the ${MAX_TRANSFER_BYTES / (1024 * 1024)} MB limit)")
                    continue
                }
                try {
                    if (isEncrypted && sessionKey != null && sessionSalt != null) {
                        val inputStream = context.contentResolver.openInputStream(childDoc.uri)
                        if (inputStream != null) {
                            val rawBytes = inputStream.use { readBounded(it, MAX_TRANSFER_BYTES, localSize) }
                            val metadata = EncryptedMetadata(
                                originalName = fileName,
                                relativePath = relativePath,
                                mimeType = childDoc.type ?: "application/octet-stream",
                                fileSize = localSize,
                                lastModified = localLastModified
                            )
                            val encContainer = cryptoEngine.encryptContainerWithKey(sessionKey, sessionSalt, metadata, rawBytes)
                            val obfuscatedName = cryptoEngine.encryptedName(nameKey!!, relativePath)
                            val tmpFile = File(stagingDir, "stage_$currentNum.enc").apply { writeBytes(encContainer) }
                            stagedItems.add(
                                StagedUploadItem(
                                    stagedFile = tmpFile,
                                    plainUri = null,
                                    uploadSize = tmpFile.length(),
                                    remotePath = obfuscatedName,
                                    relativePath = relativePath,
                                    originalFileName = fileName,
                                    localLastModified = localLastModified,
                                    localSize = localSize
                                )
                            )
                        } else {
                            errors.add("$fileName (could not be read)")
                        }
                    } else {
                        stagedItems.add(
                            StagedUploadItem(
                                stagedFile = null,
                                plainUri = childDoc.uri,
                                uploadSize = localSize,
                                remotePath = relativePath,
                                relativePath = relativePath,
                                originalFileName = fileName,
                                localLastModified = localLastModified,
                                localSize = localSize
                            )
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: OutOfMemoryError) {
                    errors.add("$fileName (not enough memory to process it)")
                } catch (_: Exception) {
                    errors.add("$fileName (could not be read or encrypted)")
                }
            }

            var filesUploaded = 0
            var bytesTotal = 0L

            val totalStaged = stagedItems.size
            val createdFolders = mutableSetOf<String>()

            for ((index, stagedItem) in stagedItems.withIndex()) {
                val currentNum = index + 1
                onProgress?.invoke(currentNum, totalStaged, "Uploading ($currentNum/$totalStaged): ${stagedItem.originalFileName}")

                val targetUrl = try {
                    resolveRemotePath(baseUrl, stagedItem.remotePath)
                } catch (_: IllegalArgumentException) {
                    errors.add("${stagedItem.originalFileName} (this name cannot be stored on the server)")
                    continue
                }

                if (!isEncrypted) {
                    val parentPath = stagedItem.relativePath.substringBeforeLast('/', "")
                    if (parentPath.isNotEmpty() && createdFolders.add(parentPath)) {
                        createWebDavDirectory(baseUrl, config, parentPath)
                    }
                }

                val requestBody = if (stagedItem.stagedFile != null) {
                    stagedItem.stagedFile.asRequestBody("application/octet-stream".toMediaTypeOrNull())
                } else {
                    UriRequestBody(context, stagedItem.plainUri!!, stagedItem.uploadSize, "application/octet-stream".toMediaTypeOrNull())
                }

                var uploadSuccess = false
                var lastErrorMsg = ""

                for (attempt in 1..3) {
                    try {
                        val request = Request.Builder()
                            .url(targetUrl)
                            .header("Authorization", Credentials.basic(config.username, config.password))
                            .header("User-Agent", "SyncMe-Android")
                            .put(requestBody)
                            .build()

                        executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin).use { response ->
                            if (response.isSuccessful || response.code == 201 || response.code == 204) {
                                uploadSuccess = true
                                filesUploaded++
                                bytesTotal += stagedItem.uploadSize

                                syncedFileStateDao.insertOrUpdate(
                                    SyncedFileState(
                                        taskId = taskId,
                                        relativePath = stagedItem.relativePath,
                                        lastModified = stagedItem.localLastModified,
                                        fileSize = stagedItem.localSize,
                                        acceptedSourceModified = maxOf(
                                            allStates[stagedItem.relativePath]?.acceptedSourceModified ?: 0L,
                                            stagedItem.localLastModified
                                        )
                                    )
                                )
                            } else {
                                lastErrorMsg = "HTTP ${response.code}"
                                if (response.code == 524 || response.code >= 500) {
                                    kotlinx.coroutines.delay(2000L * attempt)
                                }
                            }
                        }
                        if (uploadSuccess) break
                    } catch (_: Exception) {
                        lastErrorMsg = "Network operation failed"
                        kotlinx.coroutines.delay(2000L * attempt)
                    }
                }

                if (!uploadSuccess) {
                    errors.add("${stagedItem.originalFileName} (upload failed, $lastErrorMsg)")
                }
            }

            
            var cleanupNote: String? = null
            if (task?.isMirrorSync == true) {
                onProgress?.invoke(totalStaged, totalStaged, "Checking for deleted files...")
                
                val states = syncedFileStateDao.getForTask(taskId)
                val orphans = MirrorSafety.uploadedOrphans(
                    task = task,
                    states = states,
                    localPaths = allFiles.mapTo(HashSet()) { it.second },
                    pathsOfOtherTasks = syncedFileStateDao.getPathsOfOtherTasks(taskId, config.url).toSet()
                )
                val skipReason = MirrorSafety.evaluate(
                    sourceCount = allFiles.size,
                    destinationCount = states.count { it.remoteLastModified == null },
                    deleteCount = orphans.size,
                    hadErrors = errors.isNotEmpty()
                )
                if (skipReason != null) {
                    cleanupNote = skipReason
                } else {
                    for (orphan in orphans) {
                        onProgress?.invoke(totalStaged, totalStaged, "Mirror sync: Deleting remote file ${orphan.relativePath}")
                        val remotePath = if (isEncrypted) cryptoEngine.encryptedName(nameKey!!, orphan.relativePath) else orphan.relativePath
                        if (deleteRemoteFile(baseUrl, config, remotePath)) {
                            syncedFileStateDao.deleteByPath(taskId, orphan.relativePath)
                        } else {
                            errors.add("${orphan.relativePath.substringAfterLast('/')} (could not be deleted on the server)")
                        }
                    }
                }
            }

            if (errors.isNotEmpty() && filesUploaded == 0 && filesSkipped == 0) {
                return SyncResult(false, 0, 0, 0L, summarizeErrors(errors))
            } else {
                val errorSummary = listOfNotNull(
                    if (filesUploaded == 0 && allFiles.isNotEmpty()) "No file was uploaded: $skippedUnmodified unchanged since last sync, $skippedFiltered excluded by filters, ${filesSkipped - skippedUnmodified - skippedFiltered} already up to date or kept remote." else null,
                    summarizeErrors(errors),
                    cleanupNote
                ).joinToString(" ").ifEmpty { null }
                return SyncResult(true, filesUploaded, filesSkipped, bytesTotal, errorSummary, hasErrors = errors.isNotEmpty())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return SyncResult(false, 0, 0, 0L, "Directory synchronization failed")
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    suspend fun downloadRemoteToLocalFolder(
        context: Context,
        config: WebDavConfig,
        taskId: Long,
        folderUriStr: String,
        isEncrypted: Boolean = false,
        passphrase: String? = null,
        syncedFileStateDao: SyncedFileStateDao,
        onProgress: ((currentFile: Int, totalFiles: Int, fileName: String) -> Unit)? = null,
        task: SyncTask? = null,
        
        allowLegacyV1: Boolean = false
    ): SyncResult {
        if (isEncrypted && passphrase.isNullOrBlank()) {
            return SyncResult(false, 0, 0, 0L, "Encryption is enabled, but the passphrase is unavailable.")
        }

        return try {
            val rootDoc = DocumentFile.fromTreeUri(context, Uri.parse(folderUriStr))
                ?: return SyncResult(false, 0, 0, 0L, "Invalid destination folder URI")

            val baseUrl = formatUrl(config.url)
            var listFailure: String? = null
            
            val recursive = !isEncrypted && (task == null || task.sourceType == SyncTask.SOURCE_FILES)
            val listing = listRemoteFilesOrNull(baseUrl, config, recursive) { listFailure = it }
                ?: return SyncResult(
                    false, 0, 0, 0L,
                    "Could not list the remote WebDAV folder" + (listFailure?.let { " ($it)." } ?: ".")
                )
            val remoteItems = listing.files
            val decryptSession = if (isEncrypted) cryptoEngine.DecryptSession(passphrase!!, allowLegacyV1 = allowLegacyV1) else null
            var aborted = false

            if (listing.problems.isEmpty() && remoteItems.none { it.name != CryptoEngine.NAME_SALT_MARKER_FILE }) {
                return SyncResult(true, 0, 0, 0L, "Remote WebDAV folder has no files to download (the server listed ${remoteItems.size} item(s), none of them backup content).")
            }

            val strategy = task?.conflictStrategy ?: SyncTask.STRATEGY_KEEP_BOTH
            val existingStatesMap = syncedFileStateDao.getForTask(taskId).associateBy { it.relativePath }
            val statesByRemoteName: Map<String, SyncedFileState> = when {
                !isEncrypted || existingStatesMap.isEmpty() -> existingStatesMap
                else -> {
                    
                    val nameKey = fetchNameSaltMarker(baseUrl, config)
                        ?.let { cryptoEngine.parseNameSaltMarker(it) }
                        ?.let { cryptoEngine.deriveNameKey(passphrase!!, it) }
                    if (nameKey == null) emptyMap()
                    else existingStatesMap.values.associateBy { cryptoEngine.encryptedName(nameKey, it.relativePath) }
                }
            }

            var filesDownloaded = 0
            var filesSkipped = 0
            var conflictsKept = 0
            var bytesTotal = 0L
            var skippedUnmodified = 0
            var skippedFiltered = 0
            val errors = listing.problems.toMutableList()

            val totalRemoteFiles = remoteItems.size
            val downloadedRelativePaths = mutableSetOf<String>()
            
            var cleanupSafe = true

            for ((index, remoteItem) in remoteItems.withIndex()) {
                val currentNum = index + 1
                val remoteLastModHeader = remoteItem.lastModified ?: ""

                
                if (remoteItem.name == CryptoEngine.NAME_SALT_MARKER_FILE) continue

                val excluded = task != null && if (isEncrypted) {
                    task.shouldExcludeFile("", (remoteItem.contentLength - CONTAINER_OVERHEAD_BYTES).coerceAtLeast(0L))
                } else {
                    task.shouldExcludeFile(remoteItem.name, remoteItem.contentLength)
                }
                if (excluded) {
                    filesSkipped++
                    skippedFiltered++
                    if (isEncrypted) cleanupSafe = false else downloadedRelativePaths.add(remoteItem.relativePath)
                    onProgress?.invoke(currentNum, totalRemoteFiles, "${remoteItem.name} [Skipped - Filtered]")
                    continue
                }

                val cachedState = statesByRemoteName[remoteItem.relativePath]
                    ?.takeIf { state -> remoteLastModHeader.isNotEmpty() && state.remoteLastModified == remoteLastModHeader }
                    ?.takeIf { state ->
                        try { findLocalDocument(rootDoc, state.relativePath) != null } catch (_: Exception) { false }
                    }
                if (cachedState != null) {
                    filesSkipped++
                    skippedUnmodified++
                    downloadedRelativePaths.add(cachedState.relativePath)
                    onProgress?.invoke(currentNum, totalRemoteFiles, "${remoteItem.name} [Skipped - Unmodified]")
                    continue
                }

                onProgress?.invoke(currentNum, totalRemoteFiles, "Downloading ${remoteItem.name}...")

                if (!isSameOrigin(baseUrl, remoteItem.href)) {
                    errors.add("${remoteItem.name} (skipped, its address is on another server)")
                    continue
                }

                val fileReq = Request.Builder()
                    .url(remoteItem.href)
                    .header("Authorization", Credentials.basic(config.username, config.password))
                    .header("User-Agent", "SyncMe-Android")
                    .get()
                    .build()

                var acceptedFromRemote = 0L
                val tempDownloadFile = File(context.cacheDir, "temp_dl_${System.currentTimeMillis()}_$index.tmp")
                try {
                    executeWithSafeRedirects(baseUrl, fileReq, pin = config.certificatePin).use { response ->
                        if (response.isSuccessful) {
                            val bytesDownloaded = downloadStreamToFile(response, tempDownloadFile)
                            val downloadedBytes = tempDownloadFile.readBytes()

                            val relPath: String
                            val incomingBytes: ByteArray

                            if (isEncrypted) {
                                onProgress?.invoke(currentNum, totalRemoteFiles, "Decrypting ${remoteItem.name}...")
                                val decryptedResult = decryptSession!!.decrypt(downloadedBytes)
                                val metadata = decryptedResult.metadata

                                if (task != null && task.shouldExcludeFile(metadata.originalName, metadata.fileSize)) {
                                    filesSkipped++
                                    downloadedRelativePaths.add(metadata.relativePath)
                                    return@use
                                }

                                val accepted = existingStatesMap[metadata.relativePath]?.acceptedSourceModified ?: 0L
                                if (metadata.lastModified < accepted) {
                                    errors.add("${metadata.originalName} (rejected, older than the version already synced, possible rollback)")
                                    downloadedRelativePaths.add(metadata.relativePath)
                                    return@use
                                }
                                acceptedFromRemote = metadata.lastModified

                                relPath = metadata.relativePath
                                incomingBytes = decryptedResult.payloadBytes
                            } else {
                                relPath = remoteItem.relativePath
                                incomingBytes = downloadedBytes
                            }

                            
                            val placed = placeIncomingFile(
                                context, rootDoc, relPath, incomingBytes, existingStatesMap[relPath], strategy
                            )
                            downloadedRelativePaths.add(relPath)

                            when (placed.outcome) {
                                PlaceOutcome.WRITTEN -> {
                                    filesDownloaded++
                                    bytesTotal += bytesDownloaded
                                }
                                PlaceOutcome.UNCHANGED -> filesSkipped++
                                PlaceOutcome.KEPT_LOCAL -> {
                                    filesSkipped++
                                    conflictsKept++
                                }
                                PlaceOutcome.KEPT_BOTH -> {
                                    filesDownloaded++
                                    bytesTotal += bytesDownloaded
                                    conflictsKept++
                                }
                            }

                            syncedFileStateDao.insertOrUpdate(
                                SyncedFileState(
                                    taskId = taskId,
                                    relativePath = relPath,
                                    lastModified = placed.stateLastModified,
                                    fileSize = placed.stateFileSize,
                                    remoteLastModified = remoteLastModHeader,
                                    acceptedSourceModified = maxOf(existingStatesMap[relPath]?.acceptedSourceModified ?: 0L, acceptedFromRemote)
                                )
                            )
                        } else {
                            errors.add("${remoteItem.name} (download failed, HTTP ${response.code})")
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    errors.add("Stopped: too many files failed authentication (wrong passphrase or tampered server data)")
                    aborted = true
                } catch (_: Exception) {
                    errors.add("${remoteItem.name} (could not be downloaded or saved)")
                } finally {
                    
                    if (isEncrypted) tempDownloadFile.delete() else StagingFiles.secureDelete(tempDownloadFile)
                }
                if (aborted) break
            }

            
            var cleanupNote: String? = null
            if (task?.isMirrorSync == true) {
                if (!cleanupSafe || aborted || errors.isNotEmpty()) {
                    cleanupNote = "Mirror cleanup skipped: some remote files could not be checked or downloaded."
                } else {
                    onProgress?.invoke(totalRemoteFiles, totalRemoteFiles, "Checking for deleted files...")
                    val states = syncedFileStateDao.getForTask(taskId)
                    val orphans = MirrorSafety.downloadedOrphans(task, states, downloadedRelativePaths).mapNotNull { state ->
                        val doc = try { findLocalDocument(rootDoc, state.relativePath) } catch (_: Exception) { null }
                        when {
                            doc == null -> { syncedFileStateDao.deleteByPath(taskId, state.relativePath); null }
                            
                            doc.lastModified() != state.lastModified || doc.length() != state.fileSize -> null
                            else -> state to doc
                        }
                    }
                    val skipReason = MirrorSafety.evaluate(
                        sourceCount = totalRemoteFiles,
                        destinationCount = states.count { it.remoteLastModified != null },
                        deleteCount = orphans.size,
                        hadErrors = false
                    )
                    if (skipReason != null) {
                        cleanupNote = skipReason
                    } else {
                        for ((state, doc) in orphans) {
                            val name = state.relativePath.substringAfterLast('/')
                            onProgress?.invoke(totalRemoteFiles, totalRemoteFiles, "Mirror sync: Deleting local file $name")
                            val deleted = try { doc.delete() } catch (_: Exception) { false }
                            if (deleted) syncedFileStateDao.deleteByPath(taskId, state.relativePath)
                            else errors.add("$name (could not be deleted on this device)")
                        }
                    }
                }
            }

            if (errors.isNotEmpty() && filesDownloaded == 0 && filesSkipped == 0) {
                return SyncResult(false, 0, 0, 0L, summarizeErrors(errors))
            } else {
                val errorSummary = listOfNotNull(
                    summarizeErrors(errors),
                    if (conflictsKept > 0) "$conflictsKept local conflict(s) kept (see conflict strategy)." else null,
                    cleanupNote
                ).joinToString(" ").ifEmpty { null }
                return SyncResult(true, filesDownloaded, filesSkipped, bytesTotal, errorSummary, hasErrors = errors.isNotEmpty())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return SyncResult(false, 0, 0, 0L, "Remote download failed")
        }
    }

    suspend fun bidirectionalSyncWebDav(
        context: Context,
        config: WebDavConfig,
        task: SyncTask,
        passphrase: String? = null,
        syncedFileStateDao: SyncedFileStateDao,
        onProgress: ((currentFile: Int, totalFiles: Int, fileName: String) -> Unit)? = null
    ): SyncResult {
        if (task.isEncrypted && passphrase.isNullOrBlank()) {
            return SyncResult(false, 0, 0, 0L, "Encryption is enabled, but the passphrase is unavailable.")
        }

        
        val safeTask = task.copy(isMirrorSync = false)

        return try {
            val uploadRes = syncFolder(
                context = context,
                config = config,
                taskId = task.id,
                folderUriStr = task.localUri,
                isEncrypted = task.isEncrypted,
                passphrase = passphrase,
                syncedFileStateDao = syncedFileStateDao,
                onProgress = onProgress,
                task = safeTask,
                checkRemoteChanges = true
            )

            val downloadRes = downloadRemoteToLocalFolder(
                context = context,
                config = config,
                taskId = task.id,
                folderUriStr = task.localUri,
                isEncrypted = task.isEncrypted,
                passphrase = passphrase,
                syncedFileStateDao = syncedFileStateDao,
                onProgress = onProgress,
                task = safeTask
            )

            SyncResult(
                success = uploadRes.success && downloadRes.success,
                filesTransferred = uploadRes.filesTransferred + downloadRes.filesTransferred,
                filesSkipped = uploadRes.filesSkipped + downloadRes.filesSkipped,
                totalBytes = uploadRes.totalBytes + downloadRes.totalBytes,
                errorMessage = listOfNotNull(uploadRes.errorMessage, downloadRes.errorMessage).joinToString("; ").ifEmpty { null },
                hasErrors = uploadRes.hasErrors || downloadRes.hasErrors
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncResult(false, 0, 0, 0L, "Bidirectional sync failed.")
        }
    }



    private suspend fun listRemoteFilesOrNull(
        baseUrl: String,
        config: WebDavConfig,
        recursive: Boolean,
        onFailure: (String) -> Unit = {}
    ): RemoteListing? {
        val coroutineContext = currentCoroutineContext()
        val files = LinkedHashMap<String, RemoteFileItem>()
        val problems = mutableListOf<String>()
        val seenFolders = hashSetOf("")
        val queue = ArrayDeque<String>().apply { add("") }
        var unsafeEntries = 0

        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val folder = queue.removeFirst()
            var failure: String? = null
            val listing = listRemoteFolderOrNull(baseUrl, config, folder) { failure = it }
            if (listing == null) {
                if (folder.isEmpty()) {
                    onFailure(failure ?: "unknown error")
                    return null
                }
                problems.add("Folder $folder could not be listed" + (failure?.let { " ($it)" } ?: ""))
                continue
            }
            unsafeEntries += listing.skipped
            listing.files.forEach { files[it.relativePath] = it }
            if (files.size > MAX_LISTING_ITEMS) {
                onFailure("more than $MAX_LISTING_ITEMS files")
                return null
            }
            if (!recursive) break
            for (sub in listing.folders) {
                if (!seenFolders.add(sub.relativePath)) continue
                if (sub.relativePath.count { it == '/' } >= MAX_FOLDER_DEPTH || seenFolders.size > MAX_LISTING_FOLDERS) {
                    onFailure("too many or too deeply nested folders")
                    return null
                }
                queue.add(sub.relativePath)
            }
        }
        if (unsafeEntries > 0) problems.add("$unsafeEntries item(s) on the server have an unsafe name")
        return RemoteListing(files.values.toList(), problems)
    }

    private fun listRemoteFolderOrNull(
        baseUrl: String,
        config: WebDavConfig,
        folder: String,
        onFailure: (String) -> Unit
    ): ParsedListing? {
        return try {
            propfind(baseUrl, config, if (folder.isEmpty()) formatUrl(baseUrl) else resolveRemotePath(baseUrl, folder) + "/", "1").use { response ->
                if (response.isSuccessful || response.code == 207) {
                    val body = response.body
                    if (body == null) {
                        onFailure("empty reply from server"); return@use null
                    }
                    if (body.contentLength() > MAX_PROPFIND_BYTES) {
                        onFailure("folder listing is too large"); return@use null
                    }
                    parsePropfind(String(readBounded(body.byteStream(), MAX_PROPFIND_BYTES), Charsets.UTF_8), baseUrl)
                } else {
                    onFailure("server answered HTTP ${response.code}")
                    null
                }
            }
        } catch (e: CrossOriginUrlException) {
            onFailure("a listed item points outside the configured WebDAV folder")
            null
        } catch (e: Exception) {
            onFailure("${e.javaClass.simpleName}: ${(e.message ?: "").take(120)}")
            null
        }
    }

    private fun propfind(baseUrl: String, config: WebDavConfig, url: String, depth: String): okhttp3.Response {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", Credentials.basic(config.username, config.password))
            .header("User-Agent", "SyncMe-Android")
            .header("Depth", depth)
            .method("PROPFIND", null)
            .build()
        return executeWithSafeRedirects(baseUrl, request, pin = config.certificatePin)
    }


    private fun deleteRemoteFile(baseUrl: String, config: WebDavConfig, remotePath: String): Boolean {
        return try {
            val url = resolveRemotePath(baseUrl, remotePath)
            val exists = propfind(baseUrl, config, url, "0").use { response ->
                when {
                    response.code == 404 -> false
                    !response.isSuccessful -> return false
                    else -> {
                        val body = response.body ?: return false
                        val listing = parsePropfind(String(readBounded(body.byteStream(), MAX_PROPFIND_BYTES), Charsets.UTF_8), baseUrl)
                        if (listing.folders.isNotEmpty() || listing.files.none { it.relativePath == remotePath }) return false
                        true
                    }
                }
            }
            !exists || deleteRemotePath(baseUrl, config, url)
        } catch (_: Exception) {
            false
        }
    }

    fun parsePropfindXml(xml: String, baseUrl: String): List<RemoteFileItem> = parsePropfind(xml, baseUrl).files

    internal fun parsePropfind(xml: String, baseUrl: String): ParsedListing {
        if (xml.length > MAX_PROPFIND_BYTES) {
            throw IllegalArgumentException("Oversized WebDAV XML response (${xml.length} bytes)")
        }

        val files = mutableListOf<RemoteFileItem>()
        val folders = mutableListOf<RemoteFileItem>()
        var skipped = 0
        val cleanBase = formatUrl(baseUrl)
        val baseDepth = cleanBase.toHttpUrlOrNull()?.pathSegments?.count { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Invalid base WebDAV URL")

        if (DOCTYPE_OR_ENTITY_REGEX.containsMatchIn(xml)) {
            throw IllegalArgumentException("DOCTYPE/ENTITY declarations are not allowed in WebDAV XML")
        }

        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true

        fun tryHarden(block: () -> Unit) {
            try { block() } catch (_: Exception) { /* feature unsupported on this parser; the DOCTYPE guard above still holds */ }
        }
        tryHarden { dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        tryHarden { dbf.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        tryHarden { dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        tryHarden { dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        tryHarden { dbf.isXIncludeAware = false }
        tryHarden { dbf.setExpandEntityReferences(false) }

        try {
            val db = dbf.newDocumentBuilder()
            val doc = db.parse(org.xml.sax.InputSource(StringReader(xml)))

            val responseList = doc.getElementsByTagNameNS("*", "response")
            for (i in 0 until responseList.length) {
                val respNode = responseList.item(i) as? org.w3c.dom.Element ?: continue

                val collections = respNode.getElementsByTagNameNS("*", "collection")
                val isFolder = collections.length > 0

                val hrefList = respNode.getElementsByTagNameNS("*", "href")
                if (hrefList.length == 0) continue
                val rawHref = hrefList.item(0).textContent?.trim() ?: continue

                val lastModList = respNode.getElementsByTagNameNS("*", "getlastmodified")
                val lastMod = if (lastModList.length > 0) lastModList.item(0).textContent?.trim() else null

                val lenList = respNode.getElementsByTagNameNS("*", "getcontentlength")
                val contentLen = if (lenList.length > 0) lenList.item(0).textContent?.trim()?.toLongOrNull() ?: 0L else 0L

                
                val fullHref = try {
                    resolveListingHref(cleanBase, rawHref)
                } catch (e: CrossOriginUrlException) {
                    throw e
                } catch (_: IllegalArgumentException) {
                    skipped++
                    continue
                }
                val parts = fullHref.toHttpUrlOrNull()?.pathSegments.orEmpty().filter { it.isNotEmpty() }.drop(baseDepth)
                if (parts.isEmpty()) continue
                if (files.size + folders.size >= MAX_LISTING_ITEMS) {
                    throw IllegalArgumentException("Remote folder lists more than $MAX_LISTING_ITEMS files")
                }

                (if (isFolder) folders else files).add(
                    RemoteFileItem(
                        href = fullHref,
                        name = parts.last(),
                        isDirectory = isFolder,
                        lastModified = lastMod,
                        contentLength = contentLen,
                        relativePath = parts.joinToString("/")
                    )
                )
            }
        } catch (e: CrossOriginUrlException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (_: Exception) {
            throw IllegalArgumentException("Malformed WebDAV XML reply")
        }

        return ParsedListing(files, folders, skipped)
    }

    fun isSameOrigin(url1: String, url2: String): Boolean {
        val u1 = url1.toHttpUrlOrNull() ?: return false
        val u2 = url2.toHttpUrlOrNull() ?: return false
        return u1.scheme.equals(u2.scheme, ignoreCase = true) &&
               u1.host.equals(u2.host, ignoreCase = true) &&
               u1.port == u2.port
    }

    fun resolveFullHref(baseUrl: String, href: String): String {
        return resolveWebDavUrl(baseUrl, href)
    }


    fun resolveListingHref(baseUrl: String, href: String): String {
        val cleanBase = formatUrl(baseUrl)
        val baseHttpUrl = cleanBase.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid base WebDAV URL")
        val raw = href.trim()
        if (raw.isEmpty()) return cleanBase
        
        if (DOT_SEGMENT_REGEX.containsMatchIn(raw)) {
            throw IllegalArgumentException("Dot segment in WebDAV href")
        }
        val resolved = (if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw.toHttpUrlOrNull()
            else baseHttpUrl.resolve(raw))
            ?: throw IllegalArgumentException("Malformed WebDAV href")
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) {
            throw IllegalArgumentException("Userinfo in WebDAV URL rejected")
        }
        val resolvedStr = resolved.toString()
        if (!isSameOrigin(cleanBase, resolvedStr)) {
            throw CrossOriginUrlException("Resolved WebDAV URL cross-origin mismatch: $resolvedStr")
        }
        
        val baseSegs = baseHttpUrl.pathSegments.filter { it.isNotEmpty() }
        val targetSegs = resolved.pathSegments.filter { it.isNotEmpty() }
        if (targetSegs.size < baseSegs.size || targetSegs.subList(0, baseSegs.size) != baseSegs) {
            throw CrossOriginUrlException("Resolved WebDAV URL escapes configured WebDAV root directory: $resolvedStr")
        }
        for (segment in resolved.pathSegments) {
            if (segment == "." || segment == ".." || segment.contains('/') || segment.contains('\u0000')) {
                throw IllegalArgumentException("Unsafe path segment in WebDAV href")
            }
        }
        return resolvedStr
    }

    
    internal fun safePathParts(relativePath: String): List<String> {
        val parts = relativePath.split('/').filter { it.isNotEmpty() }
        if (relativePath.startsWith("/") || relativePath.contains('\u0000') || parts.any { it == "." || it == ".." }) {
            throw IllegalArgumentException("Unsafe path rejected")
        }
        return parts
    }

    fun resolveRemotePath(baseUrl: String, relativePath: String): String {
        val base = formatUrl(baseUrl).toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid base WebDAV URL")
        val parts = safePathParts(relativePath)
        require(parts.isNotEmpty()) { "Empty WebDAV path" }
        return base.newBuilder().query(null).fragment(null).apply { parts.forEach { addPathSegment(it) } }.build().toString()
    }

    private fun findLocalDocument(rootDoc: DocumentFile, relativePath: String): DocumentFile? {
        val parts = safePathParts(relativePath)
        if (parts.isEmpty()) return null
        var current: DocumentFile = rootDoc
        for (i in 0 until parts.size - 1) {
            current = current.findFile(parts[i])?.takeIf { it.isDirectory } ?: return null
        }
        return current.findFile(parts.last())?.takeIf { it.isFile }
    }

    private enum class PlaceOutcome { WRITTEN, UNCHANGED, KEPT_LOCAL, KEPT_BOTH }

    
    private data class PlacedFile(val outcome: PlaceOutcome, val stateLastModified: Long, val stateFileSize: Long)

    private fun placeIncomingFile(
        context: Context,
        rootDoc: DocumentFile,
        relativePath: String,
        bytes: ByteArray,
        knownState: SyncedFileState?,
        strategy: String
    ): PlacedFile {
        val existing = findLocalDocument(rootDoc, relativePath)
        if (existing == null) {
            val created = getOrCreateLocalDocument(rootDoc, relativePath)
                ?: throw Exception("Could not create local file")
            writeLocalBytes(context, created, bytes)
            return PlacedFile(PlaceOutcome.WRITTEN, created.lastModified(), created.length())
        }

        val locallyModified = knownState == null ||
            existing.lastModified() != knownState.lastModified ||
            existing.length() != knownState.fileSize

        if (hasSameContent(context, existing, bytes)) {
            return PlacedFile(PlaceOutcome.UNCHANGED, existing.lastModified(), existing.length())
        }

        if (!locallyModified) {
            writeLocalBytes(context, existing, bytes)
            return PlacedFile(PlaceOutcome.WRITTEN, existing.lastModified(), existing.length())
        }

        return when (strategy) {
            SyncTask.STRATEGY_REMOTE_WINS -> {
                writeLocalBytes(context, existing, bytes)
                PlacedFile(PlaceOutcome.WRITTEN, existing.lastModified(), existing.length())
            }
            SyncTask.STRATEGY_LOCAL_WINS -> PlacedFile(PlaceOutcome.KEPT_LOCAL, -1L, -1L)
            else -> {
                val copy = getOrCreateLocalDocument(rootDoc, conflictCopyPath(relativePath))
                    ?: throw Exception("Could not create conflict copy")
                writeLocalBytes(context, copy, bytes)
                PlacedFile(PlaceOutcome.KEPT_BOTH, -1L, -1L)
            }
        }
    }

    private fun writeLocalBytes(context: Context, doc: DocumentFile, bytes: ByteArray) {
        val os = context.contentResolver.openOutputStream(doc.uri, "wt")
            ?: throw Exception("Cannot open local output stream")
        os.use { it.write(bytes) }
    }

    private fun hasSameContent(context: Context, doc: DocumentFile, bytes: ByteArray): Boolean {
        if (doc.length() != bytes.size.toLong()) return false
        val input = context.contentResolver.openInputStream(doc.uri) ?: return false
        return input.use { stream ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (stream.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
            java.security.MessageDigest.isEqual(
                digest.digest(),
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            )
        }
    }

    private fun conflictCopyPath(relativePath: String): String {
        val dir = relativePath.substringBeforeLast('/', "")
        val name = relativePath.substringAfterLast('/')
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) name.substringAfterLast('.') else ""
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val newName = if (ext.isNotEmpty()) "${base}_conflict_$stamp.$ext" else "${base}_conflict_$stamp"
        return if (dir.isEmpty()) newName else "$dir/$newName"
    }

    private fun getOrCreateLocalDocument(rootDoc: DocumentFile, relativePath: String): DocumentFile? {
        val parts = safePathParts(relativePath)
        if (parts.isEmpty()) return null

        var currentDoc = rootDoc

        for (i in 0 until parts.size - 1) {
            val dirName = parts[i]
            var subDir = currentDoc.findFile(dirName)
            if (subDir == null || !subDir.isDirectory) {
                subDir = currentDoc.createDirectory(dirName)
            }
            if (subDir == null) return null
            currentDoc = subDir
        }

        val fileName = parts.last()
        val existing = currentDoc.findFile(fileName)
        if (existing != null && existing.isFile) {
            return existing
        }

        val created = currentDoc.createFile("application/octet-stream", fileName) ?: return null
        if (created.name == fileName) return created
        try { created.delete() } catch (_: Exception) {}
        return null
    }

    private fun createWebDavDirectory(baseUrl: String, config: WebDavConfig, relativePath: String) {
        try {
            val parts = relativePath.split('/').filter { it.isNotEmpty() }
            var currentPath = ""
            for (part in parts) {
                currentPath = if (currentPath.isEmpty()) part else "$currentPath/$part"
                val targetUrl = resolveRemotePath(baseUrl, currentPath)
                val request = Request.Builder()
                    .url(targetUrl)
                    .header("Authorization", Credentials.basic(config.username, config.password))
                    .header("User-Agent", "SyncMe-Android")
                    .method("MKCOL", null)
                    .build()

                clientFor(baseUrl, config.certificatePin).newCall(request).execute().close()
            }
        } catch (_: Exception) {}
    }

    private fun formatUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val url = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> throw IllegalArgumentException("Cleartext HTTP connections are disabled. WebDAV requires HTTPS.")
            else -> "https://$trimmed"
        }
        return if (url.endsWith("/")) url else "$url/"
    }

    fun downloadStreamToFile(response: okhttp3.Response, tempFile: File, maxBytes: Long = MAX_DOWNLOAD_BYTES): Long {
        val body = response.body ?: throw IllegalArgumentException("Response body is null")
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw IllegalArgumentException("Content-Length ($contentLength bytes) exceeds maximum permitted limit ($maxBytes bytes)")
        }

        var totalBytesRead = 0L
        val buffer = ByteArray(64 * 1024)

        try {
            body.byteStream().use { inputStream ->
                tempFile.outputStream().use { outputStream ->
                    var bytesRead: Int
                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        totalBytesRead += bytesRead
                        if (totalBytesRead > maxBytes) {
                            throw IllegalArgumentException("Downloaded data ($totalBytesRead bytes) exceeded maximum permitted limit ($maxBytes bytes)")
                        }
                        outputStream.write(buffer, 0, bytesRead)
                    }
                    outputStream.flush()
                }
            }
            return totalBytesRead
        } catch (e: Exception) {
            StagingFiles.secureDelete(tempFile)
            throw e
        }
    }

    companion object {
        
        const val MAX_TRANSFER_BYTES = 100 * 1024 * 1024L
        const val MAX_DOWNLOAD_BYTES = MAX_TRANSFER_BYTES
        const val MAX_PROPFIND_BYTES = 10 * 1024 * 1024L
        const val MAX_LISTING_ITEMS = 10_000
        private const val MAX_LISTING_FOLDERS = 2_000
        private const val MAX_FOLDER_DEPTH = 32
        private const val CONTAINER_OVERHEAD_BYTES = 64L * 1024

        private fun summarizeErrors(errors: List<String>): String? {
            if (errors.isEmpty()) return null
            val more = if (errors.size > 3) "; and ${errors.size - 3} more" else ""
            return "${errors.size} problem(s): ${errors.take(3).joinToString("; ")}$more."
        }

        
        fun describeConnectionFailure(e: Throwable): String = when (e) {
            is WebDavStatusException -> e.message ?: "Connection failed."
            is CrossOriginUrlException -> "The server redirects to a different address. Enter the final WebDAV URL."
            is java.net.UnknownHostException -> "Server not found. Check the URL and your internet connection."
            is java.net.SocketTimeoutException -> "The server did not answer in time."
            is java.net.ConnectException -> "The server refused the connection. Check the address and port."
            is javax.net.ssl.SSLPeerUnverifiedException -> "The server's certificate does not match its address or your certificate pins."
            is javax.net.ssl.SSLException -> "No secure connection could be made. The server's certificate may be invalid, expired or self-signed."
            is IllegalArgumentException -> ErrorSanitizer.sanitize(e.message ?: "Invalid WebDAV URL.")
            else -> "Connection failed. Check the URL and your internet connection."
        }

        private val DOCTYPE_OR_ENTITY_REGEX = Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE)

        private val DOT_SEGMENT_REGEX = Regex("(?i)(^|/)(\\.|%2e){1,2}(?=/|\\?|#|$)")

        
        val CERT_PIN_REGEX = CertPins.PIN_REGEX


        fun readBounded(input: java.io.InputStream, limit: Long, sizeHint: Long = -1L): ByteArray {
            var buf = ByteArray(if (sizeHint in 1..limit) sizeHint.toInt() else minOf(limit, 64L * 1024).toInt())
            var total = 0
            while (true) {
                if (total == buf.size) {
                    
                    val probe = input.read()
                    if (probe == -1) break
                    if (total.toLong() >= limit) throw IllegalArgumentException("Data exceeds the maximum permitted size ($limit bytes)")
                    buf = buf.copyOf(minOf(limit, buf.size.toLong() * 2).toInt())
                    buf[total++] = probe.toByte()
                    continue
                }
                val n = input.read(buf, total, buf.size - total)
                if (n == -1) break
                total += n
            }
            return if (buf.size == total) buf else buf.copyOf(total)
        }

        fun cleanupStagingDirectories(context: Context) {
            StagingFiles.cleanupStale(context.cacheDir)
        }
    }

    fun resolveWebDavUrl(baseUrl: String, relativePath: String): String {
        val cleanBaseUrl = formatUrl(baseUrl)
        val baseHttpUrl = cleanBaseUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid base WebDAV URL: $baseUrl")

        val rawPath = relativePath.trim()
        if (rawPath.isBlank()) {
            return cleanBaseUrl
        }

        val isAbsoluteUrl = rawPath.startsWith("http://", ignoreCase = true) || rawPath.startsWith("https://", ignoreCase = true)

        val lowerRaw = rawPath.lowercase()
        if (lowerRaw.contains("%2e%2e") || lowerRaw.contains("%2f") || lowerRaw.contains("%5c") || lowerRaw.contains("%00") || lowerRaw.contains("%25")) {
            throw IllegalArgumentException("Encoded path traversal or separator sequence detected in WebDAV URL: $rawPath")
        }

        if (!isAbsoluteUrl && (DOT_SEGMENT_REGEX.containsMatchIn(rawPath) || rawPath.contains("\u0000") || rawPath.contains(":") || rawPath.startsWith("\\"))) {
            throw IllegalArgumentException("Unsafe path component detected in WebDAV URL: $rawPath")
        }

        val resolvedUrl = if (isAbsoluteUrl) {
            rawPath.toHttpUrlOrNull() ?: throw IllegalArgumentException("Malformed absolute WebDAV URL: $rawPath")
        } else if (rawPath.startsWith("/")) {
            baseHttpUrl.newBuilder().encodedPath(rawPath).build()
        } else {
            baseHttpUrl.resolve(rawPath) ?: throw IllegalArgumentException("Failed to resolve WebDAV path: $rawPath")
        }

        if (resolvedUrl.username.isNotEmpty() || resolvedUrl.password.isNotEmpty()) {
            throw IllegalArgumentException("Userinfo in WebDAV URL rejected: $resolvedUrl")
        }

        val resolvedStr = resolvedUrl.toString()
        if (!isSameOrigin(cleanBaseUrl, resolvedStr)) {
            throw CrossOriginUrlException("Resolved WebDAV URL cross-origin mismatch: $resolvedStr")
        }

        val baseRootPath = if (baseHttpUrl.encodedPath.endsWith("/")) baseHttpUrl.encodedPath else "${baseHttpUrl.encodedPath}/"
        val targetPath = if (resolvedUrl.encodedPath.endsWith("/")) resolvedUrl.encodedPath else "${resolvedUrl.encodedPath}/"

        if (!targetPath.startsWith(baseRootPath)) {
            throw CrossOriginUrlException("Resolved WebDAV URL escapes configured WebDAV root directory: $resolvedStr (Root: $baseRootPath)")
        }

        return resolvedStr
    }

    private fun getFileNameFromUri(context: Context, uri: Uri): String? {
        var name: String? = null
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index != -1) {
                        name = cursor.getString(index)
                    }
                }
            }
        }
        if (name == null) {
            name = uri.path?.let { p ->
                val cut = p.lastIndexOf('/')
                if (cut != -1) p.substring(cut + 1) else p
            }
        }
        return name
    }
}
