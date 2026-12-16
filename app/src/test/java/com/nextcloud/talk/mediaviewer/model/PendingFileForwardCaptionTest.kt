/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.mediaviewer.model

import com.nextcloud.talk.chat.viewmodels.editorCaption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The confirmation of a file forward: the taken entry carries the caption that is sent under the file, built with the
 * note of the forward always on the first line, whatever the user did to the editable field.
 */
class PendingFileForwardCaptionTest {

    private fun entry(note: String, caption: String) =
        PendingFileForward.Entry(
            userId = 1L,
            remotePath = "/Talk/a.jpg",
            note = note,
            caption = caption,
            fileId = "7",
            fileName = "a.jpg",
            fileSize = 10L
        )

    private fun entry(caption: String) = entry("Forwarded from Ada", caption)

    @Test
    fun `the text confirmed in the dialog becomes the caption of the taken entry`() {
        val key = PendingFileForward.put(entry("how it looks"))
        val captions = mapOf(key to "how it looks")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada\nhow it looks", confirmed.single().caption)
        assertNull(PendingFileForward.peek(key))
    }

    @Test
    fun `a cleared field keeps only the forwarded note`() {
        val key = PendingFileForward.put(entry("Forwarded from Ada\nhow it looks"))
        val captions = mapOf(key to "")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada", confirmed.single().caption)
    }

    @Test
    fun `a blank field keeps only the forwarded note`() {
        val key = PendingFileForward.put(entry("Forwarded from Ada\nhow it looks"))
        val captions = mapOf(key to "   ")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada", confirmed.single().caption)
    }

    @Test
    fun `a changed text keeps the note on the first line`() {
        val key = PendingFileForward.put(entry("Forwarded from Ada\nhow it looks"))
        val captions = mapOf(key to "edited text")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada\nedited text", confirmed.single().caption)
    }

    @Test
    fun `a field kept as it was sends the caption of the entry byte for byte`() {
        val key = PendingFileForward.put(entry("how it looks"))
        val captions = mapOf(key to "how it looks")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada\nhow it looks", confirmed.single().caption)
    }

    @Test
    fun `a field left with the file placeholder keeps only the note`() {
        val key = PendingFileForward.put(entry("{file}"))
        val captions = mapOf(key to "{file}")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada", confirmed.single().caption)
    }

    @Test
    fun `every file gets the text of its own field`() {
        val first = PendingFileForward.put(entry("first"))
        val second = PendingFileForward.put(entry("second"))
        val captions = mapOf(first to "edited first", second to "second")

        val confirmed = PendingFileForward.takeConfirmed(listOf(first, second), captions)

        assertEquals(
            listOf("Forwarded from Ada\nedited first", "Forwarded from Ada\nsecond"),
            confirmed.map { it.caption }
        )
        assertEquals(listOf("/Talk/a.jpg", "/Talk/a.jpg"), confirmed.map { it.remotePath })
    }

    @Test
    fun `a key without a text keeps the caption of its entry`() {
        val key = PendingFileForward.put(entry("how it looks"))

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), emptyMap())

        assertEquals("Forwarded from Ada\nhow it looks", confirmed.single().caption)
    }

    @Test
    fun `a text typed into the empty field of a file without a caption arrives without the placeholder`() {
        // a file sent without a caption starts with an empty field: the placeholder of the entry is not shown
        val shown = editorCaption("{file}")
        // the user types after what the field shows; the sent caption must not carry the placeholder
        val key = PendingFileForward.put(entry("{file}"))
        val captions = mapOf(key to "${shown}typed later")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("Forwarded from Ada\ntyped later", confirmed.single().caption)
    }
}
