package com.xayah.databackup.rootservice

import android.os.IBinder
import com.xayah.libnative.ZygiskGuardClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class ZygiskGuardTest {
    private class TestLock(private val mOnClose: () -> Unit = {}) : ZygiskGuardClient.UidLock {
        override var isHeld: Boolean = true
        override fun close() = mOnClose()
    }

    @Test
    fun lostLockInvalidatesOnlyItsOwnSessionAndPreventsAnotherWrite() {
        val registry = ZygiskGuardSessions()
        val lock = TestLock()
        var stops = 0
        val token = registry.acquire(Owner().binder) {
            ZygiskGuardSession(mUidLock = lock) { stops++ }
        }
        val fallback = registry.acquire(Owner().binder) { ZygiskGuardSession() }
        assertTrue(registry.isValid(token))
        lock.isHeld = false
        assertTrue(registry.isValid(token).not())
        assertTrue(registry.isValid(fallback))
        assertThrows(IllegalStateException::class.java) { registry.stopAppAndWait(token) }
        assertEquals(1, stops)
        registry.close()
        assertTrue(registry.isValid(fallback).not())
    }

    @Test
    fun protectedTargetsCannotBeStoppedOrRestored() {
        for (target in 0..2) {
            fun policy(requireStoppable: Boolean) = getZygiskGuardPolicy(
                isSelf = target == 0,
                isPersistent = target == 1,
                hasProtectedSibling = target == 2,
                isSharedUid = target == 2,
                requireStoppable = requireStoppable,
            )
            assertEquals(ZygiskGuardPolicy.VerifyOnly, policy(false))
            assertThrows(RuntimeException::class.java) { policy(true) }
        }
        assertEquals(ZygiskGuardPolicy.PackageOnly, getZygiskGuardPolicy(false, false, false, true, false))
        assertEquals(ZygiskGuardPolicy.ExclusiveUid, getZygiskGuardPolicy(false, false, false, false, true))
    }

    private class Owner {
        var death: IBinder.DeathRecipient? = null
        var isDead = false
        val binder = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IBinder::class.java)) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    check(isDead.not())
                    death = args?.first() as IBinder.DeathRecipient
                    null
                }
                "unlinkToDeath" -> {
                    check(death === args?.first())
                    death = null
                    true
                }
                else -> error("Unexpected Binder operation")
            }
        } as IBinder
    }

    @Test
    fun binderDeathExplicitReleaseAndShutdownCloseOnlyOwnedSessionsOnce() {
        val registry = ZygiskGuardSessions()
        val owners = List(3) { Owner() }
        val closes = IntArray(3)
        var stopAppCallCount = 0
        val tokens = owners.mapIndexed { index, owner ->
            registry.acquire(owner.binder) {
                ZygiskGuardSession(mUidLock = TestLock { closes[index]++ }) { stopAppCallCount++ }
            }
        }
        requireNotNull(owners[0].death).binderDied()
        registry.release(tokens[0])
        assertThrows(IllegalStateException::class.java) { registry.stopAppAndWait(tokens[0]) }
        registry.stopAppAndWait(tokens[1])
        assertEquals(4, stopAppCallCount)
        registry.release(tokens[1])
        assertEquals(listOf(1, 1, 0), closes.toList())
        registry.close()
        registry.close()
        assertTrue(owners.all { it.death == null })
        assertEquals(listOf(1, 1, 1), closes.toList())
    }

    @Test
    fun binderDeathWhileWaitingForExitReleasesLockImmediately() {
        val registry = ZygiskGuardSessions()
        val owner = Owner()
        var closes = 0
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner.binder) {
                ZygiskGuardSession(mUidLock = TestLock { closes++ }) {
                    requireNotNull(owner.death).binderDied()
                    assertEquals(1, closes)
                }
            }
        }
        registry.close()
        assertEquals(1, closes)
    }

    @Test
    fun failedRegistrationReleasesLock() {
        val registry = ZygiskGuardSessions()
        val owner = Owner().apply { isDead = true }
        var closes = 0
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner.binder) { ZygiskGuardSession(TestLock { closes++ }) }
        }
        assertEquals(1, closes)
    }
}
