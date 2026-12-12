/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 */
package com.nextcloud.talk.activities

import android.app.Application
import android.os.Bundle
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.models.json.capabilities.CapabilitiesDto
import com.nextcloud.talk.models.json.capabilities.SpreedCapabilityDto
import com.nextcloud.talk.jobs.CallPushPayload
import com.nextcloud.talk.models.json.generic.GenericOverall
import com.nextcloud.talk.call.TelecomManager
import com.nextcloud.talk.services.CallForegroundService
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_CONVERSATION_NAME
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_ROOM_TOKEN
import io.reactivex.Observable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The call rules that now live in [CallForegroundService]: the flag of the held Telecom connection (the "own call"
 * filter of the push worker) across the call statuses, and the leave of a rejoin, which stays in the call on the
 * server while the user is alone in it. The ring time itself is the timer of the session holder (45 s), covered by
 * CallSessionStateHolderTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class CallActivityCallRulesTest {

    private val ncApi: NcApi = mock()
    private val telecomManager: TelecomManager = mock()
    private lateinit var service: CallForegroundService

    @Before
    fun setUp() {
        whenever(ncApi.leaveCall(anyOrNull(), any(), anyOrNull())).thenReturn(Observable.just(GenericOverall()))
        whenever(telecomManager.hasActiveCall(anyOrNull())).thenReturn(false)

        service = Robolectric.buildService(CallForegroundService::class.java).create().get()
        service.ncApi = ncApi
        service.telecomManager = telecomManager
        val user: User = mock()
        whenever(user.id).thenReturn(USER_ID)
        whenever(user.current).thenReturn(true)
        whenever(user.hasSpreedFeatureCapability(any())).thenReturn(true)
        val spreed = SpreedCapabilityDto().apply { features = listOf("conversation-v4") }
        val capabilities = CapabilitiesDto().apply { this.spreedCapability = spreed }
        whenever(user.capabilities).thenReturn(capabilities)
        service.attachSession(
            Bundle().apply {
                putString(KEY_ROOM_TOKEN, TOKEN)
                putString(KEY_CONVERSATION_NAME, "Test call")
            },
            user
        )
    }

    @After
    fun tearDown() {
        CallActivity.activeCall = null
        service.onDestroy()
    }

    @Test
    fun theTelecomConnectionIsHeldWhileTheCallLivesAndReleasedWhenItEnds() {
        service.transitionCallStatus(CallStatus.JOINED)
        assertEquals(CallPushPayload.ActiveCall(USER_ID, TOKEN), CallActivity.activeCall)

        service.transitionCallStatus(CallStatus.RECONNECTING)
        assertEquals(CallPushPayload.ActiveCall(USER_ID, TOKEN), CallActivity.activeCall)

        service.transitionCallStatus(CallStatus.CALLING_TIMEOUT)
        assertNull(CallActivity.activeCall)

        // "call again" puts the connection back
        service.transitionCallStatus(CallStatus.RECONNECTING)
        assertEquals(CallPushPayload.ActiveCall(USER_ID, TOKEN), CallActivity.activeCall)

        service.transitionCallStatus(CallStatus.LEAVING)
        assertNull(CallActivity.activeCall)
    }

    @Test
    fun aRejoinAloneInTheCallDoesNotLeaveItOnTheServer() {
        service.transitionCallStatus(CallStatus.PUBLISHER_FAILED)

        service.hangup(shutDownView = false, endCallForAll = false, leaveCall = false)
        verify(ncApi, never()).leaveCall(anyOrNull(), any(), anyOrNull())

        service.hangup(shutDownView = false, endCallForAll = false, leaveCall = true)
        verify(ncApi).leaveCall(anyOrNull(), any(), eq(null))
    }

    @Test
    fun aHangupOfAScreenLeftNeverEndsTheCallForTheOthers() {
        // the join was requested by an earlier instance that is gone: the flag of the join is not set
        service.hangup(shutDownView = false, endCallForAll = true, leaveCall = true)
        verify(ncApi).leaveCall(anyOrNull(), any(), eq(null))
    }

    private companion object {
        const val USER_ID = 7L
        const val TOKEN = "abc123"
    }
}
