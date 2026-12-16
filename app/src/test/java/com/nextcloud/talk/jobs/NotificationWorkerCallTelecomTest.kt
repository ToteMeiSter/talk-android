/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.jobs

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Color
import android.os.Looper
import android.telecom.DisconnectCause
import androidx.core.app.NotificationManagerCompat
import androidx.core.telecom.CallControlScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.github.aurae.retrofit2.LoganSquareConverterFactory
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.application.NextcloudTalkApplicationComponent
import com.nextcloud.talk.call.TelecomManager
import com.nextcloud.talk.chat.data.network.ChatNetworkDataSource
import com.nextcloud.talk.data.database.dao.ConversationsDao
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.logger.Logger
import com.nextcloud.talk.models.domain.ConversationModel
import com.nextcloud.talk.models.json.capabilities.CapabilitiesDto
import com.nextcloud.talk.models.json.capabilities.SpreedCapabilityDto
import com.nextcloud.talk.models.json.conversations.ConversationEnums
import com.nextcloud.talk.call.RingingCallRegistry
import com.nextcloud.talk.users.UserManager
import com.nextcloud.talk.utils.NotificationUtils
import com.nextcloud.talk.utils.bundle.BundleKeys
import com.nextcloud.talk.utils.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import retrofit2.Retrofit
import retrofit2.adapter.rxjava2.RxJava2CallAdapterFactory
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * A call push runs through two [NotificationWorker]s: stage 1 rings from the push and registers the call with
 * Telecom, stage 2 (another worker, started by the system) asks the server. The Telecom call of stage 1 must not
 * outlive the ring: not when stage 2 learns that the call is over, and not when stage 2 runs after the ring ended.
 *
 * Both workers are the real class with the real [TelecomManager]; the server is a [MockWebServer]. Telecom itself is
 * never bound in a unit test, so "ended" is the decision of the [TelecomManager]: it drops the call and sends Telecom
 * one disconnect with the cause the test expects. That Telecom ends the call on it is left to the smoke test.
 */
@Suppress("TooManyFunctions")
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationWorkerCallTelecomTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var user: User
    private lateinit var telecomManager: TelecomManager
    private lateinit var callControlScope: CallControlScope
    private lateinit var workerContext: WorkerContext
    private var notificationId = 0

    /** What the server answers in stage 2 about the room of the call. */
    private var room: ConversationModel = serverRoom(hasCall = true)

    /** The causes [TelecomManager] sent to Telecom to end a call of the test, in order. */
    private val disconnectCauses = mutableListOf<Int>()

    private val logger: Logger = mock()
    private val appPreferences: AppPreferences = mock()
    private val userManager: UserManager = mock()
    private val conversationsDao: ConversationsDao = mock()
    private val ringingCallRegistry = RingingCallRegistry()
    private val appScope = CoroutineScope(UnconfinedTestDispatcher())
    private val chatNetwork: ChatNetworkDataSource = mock {
        on { getRoom(any(), any()) } doSuspendableAnswer { room }
    }

    // The workers this test built itself get their dependencies; a worker the WorkManager of the test may start
    // on its own gets none and stops at once.
    private val ownWorkers: MutableSet<NotificationWorker> =
        Collections.newSetFromMap(IdentityHashMap())
    private val knownStageTwoWork = mutableListOf<UUID>()
    private var pushCount = 0

    // the setters of the singleton are not public: only the real application sets them
    private val sharedApplicationField = NextcloudTalkApplication::class.java
        .getDeclaredField("sharedApplication")
        .apply { isAccessible = true }
    private val callControlScopeField = TelecomManager::class.java
        .getDeclaredField("currentCallControlScope")
        .apply { isAccessible = true }
    private var previousApplication: NextcloudTalkApplication? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        workerContext = WorkerContext(context)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        server = MockWebServer()
        server.start()
        user = User(
            id = USER_ID,
            userId = "me",
            username = "me",
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = "app-password",
            capabilities = CapabilitiesDto().apply {
                spreedCapability = SpreedCapabilityDto().apply { features = listOf(FEATURE_CONVERSATION_V4) }
            }
        )
        telecomManager = TelecomManager(telecomContext(), mock())

        // Telecom hands the scope out when it adds the call; it never does here, so the test lends its own
        callControlScope = mock()
        whenever { callControlScope.disconnect(any()) }.doSuspendableAnswer {
            disconnectCauses += it.getArgument<DisconnectCause>(0).code
            null
        }

        whenever { userManager.getUserWithId(USER_ID) }.doSuspendableAnswer { user }
        whenever(conversationsDao.getConversationForUser(USER_ID, ROOM_TOKEN)).thenReturn(flowOf(null))

        previousApplication = sharedApplicationField.get(null) as NextcloudTalkApplication?
        sharedApplicationField.set(null, applicationInjecting(retrofit()))
    }

    @After
    fun tearDown() {
        sharedApplicationField.set(null, previousApplication)
        server.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `stage two withdraws the Telecom call of stage one when the caller hung up`() {
        // the caller left before the ring time ran out: the first poll of stage 2 finds nobody in the call
        server.enqueue(nobodyInTheCall())
        val stageTwoInput = ringFromPush()

        runStageTwo(stageTwoInput)

        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertCallEndedWith(DisconnectCause.MISSED)
        assertEquals(
            "stage 2 polled the participants of the call",
            "/ocs/v2.php/apps/spreed/api/v4/call/$ROOM_TOKEN",
            requestedPath()
        )
    }

    @Test
    fun `stage two ends the Telecom call of stage one when the server says the call is over`() {
        // the caller left before stage 2 asked the server: the room reports no call
        room = serverRoom(hasCall = false)
        val stageTwoInput = ringFromPush()

        runStageTwo(stageTwoInput)

        assertCallEndedWith(DisconnectCause.MISSED)
        assertEquals("the server was asked for the room, not for the participants", 0, server.requestCount)
    }

    @Test
    fun `a late stage two ends the Telecom call whose ring timed out`() {
        // the network came up for the app after the ring time ran out: the timeout of the notification took it down
        // long ago, the Telecom call of stage 1 is all that is left of the call
        val stageTwoInput = ringFromPush()

        letRingTimeoutDismiss()
        runStageTwo(stageTwoInput)

        assertCallEndedWith(DisconnectCause.MISSED)
        assertEquals("the server was not asked about a call that is over", 0, server.requestCount)
    }

    @Test
    fun `a late stage two leaves an answered call alone`() {
        val stageTwoInput = ringFromPush()
        // answered on this device: the call screen took the notification down
        telecomManager.markIncomingCallAnswered(ROOM_TOKEN)
        letRingTimeoutDismiss()

        runStageTwo(stageTwoInput)

        assertTrue("an answered call is not missed", telecomManager.hasActiveCall(ROOM_TOKEN))
        assertTrue("Telecom was told nothing", disconnectCauses.isEmpty())
    }

    @Test
    fun `a late stage two of an earlier call does not end a newer call for the same room`() {
        val earlierStageTwoInput = ringFromPush()
        // the earlier call was declined, a second call for the same room rings afterwards
        telecomManager.endRingingCall(ROOM_TOKEN, DisconnectCause.REJECTED)
        disconnectCauses.clear()
        dismissNotification()
        aMomentPasses()
        val newerStageTwoInput = ringFromPush()
        assertTrue("the newer call rings in Telecom", telecomManager.hasActiveCall(ROOM_TOKEN))

        runStageTwo(earlierStageTwoInput)

        assertTrue("the newer call still rings", telecomManager.hasActiveCall(ROOM_TOKEN))
        assertTrue("Telecom was told nothing about the newer call", disconnectCauses.isEmpty())

        // the newer call is ended by its own stage 2 once its notification is gone: the guard above is not empty
        letRingTimeoutDismiss()
        runStageTwo(newerStageTwoInput)

        assertCallEndedWith(DisconnectCause.MISSED)
    }

    @Test
    fun `a delete push ends the Telecom call of stage one without the network`() {
        ringFromPush()

        assertTrue("the delete push succeeded", worker(deletePushInput()).doWork() is ListenableWorker.Result.Success)

        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertCallEndedWith(DisconnectCause.MISSED)
        assertEquals("the call was ended by stage 1, the server was not asked", 0, server.requestCount)
    }

    @Test
    fun `a delete push after the ring timed out still ends the Telecom call`() {
        ringFromPush()
        // the notification is gone after the ring timeout: the registration id cannot be read from it any more
        dismissNotification()

        assertTrue("the delete push succeeded", worker(deletePushInput()).doWork() is ListenableWorker.Result.Success)

        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertCallEndedWith(DisconnectCause.MISSED)
        assertEquals("the server was not asked", 0, server.requestCount)
    }

    @Test
    fun `after a delete push the next call registers with Telecom again`() {
        ringFromPush()
        assertTrue(worker(deletePushInput()).doWork() is ListenableWorker.Result.Success)
        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        disconnectCauses.clear()

        // a new call of another room: its stage 1 must reach Telecom, not sink into the ghost of the first call
        aMomentPasses()
        val nextStageTwoInput = ringFromPush(NEXT_ROOM_TOKEN)

        assertTrue("the next call rings in Telecom", telecomManager.hasActiveCall(NEXT_ROOM_TOKEN))

        // and its own stage 2 ends its own Telecom call, not the ghost of the first one
        room = serverRoom(hasCall = false)
        runStageTwo(nextStageTwoInput)
        assertCallEndedWith(DisconnectCause.MISSED, roomToken = NEXT_ROOM_TOKEN)
    }

    @Test
    fun `a delete-all push ends the Telecom call of stage one`() {
        ringFromPush()

        assertTrue(
            "the delete-all push succeeded",
            worker(deleteAllPushInput()).doWork() is ListenableWorker.Result.Success
        )

        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertCallEndedWith(DisconnectCause.MISSED)
    }

    @Test
    fun `a delete-multiple push ends the Telecom call of stage one`() {
        ringFromPush()

        assertTrue(
            "the delete-multiple push succeeded",
            worker(deleteMultiplePushInput()).doWork() is ListenableWorker.Result.Success
        )

        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertCallEndedWith(DisconnectCause.MISSED)
    }

    @Test
    fun `a delete push leaves an answered call alone`() {
        ringFromPush()
        // answered on this device: the delete push of the ended ring must not kill the picked-up call
        telecomManager.markIncomingCallAnswered(ROOM_TOKEN)

        assertTrue(worker(deletePushInput()).doWork() is ListenableWorker.Result.Success)

        awaitOnMainThread { telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertTrue("an answered call is not ended by a delete push", telecomManager.hasActiveCall(ROOM_TOKEN))
        assertTrue("Telecom was told nothing", disconnectCauses.isEmpty())
    }

    @Test
    fun `a delete push and a late stage two end the Telecom call once`() {
        val stageTwoInput = ringFromPush()

        assertTrue(worker(deletePushInput()).doWork() is ListenableWorker.Result.Success)
        runStageTwo(stageTwoInput)

        awaitOnMainThread { !telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertEquals("one disconnect, no duplicate", listOf(DisconnectCause.MISSED), disconnectCauses)
        assertEquals("the server was not asked", 0, server.requestCount)
    }

    @Test
    fun `a delete push that ran before stage one still lets stage two end the call`() {
        // the push of the delete overtook the push of the call: nothing to end yet, and stage 2 was enqueued
        // after the delete had canceled stage 2 by name, so the ready branch of stage 2 remains
        pushCount++ // the nid of the call push the delete overtook
        assertTrue(worker(deletePushInput()).doWork() is ListenableWorker.Result.Success)
        val stageTwoInput = ringFromPush()

        room = serverRoom(hasCall = false)
        runStageTwo(stageTwoInput)

        assertCallEndedWith(DisconnectCause.MISSED)
    }

    @Test
    fun `a redelivered call push adds no second Telecom call`() {
        ringFromPush()
        val nid = FIRST_PUSH_NOTIFICATION_ID + pushCount
        aMomentPasses()

        // the same push delivered again: stage 1 rings from it once more, Telecom must keep one call
        val redelivered = Data.Builder()
            .putLong(BundleKeys.KEY_NOTIFICATION_USER_ID, USER_ID)
            .putString(BundleKeys.KEY_NOTIFICATION_CLEARTEXT_SUBJECT, callPushSubject(ROOM_TOKEN, nid))
            .build()
        assertTrue("the redelivered push succeeded", worker(redelivered).doWork() is ListenableWorker.Result.Success)

        awaitOnMainThread { telecomManager.hasActiveCall(ROOM_TOKEN) }
        assertTrue("one Telecom call, no second registration", telecomManager.hasActiveCall(ROOM_TOKEN))
        assertTrue("Telecom was told nothing", disconnectCauses.isEmpty())
        assertEquals(
            "the redelivery did not enqueue a second stage 2",
            0,
            stageTwoWorkCount()
        )
    }

    @Test
    fun `a Telecom call that ended unattended is written to the log`() {
        // without the line the log cannot tell a call that rang and was missed from no call at all
        room = serverRoom(hasCall = false)
        val stageTwoInput = ringFromPush()

        runStageTwo(stageTwoInput)

        val lines = ShadowLog.getLogsForTag(TELECOM_TAG).map { it.msg }.filter { it.contains(OUTCOME_PREFIX) }
        assertEquals("one line per ended call", 1, lines.size)
        assertTrue("it names the cause: ${lines.first()}", lines.first().contains("cause=MISSED"))
    }

    /** Stage 1 of a fresh call push: rings, registers the call with Telecom, enqueues stage 2; the input of it. */
    private fun ringFromPush(roomToken: String = ROOM_TOKEN): Data {
        val stageOne = worker(callPushInput(roomToken))
        assertTrue("stage 1 succeeded", stageOne.doWork() is ListenableWorker.Result.Success)

        val stageTwoInput = enqueuedStageTwoInput()
        notificationId = stageTwoInput.getLong(BundleKeys.KEY_NOTIFICATION_STAGE1_TIME, 0L).toInt()
        assertTrue(
            "stage 1 shows the ringing notification",
            NotificationUtils.isNotificationVisible(context, notificationId)
        )
        assertTrue("stage 1 registered the ringing call with Telecom", telecomManager.hasActiveCall(roomToken))
        // as if Telecom had added the call and handed its scope to the app
        callControlScopeField.set(telecomManager, callControlScope)
        return stageTwoInput
    }

    /** Stage 2 as the system starts it: a new worker with the input stage 1 handed over. */
    private fun runStageTwo(stageTwoInput: Data) {
        assertTrue("stage 2 succeeded", worker(stageTwoInput).doWork() is ListenableWorker.Result.Success)
    }

    /** TelecomManager dropped the call and told Telecom to disconnect it with [cause], once. */
    private fun assertCallEndedWith(cause: Int, roomToken: String = ROOM_TOKEN) {
        assertFalse(
            "The Telecom call outlived the ring: it is still registered",
            telecomManager.hasActiveCall(roomToken)
        )
        assertEquals("the cause TelecomManager sent to Telecom", listOf(cause), disconnectCauses)
    }

    /** The system takes the notification of the call down at the end of the ring: what its timeout does. */
    private fun letRingTimeoutDismiss() {
        // Robolectric keeps a notification past its timeout, so the step of the system is done here
        dismissNotification()
    }

    private fun dismissNotification() {
        NotificationManagerCompat.from(context).cancel(notificationId)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Time passes, so that the next push gets a notification of its own. */
    private fun aMomentPasses() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        Thread.sleep(SAME_MOMENT_MS)
    }

    private fun callPushInput(roomToken: String = ROOM_TOKEN): Data {
        pushCount++
        val subject = callPushSubject(roomToken, FIRST_PUSH_NOTIFICATION_ID + pushCount)
        return Data.Builder()
            .putLong(BundleKeys.KEY_NOTIFICATION_USER_ID, USER_ID)
            .putString(BundleKeys.KEY_NOTIFICATION_CLEARTEXT_SUBJECT, subject)
            .build()
    }

    /** The delete push of the server for the notification of the last call push. */
    private fun deletePushInput(): Data =
        deleteInput("""{"app":"spreed","type":"delete","delete":true,"id":"room1","nid":${callPushNid()}}""")

    private fun deleteAllPushInput(): Data =
        deleteInput("""{"app":"spreed","type":"delete","delete-all":true,"id":"room1","nid":${callPushNid()}}""")

    private fun deleteMultiplePushInput(): Data {
        val nid = callPushNid()
        val subject = """{"app":"spreed","type":"delete","delete-multiple":true,"id":"room1","nids":[$nid]}"""
        return deleteInput(subject)
    }

    /** The server notification id the last call push carried. */
    private fun callPushNid(): Long = FIRST_PUSH_NOTIFICATION_ID + pushCount

    private fun deleteInput(subject: String): Data =
        Data.Builder()
            .putLong(BundleKeys.KEY_NOTIFICATION_USER_ID, USER_ID)
            .putString(BundleKeys.KEY_NOTIFICATION_CLEARTEXT_SUBJECT, subject)
            .build()

    /** The stage-2 work requests of the account the test WorkManager holds. */
    private fun stageTwoWorkCount(): Int =
        WorkManager.getInstance(context)
            .getWorkInfosByTag(NotificationWorker.networkStageTag(USER_ID))
            .get()
            .count { it.id !in knownStageTwoWork }

    /** The input of the stage 2 that stage 1 enqueued for the push, as WorkManager stored it. */
    private fun enqueuedStageTwoInput(): Data {
        val workManager = WorkManager.getInstance(context)
        val workId = workManager.getWorkInfosByTag(NotificationWorker.networkStageTag(USER_ID))
            .get()
            .map { it.id }
            .first { it !in knownStageTwoWork }
        knownStageTwoWork += workId
        val spec = (workManager as WorkManagerImpl).workDatabase.workSpecDao().getWorkSpec(workId.toString())
        return requireNotNull(spec) { "stage 2 of the call push is not enqueued" }.input
    }

    private fun worker(input: Data): NotificationWorker =
        TestListenableWorkerBuilder<NotificationWorker>(workerContext)
            .setInputData(input)
            .build()
            .also { ownWorkers += it }

    /** The server of the test: stage 2 asks it for the participants of the call. */
    private fun retrofit(): Retrofit =
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addCallAdapterFactory(RxJava2CallAdapterFactory.create())
            .addConverterFactory(LoganSquareConverterFactory.create())
            .build()

    /** The application as the workers see it: its component hands this test's workers their dependencies. */
    private fun applicationInjecting(retrofit: Retrofit): NextcloudTalkApplication {
        val client = OkHttpClient()
        val component = mock<NextcloudTalkApplicationComponent> {
            on { inject(any<NotificationWorker>()) } doAnswer {
                it.getArgument<NotificationWorker>(0).takeIf { target -> target in ownWorkers }?.apply {
                    logger = this@NotificationWorkerCallTelecomTest.logger
                    appPreferences = this@NotificationWorkerCallTelecomTest.appPreferences
                    telecomManager = this@NotificationWorkerCallTelecomTest.telecomManager
                    userManager = this@NotificationWorkerCallTelecomTest.userManager
                    conversationsDao = this@NotificationWorkerCallTelecomTest.conversationsDao
                    chatNetworkDataSource = chatNetwork
                    this.retrofit = retrofit
                    okHttpClient = client
                    this.appScope = this@NotificationWorkerCallTelecomTest.appScope
                    ringingCallRegistry = this@NotificationWorkerCallTelecomTest.ringingCallRegistry
                }
                Unit
            }
        }
        return mock {
            on { applicationContext } doReturn workerContext
            on { componentApplication } doReturn component
        }
    }

    /** As in TelecomManagerTest: Telecom is never bound, a registered call stays registered until it is ended. */
    private fun telecomContext(): Context {
        val platformTelecom = mock<android.telecom.TelecomManager>()
        val telecomContext = mock<Context>()
        whenever(telecomContext.packageName).thenReturn("com.nextcloud.talk2")
        whenever(telecomContext.getSystemService(Context.TELECOM_SERVICE)).thenReturn(platformTelecom)
        whenever(telecomContext.getSystemService(android.telecom.TelecomManager::class.java))
            .thenReturn(platformTelecom)
        whenever(telecomContext.applicationContext).thenReturn(telecomContext)
        return telecomContext
    }

    /** Lets the main thread run what the poll threads posted, until [condition] holds or the wait ran out. */
    private fun awaitOnMainThread(condition: () -> Boolean) {
        // bounded by tries, not by a clock: the clocks of Robolectric may stand still
        var tries = 0
        while (!condition() && tries < MAX_POLLS) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MS)
            tries++
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun requestedPath(): String =
        requireNotNull(server.takeRequest(REQUEST_WAIT_S, TimeUnit.SECONDS)) { "stage 2 did not poll" }
            .url
            .encodedPath

    /**
     * The context of the workers. The app is built without resources for unit tests, so the reads of the call
     * notifications (the tint and the name of a CallStyle action icon, the text of "missed call") are answered here;
     * everything else goes to the context of the test, also its notification manager.
     */
    private class WorkerContext(base: Context) : ContextWrapper(base) {
        private val resources = mock<Resources> {
            on { getString(any()) } doReturn "Missed call"
            on { getColor(any()) } doReturn Color.WHITE
            on { getColor(any(), any()) } doReturn Color.WHITE
            on { getResourceName(any()) } doReturn "${base.packageName}:0"
        }

        override fun getApplicationContext(): Context = this

        override fun getResources(): Resources = resources
    }

    private companion object {
        private const val USER_ID = 7L
        private const val ROOM_TOKEN = "room1"
        private const val NEXT_ROOM_TOKEN = "room2"
        private const val FEATURE_CONVERSATION_V4 = "conversation-v4"
        private const val FIRST_PUSH_NOTIFICATION_ID = 4242L
        private const val PARTICIPANTS_EMPTY =
            """{"ocs":{"meta":{"status":"ok","statuscode":200,"message":"OK"},"data":[]}}"""
        private const val MAX_POLLS = 500
        private const val POLL_MS = 20L
        private const val SAME_MOMENT_MS = 5L
        private const val REQUEST_WAIT_S = 5L
        private const val TELECOM_TAG = "TelecomManager"
        private const val OUTCOME_PREFIX = "Unattended incoming call ended"

        /** The call push of the server for the notification [notificationId]: one stage 2 per push. */
        private fun callPushSubject(roomToken: String, notificationId: Long): String =
            """{"app":"spreed","type":"call","subject":"Incoming call","id":"$roomToken","nid":$notificationId}"""

        /** The server's answer to the participants poll: nobody is in the call any more. */
        private fun nobodyInTheCall(): MockResponse = MockResponse(body = PARTICIPANTS_EMPTY)

        /** A group conversation of the server as stage 2 reads it. */
        private fun serverRoom(hasCall: Boolean): ConversationModel =
            mock {
                on { this.hasCall } doReturn hasCall
                on { token } doReturn ROOM_TOKEN
                on { displayName } doReturn "Guest"
                on { name } doReturn "guest"
                on { callFlag } doReturn 0
                on { type } doReturn ConversationEnums.ConversationType.ROOM_GROUP_CALL
            }
    }
}
