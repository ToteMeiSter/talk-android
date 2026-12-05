/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.chat.data.io

import android.media.AudioFormat
import android.media.AudioRecord
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * AudioRecord whose `stop()` does not return until the test lets it: what audioserver did to the app on an
 * Honor ALT-LX1 (ANR after a call, #5136). Every call to `read`, `stop` and `release` is listed with the
 * recorder and the thread, so a test can tell the main thread from the thread that reads.
 *
 * A test names it in `@Config(shadows = ...)`. It replaces the AudioRecord shadow of Robolectric for that test.
 */
@Implements(AudioRecord::class)
class BlockedStopAudioRecord {

    /** One call of the test: the method, the recorder and the thread that made it. */
    data class Call(val method: String, val recorder: AudioRecord, val thread: Thread)

    @RealObject
    private lateinit var audioRecord: AudioRecord

    @Implementation
    protected fun stop() {
        calls.add(Call("stop", audioRecord, Thread.currentThread()))
        letStopReturn.await()
    }

    @Implementation
    protected fun release() {
        calls.add(Call("release", audioRecord, Thread.currentThread()))
    }

    // The names of the two shadows marked below are the names of the native methods of AudioRecord: a shadow is
    // found by its name.
    // FunctionName is ktlint's id of the same rule: the names below are the AudioRecord native methods
    // a Robolectric shadow is found by, renaming them is impossible
    @Suppress("FunctionNaming", "FunctionName")
    @Implementation
    protected fun native_read_in_byte_array(
        audioData: ByteArray,
        offsetInBytes: Int,
        sizeInBytes: Int,
        isBlocking: Boolean
    ): Int {
        calls.add(Call("read", audioRecord, Thread.currentThread()))
        return sizeInBytes
    }

    companion object {
        private val calls = CopyOnWriteArrayList<Call>()
        private var letStopReturn = CountDownLatch(1)

        // Robolectric's own shadow is replaced, so its buffer size is computed here as it does it: a quarter of a
        // second
        // FunctionName is ktlint's id of the same rule: the names below are the AudioRecord native methods
        // a Robolectric shadow is found by, renaming them is impossible
        @Suppress("FunctionNaming", "FunctionName")
        @Implementation
        @JvmStatic
        protected fun native_get_min_buff_size(sampleRateInHz: Int, channelCount: Int, audioFormat: Int): Int {
            val frameSize = when (audioFormat) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_FLOAT -> 2 * channelCount
                else -> return AudioRecord.ERROR_BAD_VALUE
            }
            return frameSize * (sampleRateInHz / BUFFERS_PER_SECOND)
        }

        /** Forgets the calls; `stop()` blocks again until [letStopReturn]. */
        fun reset() {
            calls.clear()
            letStopReturn = CountDownLatch(1)
        }

        /** Lets every `stop()` that waits return. */
        fun letStopReturn() {
            letStopReturn.countDown()
        }

        /** The calls of the method so far, oldest first. [method] is `read`, `stop` or `release`. */
        fun callsTo(method: String): List<Call> = calls.filter { it.method == method }

        /** The calls of the method that [thread] made; fewer than [count] if they do not come in time. */
        fun awaitCalls(method: String, thread: Thread, count: Int, timeoutMillis: Long = WAIT_MILLIS): List<Call> {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (System.nanoTime() < deadline) {
                val found = callsTo(method).filter { it.thread === thread }
                if (found.size >= count) {
                    return found
                }
                Thread.sleep(POLL_MILLIS)
            }
            return emptyList()
        }

        /**
         * Runs [call] on the calling thread. If it does not return within [watchdogMillis], lets `stop()` return
         * and keeps where the thread stood: the hang of the device, shortened, so the test fails instead of
         * hanging.
         */
        fun callWithWatchdog(watchdogMillis: Long, call: () -> Unit): Watch {
            val callingThread = Thread.currentThread()
            val returned = CountDownLatch(1)
            val whereStood = AtomicReference<String>()
            val watchdog = Thread {
                if (!returned.await(watchdogMillis, TimeUnit.MILLISECONDS)) {
                    whereStood.set(
                        callingThread.stackTrace
                            .filter {
                                it.className.startsWith("com.nextcloud.talk") ||
                                    it.className == "android.media.AudioRecord"
                            }
                            .joinToString(" <- ") {
                                "${it.className.substringAfterLast('.')}.${it.methodName}(${it.lineNumber})"
                            }
                    )
                    letStopReturn()
                }
            }
            watchdog.isDaemon = true
            watchdog.start()
            val started = System.nanoTime()
            call()
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            returned.countDown()
            watchdog.join(TimeUnit.SECONDS.toMillis(JOIN_SECONDS))
            return Watch(elapsedMillis, whereStood.get() ?: "(the watchdog did not look)")
        }

        private const val WAIT_MILLIS = 5000L
        private const val POLL_MILLIS = 10L
        private const val JOIN_SECONDS = 5L
        private const val BUFFERS_PER_SECOND = 4
    }

    /** What [callWithWatchdog] saw: how long the call took, and where the thread stood if it did not return. */
    data class Watch(val elapsedMillis: Long, val whereStood: String)
}
