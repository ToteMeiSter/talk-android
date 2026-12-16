/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.jobs

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

@Suppress("TooManyFunctions")
class CallPushRetryPolicyTest {

    private fun http(code: Int) = HttpException(Response.error<Any>(code, "".toResponseBody()))

    @Test
    fun networkErrorsAreTransient() {
        assertTrue(CallPushRetryPolicy.isTransient(UnknownHostException("no dns")))
        assertTrue(CallPushRetryPolicy.isTransient(SocketTimeoutException()))
        assertTrue(CallPushRetryPolicy.isTransient(IOException("Software caused connection abort")))
        assertTrue(CallPushRetryPolicy.isTransient(SSLException("Read error: ssl=0x1: I/O error during system call")))
    }

    @Test
    fun certificateProblemsArePermanent() {
        val e = SSLHandshakeException("bad cert").apply { initCause(CertificateException("expired")) }
        assertFalse(CallPushRetryPolicy.isTransient(e))
    }

    @Test
    fun certPathValidatorExceptionInCauseChainIsPermanent() {
        val e = SSLException("trust failure", CertPathValidatorException("no anchor"))
        assertFalse(CallPushRetryPolicy.isTransient(e))
    }

    @Test
    fun requestTimeoutIsTransient() {
        assertTrue(CallPushRetryPolicy.isTransient(TimeoutException()))
    }

    @Test
    fun httpStatusClassification() {
        assertTrue(CallPushRetryPolicy.isTransient(http(500)))
        assertTrue(CallPushRetryPolicy.isTransient(http(503)))
        assertTrue(CallPushRetryPolicy.isTransient(http(408)))
        assertTrue(CallPushRetryPolicy.isTransient(http(429)))
        assertFalse(CallPushRetryPolicy.isTransient(http(401)))
        assertFalse(CallPushRetryPolicy.isTransient(http(403)))
        assertFalse(CallPushRetryPolicy.isTransient(http(404)))
    }

    @Test
    fun nonIoErrorsArePermanent() {
        assertFalse(CallPushRetryPolicy.isTransient(NullPointerException()))
        assertFalse(CallPushRetryPolicy.isTransient(IllegalStateException()))
    }

    @Test
    fun roomFetchRetriesOnlyInsideWindow() {
        val e = UnknownHostException()
        assertTrue(CallPushRetryPolicy.shouldRetry(e, 0, CallPushRetryPolicy.ROOM_FETCH_WINDOW_MS))
        assertTrue(CallPushRetryPolicy.shouldRetry(e, 44_999, CallPushRetryPolicy.ROOM_FETCH_WINDOW_MS))
        assertFalse(CallPushRetryPolicy.shouldRetry(e, 45_000, CallPushRetryPolicy.ROOM_FETCH_WINDOW_MS))
        assertFalse(CallPushRetryPolicy.shouldRetry(http(404), 0, CallPushRetryPolicy.ROOM_FETCH_WINDOW_MS))
    }

    // ---- room fetch loop, virtual time ----

    private class FakeRoom(val hasCall: Boolean = true)

    @Test
    fun hangingFirstAttemptIsCutAndRetried() =
        runTest {
            var calls = 0
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { false }
            ) {
                calls++
                if (calls == 1) awaitCancellation() else FakeRoom()
            }
            assertTrue(room != null)
            assertEquals(2, calls)
            // 10 s attempt timeout + 3 s pause, not the whole 45 s window
            assertEquals(13_000L, currentTime)
        }

    @Test
    fun roomFetchGivesUpWhenWindowIsUsedUp() =
        runTest {
            var calls = 0
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { false }
            ) {
                calls++
                throw UnknownHostException()
            }
            assertNull(room)
            assertTrue(calls > 5)
            assertTrue(currentTime <= CallPushRetryPolicy.ROOM_FETCH_WINDOW_MS + CallPushRetryPolicy.RETRY_DELAY_MS)
        }

    @Test
    fun roomFetchDoesNotRetryPermanentError() =
        runTest {
            var calls = 0
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { false }
            ) {
                calls++
                throw http(404)
            }
            assertNull(room)
            assertEquals(1, calls)
        }

    @Test
    fun delayedRoomWithoutCallIsReturnedNotDropped() =
        runTest {
            var calls = 0
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { false }
            ) {
                calls++
                if (calls == 1) throw UnknownHostException() else FakeRoom(hasCall = false)
            }
            assertEquals(false, room?.hasCall)
        }

    @Test
    fun firstTryRoomWithoutCallIsReturnedNotDropped() =
        runTest {
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { false }
            ) { FakeRoom(hasCall = false) }
            assertEquals(false, room?.hasCall)
        }

    @Test
    fun firstTryRoomWithCallIsReturned() =
        runTest {
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { false }
            ) { FakeRoom(hasCall = true) }
            assertTrue(room != null)
        }

    @Test
    fun stoppedWorkerStopsTheLoop() =
        runTest {
            var calls = 0
            val room = CallPushRetryPolicy.fetchRoomWithRetry<FakeRoom>(
                elapsedMs = { currentTime },
                isStopped = { calls >= 1 }
            ) {
                calls++
                throw UnknownHostException()
            }
            assertNull(room)
            assertEquals(1, calls)
        }
}
