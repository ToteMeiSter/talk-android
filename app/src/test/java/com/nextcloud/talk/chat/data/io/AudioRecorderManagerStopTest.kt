/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.chat.data.io

import android.Manifest
import android.media.AudioRecord
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * [AudioRecorderManager] when `AudioRecord.stop()` does not return (#5136: the same call into audioserver hangs
 * the chat as it hangs the call). `start()`, `stop()` and `handleOnStop()` are the real methods that the chat
 * calls on its main thread. The recorder is [BlockedStopAudioRecord].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [BlockedStopAudioRecord::class])
class AudioRecorderManagerStopTest {

    private val manager = AudioRecorderManager()
    private val context get() = RuntimeEnvironment.getApplication()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        BlockedStopAudioRecord.reset()
        // MainScope() starts its coroutine on the calling thread at once; the observer then goes to Dispatchers.IO
        Dispatchers.setMain(UnconfinedTestDispatcher())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        BlockedStopAudioRecord.letStopReturn()
        Dispatchers.resetMain()
    }

    @Test
    fun stopReturnsWhileTheRecorderStopIsBlocked() {
        manager.start(context)
        val recorder = awaitReadOffTheMainThread().recorder

        stopOnTheMainThread { manager.stop() }

        // the observer is the one that waits in stop(), the main thread is not
        val stop = awaitCalls("stop").first()
        assertNotSame(Looper.getMainLooper().thread, stop.thread)
        assertEquals(recorder, stop.recorder)
        assertEquals("nothing is released while stop() waits", 0, BlockedStopAudioRecord.callsTo("release").size)

        BlockedStopAudioRecord.letStopReturn()

        assertEquals(stop.thread, awaitCalls("release").first().thread)
    }

    @Test
    fun handleOnStopEndsTheRecorderWhileTheStopIsBlocked() {
        manager.start(context)
        val recorder = awaitReadOffTheMainThread().recorder

        stopOnTheMainThread { manager.handleOnStop() }

        val stop = awaitCalls("stop").first()
        assertNotSame(Looper.getMainLooper().thread, stop.thread)
        assertEquals(recorder, stop.recorder)
        assertEquals(0, BlockedStopAudioRecord.callsTo("release").size)

        BlockedStopAudioRecord.letStopReturn()

        assertEquals(stop.thread, awaitCalls("release").first().thread)
    }

    @Test
    fun theRecorderRestartsWhileTheOldStopNeverReturns() {
        manager.start(context)
        val first = awaitReadOffTheMainThread().recorder
        stopOnTheMainThread { manager.stop() }
        assertTrue(awaitCalls("stop").isNotEmpty())

        // started again while the first stop() still waits: a new recorder, the old one is left alone
        manager.start(context)
        val second = awaitReadOfAnotherRecorder(first).recorder
        assertNotSame(first, second)
        assertEquals(1, BlockedStopAudioRecord.callsTo("stop").size)

        stopOnTheMainThread { manager.stop() }

        val stops = awaitCalls("stop", 2)
        assertEquals(setOf(first, second), stops.map { it.recorder }.toSet())

        BlockedStopAudioRecord.letStopReturn()

        val releases = awaitCalls("release", 2)
        assertEquals(setOf(first, second), releases.map { it.recorder }.toSet())
        assertEquals(stops.map { it.thread }.toSet(), releases.map { it.thread }.toSet())
    }

    /**
     * Runs [call] on the main thread. Fails if it does not return while `stop()` is blocked, and says where the
     * main thread stood.
     */
    private fun stopOnTheMainThread(call: () -> Unit) {
        assertSame(
            "the test calls the manager on the main thread",
            Looper.getMainLooper().thread,
            Thread.currentThread()
        )
        val watch = BlockedStopAudioRecord.callWithWatchdog(WATCHDOG_MILLIS, call)
        if (watch.elapsedMillis >= LIMIT_MILLIS) {
            fail(
                "the call took ${watch.elapsedMillis} ms while AudioRecord.stop() was blocked. " +
                    "The main thread stood in: ${watch.whereStood}"
            )
        }
    }

    /** The calls of the method once at least [count] of them exist; fewer if they do not come in time. */
    private fun awaitCalls(method: String, count: Int = 1): List<BlockedStopAudioRecord.Call> {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (System.nanoTime() < deadline) {
            val found = BlockedStopAudioRecord.callsTo(method)
            if (found.size >= count) {
                return found
            }
            Thread.sleep(10)
        }
        return BlockedStopAudioRecord.callsTo(method)
    }

    private fun awaitReadOffTheMainThread(): BlockedStopAudioRecord.Call {
        val main = Looper.getMainLooper().thread
        return awaitRead { it.thread !== main }
    }

    private fun awaitReadOfAnotherRecorder(recorder: AudioRecord): BlockedStopAudioRecord.Call =
        awaitRead { it.recorder !== recorder }

    private fun awaitRead(match: (BlockedStopAudioRecord.Call) -> Boolean): BlockedStopAudioRecord.Call {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (System.nanoTime() < deadline) {
            BlockedStopAudioRecord.callsTo("read").firstOrNull(match)?.let { return it }
            Thread.sleep(10)
        }
        error("no read of the kind the test waits for")
    }

    private companion object {
        /** The limit of the call: far above one that returns at once, below the watchdog. */
        const val LIMIT_MILLIS = 1500L
        const val WATCHDOG_MILLIS = 3000L
        const val WAIT_MILLIS = 5000L
    }
}
