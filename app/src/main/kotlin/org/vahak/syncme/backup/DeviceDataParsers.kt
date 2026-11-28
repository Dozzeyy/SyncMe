/*
 * SyncMe
 * Copyright (C) 2026 Bhuvan (app.upstream242@passmail.com)
 * SPDX-License-Identifier: GPL-3.0-or-later

 This program is free software; you can redistribute it and/or modify
 it under the terms of the GNU General Public License as published by
 the Free Software Foundation; either version 2 of the License, or
 (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.
 */

package org.vahak.syncme.backup

import org.json.JSONObject
import org.vahak.syncme.data.SyncTask

data class SmsRecord(
    val address: String,
    val body: String,
    val date: Long,
    val dateSent: Long,
    val type: Int,
    val read: Int
)

data class CallRecord(
    val number: String,
    val cachedName: String,
    val date: Long,
    val durationSeconds: Long,
    val type: Int
)

object DeviceBackupFiles {
    const val CONTACTS = "contacts_backup.vcf"
    const val SMS = "sms_messages_backup.json"
    const val CALL_LOGS = "call_logs_backup.json"

    fun fileNameFor(sourceType: String): String? = when (sourceType) {
        SyncTask.SOURCE_CONTACTS -> CONTACTS
        SyncTask.SOURCE_MESSAGES -> SMS
        SyncTask.SOURCE_CALL_LOGS -> CALL_LOGS
        else -> null
    }
}

object DeviceBackupParsers {
    const val MAX_RECORDS = 1_000_000
    private const val MAX_BODY_CHARS = 200_000
    private const val MAX_ADDRESS_CHARS = 200


    private val SMS_TYPES = 1..6


    private val CALL_TYPES = 1..7

    class ParseResult<T>(val records: List<T>, val invalid: Int)

    fun parseSms(bytes: ByteArray): ParseResult<SmsRecord> {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        require(root.optString("backupType") == "MESSAGES_SMS") { "This is not an SMS backup file" }
        val arr = root.optJSONArray("messages") ?: throw IllegalArgumentException("The SMS backup has no messages list")
        require(arr.length() <= MAX_RECORDS) { "The SMS backup is too large" }
        val out = ArrayList<SmsRecord>(arr.length())
        var invalid = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) { invalid++; continue }
            val address = str(o, "address").take(MAX_ADDRESS_CHARS)
            val type = o.optInt("type", 1)
            val date = o.optLong("date", 0L)
            if (address.isBlank() || type !in SMS_TYPES || date <= 0L) { invalid++; continue }
            out.add(
                SmsRecord(
                    address = address,
                    body = str(o, "body").take(MAX_BODY_CHARS),
                    date = date,
                    dateSent = o.optLong("dateSent", 0L).coerceAtLeast(0L),
                    type = type,
                    read = if (o.optInt("read", 1) == 0) 0 else 1
                )
            )
        }
        return ParseResult(out, invalid)
    }

    fun parseCallLogs(bytes: ByteArray): ParseResult<CallRecord> {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        require(root.optString("backupType") == "CALL_LOGS") { "This is not a call log backup file" }
        val arr = root.optJSONArray("callLogs") ?: throw IllegalArgumentException("The call log backup has no entries")
        require(arr.length() <= MAX_RECORDS) { "The call log backup is too large" }
        val out = ArrayList<CallRecord>(arr.length())
        var invalid = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) { invalid++; continue }
            val type = o.optInt("type", 1)
            val date = o.optLong("date", 0L)
            if (type !in CALL_TYPES || date <= 0L) { invalid++; continue }
            out.add(
                CallRecord(
                    number = str(o, "number").take(MAX_ADDRESS_CHARS),
                    cachedName = str(o, "cachedName").take(MAX_ADDRESS_CHARS),
                    date = date,
                    durationSeconds = o.optLong("durationSeconds", 0L).coerceAtLeast(0L),
                    type = type
                )
            )
        }
        return ParseResult(out, invalid)
    }


    private fun str(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key, "")
}


class ContactIndex {
    private class Entry(val phones: Set<String>, val emails: Set<String>)

    private val byName = HashMap<String, MutableList<Entry>>()

    fun add(name: String, phones: Collection<String>, emails: Collection<String>) {
        byName.getOrPut(key(name)) { ArrayList() }.add(Entry(normPhones(phones), normEmails(emails)))
    }


    fun contains(name: String, phones: Collection<String>, emails: Collection<String>): Boolean {
        val entries = byName[key(name)] ?: return false
        val p = normPhones(phones)
        val e = normEmails(emails)
        return entries.any { x ->
            (p.isEmpty() && e.isEmpty() && x.phones.isEmpty() && x.emails.isEmpty()) ||
                x.phones.any { it in p } || x.emails.any { it in e }
        }
    }

    private fun key(name: String) = name.trim().lowercase()
    private fun normEmails(v: Collection<String>) = v.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    private fun normPhones(v: Collection<String>) =
        v.map { it.filter(Char::isDigit).takeLast(10) }.filter { it.isNotEmpty() }.toSet()
}
