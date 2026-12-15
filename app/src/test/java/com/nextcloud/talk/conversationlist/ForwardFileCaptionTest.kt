/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.conversationlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The meta data that sends the caption the user confirmed in the dialog of a file forward under the file: it is
 * absent when the field was cleared.
 */
class ForwardFileCaptionTest {

    @Test
    fun `the share metadata carries the confirmed text`() {
        assertEquals("{\"caption\":\"how it looks\"}", ConversationsListActivity.forwardedMetaData("how it looks"))
    }

    @Test
    fun `the share metadata of a file without a text is absent`() {
        assertNull(ConversationsListActivity.forwardedMetaData(""))
    }
}
