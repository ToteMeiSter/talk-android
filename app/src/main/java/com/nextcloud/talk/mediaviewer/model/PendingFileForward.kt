/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.mediaviewer.model

import com.nextcloud.talk.chat.viewmodels.forwardedCaption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A file the user is forwarding, kept in the memory of this process while the conversation is picked. The conversation
 * list is exported, so the path of the file must never come in through an intent: the intent only carries the random
 * key of an entry made here. A key without an entry (foreign intent, dead process) forwards nothing.
 */
object PendingFileForward {

    /**
     * [note] is the attribution the app itself writes for a forward ("Forwarded from <author>"): the confirmation
     * dialog shows it above the editable field and it is sent under the file whatever the user does to the field.
     * [caption] is the text the message carried on its own, the only part the user edits. [fileId], [fileName] and
     * [fileSize] describe the file for the copy that is made when the user may not share it again (a file of another
     * user). [fileId] and [fileName] are blank when the message does not tell them; then no copy is possible.
     * [permissions] are the permissions of the file in the message (mask 2 update, mask 16 share), null when the
     * message does not tell them; they decide between share and copy before the request.
     */
    data class Entry(
        val userId: Long,
        val remotePath: String,
        val note: String,
        val caption: String,
        val fileId: String,
        val fileName: String,
        val fileSize: Long,
        val permissions: Int? = null
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun put(entry: Entry): String {
        val key = UUID.randomUUID().toString()
        entries[key] = entry
        return key
    }

    /** Reads the entry without removing it, e.g. to show the confirmation (a rotation must not lose it). */
    fun peek(key: String?): Entry? = key?.let { entries[it] }

    /** Reads the entry and removes it, so that a key works once. */
    fun take(key: String?): Entry? = key?.let { entries.remove(it) }

    /**
     * Reads the entries of [keys] and removes them, like [take] for every key once. [captions] carries the text the
     * user confirmed in the dialog of the forwarding, by the same keys as the entries. The taken entry carries the
     * caption that is sent under the file, built by [forwardedCaption]: the note stays on the first line, a blank or
     * placeholder text leaves the note alone, and the untouched text of a field gives the result byte for byte. A key
     * without a text is built from the caption of its entry.
     */
    fun takeConfirmed(keys: List<String>, captions: Map<String, String>): List<Entry> =
        keys.mapNotNull { key ->
            take(key)?.let { entry ->
                val text = captions[key] ?: entry.caption
                entry.copy(caption = forwardedCaption(entry.note, text))
            }
        }
}
