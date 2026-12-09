/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2021-2025 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-FileCopyrightText: 2022 Andy Scherzinger <info@andy-scherzinger.de>
 * SPDX-FileCopyrightText: 2017-2018 Mario Danic <mario@lovelyhq.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.jobs

import android.Manifest
import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.telecom.DisconnectCause
import android.text.TextUtils
import android.util.Base64
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.app.TaskStackBuilder
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import autodagger.AutoInjector
import coil.imageLoader
import coil.request.ImageRequest
import com.bluelinelabs.logansquare.LoganSquare
import com.nextcloud.talk.BuildConfig
import com.nextcloud.talk.R
import com.nextcloud.talk.activities.CallActivity
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.application.NextcloudTalkApplication.Companion.sharedApplication
import com.nextcloud.talk.arbitrarystorage.ArbitraryStorageManager
import com.nextcloud.talk.call.CallPushIdentity
import com.nextcloud.talk.call.IncomingCallActions
import com.nextcloud.talk.call.TelecomManager
import com.nextcloud.talk.callnotification.CallNotificationActivity
import com.nextcloud.talk.chat.ChatActivity
import com.nextcloud.talk.chat.data.network.ChatNetworkDataSource
import com.nextcloud.talk.conversationlist.ConversationsListActivity
import com.nextcloud.talk.conversationlist.DirectShareHelper
import com.nextcloud.talk.data.database.dao.ConversationsDao
import com.nextcloud.talk.data.database.mappers.toDomainModel
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.logger.AppLog as Log
import com.nextcloud.talk.invitation.InvitationsActivity
import com.nextcloud.talk.logger.Logger
import com.nextcloud.talk.models.domain.ConversationModel
import com.nextcloud.talk.models.json.chat.ChatUtils.Companion.getParsedMessage
import com.nextcloud.talk.models.json.participants.ParticipantDto
import com.nextcloud.talk.models.json.participants.ParticipantsOverall
import com.nextcloud.talk.models.json.push.DecryptedPushMessageDto
import com.nextcloud.talk.models.json.push.NotificationUserDto
import com.nextcloud.talk.receivers.DeclineCallReceiver
import com.nextcloud.talk.receivers.DirectReplyReceiver
import com.nextcloud.talk.receivers.DismissRecordingAvailableReceiver
import com.nextcloud.talk.receivers.MarkAsReadReceiver
import com.nextcloud.talk.receivers.ShareRecordingToChatReceiver
import com.nextcloud.talk.users.UserManager
import com.nextcloud.talk.utils.ActorAvatar
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.BoundedLoad
import com.nextcloud.talk.utils.CharacterAvatarUtils
import com.nextcloud.talk.utils.DeepLinkHandler
import com.nextcloud.talk.utils.DisplayUtils
import com.nextcloud.talk.utils.InternalEntryPoint
import com.nextcloud.talk.utils.NotificationUtils
import com.nextcloud.talk.utils.NotificationUtils.cancelAllNotificationsForAccount
import com.nextcloud.talk.utils.NotificationUtils.cancelNotification
import com.nextcloud.talk.utils.NotificationUtils.findNotificationForRoom
import com.nextcloud.talk.utils.NotificationUtils.getCallRingtoneUri
import com.nextcloud.talk.utils.NotificationUtils.loadAvatarSync
import com.nextcloud.talk.utils.PushDiag
import com.nextcloud.talk.utils.SafeEmoji
import com.nextcloud.talk.utils.PushUtils
import com.nextcloud.talk.utils.ShortcutManagerHelper
import com.nextcloud.talk.utils.bundle.BundleKeys
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_DISMISS_RECORDING_URL
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_INTERNAL_USER_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_MESSAGE_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_NOTIFICATION_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_NOTIFICATION_RESTRICT_DELETION
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_NOTIFICATION_TIMESTAMP
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_OPENED_VIA_NOTIFICATION
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_ROOM_TOKEN
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_SHARE_RECORDING_TO_CHAT_URL
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_SYSTEM_NOTIFICATION_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_THREAD_ID
import com.nextcloud.talk.utils.preferences.AppPreferences
import com.nextcloud.talk.utils.setExpeditedIfSupported
import io.reactivex.Observer
import io.reactivex.disposables.Disposable
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.JavaNetCookieJar
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import java.net.CookieManager
import java.security.InvalidKeyException
import java.security.NoSuchAlgorithmException
import java.security.PrivateKey
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.NoSuchPaddingException
import javax.inject.Inject

@Suppress("TooManyFunctions", "LargeClass", "CyclomaticComplexMethod")
@AutoInjector(NextcloudTalkApplication::class)
class NotificationWorker(context: Context, workerParams: WorkerParameters) : Worker(context, workerParams) {

    @Inject
    lateinit var logger: Logger

    @Inject
    lateinit var appPreferences: AppPreferences

    @Inject
    lateinit var telecomManager: TelecomManager

    // set when the ringing notification first registers the call with Telecom; a later update of the same
    // notification must not register a second Telecom call. Stage 2 runs in another worker and gets the id
    // through its input (see [networkStageRequest]): it ends the Telecom call by it
    private var telecomRegistrationId: String? = null

    @JvmField
    @Inject
    var arbitraryStorageManager: ArbitraryStorageManager? = null

    @JvmField
    @Inject
    var retrofit: Retrofit? = null

    var chatNetworkDataSource: ChatNetworkDataSource? = null
        @Inject set

    @Inject
    lateinit var conversationsDao: ConversationsDao

    @Inject
    lateinit var userManager: UserManager

    @JvmField
    @Inject
    var okHttpClient: OkHttpClient? = null
    private lateinit var credentials: String
    private lateinit var ncApi: NcApi
    private lateinit var pushMessage: DecryptedPushMessageDto
    private lateinit var user: User
    private var context: Context? = null
    private var conversationType: String? = "one2one"
    private lateinit var notificationManager: NotificationManagerCompat
    private var imagePreviewUrl: String? = null
    private var imageMimeType: String? = null

    // a notification was written for this push; the one of a chat push was written from its subject
    private var notified = false
    private var subjectShown = false

    // the subject of a chat push is the name of the sender: the name for messages the server gives no user for
    private var firstTitle: String = ""

    override fun doWork(): Result {
        sharedApplication!!.componentApplication.inject(this)
        context = applicationContext
        val networkStage = inputData.getBoolean(BundleKeys.KEY_NOTIFICATION_NETWORK_STAGE, false)

        logger.d(TAG, "NotificationWorker::doWork stage=${stageNumber(networkStage)}")
        logPushDiagnostics(networkStage)

        if (!initDecryptedData(inputData)) {
            logger.e(TAG, "Aborting NotificationWorker::doWork because user/pushMessage could not be initialized")
            return Result.failure()
        }

        notificationManager = NotificationManagerCompat.from(context!!)

        // stage 2 keeps the time of stage 1: every run of it writes the same notification, also for a call
        pushMessage.timestamp = PushNotificationDecision.pushTimestamp(
            inputData.getLong(BundleKeys.KEY_NOTIFICATION_STAGE1_TIME, 0L),
            System.currentTimeMillis()
        )

        logger.d(TAG, pushMessage.toString())
        logger.d(TAG, "pushMessage.id (=KEY_ROOM_TOKEN): " + pushMessage.id)
        logger.d(TAG, "pushMessage.notificationId: " + pushMessage.notificationId)
        logger.d(TAG, "pushMessage.notificationIds: " + pushMessage.notificationIds.toString())
        logger.d(TAG, "pushMessage.timestamp: " + pushMessage.timestamp)

        if (networkStage) {
            runNetworkStage()
        } else {
            runLocalStage()
        }

        return Result.success()
    }

    /**
     * Stage 1: everything that needs no network. A push that needs the server hands the rest to stage 2, which the
     * system starts when the network is open for the app.
     */
    private fun runLocalStage() {
        if (pushMessage.delete) {
            // the ring is over: the Telecom call of stage 1 must not outlive its canceled stage 2 (ghost call)
            telecomManager.endUnattendedCallForNotification(
                user.id!!,
                pushMessage.notificationId,
                DisconnectCause.MISSED
            )
            cancelNotification(context, user, pushMessage.notificationId)
            cancelNetworkStage(pushMessage.notificationId)
        } else if (pushMessage.deleteAll) {
            telecomManager.endUnattendedCallForAccount(user.id!!)
            cancelAllNotificationsForAccount(context, user)
            WorkManager.getInstance(applicationContext).cancelAllWorkByTag(networkStageTag(user.id))
            PushDiag.i("stage 2 cancelled for the account: tag=${networkStageTag(user.id)}")
        } else if (pushMessage.deleteMultiple) {
            for (notificationId in pushMessage.notificationIds!!) {
                telecomManager.endUnattendedCallForNotification(
                    user.id!!,
                    notificationId,
                    DisconnectCause.MISSED
                )
                cancelNotification(context, user, notificationId)
                cancelNetworkStage(notificationId)
            }
        } else if (isTalkNotification()) {
            logger.d(TAG, "pushMessage.type: " + pushMessage.type)
            when (PushNotificationDecision.stage1Route(pushMessage.type)) {
                PushNotificationDecision.Stage1Route.SUBJECT_THEN_SERVER -> {
                    // a chat message is shown from the push subject at once, the server data only improves it
                    showFromSubject(createContentIntent())
                    enqueueNetworkStage()
                }

                PushNotificationDecision.Stage1Route.SERVER -> enqueueNetworkStage()

                PushNotificationDecision.Stage1Route.CALL_FROM_PUSH -> {
                    // a call rings from the push at once, the server only confirms that it is still going on
                    if (showCallFromPush()) enqueueNetworkStage()
                }

                PushNotificationDecision.Stage1Route.NONE -> Log.e(TAG, pushMessage.type + " is not handled")
            }
        } else if (isAdminTalkNotification()) {
            logger.d(TAG, "pushMessage.type: " + pushMessage.type)
            when (pushMessage.type) {
                TYPE_ADMIN_NOTIFICATIONS -> handleInternalPushMessage()
                else -> Log.e(TAG, pushMessage.type + " is not handled")
            }
        } else if (isInternal()) {
            handleInternalPushMessage()
        } else {
            logger.d(TAG, "a pushMessage that is not for spreed was received.")
        }
    }

    /** Stage 2: the requests to the server. The system starts it when it lets the app use the network. */
    private fun runNetworkStage() {
        initNcApiAndCredentials()
        waitForOpenNetwork()
        subjectShown = inputData.getBoolean(BundleKeys.KEY_NOTIFICATION_SUBJECT_SHOWN, false)
        telecomRegistrationId = inputData.getString(BundleKeys.KEY_NOTIFICATION_TELECOM_REGISTRATION_ID)
        notified = subjectShown
        if (pushMessage.type == TYPE_CHAT) {
            firstTitle = pushMessage.subject.substringBefore(LINEBREAK)
        }
        when (PushNotificationDecision.stage2Handler(pushMessage.type)) {
            PushNotificationDecision.Stage2Handler.NOTIFICATION -> handleNonCallPushMessage()
            PushNotificationDecision.Stage2Handler.REMOTE_TALK_SHARE -> handleRemoteTalkSharePushMessage()
            PushNotificationDecision.Stage2Handler.CALL -> handleCallPushMessage()
            PushNotificationDecision.Stage2Handler.NONE -> Log.e(TAG, pushMessage.type + " is not handled")
        }
    }

    private fun enqueueNetworkStage() {
        val request = networkStageRequest(
            inputData,
            subjectShown,
            user.id,
            pushMessage.timestamp,
            telecomRegistrationId
        )
        val name = networkStageName(user.id, pushMessage.notificationId, pushMessage.timestamp)
        WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
        PushDiag.i(
            "stage 2 enqueued: workId=${request.id} name=$name type=${pushMessage.type} subjectShown=$subjectShown"
        )
    }

    private fun cancelNetworkStage(notificationId: Long?) {
        val name = networkStageName(user.id, notificationId, 0L)
        WorkManager.getInstance(applicationContext).cancelUniqueWork(name)
        PushDiag.i("stage 2 cancelled: name=$name")
    }

    private fun stageNumber(networkStage: Boolean) = if (networkStage) STAGE_NETWORK else STAGE_LOCAL

    private fun sinceSentText(): String {
        val sentTime = inputData.getLong(BundleKeys.KEY_NOTIFICATION_PUSH_SENT_TIME, 0L)
        return if (sentTime > 0L) "${System.currentTimeMillis() - sentTime} ms" else "unknown"
    }

    /**
     * JobScheduler gives the worker the network of its job (`SystemJobService.onStartJob`, WorkManager 2.11.2),
     * GreedyScheduler starts it without one. A job without an assigned network looks the same, so the answer is
     * "jobScheduler" or "unknown", never "greedy".
     */
    private fun starterText() = if (network != null) STARTER_JOB else STARTER_UNKNOWN

    private fun sinceStage1Text(): String {
        val stage1Time = inputData.getLong(BundleKeys.KEY_NOTIFICATION_STAGE1_TIME, 0L)
        return if (stage1Time > 0L) "${System.currentTimeMillis() - stage1Time} ms" else "unknown"
    }

    /** Network state of the app and the delay between the sending of the push and this run, for the settings log. */
    private fun logPushDiagnostics(networkStage: Boolean) {
        val starter = if (networkStage) "starter=${starterText()} sinceStage1=${sinceStage1Text()} " else ""
        PushDiag.i(
            "doWork: stage=${stageNumber(networkStage)} sinceSent=${sinceSentText()} runAttempt=$runAttemptCount " +
                starter +
                PushDiag.describeNetworkAndProcess(applicationContext, withPower = true)
        )
    }

    /**
     * Stage 2 that GreedyScheduler started while the system keeps the network closed would fail at once, and the
     * end of the run makes WorkManager cancel the expedited job of JobScheduler that opens the network
     * (`Schedulers.registerRescheduling`). The run waits for that job instead, for at most
     * [PushNotificationDecision.NETWORK_WAIT_MAX_MS]; after that it goes on as before (subject fallback).
     */
    private fun waitForOpenNetwork() {
        val blocked = PushDiag.isNetworkBlocked(applicationContext)
        if (!PushNotificationDecision.shouldWaitForNetwork(network != null, blocked)) return
        val result = PushNotificationDecision.waitForOpenNetwork(
            isBlocked = { PushDiag.isNetworkBlocked(applicationContext) },
            isStopped = { isStopped },
            now = SystemClock::elapsedRealtime,
            sleep = SystemClock::sleep
        )
        PushDiag.i(
            "stage 2 network wait: starter=${starterText()} waited=${result.waitedMs} ms opened=${result.opened} " +
                "stopped=$isStopped ${PushDiag.describeNetworkAndProcess(applicationContext)}"
        )
    }

    private fun logFullNotificationShown() {
        PushDiag.i(
            "full notification shown: type=${pushMessage.type} sinceSent=${sinceSentText()} " +
                "stage=$STAGE_NETWORK network=${PushDiag.describeNetworkAndProcess(applicationContext)}"
        )
    }

    private fun handleInternalPushMessage() {
        showNotification(ConversationsListActivity.createAccountSwitchIntent(context!!, user.id!!), null)
    }

    private fun handleNonCallPushMessage() {
        getNcDataAndShowNotification(createContentIntent())
    }

    /**
     * Enqueues a [ChatMessageCatchUpWorker] that prefetches the pushed room's messages into the
     * local database so they are instantly visible when the chat is opened from the notification
     * (or later). Applies to every push type whose notification opens a chat: chat, room,
     * reminder and recording, whose push id is the room token. For messages in a thread,
     * [threadId] targets the thread so its chat block is extended. The worker runs independently
     * of this one: the notification is displayed beforehand and a slow or failing fetch (retried
     * there with backoff) can never delay it.
     */
    private fun catchUpPushedRoom(threadId: Long?) {
        val roomToken = pushMessage.id
        if (pushMessage.type !in CHAT_OPENING_TYPES || roomToken == null) {
            logger.d(TAG, "Skipping message catch-up for pushed room (no chat push)")
            return
        }
        ChatMessageCatchUpWorker.enqueue(applicationContext, user.id!!, roomToken, threadId)
    }

    private fun handleRemoteTalkSharePushMessage() {
        getNcDataAndShowNotification(
            Intent(context, InvitationsActivity::class.java).putExtra(KEY_INTERNAL_USER_ID, user.id!!)
        )
    }

    /**
     * Stage 1 of a call push: the ringing notification comes from the push (subject, room token) and the cached
     * conversation, or from audio-call defaults without a cache. No request: the process of a backgrounded app can be
     * frozen and its network closed right after the push, and a call shown only after the server answered never rang.
     *
     * @return true if stage 2 has to run: it checks that the ringing call is still going on, or for an old push
     *  (nothing shown) decides between ringing and "missed call"
     */
    @Suppress("TooGenericExceptionCaught")
    private fun showCallFromPush(): Boolean {
        val userBeingCalled = runBlocking { userManager.getUserWithId(user.id!!) }
        val roomToken = pushMessage.id!!
        val cachedConversation = try {
            runBlocking { conversationsDao.getConversationForUser(user.id!!, roomToken).first() }?.toDomainModel()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read cached conversation", e)
            null
        }
        val capabilities = userBeingCalled?.capabilities?.spreedCapability
        val pushedCall = (
            cachedConversation
                ?.let { CallPushPayload.IncomingCall.fromConversation(it, pushMessage.subject, capabilities) }
                ?: CallPushPayload.IncomingCall.fromPush(roomToken, pushMessage.subject)
            ).withUnknownCallType()

        val sentTime = inputData.getLong(BundleKeys.KEY_NOTIFICATION_PUSH_SENT_TIME, 0L)
        // the age is the phone clock against the FCM time: a clock that runs ahead must not drop a live call
        val stale = CallPushPayload.isStale(sentTime, pushMessage.timestamp)
        val shown = when (
            CallPushPayload.stage1Action(
                stale,
                CallPushPayload.isOwnCall(CallActivity.activeCall, user.id, roomToken)
            )
        ) {
            CallPushPayload.Stage1Action.OWN_CALL -> {
                // the user is in this call: the push comes from a rejoin of the other side, not a new call
                Log.d(TAG, "Call push for the call the user is in, not ringing")
                removeNotification(pushMessage.timestamp.toInt())
                null
            }

            CallPushPayload.Stage1Action.ASK_SERVER -> {
                Log.d(TAG, "Call push is older than ${CallPushPayload.MAX_PUSH_AGE_MS} ms, asking the server first")
                false
            }

            CallPushPayload.Stage1Action.RING -> {
                showCallNotification(pushedCall, isUpdate = false)
                true
            }
        }
        // stage 2 reads "subject shown = false" as: nothing rings yet, the push is old
        subjectShown = shown == true
        return shown != null
    }

    /**
     * Stage 2 of a call push: asks the server only whether the call is still going on. The ringing notification
     * stays untouched when there is no answer; its timeout ends the ringing.
     */
    private fun handleCallPushMessage() {
        // nothing is shown by stage 1 for an old push (subjectShown=false): the server decides
        val stalePush = !subjectShown
        if (!stalePush && !NotificationUtils.isNotificationVisible(context, pushMessage.timestamp.toInt())) {
            // declined, answered, deleted or timed out before the system gave the app the network: the ring is
            // over, so the Telecom call of stage 1 ends with it, unless it was answered (TelecomManager checks)
            Log.d(TAG, "Call notification is gone, not asking the server")
            telecomRegistrationId?.let {
                telecomManager.endUnattendedIncomingCall(it, DisconnectCause.MISSED)
            }
            return
        }
        val userBeingCalled = runBlocking { userManager.getUserWithId(user.id!!) }
        val room = fetchRoomForCall(userBeingCalled)

        val state = if (stalePush) {
            CallPushPayload.stateOfStalePush(room?.hasCall)
        } else {
            CallPushPayload.stateOf(room?.hasCall)
        }
        when (state) {
            CallPushPayload.CallState.RING ->
                if (stalePush || NotificationUtils.isNotificationVisible(context, pushMessage.timestamp.toInt())) {
                    showCallNotification(
                        CallPushPayload.IncomingCall.fromConversation(
                            room!!,
                            pushMessage.subject,
                            userBeingCalled?.capabilities?.spreedCapability
                        ),
                        isUpdate = !stalePush
                    )
                    telecomRegistrationId?.let { registration -> checkIfCallIsActive(room!!, registration) }
                } else {
                    // declined, answered or deleted while the server was asked: do not ring again, and do not
                    // leave the Telecom call of stage 1 ringing as a ghost (e.g. the ring timed out meanwhile)
                    Log.d(TAG, "Call notification is gone, not showing it again")
                    telecomRegistrationId?.let { telecomManager.endUnattendedIncomingCall(it, DisconnectCause.MISSED) }
                }

            CallPushPayload.CallState.MISSED -> {
                showMissedCallNotification(
                    room?.displayName ?: pushMessage.subject,
                    requireRingingCall = !stalePush
                )
                telecomRegistrationId?.let {
                    telecomManager.endUnattendedIncomingCall(it, DisconnectCause.MISSED)
                }
                removeNotification(pushMessage.timestamp.toInt())
            }

            CallPushPayload.CallState.UNKNOWN -> Log.d(TAG, "Call state unknown, keeping the call notification")
        }
    }

    @Suppress("LongMethod")
    private fun showCallNotification(call: CallPushPayload.IncomingCall, isUpdate: Boolean) {
        val fullScreenIntent = Intent(context, CallNotificationActivity::class.java)
        val bundle = call.toBundle(user.id!!, pushMessage.timestamp.toInt())

        fullScreenIntent.putExtras(bundle)
        fullScreenIntent.flags = getIntentFlags()

        val requestCode = System.currentTimeMillis().toInt()

        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            requestCode,
            fullScreenIntent,
            pendingIntentFlags()
        )

        val pendingIntentFlags = pendingIntentFlags()

        val isVideoCall = call.isVideoCall

        val answerBundle = call.toAnswerBundle(user.id!!, pushMessage.timestamp.toInt())
        val answerPendingIntentOffset =
            if (isVideoCall) ANSWER_VIDEO_REQUEST_OFFSET else ANSWER_VOICE_REQUEST_OFFSET
        val primaryAnswerIntent = PendingIntent.getActivity(
            applicationContext,
            requestCode + answerPendingIntentOffset,
            Intent(applicationContext, CallActivity::class.java).apply {
                putExtras(answerBundle)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            pendingIntentFlags
        )

        val declinePendingIntent = PendingIntent.getBroadcast(
            applicationContext,
            requestCode + DECLINE_CALL_REQUEST_OFFSET,
            Intent(applicationContext, DeclineCallReceiver::class.java).apply {
                putExtra(KEY_NOTIFICATION_TIMESTAMP, pushMessage.timestamp.toInt())
                putExtra(KEY_ROOM_TOKEN, pushMessage.id)
            },
            pendingIntentFlags
        )

        val soundUri = getCallRingtoneUri(applicationContext, appPreferences)
        // During a call the incoming call must not take the screen over and must not ring in a loop over the
        // voices of the call: a heads-up with Answer / Decline and one short sound and vibration
        val duringCall = CallActivity.activeCall != null
        // every post starts a timeout of its own: set what is left of the 55 s since the push, not all of it again
        val ringTimeoutMs = CallPushPayload.notificationTimeoutMs(ringAgeMs())
        logger.d(TAG, "incoming call notification, duringCall=$duringCall")
        val notificationChannelId = NotificationUtils.incomingCallChannel(duringCall).name
        val uri = user.baseUrl!!.toUri()
        val baseUrl = uri.host

        val callerPersonBuilder = Person.Builder()
            .setName(call.displayName)
            .setImportant(true)
        // the avatar is a request: only the update, which runs when the server could be asked, loads it
        if (call.isOneToOne && isUpdate) {
            val avatarUrl = ApiUtils.getUrlForAvatar(
                user.baseUrl!!,
                call.name,
                false,
                darkMode = DisplayUtils.isDarkModeOn(applicationContext)
            )
            loadAvatarSync(avatarUrl, applicationContext)?.let { callerPersonBuilder.setIcon(it) }
        }
        val callerPerson = callerPersonBuilder.build()

        val notificationBuilder =
            NotificationUtils.applyCallDismissal(
                NotificationCompat.Builder(applicationContext, notificationChannelId),
                user.id!!,
                pushMessage.notificationId,
                ringTimeoutMs
            )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setSmallIcon(R.drawable.ic_call_black_24dp)
                .setSubText(baseUrl)
                .setShowWhen(true)
                .setWhen(pushMessage.timestamp)
                .setContentTitle(SafeEmoji.process(call.title))
                // auto cancel is set to false because notification (including sound) should continue while
                // CallNotificationActivity is active
                .setAutoCancel(false)
                .setOngoing(true)
                // the update with the server data and a stage 2 that runs again write the same notification (same
                // id) without a second ring
                .setOnlyAlertOnce(true)
                .setContentIntent(fullScreenPendingIntent)
        if (duringCall) {
            notificationBuilder
                .setContentText(callerPerson.name)
                .setVibrate(longArrayOf(0, VIBRATION_ON_MS, VIBRATION_PAUSE_MS, VIBRATION_ON_MS))
                .addAction(
                    R.drawable.ic_call_end_white_24px,
                    applicationContext.getString(R.string.nc_call_notification_decline),
                    declinePendingIntent
                )
                .addAction(
                    R.drawable.ic_call_black_24dp,
                    applicationContext.getString(R.string.nc_call_notification_answer),
                    primaryAnswerIntent
                )
        } else {
            notificationBuilder
                .setFullScreenIntent(fullScreenPendingIntent, true)
                .setSound(soundUri)
                .setStyle(
                    NotificationCompat.CallStyle
                        .forIncomingCall(callerPerson, declinePendingIntent, primaryAnswerIntent)
                        .setIsVideo(isVideoCall)
                )
        }
        val notification = notificationBuilder
            .addExtras(call.toNotificationExtras(user.id!!, pushMessage.timestamp.toInt()))
            .build()
        if (!duringCall) {
            notification.flags = notification.flags or Notification.FLAG_INSISTENT
        }

        sendNotification(pushMessage.timestamp.toInt(), notification)

        // Telecom answer/reject paths (headset, watch, car): register once per ringing notification; the stage 2
        // update of the same notification and the heads-up shown during a call must not add another Telecom call
        if (!duringCall && !isUpdate) {
            val callNotificationId = pushMessage.timestamp.toInt()
            telecomRegistrationId = telecomManager.addIncomingCall(
                displayName = call.displayName.ifEmpty {
                    applicationContext.getString(R.string.nc_app_product_name)
                },
                roomToken = pushMessage.id ?: "",
                isVideo = call.isVideoCall,
                actions = IncomingCallActions(
                    onAnswerCall = {
                        openCallAnsweredViaTelecom(primaryAnswerIntent, callNotificationId, pushMessage.subject)
                    },
                    onRejectCall = {
                        try {
                            declinePendingIntent.send()
                        } catch (e: PendingIntent.CanceledException) {
                            Log.e(TAG, "Decline pending intent canceled", e)
                        }
                    }
                ),
                pushIdentity = CallPushIdentity(user.id!!, pushMessage.notificationId)
            )
        }
        logFullNotificationShown()
    }

    /** How long the call has been ringing: the way of the push plus the time since stage 1 took it. */
    private fun ringAgeMs(): Long =
        CallPushPayload.ringAgeMs(
            sentTime = inputData.getLong(BundleKeys.KEY_NOTIFICATION_PUSH_SENT_TIME, 0L),
            arrivalTime = pushMessage.timestamp,
            sinceArrivalMs = (System.currentTimeMillis() - pushMessage.timestamp).coerceAtLeast(0L)
        )

    /**
     * Loads the room of a call push. The network may come up late after the push woke the device (Doze, microG),
     * so transient failures are retried inside the call window, see [CallPushRetryPolicy.fetchRoomWithRetry].
     * Any answer of the server is returned, also a room without a running call: [CallPushPayload.stateOf] decides.
     */
    private fun fetchRoomForCall(userBeingCalled: User?): ConversationModel? {
        val startedAt = SystemClock.elapsedRealtime()
        val room = runBlocking {
            CallPushRetryPolicy.fetchRoomWithRetry(
                elapsedMs = { SystemClock.elapsedRealtime() - startedAt },
                isStopped = { isStopped }
            ) {
                chatNetworkDataSource?.getRoom(userBeingCalled!!, roomToken = pushMessage.id!!)
            }
        }
        PushDiag.i(
            "stage 2 request: room for call result=${if (room != null) "ok" else "none"} " +
                "took=${SystemClock.elapsedRealtime() - startedAt} ms stopped=$isStopped " +
                PushDiag.describeNetworkAndProcess(applicationContext)
        )
        return room
    }

    private fun initNcApiAndCredentials() {
        credentials = user.getCredentials()
        ncApi = retrofit!!.newBuilder().client(
            okHttpClient!!.newBuilder().cookieJar(
                JavaNetCookieJar(
                    CookieManager()
                )
            ).build()
        ).build().create(
            NcApi::class.java
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun initDecryptedData(inputData: Data): Boolean =
        try {
            if (inputData.hasKeyWithValueOfType(BundleKeys.KEY_NOTIFICATION_CLEARTEXT_SUBJECT, String::class.java)) {
                initFromCleartextSubject(inputData)
            } else {
                initFromEncryptedSubject(inputData)
            }
        } catch (e: Exception) {
            logger.e(TAG, "Error occurred while initializing decoded data ", e)
            false
        }

    private fun initFromCleartextSubject(inputData: Data): Boolean {
        val subject = inputData.getString(BundleKeys.KEY_NOTIFICATION_CLEARTEXT_SUBJECT)
        val id = inputData.getLong(BundleKeys.KEY_NOTIFICATION_USER_ID, -1)
        user = runBlocking { userManager.getUserWithId(id) }!!
        pushMessage = LoganSquare.parse(subject, DecryptedPushMessageDto::class.java)
        return true
    }

    private fun initFromEncryptedSubject(inputData: Data): Boolean {
        val subject = inputData.getString(BundleKeys.KEY_NOTIFICATION_SUBJECT)
        val signature = inputData.getString(BundleKeys.KEY_NOTIFICATION_SIGNATURE)

        val base64DecodedSubject = Base64.decode(subject, Base64.DEFAULT)
        val base64DecodedSignature = Base64.decode(signature, Base64.DEFAULT)
        val pushUtils = PushUtils()
        val privateKey = pushUtils.readKeyFromFile(false) as PrivateKey
        return try {
            val signatureVerification = pushUtils.verifySignature(
                base64DecodedSignature,
                base64DecodedSubject
            )
            if (signatureVerification.signatureValid) {
                val decryptedSubject = decryptSubject(privateKey, base64DecodedSubject)

                pushMessage = LoganSquare.parse(
                    String(decryptedSubject),
                    DecryptedPushMessageDto::class.java
                )
                user = signatureVerification.user!!
                true
            } else {
                logger.e(TAG, "Signature verification failed, discarding push message")
                false
            }
        } catch (e: NoSuchAlgorithmException) {
            logger.e(TAG, "No proper algorithm to decrypt the message ", e)
            false
        } catch (e: NoSuchPaddingException) {
            logger.e(TAG, "No proper padding to decrypt the message ", e)
            false
        } catch (e: InvalidKeyException) {
            logger.e(TAG, "Invalid private key ", e)
            false
        }
    }

    private fun decryptSubject(privateKey: PrivateKey, base64DecodedSubject: ByteArray): ByteArray =
        try {
            val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding")
            cipher.init(Cipher.DECRYPT_MODE, privateKey)
            cipher.doFinal(base64DecodedSubject)
        } catch (e: BadPaddingException) {
            Log.d(TAG, "OAEP padding failed, trying PKCS1 for compatibility", e)
            val cipher = Cipher.getInstance("RSA/None/PKCS1Padding")
            cipher.init(Cipher.DECRYPT_MODE, privateKey)
            cipher.doFinal(base64DecodedSubject)
        }

    private fun isTalkNotification() = SPREED_APP == pushMessage.app
    private fun isInternal() = INTERNAL == pushMessage.app

    private fun isAdminTalkNotification() = ADMIN_NOTIFICATION_TALK == pushMessage.app

    private fun getNcDataAndShowNotification(intent: Intent) {
        val startedAt = SystemClock.elapsedRealtime()
        // see https://github.com/nextcloud/notifications/blob/master/docs/ocs-endpoint-v2.md
        ncApi.getNcNotification(
            credentials,
            ApiUtils.getUrlForNcNotificationWithId(
                user.baseUrl!!,
                pushMessage.notificationId.toString()
            )
        ).blockingSubscribe(
            { notificationOverall ->
                logRequestEnd(startedAt, null)
                val update = prepareUpdate(intent, notificationOverall.ocs!!.notification)
                if (update.ncNotification != null) {
                    showNotification(intent, update.ncNotification, update)
                    logFullNotificationShown()
                    reportIncomingMessageShortcut(update.shortcutName)
                    catchUpPushedRoom(update.threadId)
                } else {
                    // the server answered without its notification: the push data itself shows the message,
                    // unless stage 1 already wrote one (PushNotificationDecision.showPushDataFallback)
                    Log.w(TAG, "NC notification response has no notification. Using data from the push itself")
                    if (PushNotificationDecision.showPushDataFallback(notified)) {
                        showNotificationFromPushData(intent)
                    }
                }
            },
            { e ->
                logRequestEnd(startedAt, e)
                onNcNotificationFailed(intent, e)
            }
        )
    }

    /** Result of the request of stage 2 and the network state after it, for the settings log. */
    private fun logRequestEnd(startedAt: Long, error: Throwable?) {
        PushDiag.i(
            "stage 2 request: result=${PushDiag.describeOutcome(error)} " +
                "took=${SystemClock.elapsedRealtime() - startedAt} ms stopped=$isStopped " +
                PushDiag.describeNetworkAndProcess(applicationContext)
        )
    }

    private fun onNcNotificationFailed(intent: Intent, e: Throwable) {
        val failure = PushNotificationDecision.onStage2Failure(
            stopped = isStopped,
            alreadyNotified = notified,
            httpCode = (e as? HttpException)?.code()
        )
        when (failure) {
            PushNotificationDecision.Stage2Failure.RERUN -> {
                // the system took the network away: it starts stage 2 again when the network is back
                Log.w(TAG, "Stage 2 stopped by the system, the request will run again", e)
                return
            }

            PushNotificationDecision.Stage2Failure.SUBJECT_FALLBACK -> showSubjectFallback(intent)

            PushNotificationDecision.Stage2Failure.NO_SHOW ->
                PushDiag.i("stage 2: nothing shown after the failed request, notified=$notified")
        }

        // without the server notification the thread id is unknown — still catch up
        // the room itself so the pushed message is cached for the main chat
        catchUpPushedRoom(threadId = null)

        Log.e(TAG, "Failed to get NC notification. Using decrypted data from push notification itself", e)
        if (BuildConfig.DEBUG) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "Failed to get NC notification", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** First notification of a chat push, from the subject alone. A failure must not stop the request. */
    @Suppress("TooGenericExceptionCaught")
    private fun showFromSubject(intent: Intent) {
        try {
            setContentsFromPushNotificationSubject()
            firstTitle = pushMessage.subject
            showNotification(intent, null)
            PushDiag.i(
                "subject notification shown: type=${pushMessage.type} sinceSent=${sinceSentText()} " +
                    "stage=$STAGE_LOCAL network=${PushDiag.describeNetworkAndProcess(applicationContext)}"
            )
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to show the notification from the push subject", e)
        }
    }

    /** The repeat of the first show after a failed request must not throw out of the error handler. */
    @Suppress("TooGenericExceptionCaught")
    private fun showSubjectFallback(intent: Intent) {
        try {
            setContentsFromPushNotificationSubject()
            showNotification(intent, null)
            PushDiag.i("subject fallback shown: type=${pushMessage.type} sinceSent=${sinceSentText()}")
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to show the notification from the push subject after a failed request", e)
        }
    }

    private fun setContentsFromPushNotificationSubject() {
        if (pushMessage.subject.contains(LINEBREAK)) {
            pushMessage.text = pushMessage.subject.substringAfter(LINEBREAK)
            pushMessage.subject = pushMessage.subject.substringBefore(LINEBREAK)
        }
    }

    /** The server data of a push and everything loaded for it, outside of the room lock. */
    private class PreparedUpdate(
        val shortcutName: String,
        val ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto?,
        val threadId: Long?,
        val senderAvatar: Bitmap?,
        val conversationAvatar: Bitmap?,
        val imageUri: Uri?
    )

    private fun prepareUpdate(
        intent: Intent,
        ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto?
    ): PreparedUpdate {
        if (ncNotification == null) return PreparedUpdate("", null, null, null, null, null)
        enrichPushMessageByNcNotificationData(ncNotification)

        val threadId = parseThreadId(ncNotification.objectId)
        threadId?.let { intent.putExtra(KEY_THREAD_ID, it) }

        // getLargeIcon() clears the subject of a one-to-one conversation: keep the name for the shortcut
        val shortcutName = pushMessage.subject

        var senderAvatar: Bitmap? = null
        var conversationAvatar: Bitmap? = null
        var imageUri: Uri? = null
        if ((TYPE_CHAT == pushMessage.type || TYPE_REMINDER == pushMessage.type) &&
            pushMessage.notificationUser != null
        ) {
            senderAvatar = loadSenderAvatar(pushMessage.notificationUser)
            conversationAvatar = if ("one2one" == conversationType) {
                senderAvatar
            } else {
                pushMessage.id?.let { loadConversationAvatar(it) } ?: senderAvatar
            }
            imageUri = imagePreviewUrl?.let { loadImageBitmapSync(it) }?.let {
                NotificationUtils.saveBitmapToCache(
                    context!!,
                    it,
                    "notification_preview_${pushMessage.id}.png"
                )
            }
        }
        return PreparedUpdate(shortcutName, ncNotification, threadId, senderAvatar, conversationAvatar, imageUri)
    }

    /**
     * The shortcut loads an avatar from the server: never inside the room lock, never before the first notify,
     * and with a limit of its own.
     */
    private fun reportIncomingMessageShortcut(displayName: String = pushMessage.subject) {
        if (pushMessage.type == TYPE_CHAT || pushMessage.type == TYPE_ROOM) {
            val token = pushMessage.id
            if (token != null && displayName.isNotEmpty()) {
                BoundedLoad.within(BoundedLoad.PICTURE_TIMEOUT_MS) {
                    DirectShareHelper.reportIncomingMessage(
                        context!!,
                        user,
                        token,
                        displayName,
                        isOneToOne = "one2one" == conversationType
                    )
                }
            }
        }
    }

    /**
     * Shows the notification from the decrypted push alone, with its subject split into subject
     * and text at the first line break, and catches up the pushed room. The thread is unknown
     * without the server notification, so the room itself is caught up.
     */
    private fun showNotificationFromPushData(intent: Intent) {
        if (pushMessage.subject.contains(LINEBREAK)) {
            pushMessage.text = pushMessage.subject.substringAfter(LINEBREAK)
            pushMessage.subject = pushMessage.subject.substringBefore(LINEBREAK)
        }
        showNotification(intent, null)
        catchUpPushedRoom(threadId = null)
    }

    private fun enrichPushMessageByNcNotificationData(
        ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto
    ) {
        pushMessage.objectId = ncNotification.objectId
        pushMessage.timestamp = ncNotification.datetime!!.millis

        if (ncNotification.messageRichParameters != null &&
            ncNotification.messageRichParameters!!.isNotEmpty()
        ) {
            pushMessage.text = getParsedMessage(
                ncNotification.messageRich,
                ncNotification.messageRichParameters
            )
        } else {
            pushMessage.text = ncNotification.message
        }

        val subjectRichParameters = ncNotification.subjectRichParameters
        if (subjectRichParameters != null && subjectRichParameters.isNotEmpty()) {
            val callHashMap = subjectRichParameters["call"]
            val userHashMap = subjectRichParameters["user"]
            val guestHashMap = subjectRichParameters["guest"]
            if (callHashMap != null && callHashMap.isNotEmpty() && callHashMap.containsKey("name")) {
                if (subjectRichParameters.containsKey("reaction")) {
                    pushMessage.subject = ""
                } else if (ncNotification.objectType == "chat") {
                    pushMessage.subject = callHashMap["name"]!!
                } else {
                    pushMessage.subject = ncNotification.subject!!
                }

                if (subjectRichParameters.containsKey("reaction")) {
                    pushMessage.text = ncNotification.subject
                }

                if (callHashMap.containsKey("call-type")) {
                    conversationType = callHashMap["call-type"]
                }
            }
            val notificationUser = NotificationUserDto()
            if (userHashMap != null && userHashMap.isNotEmpty()) {
                notificationUser.id = userHashMap["id"]
                notificationUser.type = userHashMap["type"]
                notificationUser.name = userHashMap["name"]
                notificationUser.server = userHashMap["server"]
                pushMessage.notificationUser = notificationUser
            } else if (guestHashMap != null && guestHashMap.isNotEmpty()) {
                notificationUser.id = guestHashMap["id"]
                notificationUser.type = guestHashMap["type"]
                notificationUser.name = guestHashMap["name"]
                pushMessage.notificationUser = notificationUser
            }
        } else {
            pushMessage.subject = ncNotification.subject.orEmpty()
        }

        checkAndExtractImagePreviewData(ncNotification)
    }

    private fun checkAndExtractImagePreviewData(
        notification: com.nextcloud.talk.models.json.notifications.NotificationDto
    ) {
        imagePreviewUrl = null
        imageMimeType = null
        val msgParams = notification.messageRichParameters
        if (msgParams != null) {
            for ((_, param) in msgParams) {
                if (extractImagePreviewData(param)) break
            }
        }
    }

    private fun extractImagePreviewData(param: HashMap<String?, String?>): Boolean {
        if (param["type"] == "file") {
            val mimetype = param["mimetype"].orEmpty()
            val fileId = param["id"]
            if (mimetype.startsWith("image/") && fileId != null) {
                val baseUrl = user.baseUrl!!
                val px = context!!.resources.displayMetrics.widthPixels
                imagePreviewUrl = ApiUtils.getUrlForFilePreviewWithFileId(baseUrl, fileId, px)
                imageMimeType = mimetype
                return true
            }
        }
        return false
    }

    @Suppress("MagicNumber", "LongMethod")
    private fun showNotification(
        intent: Intent,
        ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto?,
        update: PreparedUpdate? = null
    ) {
        var category = ""
        when (pushMessage.type) {
            TYPE_CHAT, TYPE_ROOM, TYPE_RECORDING, TYPE_REMINDER, TYPE_ADMIN_NOTIFICATIONS, TYPE_REMOTE_TALK_SHARE ->
                category = Notification.CATEGORY_MESSAGE

            TYPE_CALL ->
                category = Notification.CATEGORY_CALL

            else -> Log.e(TAG, "unknown pushMessage.type")
        }

        // the first notification of a chat push has no network: no shortcut (avatar), no avatars, no preview
        val fromSubjectOnly = TYPE_CHAT == pushMessage.type && ncNotification == null
        // a fallback after a failed request of a room push keeps the old order: shortcut first
        if (update == null && !fromSubjectOnly) reportIncomingMessageShortcut()

        val pendingIntent = createUniquePendingIntent(intent)
        val uri = user.baseUrl!!.toUri()
        val baseUrl = uri.host

        var contentTitle: CharSequence? = ""
        if (!TextUtils.isEmpty(pushMessage.subject)) {
            contentTitle = SafeEmoji.process(pushMessage.subject)
        }

        var contentText: CharSequence? = ""
        if (!TextUtils.isEmpty(pushMessage.text)) {
            contentText = SafeEmoji.process(pushMessage.text)
        }

        val autoCancelOnClick = TYPE_RECORDING != pushMessage.type

        val notificationBuilder =
            createNotificationBuilder(
                category,
                contentTitle,
                contentText,
                baseUrl,
                pendingIntent,
                autoCancelOnClick
            )

        if (ncNotification != null) {
            notificationBuilder.setLargeIcon(getLargeIcon())
        }

        // Only the short part that reads the active notification, merges the history and notifies is locked:
        // two pushes of one conversation must not overwrite the message of each other. No network in here.
        synchronized(roomLocks.getOrPut("${user.id}@${pushMessage.id}") { Any() }) {
            writeNotification(notificationBuilder, ncNotification, update, fromSubjectOnly)
        }
    }

    @Suppress("LongMethod")
    private fun writeNotification(
        notificationBuilder: NotificationCompat.Builder,
        ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto?,
        update: PreparedUpdate?,
        fromSubjectOnly: Boolean
    ) {
        val activeStatusBarNotification = pushMessage.id?.let {
            findNotificationForRoom(
                context,
                user,
                it
            )
        }
        val activeMessages = activeStatusBarNotification?.let {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification)?.messages
        }
        val isChat = TYPE_CHAT == pushMessage.type
        val alert = if (isChat) {
            PushNotificationDecision.decide(
                isEnrichment = subjectShown && ncNotification != null,
                activeMessages = activeMessages,
                pushNotificationId = pushMessage.notificationId
            )
        } else {
            PushNotificationDecision.decideNonChat(
                activeStatusBarNotification?.notification?.extras?.getLong(KEY_NOTIFICATION_ID),
                pushMessage.notificationId
            )
        }
        if (alert == PushNotificationDecision.Alert.SKIP) {
            Log.d(TAG, "The message of this push is no longer in the notification, nothing written")
            return
        }
        // the enriched version of a notification that is already on screen must stay silent
        notificationBuilder.setOnlyAlertOnce(alert == PushNotificationDecision.Alert.SILENT)
        if (alert == PushNotificationDecision.Alert.SILENT) {
            // the id of the server notification of the newest message stays the one a delete push looks for
            activeStatusBarNotification?.notification?.extras?.getLong(KEY_NOTIFICATION_ID)?.let {
                notificationBuilder.extras.putLong(KEY_NOTIFICATION_ID, it)
            }
        }

        // NOTE - systemNotificationId is an internal ID used on the device only.
        // It is NOT the same as the notification ID used in communication with the server.
        val systemNotificationId: Int =
            activeStatusBarNotification?.id ?: calculateCRC32(System.currentTimeMillis().toString()).toInt()

        if (fromSubjectOnly) {
            styleSubjectConversation(notificationBuilder, activeStatusBarNotification)
        } else if (isChat || (TYPE_REMINDER == pushMessage.type && pushMessage.notificationUser != null)) {
            styleConversationNotification(
                notificationBuilder,
                activeStatusBarNotification,
                update?.senderAvatar,
                update?.conversationAvatar,
                update?.imageUri
            )
            addReplyAction(notificationBuilder, systemNotificationId)
            addMarkAsReadAction(notificationBuilder, systemNotificationId)
            pushConversationShortcut(notificationBuilder, update?.conversationAvatar)
        }

        if (TYPE_RECORDING == pushMessage.type && ncNotification != null) {
            addDismissRecordingAvailableAction(notificationBuilder, systemNotificationId, ncNotification)
            addShareRecordingToChatAction(notificationBuilder, systemNotificationId, ncNotification)
        }
        sendNotification(systemNotificationId, notificationBuilder.build())
        notified = true
        if (fromSubjectOnly) subjectShown = true
    }

    private fun createNotificationBuilder(
        category: String,
        contentTitle: CharSequence?,
        contentText: CharSequence?,
        baseUrl: String?,
        pendingIntent: PendingIntent?,
        autoCancelOnClick: Boolean
    ): NotificationCompat.Builder {
        val notificationBuilder = NotificationCompat.Builder(context!!, "1")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(category)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(contentTitle)
            .setContentText(contentText)
            .setSubText(baseUrl)
            .setWhen(pushMessage.timestamp)
            .setShowWhen(true)
            .setContentIntent(pendingIntent)
            .setAutoCancel(autoCancelOnClick)
            .setColor(context!!.resources.getColor(R.color.colorPrimary, null))

        val notificationInfoBundle = Bundle()
        notificationInfoBundle.putLong(KEY_INTERNAL_USER_ID, user.id!!)
        // could be an ID or a TOKEN
        notificationInfoBundle.putString(KEY_ROOM_TOKEN, pushMessage.id)
        notificationInfoBundle.putLong(KEY_NOTIFICATION_ID, pushMessage.notificationId!!)

        if (pushMessage.type == TYPE_RECORDING) {
            notificationInfoBundle.putBoolean(KEY_NOTIFICATION_RESTRICT_DELETION, true)
        }

        notificationBuilder.setExtras(notificationInfoBundle)

        when (pushMessage.type) {
            TYPE_CHAT,
            TYPE_ROOM,
            TYPE_RECORDING,
            TYPE_REMINDER,
            TYPE_ADMIN_NOTIFICATIONS,
            TYPE_REMOTE_TALK_SHARE -> {
                notificationBuilder.setChannelId(
                    NotificationUtils.getMessagesNotificationChannelId(applicationContext)
                )
            }
        }

        notificationBuilder.setContentIntent(pendingIntent)
        val groupName = user.id.toString() + "@" + pushMessage.id
        notificationBuilder.setGroup(calculateCRC32(groupName).toString())
        return notificationBuilder
    }

    private fun getLargeIcon(): Bitmap {
        val largeIcon: Bitmap
        if (pushMessage.type == TYPE_RECORDING) {
            largeIcon = ContextCompat.getDrawable(context!!, R.drawable.ic_baseline_videocam_24)?.toBitmap()!!
        } else {
            when (conversationType) {
                "one2one" -> {
                    pushMessage.subject = ""
                    largeIcon =
                        ContextCompat.getDrawable(context!!, R.drawable.ic_baseline_person_black_24)?.toBitmap()!!
                }

                "group" ->
                    largeIcon =
                        ContextCompat.getDrawable(context!!, R.drawable.ic_people_group_black_24px)?.toBitmap()!!

                "public" ->
                    largeIcon =
                        ContextCompat.getDrawable(context!!, R.drawable.ic_link_black_24px)?.toBitmap()!!

                else -> // assuming one2one
                    largeIcon = if (TYPE_CHAT == pushMessage.type || TYPE_ROOM == pushMessage.type) {
                        ContextCompat.getDrawable(context!!, R.drawable.ic_comment)?.toBitmap()!!
                    } else if (TYPE_REMINDER == pushMessage.type) {
                        ContextCompat.getDrawable(context!!, R.drawable.ic_timer_black_24dp)?.toBitmap()!!
                    } else {
                        ContextCompat.getDrawable(context!!, R.drawable.ic_call_black_24dp)?.toBitmap()!!
                    }
            }
        }
        return largeIcon
    }

    private fun calculateCRC32(s: String): Long {
        val crc32 = CRC32()
        crc32.update(s.toByteArray())
        return crc32.value
    }

    private fun styleConversationNotification(
        notificationBuilder: NotificationCompat.Builder,
        activeStatusBarNotification: StatusBarNotification?,
        senderAvatar: Bitmap?,
        conversationAvatar: Bitmap?,
        imageUri: Uri?
    ) {
        // a message of a user the server does not know (deleted user) has no notificationUser
        val notificationUser = pushMessage.notificationUser

        val userType = notificationUser?.type
        var style: NotificationCompat.MessagingStyle? = null
        if (activeStatusBarNotification != null) {
            style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(
                activeStatusBarNotification.notification
            )
        }
        val personBuilder = Person.Builder()
            .setKey(user.id.toString() + "@" + (notificationUser?.cloudId ?: notificationUser?.id ?: firstTitle))
            .setName(SafeEmoji.process(notificationUser?.nameWithServer ?: firstTitle))
            .setBot("bot" == userType)

        if (senderAvatar != null) {
            personBuilder.setIcon(IconCompat.createWithBitmap(senderAvatar))
        }
        if (conversationAvatar != null) {
            notificationBuilder.setLargeIcon(conversationAvatar)
        }

        val deviceUser = Person.Builder()
            .setKey(user.id.toString() + "@" + user.userId)
            .setName(user.displayName ?: user.userId ?: "You")
            .build()

        val sender = personBuilder.build()
        val newStyle = NotificationCompat.MessagingStyle(deviceUser)
        newStyle.conversationTitle = pushMessage.subject.ifEmpty { sender.name }
        newStyle.isGroupConversation = "one2one" != conversationType
        val message = NotificationCompat.MessagingStyle.Message(
            pushMessage.text,
            pushMessage.timestamp,
            sender
        )
        PushMessageHistory.merge(style?.messages.orEmpty(), pushMessage.notificationId, message)
            .forEach { newStyle.addMessage(it) }

        if (imageUri != null) {
            val imageMessage = NotificationCompat.MessagingStyle.Message(
                "",
                pushMessage.timestamp,
                sender
            )
            imageMessage.setData(imageMimeType ?: "image/*", imageUri)
            newStyle.addMessage(imageMessage)
        }

        notificationBuilder.setStyle(newStyle)
    }

    /**
     * Style of the notification that is shown from the subject of the push alone. The message is marked with the
     * id of the push, so that the enriched message replaces it instead of being added a second time.
     */
    private fun styleSubjectConversation(
        notificationBuilder: NotificationCompat.Builder,
        activeStatusBarNotification: StatusBarNotification?
    ) {
        val sender = Person.Builder()
            .setKey(user.id.toString() + "@" + pushMessage.subject)
            .setName(SafeEmoji.process(pushMessage.subject))
            .build()
        val deviceUser = Person.Builder()
            .setKey(user.id.toString() + "@" + user.userId)
            .setName(user.displayName ?: user.userId ?: "You")
            .build()
        val style = activeStatusBarNotification?.let {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification)
        }
        val newStyle = NotificationCompat.MessagingStyle(deviceUser)
        newStyle.conversationTitle = pushMessage.subject
        val message = NotificationCompat.MessagingStyle.Message(
            pushMessage.text ?: pushMessage.subject,
            pushMessage.timestamp,
            sender
        )
        PushMessageHistory.merge(style?.messages.orEmpty(), pushMessage.notificationId, message)
            .forEach { newStyle.addMessage(it) }
        notificationBuilder.setStyle(newStyle)
    }

    private fun loadSenderAvatar(notificationUser: NotificationUserDto?): Bitmap? {
        val userType = notificationUser?.type ?: return null
        val cloudId = notificationUser.cloudId
        val roomToken = pushMessage.id

        return if (cloudId != null && roomToken != null) {
            val avatarUrl = ApiUtils.getUrlForFederatedAvatar(
                user.baseUrl!!,
                roomToken,
                cloudId,
                if (DisplayUtils.isDarkModeOn(context!!)) 1 else 0,
                false
            )
            NotificationUtils.loadAvatarBitmapSync(avatarUrl, context!!, credentials)
        } else if ("user" == userType) {
            val avatarUrl = ApiUtils.getUrlForAvatar(
                user.baseUrl!!,
                notificationUser.id,
                false,
                darkMode = DisplayUtils.isDarkModeOn(context!!)
            )
            NotificationUtils.loadAvatarBitmapSync(avatarUrl, context!!, timeoutMs = BoundedLoad.PICTURE_TIMEOUT_MS)
        } else {
            // Guests and bots have no avatar on the server, so theirs is drawn from their name here
            val avatar = CharacterAvatarUtils.avatarFor(
                actorType = userType,
                actorId = notificationUser.id,
                displayName = notificationUser.name,
                guestLabel = context!!.getString(R.string.nc_guest)
            )
            (avatar as? ActorAvatar.Character)?.let { NotificationUtils.characterAvatarBitmap(context!!, it) }
        }
    }

    private fun loadConversationAvatar(roomToken: String): Bitmap? =
        NotificationUtils.loadConversationAvatarBitmapSync(
            user.baseUrl,
            roomToken,
            credentials,
            context!!,
            isOneToOne = false,
            timeoutMs = BoundedLoad.PICTURE_TIMEOUT_MS
        )

    private fun loadImageBitmapSync(imageUrl: String): Bitmap? {
        var bitmap: Bitmap? = null
        val request = ImageRequest.Builder(context!!)
            .data(imageUrl)
            .allowHardware(false)
            .addHeader("Authorization", credentials)
            .target(
                onSuccess = { result -> bitmap = (result as BitmapDrawable).bitmap },
                onError = { Log.w(TAG, "Failed to load notification image: $imageUrl") }
            )
            .build()
        // cancelled at the limit, the target keeps no bitmap: the notification is shown without the picture
        BoundedLoad.within(BoundedLoad.PICTURE_TIMEOUT_MS) { context!!.imageLoader.execute(request) }
        return bitmap
    }

    private fun pushConversationShortcut(notificationBuilder: NotificationCompat.Builder, avatarBitmap: Bitmap?) {
        val notificationUser = pushMessage.notificationUser ?: return
        val roomToken = pushMessage.id?.takeIf(DeepLinkHandler::isValidToken) ?: return
        // like the conversation shortcuts of the conversation list, which use the same id
        val intent = ShortcutManagerHelper.createConversationIntent(context!!, roomToken, user) ?: return

        val shortcutId = ShortcutManagerHelper.getShortcutId(roomToken, user.id!!)

        val personBuilder = Person.Builder()
            .setKey(user.id.toString() + "@" + (notificationUser.cloudId ?: notificationUser.id))
            .setName(SafeEmoji.process(notificationUser.nameWithServer.orEmpty()))

        if (avatarBitmap != null) {
            personBuilder.setIcon(IconCompat.createWithBitmap(avatarBitmap))
        }

        val shortcut = ShortcutInfoCompat.Builder(context!!, shortcutId)
            .setShortLabel(pushMessage.subject.ifEmpty { notificationUser.nameWithServer ?: "Chat" })
            .setLongLived(true)
            .setIntent(intent)
            .setPerson(personBuilder.build())
            .build()

        ShortcutManagerCompat.pushDynamicShortcut(context!!, shortcut)
        notificationBuilder.setShortcutId(shortcutId)
    }

    private fun buildIntentForAction(
        cls: Class<*>,
        systemNotificationId: Int,
        messageId: Int,
        mutable: Boolean = false
    ): PendingIntent {
        val actualIntent = Intent(context, cls)

        // NOTE - systemNotificationId is an internal ID used on the device only.
        // It is NOT the same as the notification ID used in communication with the server.
        actualIntent.putExtra(KEY_SYSTEM_NOTIFICATION_ID, systemNotificationId)
        actualIntent.putExtra(KEY_INTERNAL_USER_ID, user.id)
        actualIntent.putExtra(KEY_ROOM_TOKEN, pushMessage.id)
        actualIntent.putExtra(KEY_MESSAGE_ID, messageId)

        return PendingIntent.getBroadcast(context, systemNotificationId, actualIntent, pendingIntentFlags(mutable))
    }

    private fun addMarkAsReadAction(notificationBuilder: NotificationCompat.Builder, systemNotificationId: Int) {
        if (pushMessage.objectId != null) {
            val messageId: Int = try {
                parseMessageId(pushMessage.objectId!!)
            } catch (nfe: NumberFormatException) {
                Log.e(TAG, "Failed to parse messageId from objectId, skip adding mark-as-read action.", nfe)
                return
            }

            val pendingIntent = buildIntentForAction(
                MarkAsReadReceiver::class.java,
                systemNotificationId,
                messageId,
                mutable = false
            )
            val markAsReadAction = NotificationCompat.Action.Builder(
                R.drawable.ic_mark_chat_read_24px,
                context!!.resources.getString(R.string.nc_mark_as_read),
                pendingIntent
            )
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false)
                .build()
            notificationBuilder.addAction(markAsReadAction)
        }
    }

    private fun addReplyAction(notificationBuilder: NotificationCompat.Builder, systemNotificationId: Int) {
        val replyLabel = context!!.resources.getString(R.string.nc_reply)
        val remoteInput = RemoteInput.Builder(NotificationUtils.KEY_DIRECT_REPLY)
            .setLabel(replyLabel)
            .build()

        val replyPendingIntent = buildIntentForAction(
            DirectReplyReceiver::class.java,
            systemNotificationId,
            0,
            mutable = true
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_reply, replyLabel, replyPendingIntent)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .addRemoteInput(remoteInput)
            .build()
        notificationBuilder.addAction(replyAction)
    }

    private fun addDismissRecordingAvailableAction(
        notificationBuilder: NotificationCompat.Builder,
        systemNotificationId: Int,
        ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto
    ) {
        var dismissLabel = ""
        var dismissRecordingUrl = ""

        for (action in ncNotification.actions!!) {
            if (!action.primary) {
                dismissLabel = action.label.orEmpty()
                dismissRecordingUrl = action.link.orEmpty()
            }
        }

        val dismissIntent = Intent(context, DismissRecordingAvailableReceiver::class.java)
        dismissIntent.putExtra(KEY_SYSTEM_NOTIFICATION_ID, systemNotificationId)
        dismissIntent.putExtra(KEY_INTERNAL_USER_ID, user.id)
        dismissIntent.putExtra(KEY_DISMISS_RECORDING_URL, dismissRecordingUrl)

        val intentFlag = pendingIntentFlags()
        val dismissPendingIntent = PendingIntent.getBroadcast(context, systemNotificationId, dismissIntent, intentFlag)

        val dismissAction = NotificationCompat.Action.Builder(R.drawable.ic_delete, dismissLabel, dismissPendingIntent)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        notificationBuilder.addAction(dismissAction)
    }

    private fun addShareRecordingToChatAction(
        notificationBuilder: NotificationCompat.Builder,
        systemNotificationId: Int,
        ncNotification: com.nextcloud.talk.models.json.notifications.NotificationDto
    ) {
        var shareToChatLabel = ""
        var shareToChatUrl = ""

        for (action in ncNotification.actions!!) {
            if (action.primary) {
                shareToChatLabel = action.label.orEmpty()
                shareToChatUrl = action.link.orEmpty()
            }
        }

        val shareRecordingIntent = Intent(context, ShareRecordingToChatReceiver::class.java)
        shareRecordingIntent.putExtra(KEY_SYSTEM_NOTIFICATION_ID, systemNotificationId)
        shareRecordingIntent.putExtra(KEY_INTERNAL_USER_ID, user.id)
        shareRecordingIntent.putExtra(KEY_SHARE_RECORDING_TO_CHAT_URL, shareToChatUrl)
        shareRecordingIntent.putExtra(KEY_ROOM_TOKEN, pushMessage.id)

        val intentFlag = pendingIntentFlags()
        val shareRecordingPendingIntent = PendingIntent.getBroadcast(
            context,
            systemNotificationId,
            shareRecordingIntent,
            intentFlag
        )

        val shareRecordingAction = NotificationCompat.Action.Builder(
            R.drawable.ic_delete,
            shareToChatLabel,
            shareRecordingPendingIntent
        )
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        notificationBuilder.addAction(shareRecordingAction)
    }

    @Throws(NumberFormatException::class)
    private fun parseMessageId(objectId: String): Int {
        val objectIdParts = objectId.split("/".toRegex()).toTypedArray()
        return if (objectIdParts.size < 2) {
            throw NumberFormatException("Invalid objectId, doesn't contain at least one '/'")
        } else {
            objectIdParts[1].toInt()
        }
    }

    private fun parseThreadId(objectId: String?): Long? = objectId?.split("/")?.getOrNull(2)?.toLongOrNull()

    /**
     * Telecom answered the call, e.g. from a Bluetooth headset, car or watch. The app is usually in the background
     * then, and Android 14+ only lets it start an activity with an explicit opt-in, and only while it is allowed to
     * at all (e.g. while the full-screen call screen is visible). As a fallback, the ringing call notification is
     * replaced by a silent one whose full-screen intent opens the call: Android starts it directly while the device
     * is locked, otherwise it can be tapped. CallActivity cancels that notification once it starts, and is
     * singleTask, so being started by both paths is fine.
     */
    private fun openCallAnsweredViaTelecom(answerIntent: PendingIntent, notificationId: Int, title: String?) {
        try {
            answerIntent.send(applicationContext, 0, null, null, null, null, backgroundActivityStartOptions())
        } catch (e: PendingIntent.CanceledException) {
            logger.e(TAG, "Answer pending intent canceled", e)
        }

        val notification = NotificationCompat.Builder(
            applicationContext,
            NotificationUtils.NotificationChannels.NOTIFICATION_CHANNEL_CALLS_V5.name
        )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setSmallIcon(R.drawable.ic_call_black_24dp)
            .setContentTitle(title?.let { SafeEmoji.process(it) })
            .setContentText(applicationContext.getString(R.string.nc_call_ongoing_notification_content))
            .setContentIntent(answerIntent)
            .setFullScreenIntent(answerIntent, true)
            .setSilent(true)
            .setOngoing(true)
            .setAutoCancel(true)
            .build()
        sendNotification(notificationId, notification)
    }

    private fun backgroundActivityStartOptions(): Bundle? =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA ->
                ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    )
                    .toBundle()

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                @Suppress("DEPRECATION")
                ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                    .toBundle()

            else -> null
        }

    private fun sendNotification(notificationId: Int, notification: Notification) {
        logger.d(TAG, "show notification with id $notificationId")
        if (ActivityCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            PushDiag.notifySkippedNoPermission("push", notificationId)
            // here to request the missing permissions, and then overriding
            //   public void onRequestPermissionsResult(int requestCode, String[] permissions,
            //                                          int[] grantResults)
            // to handle the case where the user grants the permission. See the documentation
            // for ActivityCompat#requestPermissions for more details.
            return
        }
        PushDiag.notify(applicationContext, "push", notificationId, notification)

        return
    }

    private fun removeNotification(notificationId: Int) {
        logger.d(TAG, "removed notification with id $notificationId")
        PushDiag.cancel(applicationContext, "worker-removeNotification", notificationId)
    }

    /**
     * Polls whether the call still rings for the user, and withdraws it once the caller hung up, the user joined on
     * another device or the ring timed out.
     *
     * The call waits for the user while its notification is shown or Telecom still has it unattended
     * ([TelecomManager.isWaitingForUser]). The latter also covers a missing notification (no notification permission)
     * and a call answered via Telecom whose call screen was never opened.
     */
    @Suppress("LongMethod")
    private fun checkIfCallIsActive(conversation: ConversationModel, telecomRegistrationId: String) {
        Log.d(TAG, "checkIfCallIsActive")
        var hasParticipantsInCall = true
        var inCallOnDifferentDevice = false

        val apiVersion = ApiUtils.getConversationApiVersion(
            user,
            intArrayOf(ApiUtils.API_V4, 1)
        )

        val notificationId = pushMessage.timestamp.toInt()
        val isWaitingForUser = {
            NotificationUtils.isNotificationVisible(context, notificationId) ||
                telecomManager.isWaitingForUser(telecomRegistrationId)
        }
        var isCallWaitingForUser = true
        var isWithdrawn = false

        // TelecomManager applies the withdrawal on the main thread, so its state may still lag behind here
        fun withdrawCall(disconnectCause: Int, reportMissed: Boolean) {
            if (isWithdrawn) {
                return
            }
            isWithdrawn = true
            isCallWaitingForUser = false
            // the user picked up via Telecom, so the call was not missed
            if (reportMissed && !telecomManager.isAnsweredNotTakenOver(telecomRegistrationId)) {
                showMissedCallNotification(conversation.displayName)
            }
            telecomManager.endUnattendedIncomingCall(telecomRegistrationId, disconnectCause)
            removeNotification(notificationId)
        }

        // the poll window counts from the push, as the timeout of the notification does
        fun pollElapsed() = ringAgeMs()

        ncApi.getPeersForCall(
            credentials,
            ApiUtils.getUrlForCall(
                apiVersion,
                user.baseUrl!!,
                pushMessage.id!!
            )
        )
            // a failed poll is not the end of the call: retry transient errors until the poll window is used up
            .compose(
                CallPushRetryPolicy.pollTransformer(
                    elapsedMs = { pollElapsed() },
                    isCallVisible = { isWaitingForUser() },
                    shouldKeepPolling = {
                        isCallWaitingForUser && hasParticipantsInCall && !inCallOnDifferentDevice
                    },
                    scheduler = Schedulers.computation(),
                    onRetry = { Log.w(TAG, "getPeersForCall failed, retrying", it) }
                )
            )
            .subscribeOn(Schedulers.io())
            .subscribe(object : Observer<ParticipantsOverall> {
                override fun onSubscribe(d: Disposable) = Unit

                override fun onNext(participantsOverall: ParticipantsOverall) {
                    val participantList: List<ParticipantDto> = participantsOverall.ocs!!.data!!
                    hasParticipantsInCall = participantList.isNotEmpty()
                    if (hasParticipantsInCall) {
                        for (participant in participantList) {
                            if (participant.actorId == user.userId &&
                                participant.actorType == ParticipantDto.ActorType.USERS
                            ) {
                                inCallOnDifferentDevice = true
                                break
                            }
                        }
                    }
                    if (inCallOnDifferentDevice) {
                        Log.d(TAG, "inCallOnDifferentDevice is true")
                        withdrawCall(DisconnectCause.REMOTE, reportMissed = false)
                    }

                    if (!hasParticipantsInCall) {
                        Log.d(TAG, "no participants in call")
                        withdrawCall(DisconnectCause.MISSED, reportMissed = true)
                    }

                    if (!isWithdrawn) {
                        isCallWaitingForUser = isWaitingForUser()
                    }
                }

                override fun onError(e: Throwable) {
                    Log.e(TAG, "Error in getPeersForCall", e)
                    val outcome = CallPushRetryPolicy.pollFailureOutcome(e, pollElapsed())
                    // only a call that rang for the whole window without being confirmed over counts as missed;
                    // a permanent error says nothing about the call, so it only stops the ringing
                    if (outcome == CallPushRetryPolicy.PollFailureOutcome.WINDOW_EXHAUSTED && isWaitingForUser()) {
                        showMissedCallNotification(conversation.displayName)
                    }
                    telecomManager.endUnattendedIncomingCall(telecomRegistrationId, DisconnectCause.MISSED)
                    removeNotification(notificationId)
                }

                override fun onComplete() {
                    if (isWaitingForUser()) {
                        // this state can be reached when call timeout is reached.
                        showMissedCallNotification(conversation.displayName)
                    }
                    telecomManager.endUnattendedIncomingCall(telecomRegistrationId, DisconnectCause.MISSED)
                    removeNotification(notificationId)
                }
            })
    }

    fun showMissedCallNotification(displayName: String, requireRingingCall: Boolean = true) {
        val isOngoingCallNotificationVisible = NotificationUtils.isNotificationVisible(
            context,
            pushMessage.timestamp.toInt()
        )

        if (isOngoingCallNotificationVisible || !requireRingingCall) {
            val notificationBuilder = NotificationCompat.Builder(
                context!!,
                NotificationUtils.getMessagesNotificationChannelId(context!!)
            )

            val intent = createContentIntent()

            val notification: Notification = notificationBuilder
                .setContentTitle(
                    String.format(
                        context!!.resources.getString(R.string.nc_missed_call),
                        displayName
                    )
                )
                .setSmallIcon(R.drawable.ic_baseline_phone_missed_24)
                .setOngoing(false)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(createUniquePendingIntent(intent))
                .build()

            val notificationId: Int = SystemClock.uptimeMillis().toInt()
            if (ActivityCompat.checkSelfPermission(
                    applicationContext,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                PushDiag.notifySkippedNoPermission("missed-call", notificationId)
                return
            }
            PushDiag.notify(applicationContext, "missed-call", notificationId, notification)
            Log.d(TAG, "'you missed a call' notification was created")
        }
    }

    /**
     * The intent the notification opens: the chat of its conversation, or else the conversation list of its account.
     */
    private fun createContentIntent(): Intent {
        val roomToken = pushMessage.id?.takeIf(DeepLinkHandler::isValidToken)
            ?: return ConversationsListActivity.createAccountSwitchIntent(context!!, user.id!!)
        val extras = Bundle().apply { putBoolean(KEY_OPENED_VIA_NOTIFICATION, true) }
        return ChatActivity.createIntent(context!!, user.id!!, roomToken, extras)
    }

    /**
     * The flags of the pending intents of a notification. They are immutable unless [mutable], e.g. for a direct reply,
     * so that apps that get hold of them, like a notification listener, can't add extras when sending them: before
     * Android 12 they were mutable by default.
     */
    private fun pendingIntentFlags(mutable: Boolean = false): Int {
        val mutabilityFlag = when {
            !mutable -> PendingIntent.FLAG_IMMUTABLE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PendingIntent.FLAG_MUTABLE
            else -> 0
        }
        return mutabilityFlag or PendingIntent.FLAG_UPDATE_CURRENT
    }

    private fun createUniquePendingIntent(intent: Intent): PendingIntent? {
        // Use unique request code to make sure that a new PendingIntent gets created for each notification
        // See https://github.com/nextcloud/talk-android/issues/2111
        val requestCode = System.currentTimeMillis().toInt()
        val intentFlag = pendingIntentFlags()
        val isConversationList = InternalEntryPoint.isStartedThrough(intent, ConversationsListActivity::class.java)
        return if (!isConversationList) {
            // a new back stack in the task of the app, with the conversation list of its account below the screen,
            // which back leads to
            val backStack = TaskStackBuilder.create(context!!)
            ConversationsListActivity.createBackStack(context!!, user.id!!, intent)
                .forEach { backStack.addNextIntent(it) }
            backStack.getPendingIntent(requestCode, intentFlag)
        } else {
            PendingIntent.getActivity(context, requestCode, intent, intentFlag)
        }
    }

    private fun getIntentFlags(): Int = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP

    companion object {
        val TAG: String = NotificationWorker::class.java.simpleName

        // one lock per conversation of an account: pushes of it run in parallel and write one notification
        private val roomLocks = ConcurrentHashMap<String, Any>()

        /**
         * Stage 2 of a push: the same worker, started when the system lets the app use the network. It gets the
         * encrypted input of stage 1 again (decrypted text is never written to the work database), whether stage 1
         * showed the subject, and the id of the Telecom registration of a call stage 1 rang
         * ([TelecomManager.addIncomingCall]): stage 2 runs in another worker, so the id reaches it only this way.
         * Without an id (no call rang) the key is left out.
         */
        fun networkStageRequest(
            stage1Input: Data,
            subjectShown: Boolean,
            userId: Long?,
            stage1Time: Long,
            telecomRegistrationId: String? = null
        ): OneTimeWorkRequest =
            OneTimeWorkRequest.Builder(NotificationWorker::class.java)
                .setInputData(
                    Data.Builder()
                        .putAll(stage1Input)
                        .putBoolean(BundleKeys.KEY_NOTIFICATION_NETWORK_STAGE, true)
                        .putBoolean(BundleKeys.KEY_NOTIFICATION_SUBJECT_SHOWN, subjectShown)
                        .putLong(BundleKeys.KEY_NOTIFICATION_STAGE1_TIME, stage1Time)
                        .apply {
                            // WorkManager keeps a key it got with null: leave the id out when no call rang
                            if (telecomRegistrationId != null) {
                                putString(BundleKeys.KEY_NOTIFICATION_TELECOM_REGISTRATION_ID, telecomRegistrationId)
                            }
                        }
                        .build()
                )
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(networkStageTag(userId))
                .setExpeditedIfSupported()
                .build()

        /** One stage 2 per push: a second run of stage 1 does not enqueue another. A delete push cancels it. */
        fun networkStageName(userId: Long?, notificationId: Long?, stage1Time: Long): String =
            "push-stage2-$userId-${notificationId ?: stage1Time}"

        /** All stages 2 of an account, for the delete-all push. */
        fun networkStageTag(userId: Long?): String = "push-stage2-$userId"
        private const val STAGE_LOCAL = 1
        private const val STAGE_NETWORK = 2
        private const val STARTER_JOB = "jobScheduler"
        private const val STARTER_UNKNOWN = "unknown"
        private const val VIBRATION_ON_MS = 400L
        private const val VIBRATION_PAUSE_MS = 200L
        private const val TYPE_CHAT = PushNotificationDecision.TYPE_CHAT
        private const val TYPE_ROOM = PushNotificationDecision.TYPE_ROOM
        private const val TYPE_CALL = PushNotificationDecision.TYPE_CALL
        private const val TYPE_RECORDING = PushNotificationDecision.TYPE_RECORDING
        private const val TYPE_REMOTE_TALK_SHARE = PushNotificationDecision.TYPE_REMOTE_TALK_SHARE
        private const val TYPE_REMINDER = PushNotificationDecision.TYPE_REMINDER
        private const val TYPE_ADMIN_NOTIFICATIONS = "admin_notifications"
        private val CHAT_OPENING_TYPES = setOf(TYPE_CHAT, TYPE_ROOM, TYPE_RECORDING, TYPE_REMINDER)
        private const val SPREED_APP = "spreed"
        private const val INTERNAL = "internal"
        private const val ADMIN_NOTIFICATION_TALK = "admin_notification_talk"
        private const val LINEBREAK: String = "\n"
        private const val ANSWER_VOICE_REQUEST_OFFSET = 1
        private const val ANSWER_VIDEO_REQUEST_OFFSET = 2
        private const val DECLINE_CALL_REQUEST_OFFSET = 3
    }
}
