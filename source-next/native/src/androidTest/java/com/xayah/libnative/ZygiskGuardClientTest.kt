package com.xayah.libnative

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ZygiskGuardClientTest {
    private val mSocketName = "guard-test-${UUID.randomUUID()}"
    private val mClient = ZygiskGuardClient(mSocketName, Process.myUid())
    private val mSuccess = byteArrayOf(0x31, 0x51, 0x42, 0x44, 1, 0, 0, 0, 0x78, 0x56, 0x34, 0x12)

    @Before
    fun loadLibrary() {
        System.loadLibrary("nativelib")
    }

    private fun withPeer(serve: (LocalSocket) -> Unit, request: () -> Unit) {
        // Android 7 has close() but LocalServerSocket does not implement Closeable there.
        val server = LocalServerSocket(mSocketName)
        try {
            val response = FutureTask {
                val socket = server.accept()
                try {
                    socket.soTimeout = 2000
                    serve(socket)
                } finally {
                    socket.close()
                }
            }
            thread(isDaemon = true) { response.run() }
            request()
            response.get(3, TimeUnit.SECONDS)
        } finally {
            server.close()
        }
    }

    private fun LocalSocket.readPacket(): ByteArray = ByteArray(12).also { DataInputStream(inputStream).readFully(it) }

    @Test
    fun pingHandlesSplitRepliesAndClosesConnection() {
        withPeer({ socket ->
            assertArrayEquals(byteArrayOf(0x31, 0x51, 0x42, 0x44, 1, 0, 1, 0, 0, 0, 0, 0), socket.readPacket())
            socket.outputStream.write(mSuccess, 0, 3)
            SystemClock.sleep(10)
            socket.outputStream.write(mSuccess, 3, 9)
            assertEquals(-1, socket.inputStream.read())
        }) {
            assertTrue(mClient.isAvailable())
        }
    }

    @Test
    fun lockAndUnlockUseTheSameConnectionAndFullUid() {
        withPeer({ socket ->
            assertArrayEquals(mSuccess.copyOf().apply { this[6] = 2 }, socket.readPacket())
            socket.outputStream.write(mSuccess)
            assertArrayEquals(mSuccess.copyOf().apply { this[6] = 3 }, socket.readPacket())
            assertEquals(-1, socket.inputStream.read())
        }) {
            val lock = requireNotNull(mClient.acquireUidLock(0x12345678))
            lock.close()
            lock.close()
        }
    }

    @Test
    fun onlyMatchingLaunchNotificationTriggersCleanupBeforeUnlock() {
        val blocked = mSuccess.copyOf().apply { this[6] = 3 }
        val otherUid = blocked.copyOf().apply { this[8] = 0 }
        for (event in listOf(blocked, otherUid, mSuccess)) {
            var cleanups = 0
            withPeer(serve = { socket ->
                socket.readPacket()
                socket.outputStream.write(mSuccess + event)
                assertArrayEquals(blocked, socket.readPacket())
                assertEquals(-1, socket.inputStream.read())
            }) {
                val lock = requireNotNull(mClient.acquireUidLock(0x12345678) { cleanups++ })
                lock.close()
                lock.close()
            }
            assertEquals(if (event.contentEquals(blocked)) 1 else 0, cleanups)
        }
    }

    @Test
    fun renewsOnOriginalSocketAndPreservesLaunchNotificationAcrossAcknowledgements() {
        val client = ZygiskGuardClient(mSocketName = mSocketName, mPeerUid = Process.myUid(), mRenewIntervalMs = 100)
        val renewed = CountDownLatch(1)
        val keepAlive = mSuccess.copyOf().apply { this[6] = 4 }
        val blocked = mSuccess.copyOf().apply { this[6] = 3 }
        val ack = mSuccess.copyOf().apply { fill(element = 0, fromIndex = 8) }
        var cleanups = 0
        withPeer(serve = { socket ->
            socket.readPacket()
            socket.outputStream.write(ack)
            assertArrayEquals(keepAlive, socket.readPacket())
            socket.outputStream.write(blocked, 0, 7)
            SystemClock.sleep(10)
            socket.outputStream.write(blocked, 7, 5)
            socket.outputStream.write(ack)
            assertArrayEquals(keepAlive, socket.readPacket())
            socket.outputStream.write(ack)
            renewed.countDown()
            assertArrayEquals(blocked, socket.readPacket())
            assertEquals(-1, socket.inputStream.read())
        }) {
            val lock = requireNotNull(client.acquireUidLock(uid = 0x12345678) { cleanups++ })
            lock.use {
                assertTrue(renewed.await(2, TimeUnit.SECONDS))
                assertTrue(it.isHeld)
            }
            assertFalse(lock.isHeld)
            lock.close()
        }
        assertEquals(1, cleanups)
    }

    @Test
    fun disconnectWithUnreadLaunchEventInvalidatesTheLeaseWithoutWaitingForRenewal() {
        val lost = CountDownLatch(1)
        val blocked = mSuccess.copyOf().apply { this[6] = 3 }
        withPeer(serve = { socket ->
            socket.readPacket()
            socket.outputStream.write(mSuccess + blocked)
        }) {
            val lock = requireNotNull(mClient.acquireUidLock(uid = 0x12345678, onLockLost = lost::countDown) { error("Stale launch") })
            lock.use {
                assertTrue(lost.await(1, TimeUnit.SECONDS))
                assertFalse(it.isHeld)
            }
        }
        // A restarted endpoint cannot restore continuity to a previous lease.
        withPeer(serve = { socket ->
            socket.readPacket()
            socket.outputStream.write(mSuccess)
            socket.readPacket()
        }) {
            requireNotNull(mClient.acquireUidLock(0x12345678)).use { assertTrue(it.isHeld) }
        }
    }

    @Test
    fun renewalTimeoutAndInvalidAcknowledgementReleaseTheLock() {
        val client = ZygiskGuardClient(mSocketName = mSocketName, mPeerUid = Process.myUid(), mRenewIntervalMs = 50)
        for (hasReply in listOf(false, true)) {
            val lost = CountDownLatch(1)
            withPeer(serve = { socket ->
                socket.readPacket()
                socket.outputStream.write(mSuccess)
                assertEquals(4, socket.readPacket()[6].toInt())
                if (hasReply) {
                    socket.outputStream.write(mSuccess.copyOf().apply { this[6] = 1 })
                }
                assertEquals(3, socket.readPacket()[6].toInt())
                assertEquals(-1, socket.inputStream.read())
            }) {
                requireNotNull(client.acquireUidLock(uid = 0x12345678, onLockLost = lost::countDown)).use {
                    assertTrue(lost.await(1, TimeUnit.SECONDS))
                    assertFalse(it.isHeld)
                }
            }
        }
    }

    @Test
    fun repeatedCloseWakesIdleMonitorsAndDoesNotReportLoss() {
        val uid = 0x12345678
        val lost = CountDownLatch(1)
        val descriptors = File("/proc/self/fd")
        val before = requireNotNull(descriptors.list()).size
        repeat(20) {
            withPeer(serve = { socket ->
                socket.readPacket()
                socket.outputStream.write(mSuccess)
                assertEquals(3, socket.readPacket()[6].toInt())
                assertEquals(-1, socket.inputStream.read())
            }) {
                val lock = requireNotNull(mClient.acquireUidLock(uid = uid, onLockLost = lost::countDown))
                lock.close()
                lock.close()
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 1000
        while (Thread.getAllStackTraces().keys.any { it.name == "ZygiskGuard-$uid" } && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(10)
        }
        assertFalse(Thread.getAllStackTraces().keys.any { it.name == "ZygiskGuard-$uid" })
        assertTrue(requireNotNull(descriptors.list()).size <= before + 3)
        assertEquals(1L, lost.count)
    }

    @Test
    fun rejectsWrongPeerBeforeSendingAnyData() {
        withPeer({ socket ->
            assertEquals(-1, socket.inputStream.read())
        }) {
            assertNull(ZygiskGuardClient(mSocketName, 0).acquireUidLock(12345))
        }
    }

    @Test
    fun rejectsInvalidHeadersAndTruncatedReplies() {
        for (index in 0..7) {
            withPeer({ socket ->
                socket.readPacket()
                socket.outputStream.write(mSuccess.copyOf().apply { this[index] = 5 })
                assertEquals(-1, socket.inputStream.read())
            }) {
                assertNull(mClient.acquireUidLock(12345))
            }
        }
        withPeer({ socket ->
            socket.readPacket()
            socket.outputStream.write(mSuccess, 0, 11)
        }) {
            assertFalse(mClient.isAvailable())
        }
    }

    @Test
    fun slowPartialReplyTimesOutAndReleasesConnection() {
        withPeer({ socket ->
            socket.readPacket()
            socket.outputStream.write(mSuccess, 0, 1)
            SystemClock.sleep(200)
            socket.outputStream.write(mSuccess, 1, 1)
            // Each gap is shorter than 300 ms, but the full reply exceeds the handshake deadline.
            SystemClock.sleep(200)
            assertThrows(IOException::class.java) { socket.outputStream.write(mSuccess, 2, 10) }
            assertEquals(-1, socket.inputStream.read())
        }) {
            val start = SystemClock.elapsedRealtime()
            assertNull(mClient.acquireUidLock(12345))
            val elapsed = SystemClock.elapsedRealtime() - start
            assertTrue("Handshake took $elapsed ms", elapsed in 250L..1000L)
        }
        withPeer({ socket ->
            socket.readPacket()
            socket.outputStream.write(mSuccess)
        }) {
            assertTrue(mClient.isAvailable())
        }
    }

    @Test
    fun interruptionDuringHandshakeReleasesTheAcknowledgedLock() {
        val caller = Thread.currentThread()
        withPeer({ socket ->
            socket.readPacket()
            caller.interrupt()
            socket.outputStream.write(mSuccess)
            assertArrayEquals(mSuccess.copyOf().apply { this[6] = 3 }, socket.readPacket())
            assertEquals(-1, socket.inputStream.read())
        }) {
            try {
                assertThrows(CancellationException::class.java) { mClient.acquireUidLock(0x12345678) }
                assertTrue(caller.isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun unavailableSocketDoesNotLeakDescriptors() {
        val descriptors = File("/proc/self/fd")
        assertFalse(mClient.isAvailable())
        val before = requireNotNull(descriptors.list()).size
        repeat(50) {
            assertNull(mClient.acquireUidLock(12345))
        }
        assertTrue(requireNotNull(descriptors.list()).size <= before + 3)
    }

    @Test
    fun interruptedCallerDoesNotFallBackToAnUnguardedSession() {
        try {
            Thread.currentThread().interrupt()
            assertThrows(CancellationException::class.java) { mClient.acquireUidLock(12345) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
