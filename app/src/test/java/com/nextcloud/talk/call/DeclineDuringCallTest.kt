/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.call

import android.app.Application
import android.content.Context
import android.telecom.DisconnectCause
import com.nextcloud.talk.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Smoke 1131 (dcl1y-kill1): declining the second incoming call X (shade action) must never end the active call Y.
 * DeclineCallReceiver routes the decline to [TelecomManager.endRingingCall]; these tests pin its guards: a decline
 * is scoped to the ringing room only, an unregistered second call can't be withdrawn into the active one, and the
 * active call only ends through its own end action (endCurrentCall with the matching room).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class DeclineDuringCallTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var platformTelecomManager: android.telecom.TelecomManager
    private lateinit var telecomManager: TelecomManager

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        context = mock(Context::class.java)
        `when`(context.packageName).thenReturn("com.nextcloud.talk2")
        platformTelecomManager = mock(android.telecom.TelecomManager::class.java)
        `when`(context.getSystemService(Context.TELECOM_SERVICE)).thenReturn(platformTelecomManager)
        `when`(context.getSystemService(android.telecom.TelecomManager::class.java)).thenReturn(platformTelecomManager)
        `when`(context.applicationContext).thenReturn(context)

        telecomManager = TelecomManager(context, mock(Logger::class.java))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `decline of X during outgoing call Y ends only X`() {
        var yDisconnectHandlerInvoked = false
        telecomManager.addOutgoingCall(
            displayName = "Y",
            roomToken = ROOM_Y,
            isVideo = true,
            onDisconnectCall = { yDisconnectHandlerInvoked = true }
        )
        assertTrue(telecomManager.hasActiveCall(ROOM_Y))

        // DeclineCallReceiver.onReceive for the shade decline of X
        telecomManager.endRingingCall(ROOM_X, DisconnectCause.REJECTED)

        assertTrue(telecomManager.hasActiveCall(ROOM_Y))
        assertFalse(yDisconnectHandlerInvoked)
    }

    @Test
    fun `decline of X during answered incoming call Y ends only X`() {
        telecomManager.addIncomingCall(
            displayName = "Y",
            roomToken = ROOM_Y,
            isVideo = false,
            actions = IncomingCallActions(onAnswerCall = {}, onRejectCall = {})
        )
        telecomManager.setCallActive(ROOM_Y)
        assertTrue(telecomManager.hasActiveCall(ROOM_Y))

        telecomManager.endRingingCall(ROOM_X, DisconnectCause.REJECTED)

        assertTrue(telecomManager.hasActiveCall(ROOM_Y))
    }

    @Test
    fun `second incoming during an active call is not registered and its withdrawal keeps Y`() {
        telecomManager.addOutgoingCall(displayName = "Y", roomToken = ROOM_Y, isVideo = true)

        // NotificationWorker skips addIncomingCall while a call is active; a registration slipped through anyway
        // must be ignored by startCall, so the ring check and the push delete can't reach the active call
        val xRegistrationId = telecomManager.addIncomingCall(
            displayName = "X",
            roomToken = ROOM_X,
            isVideo = true,
            actions = IncomingCallActions(onAnswerCall = {}, onRejectCall = {})
        )

        assertTrue(telecomManager.hasActiveCall(ROOM_Y))
        assertFalse(telecomManager.hasActiveCall(ROOM_X))
        assertFalse(telecomManager.isWaitingForUser(xRegistrationId))

        telecomManager.endUnattendedIncomingCall(xRegistrationId, DisconnectCause.MISSED)
        telecomManager.endRingingCall(ROOM_X, DisconnectCause.REJECTED)

        assertTrue(telecomManager.hasActiveCall(ROOM_Y))
    }

    @Test
    fun `own end action of Y still ends Y`() {
        telecomManager.addOutgoingCall(displayName = "Y", roomToken = ROOM_Y, isVideo = true)
        assertTrue(telecomManager.hasActiveCall(ROOM_Y))

        telecomManager.endCurrentCall(ROOM_Y)

        assertFalse(telecomManager.hasActiveCall(ROOM_Y))
    }

    companion object {
        private const val ROOM_Y = "rsr46r5b"
        private const val ROOM_X = "mba7dd5t"
    }
}
