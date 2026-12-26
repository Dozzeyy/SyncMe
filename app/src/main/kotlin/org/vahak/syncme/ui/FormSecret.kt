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

package org.vahak.syncme.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue


class FormSecret {
    var isOpen by mutableStateOf(false)
        private set

    
    var initial by mutableStateOf<String?>(null)
        private set
    var value by mutableStateOf("")
    var confirm by mutableStateOf("")

    fun open(stored: String?) {
        initial = stored
        value = stored ?: ""
        confirm = ""
        isOpen = true
    }

    fun close() {
        isOpen = false
        initial = null
        value = ""
        confirm = ""
    }
}
