/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.activities

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentActivity
import com.nextcloud.talk.chat.data.io.BlockedStopAudioRecord
import com.nextcloud.talk.logger.Logger
import com.nextcloud.talk.utils.permissions.PlatformPermissionUtil
import org.greenrobot.eventbus.EventBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.invoke.MethodHandles
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The mic level detection of [CallActivity] when `AudioRecord.stop()` does not return (#5136: ANR after hanging
 * up a call on an Honor ALT-LX1). `onStop()` is the real method of the activity, called on the main thread. The
 * detection is started by the real `startMicInputDetection()`. The recorder is [BlockedStopAudioRecord].
 * `CallActivity.onCreate()` needs Dagger and WebRTC, so it does not run. The activity goes through
 * [FragmentActivity.onCreate] alone: it attaches what `onStop()` of the base classes needs. The AppCompat
 * delegate is a mock, as the unit tests of the app have no resources for its window decoration.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33], shadows = [BlockedStopAudioRecord::class])
class CallActivityMicInputStopTest {

    private lateinit var activity: CallActivity
    private val detectorThreads = mutableListOf<Thread>()

    @Before
    fun setUp() {
        BlockedStopAudioRecord.reset()
        activity = Robolectric.buildActivity(CallActivity::class.java).get()
        // The real AppCompat delegate cannot build its window decoration without app resources: a mock, see above
        AppCompatActivity::class.java.getDeclaredField("mDelegate")
            .apply { isAccessible = true }
            .set(activity, mock<AppCompatDelegate>())
        // The fragment controller is attached in FragmentActivity.onCreate(), called here as `super.onCreate(bundle)`
        // would. Method.invoke() would call CallActivity.onCreate() instead.
        val onCreate = FragmentActivity::class.java.getDeclaredMethod("onCreate", Bundle::class.java)
        MethodHandles.privateLookupIn(FragmentActivity::class.java, MethodHandles.lookup())
            .unreflectSpecial(onCreate, FragmentActivity::class.java)
            .invoke(activity, null)
        val permissionUtil: PlatformPermissionUtil = mock {
            on { isMicrophonePermissionGranted() } doReturn true
        }
        setField("permissionUtil", permissionUtil)
        // onStop() of the base classes logs and leaves the event bus
        setField("logger", mock<Logger>())
        setField("eventBus", mock<EventBus>())
    }

    @After
    fun tearDown() {
        BlockedStopAudioRecord.letStopReturn()
        detectorThreads.forEach { it.join(TimeUnit.SECONDS.toMillis(5)) }
        CallActivity.activeCall = null
    }

    @Test
    fun onStopReturnsWhileTheRecorderStopIsBlocked() {
        startMicInputDetection()
        val detector = detectorThread()
        assertTrue(BlockedStopAudioRecord.awaitCalls("read", detector, 1).isNotEmpty())

        onStopOnTheMainThread()

        // the main thread is free: it runs what is posted to its looper
        val ran = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post { ran.set(true) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ran.get())

        // the detector thread is the one that waits in stop(), the main thread is not
        val stop = BlockedStopAudioRecord.awaitCalls("stop", detector, 1)
        assertTrue("the detector thread must be the one in stop()", stop.isNotEmpty())
        assertTrue(detector.isAlive)
        assertEquals("nothing is released while stop() waits", 0, BlockedStopAudioRecord.callsTo("release").size)

        BlockedStopAudioRecord.letStopReturn()

        assertTrue(BlockedStopAudioRecord.awaitCalls("release", detector, 1).isNotEmpty())
        detector.join(TimeUnit.SECONDS.toMillis(5))
        assertFalse("the detector thread ends", detector.isAlive)
    }

    @Test
    fun theDetectionRestartsWhileTheOldStopNeverReturns() {
        startMicInputDetection()
        val first = detectorThread()
        onStopOnTheMainThread()
        assertTrue(BlockedStopAudioRecord.awaitCalls("stop", first, 1).isNotEmpty())

        // the next call sets the detection up again while the first stop() still waits
        startMicInputDetection()
        val second = detectorThread()
        assertNotSame(first, second)
        val reads = BlockedStopAudioRecord.awaitCalls("read", second, 1)
        assertTrue("the new detector reads", reads.isNotEmpty())
        assertNotSame(BlockedStopAudioRecord.callsTo("stop").first().recorder, reads.first().recorder)

        onStopOnTheMainThread()
        assertTrue(BlockedStopAudioRecord.awaitCalls("stop", second, 1).isNotEmpty())

        BlockedStopAudioRecord.letStopReturn()

        assertTrue(BlockedStopAudioRecord.awaitCalls("release", first, 1).isNotEmpty())
        assertTrue(BlockedStopAudioRecord.awaitCalls("release", second, 1).isNotEmpty())
        first.join(TimeUnit.SECONDS.toMillis(5))
        second.join(TimeUnit.SECONDS.toMillis(5))
        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
    }

    /**
     * Calls `onStop()` on the main thread. Fails if it does not return while `stop()` is blocked, and says
     * where the main thread stood.
     */
    private fun onStopOnTheMainThread() {
        assertSame(
            "the test calls onStop() on the main thread",
            Looper.getMainLooper().thread,
            Thread.currentThread()
        )
        val watch = BlockedStopAudioRecord.callWithWatchdog(WATCHDOG_MILLIS) { onStop() }
        if (watch.elapsedMillis >= ON_STOP_LIMIT_MILLIS) {
            fail(
                "onStop() took ${watch.elapsedMillis} ms while AudioRecord.stop() was blocked. " +
                    "The main thread stood in: ${watch.whereStood}"
            )
        }
    }

    private fun onStop() {
        CallActivity::class.java.getDeclaredMethod("onStop").apply { isAccessible = true }.invoke(activity)
    }

    private fun startMicInputDetection() {
        CallActivity::class.java.getDeclaredMethod("startMicInputDetection")
            .apply { isAccessible = true }
            .invoke(activity)
    }

    private fun detectorThread(): Thread =
        requireNotNull(field("micInputAudioRecordThread") as? Thread) { "the detection did not start" }
            .also { detectorThreads.add(it) }

    private fun field(name: String): Any? {
        var type: Class<*>? = CallActivity::class.java
        while (type != null) {
            val declared = type.declaredFields.firstOrNull { it.name == name }
            if (declared != null) {
                return declared.apply { isAccessible = true }.get(activity)
            }
            type = type.superclass
        }
        error("CallActivity has no field $name")
    }

    private fun setField(name: String, value: Any?) {
        var type: Class<*>? = CallActivity::class.java
        while (type != null) {
            val declared = type.declaredFields.firstOrNull { it.name == name }
            if (declared != null) {
                declared.apply { isAccessible = true }.set(activity, value)
                return
            }
            type = type.superclass
        }
        error("CallActivity has no field $name")
    }

    private companion object {
        /** The limit of `onStop()`: far above a call that returns at once, below the watchdog. */
        const val ON_STOP_LIMIT_MILLIS = 1500L
        const val WATCHDOG_MILLIS = 3000L
    }
}
