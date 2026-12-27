package com.xayah.core.service.util

import com.google.gson.Gson
import com.xayah.core.model.DataType
import com.xayah.core.model.database.HybridXferExtra
import com.xayah.core.model.database.HybridXferNewLinkExtra
import com.xayah.core.model.database.NewLinkPackingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveSchedulerTest {
    @Test
    fun classicAdbPreservesSavedChoicesAndGatesParallelStreaming() {
        val gson = Gson()
        val old = gson.fromJson("""{"enabledInterfaces":["USB_ADB"]}""", HybridXferExtra::class.java)
        assertTrue(old.useAutoAdbParallel())
        assertEquals(NewLinkPackingMode.B, old.effectivePackingMode())
        assertEquals(2, old.archiveConcurrency())
        assertFalse(old.copy(usbParallelChannels = 8).useAutoAdbParallel())
        assertFalse(old.copy(autoAdbParallel = false).useAutoAdbParallel())
        assertEquals(1, old.copy(packingMode = NewLinkPackingMode.A).archiveConcurrency())
        for (disabled in listOf(HybridXferExtra(), old.copy(inlineCrc32 = false), old.copy(continuousStream = false))) {
            assertFalse(disabled.useAutoAdbParallel())
            assertEquals(1, disabled.archiveConcurrency())
        }
        val saved = old.copy(packingMode = NewLinkPackingMode.AB, parallelArchives = 3, nativeTarPrefetchThreads = 6)
        assertEquals(saved, gson.fromJson(gson.toJson(saved), HybridXferExtra::class.java))
        assertEquals(3, saved.archiveConcurrency())
    }

    @Test
    fun legacyAndNewProfilesKeepTheirMode() {
        val gson = Gson()
        val default = HybridXferNewLinkExtra()
        val legacy = gson.fromJson("""{"enableNativeFastTar":false}""", HybridXferNewLinkExtra::class.java)
        assertFalse(default.enableNativeFastTar)
        assertEquals(NewLinkPackingMode.B, default.effectivePackingMode())
        assertEquals(2, default.archiveConcurrency())
        assertEquals(2, legacy.archiveConcurrency())
        val native = gson.fromJson("""{"enableNativeFastTar":true}""", HybridXferNewLinkExtra::class.java)
        assertTrue(native.enableNativeFastTar)
        assertEquals(NewLinkPackingMode.A, native.effectivePackingMode())
        assertEquals(1, native.archiveConcurrency())
        val custom = default.copy(parallelArchives = 4, nativeTarPrefetchThreads = 8)
        assertEquals(custom, gson.fromJson(gson.toJson(custom), HybridXferNewLinkExtra::class.java))
        assertEquals(4, custom.archiveConcurrency())
        assertEquals(1, custom.copy(continuousStream = false).archiveConcurrency())
        assertEquals(1, custom.copy(inlineCrc32 = false).archiveConcurrency())
        assertEquals(1, custom.copy(parallelArchives = 0).archiveConcurrency())
        assertEquals(4, custom.copy(parallelArchives = 99).archiveConcurrency())
    }

    @Test
    fun hybridPreservesBothSettingsAndFallsBackToPrefetch() {
        val gson = Gson()
        val saved = HybridXferNewLinkExtra(
            packingMode = NewLinkPackingMode.AB, enableNativeFastTar = true,
            parallelArchives = 3, nativeTarPrefetchThreads = 5,
        )
        val restored = gson.fromJson(gson.toJson(saved), HybridXferNewLinkExtra::class.java)
        assertEquals(saved, restored)
        assertEquals(3, restored.archiveConcurrency())
        assertTrue(restored.effectivePackingMode().prefetch)
        assertEquals(5, restored.nativeTarPrefetchThreads)
        for (limited in listOf(restored.copy(continuousStream = false), restored.copy(inlineCrc32 = false))) {
            assertEquals(1, limited.archiveConcurrency())
            assertTrue(limited.effectivePackingMode().prefetch)
        }
        assertEquals(1, restored.copy(packingMode = NewLinkPackingMode.A).archiveConcurrency())
        assertFalse(restored.copy(packingMode = NewLinkPackingMode.B).effectivePackingMode().prefetch)
    }

    @Test
    fun userAndDataShareTwoSlotsEvenWithAnotherAppQueued() = runBlocking {
        val scheduler = ArchiveScheduler(2)
        val inFlight = mutableListOf<Pair<Int, DataType>>()
        val bothPartitionsStarted = CompletableDeferred<Unit>()
        val secondAppStarted = CompletableDeferred<Unit>()
        withTimeout(5000) {
            scheduler.forEachPackage(listOf(1, 2)) { app ->
                scheduler.archives { type ->
                    if (inFlight.size < 2) inFlight.add(app to type)
                    if (inFlight.size == 2) bothPartitionsStarted.complete(Unit)
                    bothPartitionsStarted.await()
                    if (app == 1 && type == DataType.PACKAGE_USER) secondAppStarted.await()
                    if (app == 2) secondAppStarted.complete(Unit)
                }
            }
        }
        assertEquals(listOf(1 to DataType.PACKAGE_USER, 1 to DataType.PACKAGE_DATA), inFlight)
    }

    @Test
    fun aSingleAppCanFillFourSlotsWithoutMixingProgressRows() = runBlocking {
        val scheduler = ArchiveScheduler(4)
        val started = mutableSetOf<DataType>()
        val four = CompletableDeferred<Unit>()
        withTimeout(5000) {
            scheduler.forEachPackage(listOf(1)) {
                scheduler.archives { type ->
                    assertTrue(started.add(type))
                    if (started.size == 4) four.complete(Unit)
                    four.await()
                }
            }
        }
        assertEquals(packageStages.toSet(), started)
        assertEquals(1, packageStages.indexOf(DataType.PACKAGE_USER))
        assertEquals(3, packageStages.indexOf(DataType.PACKAGE_DATA))
    }

    @Test
    fun cancelledStageCannotPublishPackageConfig() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                ArchiveScheduler(2).archives { if (it == packageStages[1]) throw CancellationException("stop") }
            }
        }
    }

    @Test
    fun globalLimitCoversAllAppsAndJoinsBeforeConfig() = runBlocking {
        for (width in 1..4) {
            val scheduler = ArchiveScheduler(width)
            var active = 0
            var peak = 0
            val gate = CompletableDeferred<Unit>()
            val finished = mutableSetOf<Int>()
            withTimeout(5000) {
                scheduler.forEachPackage((1..7).toList()) { app ->
                    val completed = mutableListOf<Int>()
                    scheduler.archives { type ->
                        peak = maxOf(peak, ++active)
                        if (active == width) gate.complete(Unit)
                        gate.await()
                        delay(1)
                        completed.add(packageStages.indexOf(type))
                        active--
                    }
                    assertEquals(packageStages.indices.toList(), if (width == 1) completed else completed.sorted())
                    assertTrue(finished.add(app))
                }
            }
            assertEquals(7, finished.size)
            assertEquals(width, peak)
            assertEquals(0, active)
        }
    }
}
