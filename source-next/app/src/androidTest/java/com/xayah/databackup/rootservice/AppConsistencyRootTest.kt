package com.xayah.databackup.rootservice

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xayah.databackup.App
import com.xayah.databackup.data.RusticRepository
import com.xayah.databackup.database.entity.Info
import com.xayah.databackup.database.entity.Option
import com.xayah.databackup.database.entity.Storage
import com.xayah.databackup.entity.BackupBackend
import com.xayah.databackup.entity.BackupConfig
import com.xayah.databackup.entity.backup.BackupEvent
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupRequest
import com.xayah.databackup.entity.backup.BackupSelection
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.service.backup.BackupAppSourceHelper
import com.xayah.databackup.service.backup.BackupMetadataHelper
import com.xayah.databackup.service.backup.BackupMmsSourceHelper
import com.xayah.databackup.service.backup.BackupSerializationHelper
import com.xayah.databackup.service.backup.archive.ArchiveBackupAppsHelper
import com.xayah.databackup.service.backup.rustic.RusticBackupHelper
import com.xayah.databackup.service.backup.rustic.RusticBackupSourceHelper
import com.xayah.databackup.util.PathHelper
import com.xayah.databackup.util.ShellHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import com.xayah.databackup.database.entity.App as BackupApp

/**
 * Opt-in only. Install a disposable native-debug-androidTest.apk for user 0 and use run-as to put a fresh UUID
 * in its consistency-fixture file. Pass the same UUID as the instrumentation argument disposableFixture.
 * This test replaces the disposable package's CE and external data. Uninstall the fixture after the run.
 * Pass expectGuard=true or false to additionally attempt a real launch during compression.
 * For a separate fault test, pass expectGuardLoss=true and interrupt the companion during the progress callback.
 */
@RunWith(AndroidJUnit4::class)
class AppConsistencyRootTest {
    @Test
    fun disposableAppBackupAndRestore() {
        val marker = InstrumentationRegistry.getArguments().getString("disposableFixture")
        assumeNotNull(marker)
        require(UUID.fromString(marker).toString() == marker)
        // Keep the instrumentation process in the foreground on ROMs that freeze background tests.
        ActivityScenario.launch(ComponentActivity::class.java).use {
            verifyRoundTrip(requireNotNull(marker))
        }
    }

    private fun verifyRoundTrip(marker: String) {
        runBlocking(Dispatchers.IO) {
            val context = App.application
            ShellHelper.initMainShell(context)
            check(RemoteRootService.checkService()) { "Requires an authorized Root debug app" }
            val packageName = "com.xayah.libnative.test"
            val dataPath = PathHelper.getAppUserDir(0, packageName)
            check(RemoteRootService.readText("$dataPath/consistency-fixture").trim() == marker)
            val externalPath = PathHelper.getAppDataDir(0, packageName)
            val externalFile = "$externalPath/fixture.txt"
            check(RemoteRootService.exists(externalPath).not()) { "Requires a disposable app without existing external data" }
            val sourcePath = "$dataPath/fixture.db-wal"
            val outputDir = File(context.cacheDir, UUID.randomUUID().toString())
            check(outputDir.mkdir())
            val app = BackupApp(packageName, 0, Info(), Option(apk = false, externalData = false, additionalData = false), Storage())
            val sources = BackupAppSourceHelper()
            val archive = ArchiveBackupAppsHelper(sources)
            val archivePath = PathHelper.getBackupAppsUserFilePath(outputDir.path, packageName, 0)
            try {
                if (InstrumentationRegistry.getArguments().getString("expectGuardLoss") == "true") {
                    verifyGuardInterruption(archive = archive, app = app, outputDir = outputDir)
                    return@runBlocking
                }
                InstrumentationRegistry.getArguments().getString("expectGuard")?.let { expected ->
                    verifyAppLaunch(
                        archive = archive,
                        app = app,
                        outputDir = outputDir,
                        marker = marker,
                        isGuardExpected = expected.toBooleanStrict(),
                    )
                }
                val events = mutableListOf<BackupEvent>()
                var writes = 0
                RemoteRootService.writeText(sourcePath, "initial")
                val hasFailures = archive.backup(app, outputDir.path) { event ->
                    events += event
                    // Inject a write after compression and before the final fingerprint for both attempts.
                    if (event is BackupEvent.PartChanged && event.index == 0 && event.outcome == BackupOutcome.Running && event.bytes > 0) {
                        // Keep the length identical to "initial" for both writes, including the immediate retry.
                        val content = if (++writes % 2 == 1) "changed" else "updated"
                        runBlocking(Dispatchers.IO) { RemoteRootService.writeText(path = sourcePath, text = content) }
                    }
                }
                assertTrue(hasFailures)
                assertTrue(writes >= 2)
                assertTrue(events.filterIsInstance<BackupEvent.PartChanged>().any { it.index == 0 && it.exitCode == STATUS_DIRTY_DATA })
                assertFalse(RemoteRootService.exists(archivePath))
                // Legacy FUSE runs as media_rw and cannot clear a root-owned directory created directly in /data/media.
                val fixtureDir = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    "/mnt/runtime/default/emulated/0/Android/data/$packageName"
                } else {
                    externalPath
                }
                check(RemoteRootService.mkdirs(fixtureDir))
                RemoteRootService.writeText(path = "$fixtureDir/fixture.txt", text = "external")
                app.option.externalData = true
                var hasChanged = false
                val hasRetryFailure = archive.backup(app, outputDir.path) { event ->
                    if (event is BackupEvent.PartChanged && event.category == BackupSourceCategory.InternalData &&
                        event.index == 0 && event.outcome == BackupOutcome.Running && event.bytes > 0 && hasChanged.not()
                    ) {
                        hasChanged = true
                        runBlocking(Dispatchers.IO) { RemoteRootService.writeText(sourcePath, "archive") }
                    }
                }
                assertTrue(hasChanged)
                assertFalse(hasRetryFailure)
                assertTrue(RemoteRootService.exists(archivePath))
                RemoteRootService.writeText(sourcePath, "modified")
                RemoteRootService.restoreArchiveApp(outputDir.path, packageName, 0, listOf(archivePath))
                assertEquals("archive", RemoteRootService.readText(sourcePath))

                val externalArchive = PathHelper.getBackupAppsDataFilePath(outputDir.path, packageName, 0)
                RemoteRootService.writeText(externalFile, "modified")
                RemoteRootService.restoreArchiveApp(outputDir.path, packageName, 0, listOf(externalArchive))
                assertEquals("external", RemoteRootService.readText(externalFile))

                val rustic = RusticBackupHelper(
                    RusticBackupSourceHelper(sources, BackupSerializationHelper(), BackupMetadataHelper(), BackupMmsSourceHelper()),
                    RusticRepository(), sources,
                )
                val backend = BackupBackend.Rustic()
                val config = BackupConfig(path = outputDir.path, backupBackend = backend)
                val request = BackupRequest(BackupSelection(config, apps = listOf(app)))
                val rusticEvents = mutableListOf<BackupEvent>()
                val dirty = rustic.backup(request) { event ->
                    rusticEvents += event
                    if (event is BackupEvent.SnapshotCreated) {
                        runBlocking(Dispatchers.IO) { RemoteRootService.writeText(sourcePath, "rustic") }
                    }
                }
                assertTrue(dirty.hasFailures)
                assertTrue(dirty.snapshotId.isNotBlank())
                assertEquals(1, rusticEvents.count { it is BackupEvent.ZygiskGuardChecked })
                val parts = rusticEvents.filterIsInstance<BackupEvent.PartChanged>()
                assertEquals(1, parts.count { it.exitCode == STATUS_DIRTY_DATA })
                assertEquals(BackupOutcome.Completed, parts.single { it.category == BackupSourceCategory.ExternalData }.outcome)
                val clean = rustic.backup(BackupRequest(request.getSelection())) {}
                assertFalse(clean.hasFailures)
                RemoteRootService.writeText(sourcePath, "modified")
                RemoteRootService.restoreRusticAppInternalData(
                    PathHelper.getBackupRepoDir(outputDir.path), backend.password, clean.snapshotId, packageName, 0, 0, listOf(dataPath),
                )
                assertEquals("rustic", RemoteRootService.readText(sourcePath))
                RemoteRootService.writeText(externalFile, "modified")
                RemoteRootService.restoreRusticAppExternalData(
                    PathHelper.getBackupRepoDir(outputDir.path), backend.password, clean.snapshotId, packageName, 0, 0, listOf(externalPath),
                )
                assertEquals("external", RemoteRootService.readText(externalFile))
            } finally {
                check(RemoteRootService.deleteRecursively(outputDir.path))
                if (RemoteRootService.exists(externalPath)) {
                    check(RemoteRootService.deleteRecursively(externalPath))
                }
            }
        }
    }

    private suspend fun verifyGuardInterruption(archive: ArchiveBackupAppsHelper, app: BackupApp, outputDir: File) {
        assertTrue(RemoteRootService.isZygiskGuardAvailable())
        val events = mutableListOf<BackupEvent>()
        var hasPaused = false
        val hasFailures = archive.backup(app = app, backupPath = outputDir.path) { event ->
            events += event
            if (hasPaused.not() && event is BackupEvent.PartChanged && event.outcome == BackupOutcome.Running && event.bytes > 0) {
                hasPaused = true
                val status = android.os.Bundle().apply { putString("stream", "Awaiting guard interruption") }
                InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
                SystemClock.sleep(5000)
            }
        }
        assertTrue(hasPaused && hasFailures)
        assertFalse(events.filterIsInstance<BackupEvent.ZygiskGuardChecked>().single().isAvailable)
        assertTrue(events.filterIsInstance<BackupEvent.PartChanged>().any { it.index == 0 && it.exitCode == STATUS_DIRTY_DATA })
        val path = PathHelper.getBackupAppsUserFilePath(parent = outputDir.path, packageName = app.packageName, userId = app.userId)
        assertFalse(RemoteRootService.exists(path))
        assertTrue(outputDir.walkTopDown().none { it.isFile })
    }

    private suspend fun verifyAppLaunch(
        archive: ArchiveBackupAppsHelper,
        app: BackupApp,
        outputDir: File,
        marker: String,
        isGuardExpected: Boolean,
    ) {
        assertEquals(isGuardExpected, RemoteRootService.isZygiskGuardAvailable())
        val dataPath = PathHelper.getAppUserDir(userId = app.userId, packageName = app.packageName)
        val probePath = "$dataPath/guard-started"
        val attemptDir = File(outputDir, "launch")
        check(attemptDir.mkdir())
        if (RemoteRootService.exists(probePath)) {
            check(RemoteRootService.deleteRecursively(probePath))
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun startProbe() {
            val command = "am start -n com.xayah.libnative.test/com.xayah.libnative.GuardProbeActivity"
            val response = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }
            check("Starting:" in response && "Error" !in response) { response }
        }

        var attempts = 0
        val hasFailures = archive.backup(app = app, backupPath = attemptDir.path) { event ->
            if (event is BackupEvent.PartChanged && event.category == BackupSourceCategory.InternalData &&
                event.index == 0 && event.outcome == BackupOutcome.Running && event.bytes > 0
            ) {
                attempts++
                // The accelerated lease test uses a shorter companion timeout than this delay.
                val delayMs = InstrumentationRegistry.getArguments().getString("probeDelayMs")?.toLong() ?: 0L
                SystemClock.sleep(delayMs)
                startProbe()
                // Wait beyond the guard throttle so even a delayed launch would reach onCreate.
                SystemClock.sleep(1800)
            }
        }
        val archivePath = PathHelper.getBackupAppsUserFilePath(parent = attemptDir.path, packageName = app.packageName, userId = app.userId)
        assertEquals(isGuardExpected, hasFailures.not())
        assertEquals(isGuardExpected, RemoteRootService.exists(archivePath))
        assertEquals(isGuardExpected, RemoteRootService.exists(probePath).not())
        val expectedAttempts = if (isGuardExpected) 1 else 2
        assertEquals(expectedAttempts, attempts)
        if (isGuardExpected.not()) {
            check(RemoteRootService.deleteRecursively(probePath))
        }
        startProbe()
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (RemoteRootService.exists(probePath) && RemoteRootService.readText(probePath).contains(marker)) {
                return
            }
            SystemClock.sleep(50)
        }
        error("Disposable app did not start after the backup session closed")
    }
}
