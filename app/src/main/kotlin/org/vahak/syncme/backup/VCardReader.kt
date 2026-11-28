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

object VCardReader {

    const val MAX_CONTACTS = 200_000
    private const val MAX_FIELD_CHARS = 10_000
    private const val MAX_ITEMS_PER_KIND = 50
    private val UNFOLD = Regex("\r?\n[ \t]")
    private val BIRTHDAY_REGEX = Regex("""^(\d{4}|-)-\d{2}-\d{2}$""")
    private val TYPE_TOKEN = Regex("[^A-Z0-9,-]")

    fun parse(bytes: ByteArray): List<VCardContact> {
        val text = String(bytes, Charsets.UTF_8).removePrefix("﻿")
        val lines = UNFOLD.replace(text, "").split(Regex("\r\n|\n|\r"))
        val out = ArrayList<VCardContact>()
        var b: Builder? = null
        for (raw in lines) {
            val line = raw.trimEnd()
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val head = line.substring(0, colon)
            val value = line.substring(colon + 1)
            val parts = head.split(';')
            val name = parts[0].substringAfterLast('.').uppercase()
            when {
                name == "BEGIN" && value.equals("VCARD", true) -> b = Builder()
                name == "END" && value.equals("VCARD", true) -> {
                    b?.build()?.let { out.add(it) }
                    b = null
                    if (out.size >= MAX_CONTACTS) return out
                }
                b != null -> b.accept(name, typeOf(parts.drop(1)), value)
            }
        }
        return out
    }


    internal fun typeOf(params: List<String>): String {
        val tokens = ArrayList<String>()
        for (p in params) {
            val v = if (p.contains('=')) {
                if (!p.substringBefore('=').equals("TYPE", true)) continue
                p.substringAfter('=')
            } else p
            v.split(',').map { it.trim().trim('"').uppercase().replace(TYPE_TOKEN, "") }.filterTo(tokens) { it.isNotEmpty() }
        }
        return tokens.distinct().joinToString(",")
    }


    internal fun splitUnescaped(value: String): List<String> {
        val res = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                cur.append(ch).append(value[i + 1]); i += 2; continue
            }
            if (ch == ';') { res.add(cur.toString()); cur.setLength(0) } else cur.append(ch)
            i++
        }
        res.add(cur.toString())
        return res
    }

    internal fun unescape(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    'n', 'N' -> sb.append('\n')
                    else -> sb.append(n) // \\ \; \, and anything else: the escaped character itself
                }
                i += 2
            } else {
                sb.append(ch); i++
            }
        }
        return sb.toString().filter { it == '\n' || !it.isISOControl() }.take(MAX_FIELD_CHARS)
    }

    private class Builder {
        var displayName = ""; var family = ""; var given = ""; var middle = ""; var prefix = ""; var suffix = ""
        var org = ""; var title = ""; var birthday = ""; var note = ""
        val phones = ArrayList<VCardContact.Typed>()
        val emails = ArrayList<VCardContact.Typed>()
        val addresses = ArrayList<VCardContact.Address>()
        val urls = ArrayList<String>()

        fun accept(name: String, type: String, value: String) {
            when (name) {
                "FN" -> if (displayName.isEmpty()) displayName = unescape(value)
                "N" -> {
                    val f = splitUnescaped(value).map(::unescape)
                    family = f.getOrElse(0) { "" }; given = f.getOrElse(1) { "" }; middle = f.getOrElse(2) { "" }
                    prefix = f.getOrElse(3) { "" }; suffix = f.getOrElse(4) { "" }
                }
                "ORG" -> if (org.isEmpty()) org = splitUnescaped(value).map(::unescape).filter { it.isNotBlank() }.joinToString(" ")
                "TITLE" -> if (title.isEmpty()) title = unescape(value)
                "TEL" -> if (phones.size < MAX_ITEMS_PER_KIND) phones.add(VCardContact.Typed(type.ifEmpty { "VOICE" }, unescape(value)))
                "EMAIL" -> if (emails.size < MAX_ITEMS_PER_KIND) emails.add(VCardContact.Typed(type.ifEmpty { "INTERNET" }, unescape(value)))
                "ADR" -> if (addresses.size < MAX_ITEMS_PER_KIND) {
                    val f = splitUnescaped(value).map(::unescape)
                    addresses.add(
                        VCardContact.Address(
                            type = type.ifEmpty { "OTHER" },
                            poBox = f.getOrElse(0) { "" }, street = f.getOrElse(2) { "" }, city = f.getOrElse(3) { "" },
                            region = f.getOrElse(4) { "" }, postalCode = f.getOrElse(5) { "" }, country = f.getOrElse(6) { "" }
                        )
                    )
                }
                "URL" -> if (urls.size < MAX_ITEMS_PER_KIND) urls.add(unescape(value))
                "BDAY" -> if (birthday.isEmpty() && BIRTHDAY_REGEX.matches(value.trim())) birthday = value.trim()
                "NOTE" -> note = if (note.isEmpty()) unescape(value) else (note + "\n" + unescape(value)).take(MAX_FIELD_CHARS)
            }
        }

        fun build(): VCardContact? {
            val c = VCardContact(
                displayName = displayName, familyName = family, givenName = given, middleName = middle,
                prefix = prefix, suffix = suffix, phones = phones.filter { it.value.isNotBlank() },
                emails = emails.filter { it.value.isNotBlank() }, organization = org, title = title,
                addresses = addresses, urls = urls.filter { it.isNotBlank() }, birthday = birthday, note = note
            )
            val hasContent = c.displayName.isNotBlank() || c.givenName.isNotBlank() || c.familyName.isNotBlank() ||
                c.phones.isNotEmpty() || c.emails.isNotEmpty() || c.organization.isNotBlank()
            return if (hasContent) c else null
        }
    }
}
