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

import org.vahak.syncme.data.SyncTask


object SyncSummary {
    fun status(result: SyncResult): String = when {
        !result.success -> SyncTask.STATUS_FAILED
        result.hasErrors -> SyncTask.STATUS_PARTIAL
        else -> SyncTask.STATUS_SUCCESS
    }

    fun success(task: SyncTask, result: SyncResult): String {
        val summary = describe(task, result)
        return if (result.hasErrors) "$summary. Some items failed: open SyncMe for details." else summary
    }

    private fun describe(task: SyncTask, result: SyncResult): String {
        if (task.isDeviceRestore) {
            val what = when (task.sourceType) {
                SyncTask.SOURCE_CONTACTS -> "contact(s)"
                SyncTask.SOURCE_MESSAGES -> "message(s)"
                SyncTask.SOURCE_CALL_LOGS -> "call log entr(ies)"
                else -> "item(s)"
            }.replace("entr(ies)", if (result.filesTransferred == 1) "entry" else "entries")
            val base = "Restored ${result.filesTransferred} $what to this device"
            return if (result.filesSkipped > 0) "$base, ${result.filesSkipped} already present" else base
        }
        val sizeKb = String.format("%.2f", result.totalBytes / 1024.0)
        val actionLabel = when {
            task.destinationMode == SyncTask.DESTINATION_LOCAL -> "Exported"
            task.syncDirection == SyncTask.DIRECTION_REMOTE_TO_LOCAL -> "Downloaded"
            else -> "Uploaded"
        }
        return if (result.filesSkipped > 0) {
            "$actionLabel ${result.filesTransferred} file(s), ${result.filesSkipped} skipped (${sizeKb} KB)"
        } else {
            "$actionLabel ${result.filesTransferred} file(s) (${sizeKb} KB)"
        }
    }
}
