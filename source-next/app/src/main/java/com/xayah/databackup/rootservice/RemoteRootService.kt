@file:Suppress("DEPRECATION")

package com.xayah.databackup.rootservice

import android.app.ActivityManagerHidden
import android.app.ActivityThread
import android.content.ComponentName
import android.content.Context
import android.content.ContextHidden
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.ApplicationInfoHidden
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.content.pm.ProviderInfo
import android.content.pm.UserInfo
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiConfigurationHidden
import android.net.wifi.WifiManagerHidden
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.StatFs
import android.os.UserHandleHidden
import android.os.UserManagerHidden
import android.provider.Telephony
import com.squareup.moshi.Moshi
import com.squareup.moshi.adapter
import com.topjohnwu.superuser.ipc.RootService
import com.xayah.databackup.App
import com.xayah.databackup.R
import com.xayah.databackup.database.entity.AppInfo
import com.xayah.databackup.database.entity.AppStorage
import com.xayah.databackup.database.entity.CallLog
import com.xayah.databackup.database.entity.Contact
import com.xayah.databackup.database.entity.Info
import com.xayah.databackup.database.entity.Mms
import com.xayah.databackup.database.entity.Sms
import com.xayah.databackup.database.entity.Storage
import com.xayah.databackup.entity.backup.ApkInstallSource
import com.xayah.databackup.entity.backup.BackupCategory
import com.xayah.databackup.entity.restore.RestoreProgressCallback
import com.xayah.databackup.entity.rustic.requireFullSnapshotId
import com.xayah.databackup.parcelables.ArchiveOperationResultParcelable
import com.xayah.databackup.parcelables.BytesParcelable
import com.xayah.databackup.parcelables.FilePathParcelable
import com.xayah.databackup.parcelables.RusticGuardedSourceParcelable
import com.xayah.databackup.parcelables.RusticSnapshotResultParcelable
import com.xayah.databackup.parcelables.StatFsParcelable
import com.xayah.databackup.rootservice.install.ApkInstallConnection
import com.xayah.databackup.rootservice.install.ApkInstallSession
import com.xayah.databackup.service.archive.ArchiveRecordPaths
import com.xayah.databackup.service.archive.ArchiveStreamHelper
import com.xayah.databackup.service.backup.BackupRecordsHelper
import com.xayah.databackup.service.restore.ApkInstallProcess.Companion.SYSTEM_PACKAGE_NAME
import com.xayah.databackup.service.restore.RestoreCallLogsHelper
import com.xayah.databackup.service.restore.RestoreContactsHelper
import com.xayah.databackup.service.restore.RestoreNetworksHelper
import com.xayah.databackup.service.restore.addNetworkForUser
import com.xayah.databackup.service.restore.requireWifiUser
import com.xayah.databackup.service.restore.archive.ArchiveRestoreAppHelper
import com.xayah.databackup.service.restore.archive.ArchiveRestoreMessagesHelper
import com.xayah.databackup.service.restore.archive.ArchiveRestorePaths
import com.xayah.databackup.service.restore.rustic.RusticRestoreApkHelper
import com.xayah.databackup.service.restore.rustic.RusticRestoreExternalDataHelper
import com.xayah.databackup.service.restore.rustic.RusticRestoreInternalDataHelper
import com.xayah.databackup.service.restore.rustic.RusticRestoreMessagesHelper
import com.xayah.databackup.service.restore.rustic.RusticRestoreNetworksHelper
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.NotificationHelper
import com.xayah.databackup.util.NotificationHelper.NOTIFICATION_ID_APPS_UPDATE_WORKER
import com.xayah.databackup.util.ParcelableHelper.marshall
import com.xayah.databackup.util.ParcelableHelper.unmarshall
import com.xayah.databackup.util.PathHelper
import com.xayah.databackup.util.PathHelper.TMP_PARCEL_PREFIX
import com.xayah.databackup.util.PathHelper.TMP_SUFFIX
import com.xayah.databackup.util.ShellHelper
import com.xayah.hiddenapi.castTo
import com.xayah.libnative.NativeLib
import com.xayah.libnative.RusticWrapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds

object RemoteRootService {
    private const val TAG = "RemoteRootService"
    private const val TIMEOUT_10S = 10
    private const val TIMEOUT_30S = 30
    private val mMoshi = Moshi.Builder().build()

    private inline fun <reified T> writeRecords(context: Context, records: List<T>): ParcelFileDescriptor {
        val file = File.createTempFile(TMP_PARCEL_PREFIX, TMP_SUFFIX, context.cacheDir)
        try {
            file.sink().buffer().use { mMoshi.adapter<List<T>>().toJson(it, records) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            file.delete()
        }
    }

    private inline fun <reified T> readRecords(descriptor: ParcelFileDescriptor): List<T> =
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).source().buffer().use {
            checkNotNull(mMoshi.adapter<List<T>>().fromJson(it))
        }

    private fun writeToParcel(context: Context, block: (Parcel) -> Unit): ParcelFileDescriptor {
        val parcel = Parcel.obtain()
        try {
            block(parcel)
            val file = File.createTempFile(TMP_PARCEL_PREFIX, TMP_SUFFIX, context.cacheDir)
            try {
                file.writeBytes(parcel.marshall())
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } finally {
                file.delete()
            }
        } finally {
            parcel.recycle()
        }
    }

    private fun <T> readFromParcel(pfd: ParcelFileDescriptor, block: (Parcel) -> T): T {
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            return block(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private var mMutex = Mutex()
    @Volatile
    private var mBinder: IBinder? = null
    @Volatile
    private var mService: IRemoteRootService? = null
    @Volatile
    private var mConnection: ServiceConnection? = null
    private val mServiceIntent by lazy { Intent().apply { component = ComponentName(App.application.packageName, Service::class.java.name) } }
    private var mRetries = 0
    private var mOnErrorEvent: (() -> Unit)? = null
    private var mOnNoSpaceLeftEvent: (() -> Unit)? = null

    class Service : RootService() {
        init {
            System.loadLibrary("nativelib")
            System.loadLibrary("tar-wrapper")
            System.loadLibrary("rustic")
            RusticWrapper.initLogger()
        }

        private var mImpl: Impl? = null

        override fun onBind(intent: Intent): IBinder = Impl(applicationContext).apply {
            onBind()
            mImpl = this
        }

        override fun onDestroy() {
            mImpl?.close()
            super.onDestroy()
        }
    }

    private class Impl(private val mContext: Context) : IRemoteRootService.Stub() {
        private lateinit var mSystemContext: Context
        private lateinit var mPackageManager: PackageManager
        private lateinit var mPackageManagerHidden: PackageManagerHidden
        private lateinit var mUserManager: UserManagerHidden
        private lateinit var mWifiManager: WifiManagerHidden
        private lateinit var mActivityManager: ActivityManagerHidden
        private lateinit var mZygiskGuardHelper: ZygiskGuardHelper
        private val mZygiskGuardSessions = ZygiskGuardSessions()
        private val mRusticSourceGuards = mutableSetOf<RusticSourceGuard>()
        private val mLock = Any()
        private var mApkInstallSession: ApkInstallSession? = null

        override fun openApkInstallSession(action: String, owner: IBinder): IApkInstallerConnection = synchronized(mLock) {
            check(mApkInstallSession == null || mApkInstallSession?.isClosed == true) { "Another APK install session is active" }
            require(action.startsWith(ApkInstallConnection.getActionPrefix(mContext.packageName))) { "Invalid installer action" }
            ApkInstallSession(
                mContext = mContext,
                mSystemContext = mSystemContext,
                action = action,
                mClientUserId = UserHandleHidden.getUserId(getCallingUid()),
                mOwner = owner
            ).also {
                mApkInstallSession = it
            }
        }

        override fun closeApkInstallSession(action: String) = synchronized(mLock) {
            if (mApkInstallSession?.action == action) {
                closeApkInstallers()
            }
        }

        fun close() {
            val guards = synchronized(mRusticSourceGuards) {
                mRusticSourceGuards.toList().also { mRusticSourceGuards.clear() }
            }
            guards.forEach { it.abort() }
            mZygiskGuardSessions.close()
            closeApkInstallers()
        }

        private fun closeApkInstallers() {
            mApkInstallSession?.close()
            mApkInstallSession = null
        }

        private fun installApks(userId: Int, packageName: String, apks: List<File>, source: ApkInstallSource?) {
            checkNotNull(mApkInstallSession) { "No active APK install session" }.install(userId, packageName, apks, source)
        }


        fun onBind() {
            mSystemContext = ActivityThread.systemMain().systemContext
            mPackageManager = mSystemContext.packageManager
            mPackageManagerHidden = mPackageManager.castTo()
            mUserManager = UserManagerHidden.get(mSystemContext).castTo()
            mWifiManager = mSystemContext.getSystemService(Context.WIFI_SERVICE).castTo()
            mActivityManager = mSystemContext.getSystemService(Context.ACTIVITY_SERVICE).castTo()
            mZygiskGuardHelper = ZygiskGuardHelper(mActivityManager, mPackageManager, mPackageManagerHidden, mContext.packageName)
        }

        override fun testConnection() {}

        override fun isZygiskGuardAvailable(): Boolean = mZygiskGuardHelper.isAvailable()

        override fun acquireZygiskGuardSession(packageName: String, userId: Int, owner: IBinder): String =
            mZygiskGuardSessions.acquire(owner) {
                mZygiskGuardHelper.openSession(packageName, userId, requireStoppable = false)
            }

        override fun stopAppAndWait(sessionToken: String) = mZygiskGuardSessions.stopAppAndWait(sessionToken)

        override fun isZygiskGuardSessionValid(sessionToken: String): Boolean = mZygiskGuardSessions.isValid(sessionToken)

        override fun releaseZygiskGuardSession(sessionToken: String) = mZygiskGuardSessions.release(sessionToken)

        override fun snapshotDirectoryState(path: String): ByteArray? = NativeLib.snapshotDirectoryState(path)

        /** Renames the temporary archive to its final path only after the caller verifies that the app data stayed unchanged. */
        override fun commitAppDataArchive(outputPath: String, attemptId: String) {
            require(UUID.fromString(attemptId).toString() == attemptId)
            val pending = File(PathHelper.getPendingArchivePath(outputPath, attemptId))
            check(pending.renameTo(File(outputPath))) { "Cannot publish verified archive" }
        }

        override fun getInstalledAppInfos(): ParcelFileDescriptor {
            return writeToParcel(mContext) { parcel ->
                val infos = mutableListOf<AppInfo>()
                val users = mUserManager.users
                users.forEach { user ->
                    infos.addAll(mPackageManagerHidden.getInstalledPackagesAsUser(0, user.id).map {
                        AppInfo(
                            packageName = it.packageName,
                            userId = user.id,
                            info = Info(
                                uid = it.applicationInfo?.uid ?: 0,
                                label = it.applicationInfo?.loadLabel(mPackageManager).toString(),
                                versionName = it.versionName ?: "",
                                versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    it.longVersionCode
                                } else {
                                    it.versionCode.toLong()
                                },
                                flags = it.applicationInfo?.flags ?: 0,
                                firstInstallTime = it.firstInstallTime,
                                lastUpdateTime = it.lastUpdateTime
                            )
                        )
                    })
                }
                parcel.writeTypedList(infos)
            }
        }

        override fun getInstalledAppStorages(): ParcelFileDescriptor {
            return writeToParcel(mContext) { parcel ->
                val builder = NotificationHelper.getNotificationBuilder(mContext)
                val manager = NotificationHelper.getNotificationManager(mContext)
                val packages = mutableListOf<Pair<Int, PackageInfo>>()
                val storages = mutableListOf<AppStorage>()
                val users = mUserManager.users
                users.forEach { user ->
                    packages.addAll(mPackageManagerHidden.getInstalledPackagesAsUser(0, user.id).map { user.id to it })
                }
                storages.addAll(packages.mapIndexed { index, (userId, item) ->
                    builder.setContentTitle(mContext.getString(R.string.worker_update_apps_storage_info))
                        .setSubText(item.applicationInfo?.loadLabel(mPackageManager) ?: item.packageName)
                        .setProgress(packages.size, index, false)
                        .setOngoing(true)
                    manager.notify(NOTIFICATION_ID_APPS_UPDATE_WORKER, builder.build())
                    val apkBytes = runCatching {
                        item.applicationInfo?.sourceDir?.let { path -> File(path).parent }?.let { path -> NativeLib.calculateTreeSize(path) }
                    }.getOrNull() ?: 0
                    val userBytes = NativeLib.calculateTreeSize(PathHelper.getAppUserDir(userId, item.packageName))
                    val userDeBytes = NativeLib.calculateTreeSize(PathHelper.getAppUserDeDir(userId, item.packageName))
                    val dataBytes = NativeLib.calculateTreeSize(PathHelper.getAppDataDir(userId, item.packageName))
                    val obbBytes = NativeLib.calculateTreeSize(PathHelper.getAppObbDir(userId, item.packageName))
                    val mediaBytes = NativeLib.calculateTreeSize(PathHelper.getAppMediaDir(userId, item.packageName))
                    AppStorage(
                        packageName = item.packageName,
                        userId = userId,
                        storage = Storage(
                            apkBytes = apkBytes,
                            internalDataBytes = userBytes + userDeBytes,
                            externalDataBytes = dataBytes,
                            additionalDataBytes = obbBytes + mediaBytes,
                        )
                    )
                })
                parcel.writeTypedList(storages)
            }
        }

        override fun getUsers(): List<UserInfo> {
            return mUserManager.users
        }

        private inline fun <T> withRecordUser(operation: (Int) -> T): T {
            val userId = UserHandleHidden.getUserId(getCallingUid())
            val identity = clearCallingIdentity()
            try {
                check(mUserManager.isUserUnlocked(userId)) { "Record user is locked" }
                return operation(userId)
            } finally {
                restoreCallingIdentity(identity)
            }
        }

        private fun requireMessageUser(userId: Int) {
            // A singleUser provider can return device-wide rows when called by root.
            val userContext = mSystemContext.castTo<ContextHidden>().createPackageContextAsUser(SYSTEM_PACKAGE_NAME, 0, UserHandleHidden.of(userId))
            val providerUris = listOf(Telephony.Sms.CONTENT_URI, Telephony.Mms.CONTENT_URI, Telephony.MmsSms.CONTENT_URI)
            for (uri in providerUris) {
                val provider = checkNotNull(userContext.packageManager.resolveContentProvider(checkNotNull(uri.authority), 0)) {
                    "Telephony provider unavailable for the calling user"
                }
                if (provider.flags and ProviderInfo.FLAG_SINGLE_USER != 0) {
                    check(userId == 0 && mUserManager.users.all { it.id == userId }) {
                        "The shared Telephony provider cannot isolate this user's messages"
                    }
                }
            }
        }

        override fun requireWifiBackupAccessForCurrentUser() = withRecordUser(::requireWifiUser)

        override fun requireMessageBackupAccessForCurrentUser() = withRecordUser(::requireMessageUser)

        override fun readContacts(): ParcelFileDescriptor = withRecordUser { userId ->
            val records = BackupRecordsHelper(RootContentResolver(mSystemContext, userId)).readContacts()
            writeRecords(mContext, records)
        }

        override fun readCallLogs(): ParcelFileDescriptor = withRecordUser { userId ->
            val records = BackupRecordsHelper(RootContentResolver(mSystemContext, userId)).readCallLogs()
            writeRecords(mContext, records)
        }

        override fun readSms(): ParcelFileDescriptor = withRecordUser { userId ->
            requireMessageUser(userId)
            val records = BackupRecordsHelper(RootContentResolver(mSystemContext, userId)).readSms()
            writeRecords(mContext, records)
        }

        override fun readMms(): ParcelFileDescriptor = withRecordUser { userId ->
            requireMessageUser(userId)
            val records = BackupRecordsHelper(RootContentResolver(mSystemContext, userId)).readMms()
            writeRecords(mContext, records)
        }

        override fun restoreArchiveContacts(archivePath: String, ids: List<String>, callback: IRestoreCallback): List<String> = synchronized(mLock) {
            withRecordUser { userId ->
                val relativePath = PathHelper.getBackupContactsConfigFileRelativePath()
                val path = ArchiveRecordPaths.getFilePath(archivePath, relativePath, userId)
                val content = File(path).readText()
                RestoreContactsHelper(RootContentResolver(mSystemContext, userId)).restore(content, ids, callback.asProgressCallback())
            }
        }

        override fun restoreArchiveCallLogs(archivePath: String, ids: List<String>, callback: IRestoreCallback): List<String> = synchronized(mLock) {
            withRecordUser { userId ->
                val relativePath = PathHelper.getBackupCallLogsConfigFileRelativePath()
                val path = ArchiveRecordPaths.getFilePath(archivePath, relativePath, userId)
                val content = File(path).readText()
                RestoreCallLogsHelper(RootContentResolver(mSystemContext, userId)).restore(content, ids, callback.asProgressCallback())
            }
        }

        override fun restoreRusticContacts(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            ids: List<String>,
            callback: IRestoreCallback,
        ): List<String> = synchronized(mLock) {
            withRecordUser { userId ->
                val relativePath = PathHelper.getBackupContactsConfigFileRelativePath()
                requireFullSnapshotId(snapshotId)
                val path = PathHelper.getRusticSnapshotMetadataFilePath(relativePath)
                val files = RusticWrapper.readSnapshotTextFiles(repositoryPath, password, snapshotId, listOf(path))
                val content = checkNotNull(mMoshi.adapter<Map<String, String>>().fromJson(files)).getValue(path)
                RestoreContactsHelper(RootContentResolver(mSystemContext, userId)).restore(content, ids, callback.asProgressCallback())
            }
        }

        override fun restoreRusticCallLogs(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            ids: List<String>,
            callback: IRestoreCallback,
        ): List<String> = synchronized(mLock) {
            withRecordUser { userId ->
                val relativePath = PathHelper.getBackupCallLogsConfigFileRelativePath()
                requireFullSnapshotId(snapshotId)
                val path = PathHelper.getRusticSnapshotMetadataFilePath(relativePath)
                val files = RusticWrapper.readSnapshotTextFiles(repositoryPath, password, snapshotId, listOf(path))
                val content = checkNotNull(mMoshi.adapter<Map<String, String>>().fromJson(files)).getValue(path)
                RestoreCallLogsHelper(RootContentResolver(mSystemContext, userId)).restore(content, ids, callback.asProgressCallback())
            }
        }

        override fun getPrivilegedConfiguredNetworks(): List<BytesParcelable> {
            val userId = UserHandleHidden.getUserId(getCallingUid())
            requireWifiUser(userId)
            val networks = mutableListOf<BytesParcelable>()
            for (config in mWifiManager.privilegedConfiguredNetworks) {
                val metadata = config.castTo<WifiConfigurationHidden>()
                if (!metadata.shared && (metadata.creatorUid < 0 || UserHandleHidden.getUserId(metadata.creatorUid) != userId)) {
                    continue
                }
                val bytes = config.marshall()
                networks.add(BytesParcelable(bytes.size, bytes))
            }
            requireWifiUser(userId)
            return networks
        }

        override fun addNetworks(configs: List<BytesParcelable>): IntArray {
            val userId = UserHandleHidden.getUserId(getCallingUid())
            val networkIds = mutableListOf<Int>()
            configs.forEach {
                it.bytes.unmarshall { parcel ->
                    val config = WifiConfigurationHidden.CREATOR.createFromParcel(parcel)
                    val id = mWifiManager.addNetworkForUser(userId, config)
                    networkIds.add(id)
                }
            }
            return networkIds.toIntArray()
        }

        override fun readStatFs(path: String): StatFsParcelable {
            val statFs = StatFs(path)
            return StatFsParcelable(statFs.availableBytes, statFs.totalBytes)
        }

        override fun listFilePaths(path: String, listFiles: Boolean, listDirs: Boolean): List<FilePathParcelable> {
            return File(path).listFiles()?.filter {
                (it.isFile && listFiles) || (it.isDirectory && listDirs)
            }?.map {
                FilePathParcelable(it.path, if (it.isFile) 0 else if (it.isDirectory) 1 else -1)
            } ?: listOf()
        }

        override fun readText(path: String): ParcelFileDescriptor {
            return writeToParcel(mContext) { parcel ->
                parcel.writeString(runCatching { File(path).readText() }.getOrNull() ?: "")
            }
        }

        override fun writeText(path: String, pfd: ParcelFileDescriptor) {
            var text = ""
            readFromParcel(pfd) { parcel -> parcel.readString()?.also { text = it } }
            val textFile = File(path)
            if (textFile.isDirectory || textFile.exists()) {
                textFile.deleteRecursively()
            }
            textFile.createNewFile()
            textFile.writeText(text)
        }

        override fun calculateTreeSize(path: String): Long {
            return NativeLib.calculateTreeSize(path)
        }

        override fun getApkInstallSource(packageName: String, userId: Int): String? {
            val manager = mSystemContext.castTo<ContextHidden>()
                .createPackageContextAsUser(SYSTEM_PACKAGE_NAME, 0, UserHandleHidden.of(userId)).packageManager
            val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val info = try {
                    manager.getInstallSourceInfo(packageName)
                } catch (_: PackageManager.NameNotFoundException) {
                    return null
                }
                ApkInstallSource(
                    initiatingPackageName = info.initiatingPackageName,
                    installingPackageName = info.installingPackageName,
                    originatingPackageName = info.originatingPackageName
                )
            } else {
                val installer = try {
                    manager.getInstallerPackageName(packageName)
                } catch (_: IllegalArgumentException) {
                    // getInstallerPackageName throws IllegalArgumentException for unknown packages.
                    return null
                }
                ApkInstallSource(installingPackageName = installer)
            }
            return source.serialize()
        }

        override fun getPackageSourceDir(packageName: String, userId: Int): List<String> {
            val app = try {
                mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo
            } catch (_: PackageManager.NameNotFoundException) {
                return emptyList()
            }
            val baseApk = app?.sourceDir ?: return emptyList()
            return listOf(baseApk) + app.splitSourceDirs.orEmpty()
        }

        override fun packageAndCompressArchive(
            outputPath: String,
            inputArgs: Array<String>,
            callback: ICallback?,
        ): ArchiveOperationResultParcelable = synchronized(mLock) {
            val workDir = File(PathHelper.getCacheDir("archive-backup", mContext.cacheDir), UUID.randomUUID().toString())
            check(workDir.mkdir()) { "Cannot create archive working directory" }
            val result = runCatching {
                val (exitCode, diagnostics) = runBlocking {
                    ArchiveStreamHelper.packageAndCompress(outputPath, workDir, callback, *inputArgs)
                }
                ArchiveOperationResultParcelable(exitCode, diagnostics)
            }
            runCatching { check(workDir.deleteRecursively()) { "Failed to remove archive working directory" } }.onFailure { error ->
                result.exceptionOrNull()?.addSuppressed(error) ?: throw error
            }
            result.getOrElse { error -> throw IllegalStateException(error.message ?: "Archive backup failed", error) }
        }

        override fun mkdirs(path: String): Boolean {
            return runCatching {
                val file = File(path)
                if (file.exists().not()) file.mkdirs() else true
            }.getOrNull() ?: false
        }

        override fun exists(path: String): Boolean {
            return runCatching { File(path).exists() }.getOrNull() ?: false
        }

        override fun deleteRecursively(path: String): Boolean {
            return runCatching { File(path).deleteRecursively() }.getOrNull() ?: false
        }

        override fun copyRecursively(source: String, target: String, overwrite: Boolean): Boolean {
            return runCatching { File(source).copyRecursively(File(target), overwrite) }.getOrNull() ?: false
        }

        override fun initRusticRepository(repositoryPath: String, password: String) {
            RusticWrapper.initRepository(repositoryPath, password)
        }

        override fun rusticRepositoryExists(repositoryPath: String): Boolean {
            return RusticWrapper.repositoryExists(repositoryPath)
        }

        override fun validateRusticRepository(repositoryPath: String, password: String) {
            RusticWrapper.validateRepository(repositoryPath, password)
        }

        override fun createRusticSnapshot(
            repositoryPath: String,
            password: String,
            sources: ParcelFileDescriptor,
            tags: List<String>,
            owner: IBinder,
            callback: ICallback?,
        ): ParcelFileDescriptor {
            val (sourcePaths, guardedSources) = readFromParcel(sources) { parcel ->
                val paths = buildMap {
                    repeat(parcel.readInt()) {
                        put(checkNotNull(parcel.readString()), checkNotNull(parcel.readString()))
                    }
                }
                paths to checkNotNull(parcel.createTypedArrayList(RusticGuardedSourceParcelable.CREATOR))
            }
            val result = createSnapshot(
                repositoryPath = repositoryPath,
                password = password,
                sourcePaths = sourcePaths,
                guardedSources = guardedSources,
                tags = tags,
                owner = owner,
                callback = callback,
            )
            return writeToParcel(mContext) { parcel -> result.writeToParcel(parcel = parcel, flags = 0) }
        }

        private fun createSnapshot(
            repositoryPath: String,
            password: String,
            sourcePaths: Map<String, String>,
            guardedSources: List<RusticGuardedSourceParcelable>,
            tags: List<String>,
            owner: IBinder,
            callback: ICallback?,
        ): RusticSnapshotResultParcelable {
            val (excludedAppSources, includedAppSources) = guardedSources.partition { it.mIsExcluded }
            val apkPaths = includedAppSources.filter { it.mIsApk }.mapTo(mutableSetOf()) { it.mSourcePath }
            validateRusticExclusions(
                sourcePaths = sourcePaths.keys,
                excludedPaths = excludedAppSources.filterNot { it.mIsApk && it.mSourcePath in apkPaths }.map { it.mSourcePath },
            )
            if (includedAppSources.isEmpty()) {
                // No app data or APKs to monitor, so we can skip the source guard.
                val snapshotId = RusticWrapper.createSnapshot(
                    repositoryPath = repositoryPath,
                    password = password,
                    sourcePaths = sourcePaths,
                    tags = tags,
                    callback = callback,
                )
                return RusticSnapshotResultParcelable(
                    mSnapshotId = snapshotId,
                    mDirtyPaths = emptyList(),
                    mIsGuardLost = false,
                )
            }
            val sourcesByPath = includedAppSources.filterNot { it.mIsApk }.associate { source ->
                source.mSourcePath to GuardedAppTarget(packageName = source.mPackageName, userId = source.mUserId)
            }
            val guard = RusticSourceGuard(
                mSourcesByPath = sourcesByPath,
                mApkPaths = apkPaths,
                mOpenSession = { packageName, userId ->
                    // Backup can rely on directory fingerprints if the app cannot be stopped safely.
                    mZygiskGuardHelper.openSession(packageName = packageName, userId = userId, requireStoppable = false)
                },
                mGetFingerprint = { path -> NativeLib.snapshotDirectoryState(path) },
            )
            val death = IBinder.DeathRecipient { guard.abort() }
            synchronized(mRusticSourceGuards) {
                mRusticSourceGuards += guard
            }
            runCatching {
                owner.linkToDeath(death, 0)
            }.onFailure {
                synchronized(mRusticSourceGuards) {
                    mRusticSourceGuards.remove(guard)
                }
                guard.close()
            }.getOrThrow()
            try {
                val snapshotId = try {
                    RusticWrapper.createSnapshot(
                        repositoryPath = repositoryPath,
                        password = password,
                        sourcePaths = sourcePaths,
                        tags = tags,
                        callback = callback,
                        guardedPaths = includedAppSources.map { it.mSourcePath }.distinct(),
                        lifecycleCallback = guard,
                    )
                } catch (error: RuntimeException) {
                    if (error is CancellationException || guard.isAborted || guard.isRetryRequested.not()) {
                        throw error
                    }
                    ""
                }
                // Native code checks for cancellation and verifies app sources before saving the snapshot.
                return RusticSnapshotResultParcelable(
                    mSnapshotId = snapshotId,
                    mDirtyPaths = guard.dirtyPaths.toList(),
                    mFailedPaths = guard.failedPaths.toList(),
                    mIsGuardLost = guard.isGuardLost,
                )
            } finally {
                synchronized(mRusticSourceGuards) {
                    mRusticSourceGuards.remove(guard)
                }
                guard.close()
                runCatching { owner.unlinkToDeath(death, 0) }
            }
        }

        override fun readRusticSnapshotTextFiles(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            paths: List<String>
        ): ParcelFileDescriptor = writeToParcel(mContext) { parcel ->
            parcel.writeString(RusticWrapper.readSnapshotTextFiles(repositoryPath, password, snapshotId, paths))
        }

        override fun deleteRusticSnapshot(repositoryPath: String, password: String, snapshotId: String): ParcelFileDescriptor {
            return writeToParcel(mContext) { parcel ->
                parcel.writeString(RusticWrapper.deleteSnapshot(repositoryPath, password, snapshotId))
            }
        }

        override fun listRusticSnapshots(repositoryPath: String, password: String): ParcelFileDescriptor {
            return writeToParcel(mContext) { parcel ->
                parcel.writeString(RusticWrapper.listSnapshots(repositoryPath, password))
            }
        }

        override fun restoreRusticSnapshot(repositoryPath: String, password: String, snapshotId: String, destinationPath: String) {
            RusticWrapper.restoreSnapshot(repositoryPath, password, snapshotId, destinationPath)
        }

        override fun restoreRusticAppApk(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            packageName: String,
            userId: Int,
            apkPaths: List<String>,
        ) = synchronized(mLock) {
            require(packageName != mContext.packageName) { "Cannot restore DataBackup while it is running" }
            require(mUserManager.users.any { it.id == userId }) { "Target user does not exist: $userId" }
            RusticRestoreApkHelper(mContext.cacheDir) { name, apks, source -> installApks(userId, name, apks, source) }.restore(
                repositoryPath = repositoryPath,
                password = password,
                snapshotId = snapshotId,
                packageName = packageName,
                apkPaths = apkPaths,
                userId = userId,
            )
            check(mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo != null) {
                "Package is not installed for user $userId: $packageName"
            }
        }

        override fun restoreArchiveApp(
            archivePath: String,
            packageName: String,
            userId: Int,
            paths: List<String>,
        ) = synchronized(mLock) {
            runCatching {
                ArchiveRestorePaths.validatePackageName(packageName)
                require(packageName != mContext.packageName) { "Cannot restore DataBackup while it is running" }
                require(mUserManager.users.any { it.id == userId }) { "Target user does not exist" }
                ArchiveRestorePaths.validateAppSelection(archivePath, packageName, userId, paths)
                val isApkRestore = paths == listOf(PathHelper.getBackupAppsApkFilePath(archivePath, packageName, userId))
                val applicationInfo = if (isApkRestore) {
                    null
                } else {
                    checkNotNull(mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo)
                }
                var seInfo: String? = null
                if (applicationInfo != null) {
                    check(applicationInfo.flags and ApplicationInfo.FLAG_PERSISTENT == 0) { "Cannot safely stop persistent package" }
                    val isDeviceProtectedDataOnly = paths == listOf(PathHelper.getBackupAppsUserDeFilePath(archivePath, packageName, userId))
                    check(isDeviceProtectedDataOnly || mUserManager.isUserUnlocked(userId)) { "Target user storage is locked" }
                    val applicationInfoHidden: ApplicationInfoHidden = applicationInfo.castTo()
                    seInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        checkNotNull(applicationInfoHidden.seInfo) + applicationInfoHidden.seInfoUser.orEmpty()
                    } else {
                        checkNotNull(applicationInfoHidden.seinfo)
                    }
                    check(seInfo.isNotBlank()) { "Missing app SELinux information" }
                    listOfNotNull(applicationInfoHidden.credentialProtectedDataDir, applicationInfo.deviceProtectedDataDir).forEach { dataDir ->
                        val restoreDirPath = File(dataDir).canonicalPath
                        val backupDirPath = File(archivePath).canonicalPath
                        require(backupDirPath != restoreDirPath && !backupDirPath.startsWith("$restoreDirPath/")) {
                            "Backup is inside the restore destination"
                        }
                    }
                }
                val session = applicationInfo?.let {
                    mZygiskGuardHelper.acquireRestoreSession(packageName, userId, expectedUid = it.uid)
                }
                session.use {
                    runBlocking {
                        ArchiveRestoreAppHelper(mContext.cacheDir).restore(
                            archivePath = archivePath,
                            packageName = packageName,
                            userId = userId,
                            paths = paths,
                            app = applicationInfo,
                            seInfo = seInfo,
                            installApks = { appPackageName, apks, source -> installApks(userId, appPackageName, apks, source) },
                        ) { checkNotNull(session).stopAppAndWait() }
                    }
                    session?.validate()
                }
                check(mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo != null) {
                    "Package is not installed for target user"
                }
            }.getOrElse { error ->
                if (error is CancellationException || error !is Exception) {
                    throw error
                }
                throw IllegalStateException("Archive app restore failed; app data may be partially restored")
            }
        }

        override fun restoreArchiveNetworks(
            archivePath: String, networkIds: List<String>, callback: IRestoreCallback,
        ): List<String> = synchronized(mLock) {
            runCatching {
                val metadataPath = ArchiveRecordPaths.getFilePath(
                    parent = archivePath,
                    metadataPath = PathHelper.getBackupNetworksConfigFileRelativePath(),
                    userId = UserHandleHidden.getUserId(getCallingUid()),
                )
                val userId = UserHandleHidden.getUserId(getCallingUid())
                requireWifiUser(userId)
                RestoreNetworksHelper(mWifiManager).restore(
                    File(metadataPath).readText(), userId, networkIds, callback.asProgressCallback(),
                )
            }.getOrElse { error ->
                if (error is CancellationException || error !is Exception) throw error
                throw IllegalStateException("Archive Wi-Fi restore failed; some networks may already be restored")
            }
        }

        override fun restoreArchiveMessages(
            archivePath: String, messageIds: List<String>, callback: IRestoreCallback,
        ): List<String> = synchronized(mLock) {
            runCatching {
                // Capture the app user before clearing Binder identity to root.
                val recordUserId = UserHandleHidden.getUserId(getCallingUid())
                requireMessageUser(recordUserId)
                val identity = clearCallingIdentity()
                try {
                    ArchiveRestoreMessagesHelper(mSystemContext, mContext.cacheDir).restore(
                        archivePath, recordUserId, messageIds, callback.asProgressCallback(),
                    )
                } finally {
                    restoreCallingIdentity(identity)
                }
            }.getOrElse { error ->
                if (error is CancellationException || error !is Exception) throw error
                throw IllegalStateException("Archive messages restore failed; some messages may already be restored")
            }
        }

        override fun checkRusticRepository(repositoryPath: String, password: String) {
            RusticWrapper.checkRepository(repositoryPath, password)
        }

        override fun restoreRusticNetworks(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            networkIds: List<String>,
            callback: IRestoreCallback,
        ): List<String> = synchronized(mLock) {
            runCatching {
                val userId = UserHandleHidden.getUserId(getCallingUid())
                requireWifiUser(userId)
                RusticRestoreNetworksHelper(mWifiManager).restore(
                    repositoryPath = repositoryPath,
                    password = password,
                    snapshotId = snapshotId,
                    userId = userId,
                    networkIds = networkIds,
                    callback = callback.asProgressCallback(),
                )
            }.getOrElse { e ->
                LogHelper.e(TAG, "restoreRusticNetworks", "", e)
                // JSON/parser exceptions may contain credentials and are not all supported by Binder.
                throw IllegalStateException("Wi-Fi restore failed; some networks may already have been restored")
            }
        }

        override fun restoreRusticMessages(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            messageIds: List<String>,
            callback: IRestoreCallback,
        ): List<String> = synchronized(mLock) {
            runCatching {
                val recordUserId = UserHandleHidden.getUserId(getCallingUid())
                requireMessageUser(recordUserId)
                val identity = clearCallingIdentity()
                try {
                    RusticRestoreMessagesHelper(mSystemContext, mContext.cacheDir, recordUserId).restore(
                        repositoryPath = repositoryPath,
                        password = password,
                        snapshotId = snapshotId,
                        messageIds = messageIds,
                        callback = callback.asProgressCallback(),
                    )
                } finally {
                    restoreCallingIdentity(identity)
                }
            }.getOrElse { e ->
                LogHelper.e(TAG, "restoreRusticMessages", "", e)
                throw IllegalStateException("Messages restore failed; some messages may already be restored")
            }
        }

        override fun restoreRusticAppExternalData(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            packageName: String,
            userId: Int,
            sourceUserId: Int,
            externalDataPaths: List<String>,
        ) = synchronized(mLock) {
            runCatching {
                require(packageName != mContext.packageName) { "Cannot restore DataBackup while it is running" }
                require(mUserManager.users.any { it.id == userId }) { "Target user does not exist: $userId" }
                require(sourceUserId >= 0) { "Invalid source user" }
                // Map backed-up external data paths to their storage kind (data, obb, media).
                val sources = mapOf(
                    PathHelper.EXTERNAL_DATA_DIR_NAME to PathHelper.getAppDataDir(sourceUserId, packageName),
                    PathHelper.EXTERNAL_OBB_DIR_NAME to PathHelper.getAppObbDir(sourceUserId, packageName),
                    PathHelper.EXTERNAL_MEDIA_DIR_NAME to PathHelper.getAppMediaDir(sourceUserId, packageName),
                ).filterValues { it in externalDataPaths }
                require(
                    externalDataPaths.isNotEmpty() && externalDataPaths.size == externalDataPaths.toSet().size &&
                            sources.values.toSet() == externalDataPaths.toSet()
                ) {
                    "External data paths do not match the source app and user"
                }
                val app = checkNotNull(mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo) {
                    "Package is not installed for user $userId: $packageName"
                }
                check(app.flags and ApplicationInfo.FLAG_PERSISTENT == 0) { "Cannot safely stop persistent package: $packageName" }
                check(mUserManager.isUserUnlocked(userId)) { "Target user external storage is locked: $userId" }
                mZygiskGuardHelper.acquireRestoreSession(packageName, userId, expectedUid = app.uid).use { session ->
                    runBlocking {
                        RusticRestoreExternalDataHelper().restore(repositoryPath, password, snapshotId, app, sources) {
                            session.stopAppAndWait()
                        }
                    }
                    session.validate()
                }
            }.getOrElse { e ->
                if (e is CancellationException || e !is Exception) {
                    throw e
                }
                throw IllegalStateException(e.message ?: "External data restore failed", e)
            }
        }

        override fun restoreRusticAppInternalData(
            repositoryPath: String,
            password: String,
            snapshotId: String,
            packageName: String,
            userId: Int,
            sourceUserId: Int,
            internalDataPaths: List<String>,
        ) = synchronized(mLock) {
            runCatching {
                require(packageName != mContext.packageName) { "Cannot restore DataBackup while it is running" }
                require(mUserManager.users.any { it.id == userId }) { "Target user does not exist: $userId" }
                require(sourceUserId >= 0) { "Invalid source user" }
                // Map backed-up internal data paths to their storage kind (true = CE, false = DE).
                val sources = mapOf(
                    true to PathHelper.getAppUserDir(sourceUserId, packageName),
                    false to PathHelper.getAppUserDeDir(sourceUserId, packageName),
                ).filterValues { it in internalDataPaths }
                require(internalDataPaths.isNotEmpty() && sources.values.toSet() == internalDataPaths.toSet()) {
                    "Internal data paths do not match the source app and user"
                }
                val app = checkNotNull(mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo) {
                    "Package is not installed for user $userId: $packageName"
                }
                check(app.flags and ApplicationInfo.FLAG_PERSISTENT == 0) { "Cannot safely stop persistent package: $packageName" }
                check(true !in sources || mUserManager.isUserUnlocked(userId)) { "Target user CE storage is locked: $userId" }
                val applicationInfoHidden: ApplicationInfoHidden = app.castTo()
                val seInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    checkNotNull(applicationInfoHidden.seInfo) + applicationInfoHidden.seInfoUser.orEmpty()
                } else {
                    checkNotNull(applicationInfoHidden.seinfo)
                }
                check(seInfo.isNotBlank()) { "Missing app SELinux information" }
                mZygiskGuardHelper.acquireRestoreSession(packageName, userId, expectedUid = app.uid).use { session ->
                    runBlocking {
                        RusticRestoreInternalDataHelper().restore(repositoryPath, password, snapshotId, app, seInfo, sources) {
                            session.stopAppAndWait()
                        }
                    }
                    session.validate()
                }
            }.getOrElse { e ->
                if (e is CancellationException || e !is Exception) {
                    throw e
                }
                // Wrap failures in a supported exception type so Binder can report them to the caller.
                throw IllegalStateException(e.message ?: "Internal data restore failed", e)
            }
        }
    }

    internal suspend fun isZygiskGuardAvailable(): Boolean = withContext(Dispatchers.IO) {
        requireService().isZygiskGuardAvailable
    }

    internal suspend fun snapshotDirectoryState(path: String): ByteArray? = withContext(Dispatchers.IO) {
        requireService().snapshotDirectoryState(path)
    }

    // Pin all operations to the Binder that owns the lock. A reconnected service cannot resume a lost session.
    internal suspend fun <T> withZygiskGuardSession(
        packageName: String,
        userId: Int,
        block: suspend (IRemoteRootService, String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val service = requireService()
        val token = service.acquireZygiskGuardSession(packageName, userId, Binder())
        try {
            currentCoroutineContext().ensureActive()
            block(service, token)
        } finally {
            withContext(NonCancellable) {
                runCatching { service.releaseZygiskGuardSession(token) }.onFailure {
                    LogHelper.w(TAG, "withZygiskGuardSession", "Unable to confirm app session release")
                }
            }
        }
    }

    internal suspend fun openApkInstallSession(): java.io.Closeable = withContext(Dispatchers.IO) {
        ApkInstallConnection.open(App.application, requireService())
    }

    /** Stops the Root service and waits for its Binder to die before clearing the connection. */
    internal suspend fun stopService() = withContext(NonCancellable + Dispatchers.IO) {
        mMutex.withLock {
            val binder = mBinder
            ShellHelper.killRootService()
            withTimeout(TIMEOUT_10S.seconds) {
                while (binder?.isBinderAlive == true) {
                    delay(50)
                }
            }
            destroyService()
        }
    }

    private fun destroyService() {
        if (mConnection != null || mService != null || mBinder != null) {
            LogHelper.i(TAG, "destroyService", "Destroy the root service.")
            mConnection = null
            mService = null
            mBinder = null
        }
    }

    private suspend fun bindService(): IRemoteRootService? {
        return withTimeoutOrNull(TIMEOUT_10S.seconds) {
            suspendCancellableCoroutine { continuation ->
                if (mService == null) {
                    mRetries++
                    destroyService()
                    LogHelper.i(TAG, "bindService", "Bind the root service, retries: $mRetries.")
                    val connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, service: IBinder) {
                            if (mConnection !== this) {
                                return
                            }
                            val ipc = IRemoteRootService.Stub.asInterface(service)
                            mBinder = service
                            mService = ipc
                            val msg = "Service connected."
                            LogHelper.i(TAG, "bindService", msg)
                            if (continuation.context.isActive) continuation.resume(ipc)
                        }

                        override fun onServiceDisconnected(name: ComponentName) {
                            if (mConnection !== this) {
                                return
                            }
                            val msg = "Service disconnected."
                            LogHelper.w(TAG, "bindService", msg)
                            destroyService()
                            if (continuation.context.isActive) continuation.resumeWithException(RemoteException(msg))
                        }

                        override fun onBindingDied(name: ComponentName) {
                            if (mConnection !== this) {
                                return
                            }
                            val msg = "Binding died."
                            LogHelper.e(TAG, "bindService", msg)
                            destroyService()
                            if (continuation.context.isActive) continuation.resumeWithException(RemoteException(msg))
                        }

                        override fun onNullBinding(name: ComponentName) {
                            if (mConnection !== this) {
                                return
                            }
                            val msg = "Null binding."
                            LogHelper.e(TAG, "bindService", msg)
                            destroyService()
                            if (continuation.context.isActive) continuation.resumeWithException(RemoteException(msg))
                        }
                    }
                    mConnection = connection
                    RootService.bind(mServiceIntent, connection)
                } else {
                    mRetries = 0
                    mService
                }
            }
        }
    }

    private suspend fun requireService(): IRemoteRootService = checkNotNull(getService()) { "Root service is unavailable" }

    private suspend fun getService(): IRemoteRootService? {
        try {
            mMutex.withLock {
                if (mBinder?.isBinderAlive == false) {
                    destroyService()
                }
                runCatching {
                    withTimeoutOrNull(TIMEOUT_30S.seconds) {
                        while (mService == null) {
                            withContext(Dispatchers.Main) {
                                mService = runCatching { bindService() }.getOrElse { error ->
                                    if (error is CancellationException) throw error
                                    null
                                }
                            }
                            delay(1.seconds)
                        }
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                }
                if (mService == null) {
                    val msg = "Failed to bind the root service."
                    LogHelper.e(TAG, "getService", msg)
                    mOnErrorEvent?.invoke()
                }
                mService?.testConnection()
                return mService
            }
        } catch (e: DeadObjectException) {
            getService()
            LogHelper.e(TAG, "getService", "Failed to get root service", e)
        }
        return mService
    }

    fun setOnErrorEvent(block: () -> Unit) {
        mOnErrorEvent = block
    }

    fun setOnNoSpaceLeftEvent(block: () -> Unit) {
        mOnNoSpaceLeftEvent = block
    }

    /**
     * Check ENOSPC in exception message
     */
    fun checkENOSPC(msg: String) {
        if (msg.contains("ENOSPC")) {
            // ENOSPC (No space left on device)
            mOnNoSpaceLeftEvent?.invoke()
        }
    }

    suspend fun checkService(): Boolean {
        mRetries = 0
        return getService() != null
    }

    suspend fun getInstalledAppInfos(): List<AppInfo> {
        val infos = mutableListOf<AppInfo>()
        getService()?.installedAppInfos?.also { pfd ->
            readFromParcel(pfd) {
                it.readTypedList(infos, AppInfo.CREATOR)
            }
        }
        return infos
    }

    suspend fun getInstalledAppStorages(): List<AppStorage> {
        val storages = mutableListOf<AppStorage>()
        getService()?.installedAppStorages?.also { pfd ->
            readFromParcel(pfd) {
                it.readTypedList(storages, AppStorage.CREATOR)
            }
        }
        return storages
    }

    suspend fun getUsers(): List<UserInfo> {
        return getService()?.users ?: listOf()
    }

    internal suspend fun requireBackupAccessForCurrentUser(categories: Collection<BackupCategory>) {
        if (BackupCategory.Networks in categories) {
            requireService().requireWifiBackupAccessForCurrentUser()
        }
        if (BackupCategory.Messages in categories) {
            requireService().requireMessageBackupAccessForCurrentUser()
        }
    }

    internal suspend fun readContacts(): List<Contact> {
        val descriptor = requireService().readContacts()
        return readRecords(descriptor)
    }

    internal suspend fun readCallLogs(): List<CallLog> {
        val descriptor = requireService().readCallLogs()
        return readRecords(descriptor)
    }

    internal suspend fun readSms(): List<Sms> {
        val descriptor = requireService().readSms()
        return readRecords(descriptor)
    }

    internal suspend fun readMms(): List<Mms> {
        val descriptor = requireService().readMms()
        return readRecords(descriptor)
    }

    internal suspend fun restoreArchiveContacts(
        archivePath: String,
        ids: List<String>,
        callback: RestoreProgressCallback
    ): List<String> = withContext(Dispatchers.IO) {
        requireService().restoreArchiveContacts(archivePath, ids, callback.asBinderCallback())
    }

    internal suspend fun restoreArchiveCallLogs(
        archivePath: String,
        ids: List<String>,
        callback: RestoreProgressCallback
    ): List<String> = withContext(Dispatchers.IO) {
        requireService().restoreArchiveCallLogs(archivePath, ids, callback.asBinderCallback())
    }

    internal suspend fun restoreRusticContacts(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        ids: List<String>,
        callback: RestoreProgressCallback,
    ): List<String> = withContext(Dispatchers.IO) {
        requireService().restoreRusticContacts(repositoryPath, password, snapshotId, ids, callback.asBinderCallback())
    }

    internal suspend fun restoreRusticCallLogs(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        ids: List<String>,
        callback: RestoreProgressCallback,
    ): List<String> = withContext(Dispatchers.IO) {
        requireService().restoreRusticCallLogs(repositoryPath, password, snapshotId, ids, callback.asBinderCallback())
    }

    suspend fun getPrivilegedConfiguredNetworks(): List<WifiConfiguration> {
        val networks = mutableListOf<WifiConfiguration>()
        requireService().getPrivilegedConfiguredNetworks().forEach {
            it.bytes.unmarshall { parcel ->
                networks.add(WifiConfigurationHidden.CREATOR.createFromParcel(parcel))
            }
        }
        return networks
    }

    suspend fun addNetworks(configs: List<WifiConfiguration>): IntArray {
        val networks = mutableListOf<BytesParcelable>()
        configs.forEach {
            val bytes = it.marshall()
            networks.add(BytesParcelable(bytes.size, bytes))
        }
        return getService()?.addNetworks(networks) ?: intArrayOf()
    }

    suspend fun readStatFs(path: String): StatFsParcelable? {
        return getService()?.readStatFs(path)
    }

    suspend fun listFilePaths(path: String, listFiles: Boolean, listDirs: Boolean): List<FilePathParcelable> {
        return getService()?.listFilePaths(path, listFiles, listDirs) ?: listOf()
    }

    suspend fun readText(path: String): String {
        var text = ""
        getService()?.readText(path)?.also { pfd -> readFromParcel(pfd) { parcel -> parcel.readString()?.also { text = it } } }
        return text
    }

    suspend fun writeText(path: String, text: String) {
        val service = getService() ?: return
        writeToParcel(App.application) { it.writeString(text) }.use { service.writeText(path, it) }
    }

    suspend fun calculateTreeSize(path: String): Long {
        return getService()?.calculateTreeSize(path) ?: 0
    }

    suspend fun getApkInstallSource(packageName: String, userId: Int): ApkInstallSource? =
        requireService().getApkInstallSource(packageName, userId)?.let { ApkInstallSource.deserialize(it) }

    suspend fun getPackageSourceDir(packageName: String, userId: Int): List<String> {
        return requireService().getPackageSourceDir(packageName, userId)
    }

    suspend fun packageAndCompressArchive(
        outputPath: String,
        inputArgs: Array<String>,
        callback: ICallback?,
    ): ArchiveOperationResultParcelable = withContext(Dispatchers.IO) {
        requireService().packageAndCompressArchive(outputPath, inputArgs, callback)
    }

    suspend fun mkdirs(path: String): Boolean {
        return getService()?.mkdirs(path) ?: false
    }

    suspend fun exists(path: String): Boolean {
        return getService()?.exists(path) ?: false
    }

    suspend fun deleteRecursively(path: String): Boolean {
        return getService()?.deleteRecursively(path) ?: false
    }

    suspend fun copyRecursively(source: String, target: String, overwrite: Boolean = false): Boolean {
        return getService()?.copyRecursively(source, target, overwrite) ?: false
    }

    suspend fun initRusticRepository(repositoryPath: String, password: String) {
        getService()?.initRusticRepository(repositoryPath, password)
    }

    suspend fun rusticRepositoryExists(repositoryPath: String): Boolean {
        return getService()?.rusticRepositoryExists(repositoryPath) ?: false
    }

    suspend fun validateRusticRepository(repositoryPath: String, password: String) {
        getService()?.validateRusticRepository(repositoryPath, password)
    }

    suspend fun createRusticSnapshot(
        repositoryPath: String,
        password: String,
        sourcePaths: Map<String, String>,
        guardedSources: List<RusticGuardedSourceParcelable> = emptyList(),
        tags: List<String> = emptyList(),
        callback: ICallback? = null,
    ): RusticSnapshotResultParcelable = withContext(Dispatchers.IO) {
        val service = requireService()
        // Use file descriptors to avoid Binder transaction size limits.
        val sources = writeToParcel(App.application) { parcel ->
            parcel.writeInt(sourcePaths.size)
            for ((source, destination) in sourcePaths) {
                parcel.writeString(source)
                parcel.writeString(destination)
            }
            parcel.writeTypedList(guardedSources)
        }
        val result = sources.use { service.createRusticSnapshot(repositoryPath, password, it, tags, Binder(), callback) }
        readFromParcel(pfd = result, block = RusticSnapshotResultParcelable.CREATOR::createFromParcel)
    }

    suspend fun readRusticSnapshotTextFiles(repositoryPath: String, password: String, snapshotId: String, paths: List<String>): String {
        val service = requireService()
        return service.readRusticSnapshotTextFiles(repositoryPath, password, snapshotId, paths).use { pfd ->
            var result: String? = null
            readFromParcel(pfd) { result = it.readString() }
            checkNotNull(result) { "Snapshot metadata is unavailable" }
        }
    }

    suspend fun deleteRusticSnapshot(repositoryPath: String, password: String, snapshotId: String): String {
        val service = requireService()
        return service.deleteRusticSnapshot(repositoryPath, password, snapshotId).use { pfd ->
            var snapshots: String? = null
            readFromParcel(pfd) { parcel -> snapshots = parcel.readString() }
            checkNotNull(snapshots) { "Root service returned no snapshot metadata" }
        }
    }

    suspend fun listRusticSnapshots(repositoryPath: String, password: String): String {
        val service = requireService()
        return service.listRusticSnapshots(repositoryPath, password).use { pfd ->
            var snapshots: String? = null
            readFromParcel(pfd) { parcel -> snapshots = parcel.readString() }
            checkNotNull(snapshots) { "Root service returned no snapshot metadata" }
        }
    }

    suspend fun restoreRusticSnapshot(repositoryPath: String, password: String, snapshotId: String, destinationPath: String) {
        getService()?.restoreRusticSnapshot(repositoryPath, password, snapshotId, destinationPath)
    }

    suspend fun restoreRusticAppApk(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        packageName: String,
        userId: Int,
        apkPaths: List<String>,
    ) = withContext(Dispatchers.IO) {
        val service = requireService()
        service.restoreRusticAppApk(repositoryPath, password, snapshotId, packageName, userId, apkPaths)
    }

    suspend fun checkRusticRepository(repositoryPath: String, password: String) {
        getService()?.checkRusticRepository(repositoryPath, password)
    }

    /**
     * Restores selected Wi-Fi records from a Rustic snapshot.
     *
     * Skips configuration variants with key-management types unknown to the current framework.
     * Records with no compatible variant are skipped without changing their security types.
     * Adds or updates matching networks and enables them without disabling other networks.
     * Restores auto-join preferences where supported, but does not explicitly request a connection.
     * Changes already applied are not rolled back if restoration fails.
     *
     * @param repositoryPath Path to the Rustic repository on the device.
     * @param password Password used to access the repository.
     * @param snapshotId Full 64-character hexadecimal snapshot ID.
     * @param networkIds Non-empty list of restore inventory keys in the form `network:<index>`,
     * where `index` is the zero-based record position in the snapshot, not a source-device network ID.
     * @param callback Synchronously receives restore progress and results for each record.
     * @return Distinct inventory keys of skipped records in selection order. Empty if no records were
     * skipped, or all selected keys if no records have a compatible configuration.
     * @throws IllegalStateException If the root service is unavailable or restoration fails.
     */
    internal suspend fun restoreRusticNetworks(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        networkIds: List<String>,
        callback: RestoreProgressCallback,
    ): List<String> = withContext(Dispatchers.IO) {
        val service = requireService()
        service.restoreRusticNetworks(repositoryPath, password, snapshotId, networkIds, callback.asBinderCallback())
    }




    /**
     * Restores selected SMS/MMS records from a Rustic snapshot.
     *
     * The root service reads the snapshot and imports received/sent messages through Telephony Provider.
     * Skips duplicates, unsupported message states and MMS records with missing attachments.
     * Earlier imports are not rolled back if restoration fails.
     *
     * @param repositoryPath Path to the Rustic repository on the device.
     * @param password Password used to access the repository.
     * @param snapshotId Full 64-character hexadecimal snapshot ID.
     * @param messageIds Non-empty list of restore inventory keys in the form `sms:<index>` or `mms:<index>`,
     * where `index` is the zero-based record position in the snapshot, not a source-device message ID.
     * @param callback Synchronously receives restore progress and results for each record.
     * @return Distinct inventory keys of skipped records in selection order. Empty if none were skipped.
     * @throws IllegalArgumentException If the snapshot ID is invalid or the selection is empty.
     * @throws IllegalStateException If the root service is unavailable or message restoration fails.
     */
    internal suspend fun restoreRusticMessages(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        messageIds: List<String>,
        callback: RestoreProgressCallback,
    ): List<String> = withContext(Dispatchers.IO) {
        requireFullSnapshotId(snapshotId)
        require(messageIds.isNotEmpty()) { "No messages selected" }
        val service = requireService()
        service.restoreRusticMessages(repositoryPath, password, snapshotId, messageIds, callback.asBinderCallback())
    }

    /**
     * Replaces selected CE/DE internal data directly in an installed app's system-created directories.
     * sourceUserId and internalDataPaths come from the manifest's app userId and included internal data paths.
     * userId identifies the destination user; source paths follow the same PathHelper rules as backup.
     * Requires a full snapshot ID; CE storage must be unlocked when selected.
     * Leaves the app stopped. Failure may leave partial data; there is no staging or rollback.
     */
    suspend fun restoreRusticAppInternalData(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        packageName: String,
        userId: Int,
        sourceUserId: Int,
        internalDataPaths: List<String>,
    ) = withContext(Dispatchers.IO) {
        val service = requireService()
        service.restoreRusticAppInternalData(repositoryPath, password, snapshotId, packageName, userId, sourceUserId, internalDataPaths)
    }

    /**
     * Replaces selected primary-storage Android/data, Android/obb and Android/media contents.
     * Requires an installed, non-persistent app and unlocked target user. Leaves the app stopped.
     * Uses source-user paths from the snapshot; failures can leave partial data (no rollback).
     */
    suspend fun restoreRusticAppExternalData(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        packageName: String,
        userId: Int,
        sourceUserId: Int,
        externalDataPaths: List<String>,
    ) = withContext(Dispatchers.IO) {
        val service = requireService()
        service.restoreRusticAppExternalData(repositoryPath, password, snapshotId, packageName, userId, sourceUserId, externalDataPaths)
    }

    suspend fun restoreArchiveApp(archivePath: String, packageName: String, userId: Int, paths: List<String>) = withContext(Dispatchers.IO) {
        requireService().restoreArchiveApp(archivePath, packageName, userId, paths)
    }

    internal suspend fun restoreArchiveNetworks(archivePath: String, ids: List<String>, callback: RestoreProgressCallback): List<String> =
        withContext(Dispatchers.IO) {
            requireService().restoreArchiveNetworks(archivePath, ids, callback.asBinderCallback())
        }

    internal suspend fun restoreArchiveMessages(archivePath: String, ids: List<String>, callback: RestoreProgressCallback): List<String> =
        withContext(Dispatchers.IO) {
            requireService().restoreArchiveMessages(archivePath, ids, callback.asBinderCallback())
        }
}
