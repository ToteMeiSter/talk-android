/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 */
package com.nextcloud.talk.activities

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.call.MessageSenderNoMcu
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.events.WebSocketCommunicationEvent
import com.nextcloud.talk.models.json.capabilities.CapabilitiesDto
import com.nextcloud.talk.models.json.capabilities.SpreedCapabilityDto
import com.nextcloud.talk.models.json.generic.GenericOverall
import com.nextcloud.talk.services.CallForegroundService
import com.nextcloud.talk.services.CallUiState
import com.nextcloud.talk.signaling.SignalingMessageReceiver
import com.nextcloud.talk.signaling.SignalingMessageSender
import com.nextcloud.talk.webrtc.PublisherRejoinPolicy
import com.nextcloud.talk.webrtc.WebSocketInstance
import io.reactivex.Observable
import io.reactivex.android.plugins.RxAndroidPlugins
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.subjects.PublishSubject
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

/**
 * Events that arrive after the dial ended ("no answer") or while a rejoin is under way: only "call again" may leave
 * the screen of "no answer", a rejoin leaves the call on the server only when the other side was in it, and the
 * give-up deadline ends the screen. The statuses are read from the state flow of the service, which is mocked
 * together with its engine calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class CallActivityLateEventsTest {

    private lateinit var activity: CallActivity
    private val ncApi: NcApi = mock()
    private val webSocketClient: WebSocketInstance = mock()
    private val service: CallForegroundService = mock()
    private val state = MutableStateFlow(CallUiState(roomToken = "abc123"))
    private val policyClock = { SystemClock.uptimeMillis() }

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(CallActivity::class.java).get()
        val user: User = mock()
        whenever(user.id).thenReturn(7L)
        whenever(user.hasSpreedFeatureCapability(any())).thenReturn(true)
        val spreed: SpreedCapabilityDto = mock()
        whenever(spreed.features).thenReturn(listOf("signaling-v3"))
        val capabilities: CapabilitiesDto = mock()
        whenever(capabilities.spreedCapability).thenReturn(spreed)
        whenever(user.capabilities).thenReturn(capabilities)
        whenever(user.current).thenReturn(true)
        setField("conversationUser", user)
        activity.logger = mock()
        setField("ncApi", ncApi)
        setField("webSocketClient", webSocketClient)
        whenever(service.uiState).thenReturn(state)
        whenever(service.session).thenReturn(mock())
        setField("callForegroundService", service)
        val callViewModel: CallViewModel = mock()
        whenever(callViewModel.participants).thenReturn(MutableStateFlow(emptyList()))
        setField("callViewModel", callViewModel)
        setField("signalingMessageSender", mock<SignalingMessageSender>())
        setField("signalingMessageReceiver", mock<SignalingMessageReceiver>())
        setField("publisherRejoinPolicy", PublisherRejoinPolicy(policyClock))
        whenever(ncApi.leaveCall(anyOrNull(), any(), anyOrNull())).thenReturn(Observable.never<GenericOverall>())
        // the start of a join (initiateCall) only asks for the signaling settings: never answered here
        whenever(ncApi.getSignalingSettings(anyOrNull(), any())).thenReturn(Observable.never())
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setInitMainThreadSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setMainThreadSchedulerHandler { Schedulers.trampoline() }
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
        RxAndroidPlugins.reset()
        CallActivity.activeCall = null
    }

    @Test
    fun theGiveUpDeadlineDoesNotEndTheScreenOfCallAgain() {
        state.value = state.value.copy(status = CallStatus.CALLING_TIMEOUT)
        val policy = field("publisherRejoinPolicy") as PublisherRejoinPolicy
        policy.onPublisherFailed()
        // the real rejoin: arms the give-up deadline (55 s from the first failure) and the pause before the next join
        invoke("rejoinCallWithNewSession", 60_000L)

        verify(service).hangup(
            shutDownView = false,
            endCallForAll = false,
            leaveCall = false,
            rejoinDelayMillis = 60_000L
        )

        idle(56)

        // the deadline passed while the screen of "call again" was up: the call is over already
        verify(service, never()).hangup(shutDownView = true, endCallForAll = false)
        assertNull("no \"could not connect\" toast on the screen of \"call again\"", ShadowToast.getLatestToast())
    }

    @Test
    fun lateEventsAfterNoAnswerDoNotDialAgain() {
        state.value = state.value.copy(status = CallStatus.CALLING_TIMEOUT)

        // a late "hello" of the rejoin chain, a late join, a late ICE failure
        val hello = WebSocketCommunicationEvent("hello", hashMapOf("version" to "1"))
        activity.onMessageEvent(hello)
        invoke("performCall")
        invoke("rejoinAfterFailure")

        assertEquals(CallStatus.CALLING_TIMEOUT, status())
        verify(ncApi, never()).joinCall(anyOrNull(), any(), any(), any(), anyOrNull())
        verify(webSocketClient, never()).clearResumeId()
        verify(service, never()).transitionCallStatus(any())
    }

    @Test
    fun aRejoinLeavesTheCallOnTheServerOnlyAfterTheOtherSideWasInIt() {
        val policy = field("publisherRejoinPolicy") as PublisherRejoinPolicy
        state.value = state.value.copy(status = CallStatus.JOINED)

        invoke("rejoinCallWithNewSession", 5_000L)
        verify(service).hangup(
            shutDownView = false,
            endCallForAll = false,
            leaveCall = false,
            rejoinDelayMillis = 5_000L
        )

        policy.onPeerJoined()
        invoke("rejoinCallWithNewSession", 5_000L)
        verify(service).hangup(
            shutDownView = false,
            endCallForAll = false,
            leaveCall = true,
            rejoinDelayMillis = 5_000L
        )
    }

    @Test
    fun aHelloWithANewSessionWhileReconnectingLeavesTheCallOnlyAfterTheOtherSideWasInIt() {
        val policy = field("publisherRejoinPolicy") as PublisherRejoinPolicy
        whenever(webSocketClient.hasMCU()).thenReturn(false)
        val hello = WebSocketCommunicationEvent("hello", hashMapOf("version" to "1"))

        state.value = state.value.copy(status = CallStatus.RECONNECTING)
        activity.onMessageEvent(hello)
        verify(service).hangup(shutDownView = false, endCallForAll = false, leaveCall = false)

        policy.onPeerJoined()
        state.value = state.value.copy(status = CallStatus.RECONNECTING)
        activity.onMessageEvent(hello)
        verify(service).hangup(shutDownView = false, endCallForAll = false, leaveCall = true)
    }

    @Test
    fun aHelloAfterNoAnswerRefreshesTheSenderButDoesNotJoinOrChangeTheState() {
        whenever(webSocketClient.hasMCU()).thenReturn(false)
        state.value = state.value.copy(status = CallStatus.CALLING_TIMEOUT)
        assertNull(field("messageSender"))

        activity.onMessageEvent(WebSocketCommunicationEvent("hello", hashMapOf("version" to "1")))

        assertNotNull("\"call again\" reuses the sender of the reconnected signaling", field("messageSender"))
        assertEquals(CallStatus.CALLING_TIMEOUT, status())
        verify(webSocketClient, never()).clearResumeId()
        verify(ncApi, never()).getSignalingSettings(anyOrNull(), any())
        verify(ncApi, never()).joinCall(anyOrNull(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun aJoinAnsweredAfterNoAnswerLeavesTheCallAgainAndDoesNotAskForTheRoom() {
        val join = PublishSubject.create<GenericOverall>()
        whenever(ncApi.joinCall(anyOrNull(), any(), any(), any(), anyOrNull())).thenReturn(join)
        setField("messageSender", MessageSenderNoMcu(mock(), emptySet(), mutableListOf()))
        state.value = state.value.copy(status = CallStatus.PUBLISHER_FAILED)
        invoke("performCall")

        state.value = state.value.copy(status = CallStatus.CALLING_TIMEOUT)
        join.onNext(GenericOverall())

        verify(service).leaveCallSilently()
        verify(ncApi, never()).getRoom(anyOrNull(), any())
        assertEquals(CallStatus.CALLING_TIMEOUT, status())
    }

    @Test
    fun aJoinThatFailsAfterNoAnswerKeepsTheScreenOfCallAgain() {
        val join = PublishSubject.create<GenericOverall>()
        whenever(ncApi.joinCall(anyOrNull(), any(), any(), any(), anyOrNull())).thenReturn(join)
        setField("messageSender", MessageSenderNoMcu(mock(), emptySet(), mutableListOf()))
        state.value = state.value.copy(status = CallStatus.PUBLISHER_FAILED)
        invoke("performCall")

        state.value = state.value.copy(status = CallStatus.CALLING_TIMEOUT)
        join.onError(java.io.IOException("late"))

        assertEquals(CallStatus.CALLING_TIMEOUT, status())
        assertTrue("the activity is not finished", !activity.isFinishing)
        verify(ncApi, never()).getRoom(anyOrNull(), any())
        verify(service, never()).hangup(shutDownView = true, endCallForAll = false)
    }

    private fun status(): CallStatus? = state.value.status

    private fun idle(seconds: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)
    }

    private fun invoke(name: String, vararg args: Any) {
        val method = CallActivity::class.java.declaredMethods.first {
            it.name == name && it.parameterCount == args.size
        }
        method.isAccessible = true
        method.invoke(activity, *args)
    }

    private fun field(name: String): Any? =
        CallActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun setField(name: String, value: Any?) {
        CallActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }
}
