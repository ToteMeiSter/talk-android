/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 */
package com.nextcloud.talk.activities

import android.app.Application
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.events.WebSocketCommunicationEvent
import com.nextcloud.talk.models.json.capabilities.CapabilitiesDto
import com.nextcloud.talk.models.json.capabilities.SpreedCapabilityDto
import com.nextcloud.talk.services.CallForegroundService
import com.nextcloud.talk.services.CallUiState
import com.nextcloud.talk.signaling.SignalingMessageReceiver
import com.nextcloud.talk.signaling.SignalingMessageSender
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * A room join that fails after the dial ended ("no answer") must not start a new join or leave the screen of
 * "call again"; on a live call the service refreshes the room session and the join is tried again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class CallActivityRoomJoinFailedTest {

    private lateinit var activity: CallActivity
    private val ncApi: NcApi = mock()
    private val service: CallForegroundService = mock()
    private val state = MutableStateFlow(CallUiState(roomToken = "abc123"))

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(CallActivity::class.java).get()
        val user: User = mock()
        whenever(user.id).thenReturn(7L)
        whenever(user.hasSpreedFeatureCapability(any())).thenReturn(true)
        val spreed: SpreedCapabilityDto = mock()
        whenever(spreed.features).thenReturn(listOf("conversation-v4"))
        val capabilities: CapabilitiesDto = mock()
        whenever(capabilities.spreedCapability).thenReturn(spreed)
        whenever(user.capabilities).thenReturn(capabilities)
        setField("conversationUser", user)
        activity.logger = mock()
        setField("ncApi", ncApi)
        whenever(service.uiState).thenReturn(state)
        whenever(service.session).thenReturn(mock())
        setField("callForegroundService", service)
        val callViewModel: CallViewModel = mock()
        whenever(callViewModel.participants).thenReturn(MutableStateFlow(emptyList()))
        setField("callViewModel", callViewModel)
        setField("signalingMessageSender", mock<SignalingMessageSender>())
        setField("signalingMessageReceiver", mock<SignalingMessageReceiver>())
        whenever(ncApi.joinRoom(anyOrNull(), any(), anyOrNull())).thenReturn(io.reactivex.Observable.never())
    }

    @Test
    fun aLateRoomJoinFailureAfterNoAnswerNeitherJoinsNorLeavesTheScreen() {
        state.value = state.value.copy(status = CallStatus.CALLING_TIMEOUT)

        activity.onMessageEvent(WebSocketCommunicationEvent("roomJoinFailed", hashMapOf("version" to "1")))

        assertEquals(CallStatus.CALLING_TIMEOUT, status())
        assertNull("no \"join failed\" toast on the screen of \"call again\"", ShadowToast.getLatestToast())
        assertFalse("the screen stays", activity.isFinishing)
        verify(service, never()).onRoomJoinFailed()
    }

    @Test
    fun aRoomJoinFailureOnALiveCallIsRetriedWithAFreshRoomSession() {
        state.value = state.value.copy(status = CallStatus.CONNECTING)
        whenever(service.onRoomJoinFailed()).thenReturn(true)

        activity.onMessageEvent(WebSocketCommunicationEvent("roomJoinFailed", hashMapOf("version" to "1")))

        verify(service).onRoomJoinFailed()
        assertNull("no \"join failed\" toast while the join is retried", ShadowToast.getLatestToast())
        assertFalse("the screen stays", activity.isFinishing)
    }

    private fun status(): CallStatus? = state.value.status

    private fun field(name: String): Any? =
        CallActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun setField(name: String, value: Any?) {
        CallActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }
}
