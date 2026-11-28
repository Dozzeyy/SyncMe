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

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds as K
import android.provider.Telephony
import org.vahak.syncme.data.SyncTask


class RestoreBlockedException(message: String) : Exception(message)

object DeviceDataRestorer {

    data class Outcome(val inserted: Int, val alreadyPresent: Int, val invalid: Int)

    private const val CONTACT_BATCH = 40
    private const val PROGRESS_EVERY = 250

    fun restore(
        context: Context,
        sourceType: String,
        payload: ByteArray,
        ensureActive: () -> Unit = {},
        onProgress: (String) -> Unit = {}
    ): Outcome = when (sourceType) {
        SyncTask.SOURCE_CONTACTS -> restoreContacts(context, payload, ensureActive, onProgress)
        SyncTask.SOURCE_MESSAGES -> restoreSms(context, payload, ensureActive, onProgress)
        SyncTask.SOURCE_CALL_LOGS -> restoreCallLogs(context, payload, ensureActive, onProgress)
        else -> throw IllegalArgumentException("Unsupported source type for Remote to Device")
    }

    

    private fun restoreSms(context: Context, payload: ByteArray, ensureActive: () -> Unit, onProgress: (String) -> Unit): Outcome {
        
        if (!DefaultSmsApp.isDefault(context)) {
            throw RestoreBlockedException(
                "SyncMe must be the default SMS app to restore messages. Set it in the task dialog, run the task, " +
                    "then switch your usual SMS app back."
            )
        }
        requireGranted(context, android.Manifest.permission.READ_SMS, "SMS")
        val parsed = DeviceBackupParsers.parseSms(payload)
        onProgress("Checking ${parsed.records.size} messages against the device...")

        val existing = HashSet<String>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.BODY),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                existing.add(smsKey(c.getString(0).orEmpty(), c.getLong(1), c.getInt(2), c.getString(3).orEmpty()))
            }
        }

        var inserted = 0; var present = 0; var failed = 0
        for ((i, m) in parsed.records.withIndex()) {
            if (i % PROGRESS_EVERY == 0) {
                ensureActive()
                onProgress("Restoring messages (${i}/${parsed.records.size})...")
            }
            if (!existing.add(smsKey(m.address, m.date, m.type, m.body))) { present++; continue }
            val v = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, m.address)
                put(Telephony.Sms.BODY, m.body)
                put(Telephony.Sms.DATE, m.date)
                if (m.dateSent > 0L) put(Telephony.Sms.DATE_SENT, m.dateSent)
                put(Telephony.Sms.TYPE, m.type)
                put(Telephony.Sms.READ, m.read)
                put(Telephony.Sms.SEEN, 1)
            }
            try {
                if (context.contentResolver.insert(Telephony.Sms.CONTENT_URI, v) != null) inserted++ else failed++
            } catch (_: SecurityException) {
                throw RestoreBlockedException("Android refused to write messages. SyncMe must be the default SMS app while the task runs.")
            }
        }
        return Outcome(inserted, present, parsed.invalid + failed)
    }

    private fun smsKey(address: String, date: Long, type: Int, body: String) = "$address|$date|$type|${body.hashCode()}|${body.length}"


    private fun restoreCallLogs(context: Context, payload: ByteArray, ensureActive: () -> Unit, onProgress: (String) -> Unit): Outcome {
        requireGranted(context, android.Manifest.permission.READ_CALL_LOG, "call log")
        requireGranted(context, android.Manifest.permission.WRITE_CALL_LOG, "call log")
        val parsed = DeviceBackupParsers.parseCallLogs(payload)
        onProgress("Checking ${parsed.records.size} call log entries against the device...")

        val existing = HashSet<String>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.DURATION),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) existing.add(callKey(c.getString(0).orEmpty(), c.getLong(1), c.getInt(2), c.getLong(3)))
        }

        var inserted = 0; var present = 0; var failed = 0
        for ((i, r) in parsed.records.withIndex()) {
            if (i % PROGRESS_EVERY == 0) {
                ensureActive()
                onProgress("Restoring call log (${i}/${parsed.records.size})...")
            }
            if (!existing.add(callKey(r.number, r.date, r.type, r.durationSeconds))) { present++; continue }
            val v = ContentValues().apply {
                put(CallLog.Calls.NUMBER, r.number)
                put(CallLog.Calls.DATE, r.date)
                put(CallLog.Calls.DURATION, r.durationSeconds)
                put(CallLog.Calls.TYPE, r.type)
                put(CallLog.Calls.NEW, 0)
                put(CallLog.Calls.IS_READ, 1)
                if (r.cachedName.isNotBlank()) put(CallLog.Calls.CACHED_NAME, r.cachedName)
            }
            try {
                if (context.contentResolver.insert(CallLog.Calls.CONTENT_URI, v) != null) inserted++ else failed++
            } catch (_: SecurityException) {
                throw RestoreBlockedException("Android refused to write the call log. Grant the call log permission to SyncMe.")
            }
        }
        return Outcome(inserted, present, parsed.invalid + failed)
    }

    private fun callKey(number: String, date: Long, type: Int, duration: Long) = "$number|$date|$type|$duration"


    private fun restoreContacts(context: Context, payload: ByteArray, ensureActive: () -> Unit, onProgress: (String) -> Unit): Outcome {
        requireGranted(context, android.Manifest.permission.READ_CONTACTS, "contacts")
        requireGranted(context, android.Manifest.permission.WRITE_CONTACTS, "contacts")
        val contacts = VCardReader.parse(payload)
        onProgress("Checking ${contacts.size} contacts against the device...")

        val index = loadExistingContacts(context)
        var inserted = 0; var present = 0; var failed = 0
        val pending = ArrayList<VCardContact>()

        fun flush() {
            if (pending.isEmpty()) return
            val ok = insertContacts(context, pending)
            if (ok) inserted += pending.size else {
            
                for (c in pending) if (insertContacts(context, listOf(c))) inserted++ else failed++
            }
            pending.clear()
        }

        for ((i, c) in contacts.withIndex()) {
            if (i % PROGRESS_EVERY == 0) {
                ensureActive()
                onProgress("Restoring contacts (${i}/${contacts.size})...")
            }
            val name = nameOf(c)
            val phones = c.phones.map { it.value }
            val emails = c.emails.map { it.value }
            if (index.contains(name, phones, emails)) { present++; continue }
            index.add(name, phones, emails)
            pending.add(c)
            if (pending.size >= CONTACT_BATCH) { ensureActive(); flush() }
        }
        flush()
        return Outcome(inserted, present, failed)
    }

    internal fun nameOf(c: VCardContact): String =
        c.displayName.ifBlank { listOf(c.prefix, c.givenName, c.middleName, c.familyName, c.suffix).filter { it.isNotBlank() }.joinToString(" ") }

    private fun loadExistingContacts(context: Context): ContactIndex {
        class Acc { var name = ""; val phones = ArrayList<String>(); val emails = ArrayList<String>() }
        val byId = LinkedHashMap<Long, Acc>()
        val mimes = arrayOf(
            K.StructuredName.CONTENT_ITEM_TYPE,
            K.Phone.CONTENT_ITEM_TYPE,
            K.Email.CONTENT_ITEM_TYPE
        )
        context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.CONTACT_ID, ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1),
            "${ContactsContract.Data.MIMETYPE} IN (?,?,?)", mimes, null
        )?.use { c ->
            while (c.moveToNext()) {
                val acc = byId.getOrPut(c.getLong(0)) { Acc() }
                val v = c.getString(2).orEmpty()
                when (c.getString(1)) {
                    mimes[0] -> if (acc.name.isEmpty()) acc.name = v
                    mimes[1] -> acc.phones.add(v)
                    mimes[2] -> acc.emails.add(v)
                }
            }
        }
        return ContactIndex().also { idx -> byId.values.forEach { idx.add(it.name, it.phones, it.emails) } }
    }

    private fun insertContacts(context: Context, batch: List<VCardContact>): Boolean {
        val ops = ArrayList<ContentProviderOperation>()
        for (c in batch) {
            val raw = ops.size
        
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .build()
            )
            fun data(mime: String, fill: ContentProviderOperation.Builder.() -> Unit) {
                val b = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, raw)
                    .withValue(ContactsContract.Data.MIMETYPE, mime)
                b.fill()
                ops.add(b.build())
            }
            val name = nameOf(c)
            if (name.isNotBlank()) data(K.StructuredName.CONTENT_ITEM_TYPE) {
                withValue(K.StructuredName.DISPLAY_NAME, name)
                withValue(K.StructuredName.GIVEN_NAME, c.givenName)
                withValue(K.StructuredName.FAMILY_NAME, c.familyName)
                withValue(K.StructuredName.MIDDLE_NAME, c.middleName)
                withValue(K.StructuredName.PREFIX, c.prefix)
                withValue(K.StructuredName.SUFFIX, c.suffix)
            }
            c.phones.forEach { p ->
                data(K.Phone.CONTENT_ITEM_TYPE) { withValue(K.Phone.NUMBER, p.value); withValue(K.Phone.TYPE, phoneType(p.type)) }
            }
            c.emails.forEach { e ->
                data(K.Email.CONTENT_ITEM_TYPE) { withValue(K.Email.ADDRESS, e.value); withValue(K.Email.TYPE, emailType(e.type)) }
            }
            if (c.organization.isNotBlank() || c.title.isNotBlank()) data(K.Organization.CONTENT_ITEM_TYPE) {
                withValue(K.Organization.COMPANY, c.organization); withValue(K.Organization.TITLE, c.title)
            }
            c.addresses.forEach { a ->
                data(K.StructuredPostal.CONTENT_ITEM_TYPE) {
                    withValue(K.StructuredPostal.TYPE, addressType(a.type))
                    withValue(K.StructuredPostal.POBOX, a.poBox)
                    withValue(K.StructuredPostal.STREET, a.street)
                    withValue(K.StructuredPostal.CITY, a.city)
                    withValue(K.StructuredPostal.REGION, a.region)
                    withValue(K.StructuredPostal.POSTCODE, a.postalCode)
                    withValue(K.StructuredPostal.COUNTRY, a.country)
                }
            }
            c.urls.forEach { u -> data(K.Website.CONTENT_ITEM_TYPE) { withValue(K.Website.URL, u) } }
            if (c.birthday.isNotBlank()) data(K.Event.CONTENT_ITEM_TYPE) {
                withValue(K.Event.START_DATE, c.birthday); withValue(K.Event.TYPE, K.Event.TYPE_BIRTHDAY)
            }
            if (c.note.isNotBlank()) data(K.Note.CONTENT_ITEM_TYPE) { withValue(K.Note.NOTE, c.note) }
        }
        return try {
            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        } catch (e: SecurityException) {
            throw RestoreBlockedException("Android refused to write contacts. Grant the contacts permission to SyncMe.")
        } catch (_: Exception) {
            false
        }
    }

    internal fun phoneType(t: String): Int {
        val s = t.split(',').toSet()
        return when {
            "CELL" in s && "WORK" in s -> K.Phone.TYPE_WORK_MOBILE
            "CELL" in s -> K.Phone.TYPE_MOBILE
            "FAX" in s && "WORK" in s -> K.Phone.TYPE_FAX_WORK
            "FAX" in s && "HOME" in s -> K.Phone.TYPE_FAX_HOME
            "PAGER" in s -> K.Phone.TYPE_PAGER
            "WORK" in s -> K.Phone.TYPE_WORK
            "HOME" in s -> K.Phone.TYPE_HOME
            else -> K.Phone.TYPE_OTHER
        }
    }

    internal fun emailType(t: String): Int {
        val s = t.split(',').toSet()
        return when {
            "WORK" in s -> K.Email.TYPE_WORK
            "HOME" in s -> K.Email.TYPE_HOME
            else -> K.Email.TYPE_OTHER
        }
    }

    internal fun addressType(t: String): Int {
        val s = t.split(',').toSet()
        return when {
            "HOME" in s -> K.StructuredPostal.TYPE_HOME
            "WORK" in s -> K.StructuredPostal.TYPE_WORK
            else -> K.StructuredPostal.TYPE_OTHER
        }
    }

    private fun requireGranted(context: Context, permission: String, what: String) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            throw RestoreBlockedException("The $what permission is not granted. Open the task and grant it, then run again.")
        }
    }
}
