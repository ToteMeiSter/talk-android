/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.chat.viewmodels

import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.WorkManagerTestInitHelper
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.chat.data.ChatMessageRepository
import com.nextcloud.talk.chat.data.model.ChatMessage
import com.nextcloud.talk.chat.data.network.ChatMessageSyncer
import com.nextcloud.talk.conversationlist.data.network.ConversationListUpdater
import com.nextcloud.talk.data.database.mappers.asEntity
import com.nextcloud.talk.data.database.model.SendStatus
import com.nextcloud.talk.data.source.local.TalkDatabase
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.data.user.model.UserEntity
import com.nextcloud.talk.jobs.ReadMarkerSyncWorker
import com.nextcloud.talk.models.domain.ConversationModel
import com.nextcloud.talk.models.json.chat.ChatMessageDto
import com.nextcloud.talk.models.json.conversations.ConversationDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.invocation.InvocationOnMock
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The read marker path of the real [ChatViewModel] once the newest message was seen: onNewestMessageSeen ->
 * local read state in the repository -> ReadMarkerSyncWorker.
 *
 * The local writes of the repository go to the real [ConversationListUpdater] on a real database in memory, as
 * [com.nextcloud.talk.chat.data.network.OfflineFirstChatRepository] does them: the unread count is counted by the DAO
 * over the stored messages, and the view model sees the stored read marker of the conversation entry afterwards.
 * What goes to the server is read from the input of the worker work in the queue.
 */
@Suppress("TooManyFunctions")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChatViewModelReadMarkerTest {

    private lateinit var viewModel: ChatViewModel
    private lateinit var db: TalkDatabase
    private lateinit var updater: ConversationListUpdater

    // the setter of the singleton is protected: only the real application sets it
    private val sharedApplicationField = NextcloudTalkApplication::class.java
        .getDeclaredField("sharedApplication")
        .apply { isAccessible = true }
    private var previousApplication: NextcloudTalkApplication? = null

    private val currentUser = User().apply {
        id = ACCOUNT_ID
        userId = "me"
    }

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        // the conversation starts with unread messages: stored marker 2620, the messages 2621 to 2623 lie above it
        db = Room.inMemoryDatabaseBuilder(context, TalkDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking {
            db.usersDao().saveUser(
                UserEntity(id = ACCOUNT_ID, userId = "me", username = "me", baseUrl = BASE_URL)
            )
            db.conversationsDao().upsertConversations(
                ACCOUNT_ID,
                listOf(
                    ConversationDto(
                        token = ROOM_TOKEN,
                        lastActivity = LOCAL_MARKER.toLong(),
                        lastReadMessage = STORED_MARKER,
                        lastCommonReadMessage = 0,
                        unreadMessages = UNREAD_AT_START,
                        lastMessage = storedMessage(LOCAL_MARKER)
                    ).asEntity(ACCOUNT_ID)
                )
            )
            db.chatMessagesDao().upsertChatMessages(
                (STORED_MARKER + 1..LOCAL_MARKER).map { storedMessage(it).asEntity(ACCOUNT_ID) }
            )
        }
        updater = ConversationListUpdater(db.chatMessagesDao(), db.chatBlocksDao(), db.conversationsDao())

        previousApplication = sharedApplicationField.get(null) as NextcloudTalkApplication?
        val application = mock<NextcloudTalkApplication>()
        whenever(application.applicationContext).thenReturn(context)
        sharedApplicationField.set(null, application)

        viewModel = newViewModel()
        storedMarker(STORED_MARKER)
    }

    @After
    fun tearDown() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        sharedApplicationField.set(null, previousApplication)
        db.close()
    }

    @Test
    fun `an own message on its way does not hold the marker back`() {
        messages(ownMessage(-77, SendStatus.PENDING), incomingMessage(LOCAL_MARKER))

        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("marker is sent", listOf(LOCAL_MARKER), queuedMarkers())
        assertEquals(LOCAL_MARKER, storedMarkerInDatabase())
    }

    @Test
    fun `a confirmed own message moves the marker to the message and sends it`() {
        messages(ownMessage(OWN_MESSAGE_ID, null), incomingMessage(LOCAL_MARKER))

        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("marker is sent", listOf(OWN_MESSAGE_ID), queuedMarkers())
        assertEquals("never below the own message", OWN_MESSAGE_ID, storedMarkerInDatabase())
    }

    @Test
    fun `a shared file that waits for its server copy holds the marker`() {
        // the share (SENT_PENDING_ACK) still carries its temporary id: accepting it moves the marker on
        // the server to the share's new id, so nothing is sent before - not even a marker below the share.
        // The local unread count is lowered all the same, like marking a chat read always does locally.
        assertEquals("the conversation starts unread", UNREAD_AT_START, unreadCount())
        messages(ownMessage(-5, SendStatus.SENT_PENDING_ACK).apply { fileShare() }, incomingMessage(LOCAL_MARKER))

        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("no marker is queued for the server", emptyList<Int>(), queuedMarkers())
        assertEquals("nothing is pending for the server", null, updater.pendingReadMarker(INTERNAL_CONVERSATION_ID))
        assertEquals("held at the stored marker", STORED_MARKER, storedMarkerInDatabase())
        assertEquals("the unread count is what lies above the seen message", 0, unreadCount())
    }

    @Test
    fun `a shared file moves the marker once its server copy arrived`() {
        // one conversation: first the share waits and nothing is sent, then its confirmed server copy
        // arrives and the marker advances to it
        messages(ownMessage(-5, SendStatus.SENT_PENDING_ACK).apply { fileShare() }, incomingMessage(LOCAL_MARKER))
        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("no marker before the server copy", emptyList<Int>(), queuedMarkers())
        assertEquals("the unread count followed locally", 0, unreadCount())
        assertEquals("held at the stored marker", STORED_MARKER, storedMarkerInDatabase())

        messages(ownMessage(SHARED_FILE_ID, null).apply { fileShare() }, incomingMessage(LOCAL_MARKER))
        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the marker is sent once, to the confirmed share", listOf(SHARED_FILE_ID), queuedMarkers())
        assertEquals("advances to the confirmed share", SHARED_FILE_ID, storedMarkerInDatabase())
    }

    @Test
    fun `a shared file that is still uploading does not hold the marker back`() {
        // a share that has not been accepted yet (PENDING) has no server message to protect: the marker
        // goes out at once, like it does for an ordinary own message on its way
        messages(ownMessage(-6, SendStatus.PENDING).apply { fileShare() }, incomingMessage(LOCAL_MARKER))

        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the marker of the placeholder goes out at once", listOf(LOCAL_MARKER), queuedMarkers())
        assertEquals(LOCAL_MARKER, storedMarkerInDatabase())
    }

    @Test
    fun `a window around an old message does not make the view model forget the own message just sent`() {
        messages(ownMessage(OWN_MESSAGE_ID, null), incomingMessage(LOCAL_MARKER))
        openOldMessageWindow(incomingMessage(OLD_MESSAGE_ID))

        viewModel.onNewestMessageSeen(LOCAL_MARKER)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("marker is sent", listOf(OWN_MESSAGE_ID), queuedMarkers())
        assertEquals("never below the own message", OWN_MESSAGE_ID, storedMarkerInDatabase())
    }

    // the chat shows a window around a quoted or searched message that is far from the newest messages;
    // the database then delivers that window instead of the newest messages
    private fun openOldMessageWindow(vararg window: ChatMessage) {
        fun field(name: String) = ChatViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        (field("contextAnchorMessageId").get(viewModel) as MutableStateFlow<Long?>).value = OLD_MESSAGE_ID.toLong()
        @Suppress("UNCHECKED_CAST")
        (field("_chatMode").get(viewModel) as MutableStateFlow<ChatViewModel.ChatMode>).value =
            ChatViewModel.ChatMode.OLD_CHATBLOCK_MODE
        ChatViewModel::class.java.getDeclaredMethod("onMessagesChanged", List::class.java)
            .apply { isAccessible = true }
            .invoke(viewModel, window.toList())
    }

    private fun storedMarker(value: Int) {
        val conversation = mock<ConversationModel>()
        whenever(conversation.lastReadMessage).thenReturn(value)
        @Suppress("UNCHECKED_CAST")
        val state = viewModel.uiState as MutableStateFlow<ChatViewModel.ChatUiState>
        state.value = state.value.copy(conversation = conversation)
    }

    private fun messages(vararg messages: ChatMessage) {
        ChatViewModel::class.java.getDeclaredField("latestMessages")
            .apply { isAccessible = true }
            .set(viewModel, messages.toList())
    }

    private fun conversationEntry() =
        runBlocking {
            requireNotNull(db.conversationsDao().getConversationForUser(ACCOUNT_ID, ROOM_TOKEN).first())
        }

    /** The conversation entry as the list shows it: what Room keeps. */
    private fun unreadCount(): Int = conversationEntry().unreadMessages

    private fun storedMarkerInDatabase(): Int = conversationEntry().lastReadMessage

    /** The markers the ReadMarkerSyncWorker works in the queue carry; the queue is one work per conversation. */
    private fun queuedMarkers(): List<Int> {
        val workManager = WorkManager.getInstance(RuntimeEnvironment.getApplication())
        return workManager.getWorkInfosForUniqueWork(ReadMarkerSyncWorker.uniqueWorkName(ACCOUNT_ID, ROOM_TOKEN))
            .get()
            .map { info ->
                val spec = (workManager as WorkManagerImpl).workDatabase.workSpecDao()
                    .getWorkSpec(info.id.toString())
                requireNotNull(spec) { "the marker work of the queue is not stored" }
                    .input
                    .getInt(KEY_LAST_READ_MESSAGE, -1)
            }
    }

    private fun target() =
        ChatMessageSyncer.SyncTarget(
            user = currentUser,
            roomToken = ROOM_TOKEN,
            threadId = null,
            credentials = "credentials",
            urlForChatting = ""
        )

    private fun repositoryAnswer(invocation: InvocationOnMock): Any? {
        val name = invocation.method.name
        val marker = invocation.arguments.firstOrNull() as? Int
        when (name) {
            "markPendingReadMarker" ->
                updater.markPendingReadMarker(INTERNAL_CONVERSATION_ID, requireNotNull(marker))

            "updateLocalReadState" -> runBlocking {
                updater.updateLocalReadState(target(), requireNotNull(marker))
                // what Room does: the conversation entry carries the stored marker, the view model observes it
                storedMarker(conversationEntry().lastReadMessage)
            }

            "updateLocalUnreadCountOnly" -> runBlocking {
                updater.updateLocalUnreadCountOnly(target(), requireNotNull(marker))
            }

            else -> return defaultAnswer(invocation)
        }
        // null for a method without a result: Mockito rejects Unit there
        return Mockito.RETURNS_DEFAULTS.answer(invocation)
    }

    private fun defaultAnswer(invocation: InvocationOnMock): Any? {
        // a null flow would make the collectors of the view model fail after the test, in viewModelScope
        if (Flow::class.java.isAssignableFrom(invocation.method.returnType)) {
            return emptyFlow<Any>()
        }
        return Mockito.RETURNS_DEFAULTS.answer(invocation)
    }

    private fun newViewModel(): ChatViewModel =
        ChatViewModel(
            logger = mock(),
            appPreferences = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            chatNetworkDataSource = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            chatRepository = Mockito.mock(ChatMessageRepository::class.java) { repositoryAnswer(it) },
            threadsRepository = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            conversationRepository = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            reactionsRepository = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            unifiedSearchRepository = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            mediaRecorderManager = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            audioFocusRequestManager = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            userManager = mock(defaultAnswer = RETURNS_DEEP_STUBS),
            appScope = CoroutineScope(Dispatchers.Unconfined),
            initialUser = currentUser,
            chatRoomToken = ROOM_TOKEN,
            conversationThreadId = null
        )

    private fun incomingMessage(id: Int): ChatMessage =
        ChatMessage().apply {
            jsonMessageId = id
            incoming = true
        }

    private fun ownMessage(id: Int, status: SendStatus?): ChatMessage =
        ChatMessage().apply {
            jsonMessageId = id
            incoming = false
            isTemporary = id < 0
            sendStatus = status
        }

    // a file share placeholder and its confirmed server copy carry the "file" message parameter
    private fun ChatMessage.fileShare() {
        messageParameters = hashMapOf("file" to hashMapOf("type" to "file"))
    }

    /** A message of another participant as the server sent it and Room keeps it. */
    private fun storedMessage(id: Int): ChatMessageDto =
        ChatMessageDto(
            id = id.toLong(),
            token = ROOM_TOKEN,
            actorType = "users",
            actorId = "other",
            actorDisplayName = "Other",
            timestamp = id.toLong(),
            message = "message $id",
            messageType = "comment",
            systemMessageType = ChatMessage.SystemMessageType.DUMMY
        )

    companion object {
        private const val ACCOUNT_ID = 1L
        private const val BASE_URL = "https://server.example.com"
        private const val ROOM_TOKEN = "room"
        private const val INTERNAL_CONVERSATION_ID = "$ACCOUNT_ID@$ROOM_TOKEN"
        private const val STORED_MARKER = 2620
        private const val LOCAL_MARKER = 2623
        private const val OWN_MESSAGE_ID = 2624
        private const val SHARED_FILE_ID = 2625
        private const val OLD_MESSAGE_ID = 1500
        private const val UNREAD_AT_START = LOCAL_MARKER - STORED_MARKER

        // the key of the input of ReadMarkerSyncWorker (private there)
        private const val KEY_LAST_READ_MESSAGE = "KEY_LAST_READ_MESSAGE"
    }
}
