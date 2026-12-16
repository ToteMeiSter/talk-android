/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.utils

import com.nextcloud.talk.call.IncomingCallRingWatcher
import org.junit.Assert.assertTrue
import org.junit.Test

/** The poll of a missed call ends before the ringing notification of the call does. */
class CallRingTimeTest {

    @Test
    fun missedCallPollEndsBeforeTheRingingNotificationDoes() {
        assertTrue(
            IncomingCallRingWatcher.MAX_RING_TIME_MILLIS < NotificationUtils.CALL_NOTIFICATION_TIMEOUT_MS
        )
    }
}
