package com.xayah.core.rootservice.impl

import android.annotation.TargetApi
import android.app.ActivityManagerHidden
import android.app.ActivityThread
import android.app.AppOpsManager
import android.app.AppOpsManagerHidden
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManager.PackageInfoFlags
import android.content.pm.PackageManagerHidden
import android.content.pm.PermissionInfo
import android.content.pm.UserInfo
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ServiceManager
import android.os.StatFs
import android.os.UserHandle
import android.os.UserHandleHidden
import android.os.UserManagerHidden
import android.view.SurfaceControlHidden
import androidx.core.content.pm.PermissionInfoCompat
import com.android.server.display.DisplayControl
import com.topjohnwu.superuser.ShellUtils
import com.xayah.core.datastore.ConstantUtil.DEFAULT_IDLE_TIMEOUT
import com.xayah.core.hiddenapi.castTo
import com.xayah.core.model.database.PackagePermission
import com.xayah.core.rootservice.IRemoteRootService
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.rootservice.parcelables.StatFsParcelable
import com.xayah.core.rootservice.parcelables.StorageStatsParcelable
import com.xayah.core.rootservice.util.ExceptionUtil.tryOn
import com.xayah.core.rootservice.util.ExceptionUtil.tryWithBoolean
import com.xayah.core.rootservice.util.SsaidUtil
import com.xayah.core.util.FileUtil
import com.xayah.core.util.HashUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.command.BaseUtil.setAllPermissions
import com.xayah.libnative.NativeLib
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.pathString

internal class RemoteRootServiceImpl(private val context: Context) : IRemoteRootService.Stub() {
    private val lock = Any()
    private var systemContext: Context
    private var packageManager: PackageManager
    private var packageManagerHidden: PackageManagerHidden
    private var packageManagerService: IPackageManager
    private var userManager: UserManagerHidden
    private var activityManager: ActivityManagerHidden
    private var appOpsManager: AppOpsManagerHidden

    private fun getSystemContext(): Context = ActivityThread.systemMain().systemContext

    @TargetApi(Build.VERSION_CODES.O)
    private fun getStorageStatsManager(): StorageStatsManager = systemContext.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager

    private fun getUserManager(): UserManagerHidden = UserManagerHidden.get(systemContext).castTo()

    private fun getActivityManager(): ActivityManagerHidden = systemContext.getSystemService(Context.ACTIVITY_SERVICE).castTo()

    private fun getAppOpsManager(): AppOpsManagerHidden = systemContext.getSystemService(Context.APP_OPS_SERVICE).castTo()

    init {
        systemContext = getSystemContext()
        packageManager = systemContext.packageManager
        packageManagerHidden = packageManager.castTo()
        packageManagerService = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        userManager = getUserManager()
        activityManager = getActivityManager()
        appOpsManager = getAppOpsManager()
    }

    override fun readStatFs(path: String): StatFsParcelable = synchronized(lock) {
        val statFs = StatFs(path)
        StatFsParcelable(statFs.availableBytes, statFs.totalBytes)
    }

    override fun mkdirs(path: String): Boolean = synchronized(lock) {
        tryOn(
            block = {
                val file = File(path)
                if (file.exists().not()) file.mkdirs() else true
            },
            onException = { false }
        )
    }

    override fun copyRecursively(path: String, targetPath: String, overwrite: Boolean): Boolean = synchronized(lock) {
        tryOn(block = { File(path).copyRecursively(target = File(targetPath), overwrite = overwrite) }, onException = { false })
    }

    override fun copyTo(path: String, targetPath: String, overwrite: Boolean): Boolean = synchronized(lock) {
        tryWithBoolean {
            File(path).copyTo(target = File(targetPath), overwrite = overwrite)
        }
    }

    override fun renameTo(src: String, dst: String): Boolean = synchronized(lock) {
        runCatching { File(src).renameTo(File(dst)) }.getOrElse { false }
    }

    override fun exists(path: String): Boolean = synchronized(lock) {
        tryOn(block = { File(path).exists() }, onException = { false })
    }

    override fun createNewFile(path: String): Boolean = synchronized(lock) {
        tryOn(block = { File(path).createNewFile() }, onException = { false })
    }

    override fun deleteRecursively(path: String): Boolean = synchronized(lock) {
        tryOn(block = { File(path).deleteRecursively() }, onException = { false })
    }

    override fun listFilePaths(path: String, listFiles: Boolean, listDirs: Boolean): List<String> = synchronized(lock) {
        FileUtil.listFilePaths(path = path, listFiles = listFiles, listDirs = listDirs)
    }

    // A large album tree can exceed Binder's transaction limit even at one level.
    override fun listChildDirectories(path: String): ParcelFileDescriptor {
        val parent = File(path)
        require(parent.isAbsolute && parent.isDirectory) { "Not a directory: $path" }
        val entries = parent.listFiles() ?: throw IllegalStateException("Cannot list $path")
        val children = entries.filter { it.isDirectory }.map { it.absolutePath }
        return writeToParcel { it.writeStringList(children) }
    }

    private fun writeToParcel(block: (Parcel) -> Unit): ParcelFileDescriptor {
        val parcel = Parcel.obtain()
        try {
            block(parcel)
            val tmpFile = File.createTempFile("databackup-parcel-", ".tmp", context.cacheDir)
            try {
                tmpFile.writeBytes(parcel.marshall())
                return ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY)
            } finally {
                tmpFile.delete()
            }
        } finally {
            parcel.recycle()
        }
    }

    override fun readText(path: String): ParcelFileDescriptor = synchronized(lock) {
        writeToParcel { parcel ->
            parcel.writeString(FileUtil.readText(path))
        }
    }

    override fun readBytes(path: String): ParcelFileDescriptor =
        synchronized(lock) {
            writeToParcel { parcel ->
                val bytes = tryOn(
                    block = {
                        File(path).readBytes()
                    },
                    onException = {
                        ByteArray(0)
                    }
                )
                parcel.writeInt(bytes.size)
                parcel.writeByteArray(bytes)
            }
        }

    override fun calculateSize(path: String): Long = synchronized(lock) {
        NativeLib.calculateSize(path)
    }

    override fun clearEmptyDirectoriesRecursively(path: String) = synchronized(lock) {
        tryOn {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                clearEmptyDirectoriesRecursivelyApi26(path)
            } else {
                clearEmptyDirectoriesRecursivelyApi24(path)
            }
        }
    }

    private fun clearEmptyDirectoriesRecursivelyApi24(path: String) {
        val dir = File(path)
        if (dir.isDirectory) {
            dir.listFiles()?.also { items ->
                if (items.isEmpty()) {
                    dir.delete()
                } else {
                    items.forEach {
                        clearEmptyDirectoriesRecursivelyApi24(it.absolutePath)
                    }
                }
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun clearEmptyDirectoriesRecursivelyApi26(path: String) {
        Files.walkFileTree(Paths.get(path), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                if (dir != null && attrs != null) {
                    if (Files.isDirectory(dir) && Files.list(dir).count() == 0L) {
                        // Empty dir
                        Files.delete(dir)
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path?, exc: IOException?): FileVisitResult {
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path?, exc: IOException?): FileVisitResult {
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun setAllPermissions(src: String): Unit = synchronized(lock) { File(src).setAllPermissions() }

    override fun getUidGid(path: String): IntArray = synchronized(lock) {
        NativeLib.getUidGid(path)
    }

    /**
     * AIDL limits transaction to 1M which means it may throw [android.os.TransactionTooLargeException]
     * when the package list is too large. So we just make it parcelable and write into tmp file to avoid that.
     */
    override fun getInstalledPackagesAsUser(flags: Int, userId: Int): ParcelFileDescriptor = synchronized(lock) {
        writeToParcel { parcel ->
            val packages = packageManagerHidden.getInstalledPackagesAsUser(flags, userId)
            parcel.writeTypedList(packages)
        }
    }

    override fun getPackageInfoAsUser(packageName: String, flags: Int, userId: Int): PackageInfo =
        synchronized(lock) { packageManagerHidden.getPackageInfoAsUser(packageName, flags, userId) }

    override fun grantRuntimePermission(packageName: String, permName: String, user: UserHandle) {
        synchronized(lock) {
            packageManagerHidden.grantRuntimePermission(packageName, permName, user)
        }
    }

    override fun revokeRuntimePermission(packageName: String, permName: String, user: UserHandle) {
        synchronized(lock) {
            packageManagerHidden.revokeRuntimePermission(packageName, permName, user)
        }
    }

    override fun getPermissionFlags(packageName: String, permName: String, user: UserHandle) =
        synchronized(lock) { packageManagerHidden.getPermissionFlags(permName, packageName, user) }

    override fun updatePermissionFlags(packageName: String, permName: String, user: UserHandle, flagMask: Int, flagValues: Int) {
        synchronized(lock) {
            packageManagerHidden.updatePermissionFlags(permName, packageName, flagMask, flagValues, user)
        }
    }

    override fun getPackageSourceDir(packageName: String, userId: Int): List<String> = synchronized(lock) {
        runCatching {
            val sourceDirList = mutableListOf<String>()
            val packageInfo = packageManagerHidden.getPackageInfoAsUser(packageName, 0, userId)
            sourceDirList.add(packageInfo.applicationInfo!!.sourceDir)
            val splitSourceDirs = packageInfo.applicationInfo!!.splitSourceDirs
            if (!splitSourceDirs.isNullOrEmpty()) for (i in splitSourceDirs) sourceDirList.add(i)
            sourceDirList
        }.getOrElse { listOf() }
    }

    override fun queryInstalled(packageName: String, userId: Int): Boolean = synchronized(lock) {
        tryWithBoolean {
            packageManagerHidden.getPackageInfoAsUser(packageName, 0, userId)
        }
    }

    override fun getPackageUid(packageName: String, userId: Int): Int = synchronized(lock) {
        runCatching {
            packageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo!!.uid
        }.getOrElse { -1 }
    }

    override fun getUserHandle(userId: Int): UserHandle = synchronized(lock) {
        UserHandleHidden.of(userId)
    }

    private fun queryStatsForPackageApi24(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable {
        val userHandle: UserHandleHidden = user.castTo()
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/base/services/core/java/com/android/server/pm/Installer.java;l=225
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/native/cmds/installd/InstalldNativeService.cpp;l=1340
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/base/services/usage/java/com/android/server/usage/StorageStatsService.java;l=439
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/base/core/java/android/app/usage/StorageStats.java;l=31
        val userDir = "${PathUtil.getPackageUserDir(userHandle.identifier)}/${packageInfo.packageName}"
        val userCacheDir = "$userDir/cache"
        val userCodeCacheDir = "$userDir/code_cache"
        val dataDir = "${PathUtil.getPackageDataDir(userHandle.identifier)}/${packageInfo.packageName}"
        val dataCacheDir = "$dataDir/cache"
        val dataCodeCacheDir = "$dataDir/code_cache"
        val obbDir = "${PathUtil.getPackageObbDir(userHandle.identifier)}/${packageInfo.packageName}"
        val obbCacheDir = "$obbDir/cache"
        val obbCodeCacheDir = "$obbDir/code_cache"
        val mediaDir = "${PathUtil.getPackageMediaDir(userHandle.identifier)}/${packageInfo.packageName}"
        val mediaCacheDir = "$mediaDir/cache"
        val mediaCodeCacheDir = "$mediaDir/code_cache"

        val appDirSize = runCatching { FileUtil.calculateSize(PathUtil.getParentPath(packageInfo.applicationInfo!!.sourceDir)) }.getOrElse { 0 }
        val cacheDirSize = FileUtil.calculateSize(userCacheDir) + FileUtil.calculateSize(userCodeCacheDir) +
                FileUtil.calculateSize(dataCacheDir) + FileUtil.calculateSize(dataCodeCacheDir) +
                FileUtil.calculateSize(obbCacheDir) + FileUtil.calculateSize(obbCodeCacheDir) +
                FileUtil.calculateSize(mediaCacheDir) + FileUtil.calculateSize(mediaCodeCacheDir)
        val dataDirSize = FileUtil.calculateSize(userDir) + FileUtil.calculateSize(dataDir) + FileUtil.calculateSize(obbDir) + FileUtil.calculateSize(mediaDir) - cacheDirSize
        return StorageStatsParcelable(
            appDirSize,
            cacheDirSize,
            dataDirSize,
            0,
        )
    }

    @TargetApi(Build.VERSION_CODES.O)
    fun queryStatsForPackageApi26(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable {
        val stats = runCatching { getStorageStatsManager().queryStatsForPackage(packageInfo.applicationInfo!!.storageUuid, packageInfo.packageName, user) }.getOrNull()

        return StorageStatsParcelable(
            stats?.appBytes ?: 0,
            stats?.cacheBytes ?: 0,
            stats?.dataBytes ?: 0,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stats?.externalCacheBytes ?: 0 else 0,
        )
    }

    override fun queryStatsForPackage(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable? = synchronized(lock) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                queryStatsForPackageApi26(packageInfo, user)
            } else {
                queryStatsForPackageApi24(packageInfo, user)
            }
        }.getOrNull()
    }

    override fun getUsers(): List<UserInfo> = synchronized(lock) {
        tryOn(
            block = {
                userManager.users
            },
            onException = {
                listOf()
            }
        )
    }

    override fun walkFileTree(path: String): ParcelFileDescriptor = synchronized(lock) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            walkFileTreeApi26(path)
        } else {
            walkFileTreeApi24(path)
        }
    }

    private fun walkFileTreeApi24(path: String): ParcelFileDescriptor {
        fun walkFileTreeRecursively(path: String): List<PathParcelable> {
            val pathParcelableList = mutableListOf<PathParcelable>()
            val file = File(path)
            if (file.isFile) {
                pathParcelableList.add(PathParcelable(file.absolutePath))
            } else if (file.isDirectory) {
                for (item in file.listFiles()!!) {
                    pathParcelableList.addAll(walkFileTreeRecursively(item.absolutePath))
                }
            }
            return pathParcelableList
        }
        return writeToParcel { parcel ->
            parcel.writeTypedList(
                tryOn(
                    block = { walkFileTreeRecursively(path) },
                    onException = {
                        listOf()
                    },
                )
            )
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun walkFileTreeApi26(path: String): ParcelFileDescriptor = writeToParcel { parcel ->
        parcel.writeTypedList(
            tryOn(
                block = {
                    val pathParcelableList = mutableListOf<PathParcelable>()
                    Files.walkFileTree(Paths.get(path), object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(dir: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(file: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                            if (file != null && attrs != null) {
                                pathParcelableList.add(PathParcelable(file.pathString))
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path?, exc: IOException?): FileVisitResult {
                            return FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: Path?, exc: IOException?): FileVisitResult {
                            return FileVisitResult.CONTINUE
                        }
                    })
                    pathParcelableList
                },
                onException = {
                    listOf()
                }
            )
        )
    }

    override fun getPackageArchiveInfo(path: String): PackageInfo? = synchronized(lock) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            systemContext.packageManager.getPackageArchiveInfo(path, PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()))?.apply {
                applicationInfo?.sourceDir = path
                applicationInfo?.publicSourceDir = path
            }
        } else {
            systemContext.packageManager.getPackageArchiveInfo(path, PackageManager.GET_ACTIVITIES)?.apply {
                applicationInfo?.sourceDir = path
                applicationInfo?.publicSourceDir = path
            }
        }
    }

    override fun getPackageSsaidAsUser(packageName: String, uid: Int, userId: Int): String? = synchronized(lock) { SsaidUtil(userId).getSsaid(packageName, uid) }
    override fun setPackageSsaidAsUser(packageName: String, uid: Int, userId: Int, ssaid: String) {
        synchronized(lock) { SsaidUtil(userId).setSsaid(packageName, uid, ssaid) }
    }

    override fun setDisplayPowerMode(mode: Int) {
        synchronized(lock) {
            val physicalDisplayIds: LongArray = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                DisplayControl.getPhysicalDisplayIds()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                SurfaceControlHidden.getPhysicalDisplayIds()
            } else {
                LongArray(1) { 0L }
            }
            physicalDisplayIds.forEach { id ->
                val token = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    DisplayControl.getPhysicalDisplayToken(id)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    SurfaceControlHidden.getPhysicalDisplayToken(id)
                } else {
                    SurfaceControlHidden.getBuiltInDisplay(id.toInt())
                }
                SurfaceControlHidden.setDisplayPowerMode(token, mode)
            }
        }
    }

    override fun getScreenOffTimeout(): Int = synchronized(lock) {
        ShellUtils.fastCmd("settings get system screen_off_timeout").toIntOrNull() ?: DEFAULT_IDLE_TIMEOUT
    }

    override fun setScreenOffTimeout(timeout: Int): Unit = synchronized(lock) {
        ShellUtils.fastCmd("settings put system screen_off_timeout $timeout")
    }

    override fun forceStopPackageAsUser(packageName: String, userId: Int) = synchronized(lock) {
        activityManager.forceStopPackageAsUser(packageName, userId)
    }

    override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int, userId: Int, callingPackage: String?) = synchronized(lock) {
        packageManagerService.setApplicationEnabledSetting(packageName, newState, flags, userId, callingPackage)
    }

    override fun getApplicationEnabledSetting(packageName: String, userId: Int): Int = synchronized(lock) {
        packageManagerService.getApplicationEnabledSetting(packageName, userId)
    }

    override fun getPermissions(packageInfo: PackageInfo): List<PackagePermission> = synchronized(lock) {
        val permissions = mutableListOf<PackagePermission>()
        val uid = packageInfo.applicationInfo?.uid ?: -1
        val packageName = packageInfo.packageName
        val requestedPermissions = packageInfo.requestedPermissions?.toList() ?: listOf()
        val requestedPermissionsFlags = packageInfo.requestedPermissionsFlags?.toList() ?: listOf()
        val ops = runCatching {
            appOpsManager.getOpsForPackage(uid, packageName, null).getOrNull(0)?.ops?.associate {
                it.op to it.mode
            }
        }.getOrNull()
        requestedPermissions.forEachIndexed { i, name ->
            runCatching {
                val permissionInfo = packageManager.getPermissionInfo(name, 0)
                val protection = PermissionInfoCompat.getProtection(permissionInfo)
                val protectionFlags = PermissionInfoCompat.getProtectionFlags(permissionInfo)
                val isGranted = (requestedPermissionsFlags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                val op = AppOpsManagerHidden.permissionToOpCode(name)
                val mode = ops?.get(op)
                if ((op != AppOpsManagerHidden.OP_NONE)
                    || (protection == PermissionInfo.PROTECTION_DANGEROUS || (protectionFlags and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0)
                ) {
                    permissions.add(PackagePermission(name, isGranted, op, mode))
                }
            }
        }
        permissions
    }

    override fun setOpsMode(code: Int, uid: Int, packageName: String?, mode: Int) = synchronized(lock) {
        appOpsManager.setMode(code, uid, packageName, mode)
    }

    override fun calculateMD5(src: String): String = synchronized(lock) { HashUtil.calculateMD5(src) }

    private class StreamingSession {
        val processes = mutableListOf<Process>()
        val stderrReaders = mutableListOf<Thread>()
        val stderr = StringBuilder()
        var pump: Thread? = null
        var pumpOutput: ParcelFileDescriptor? = null
        var nativeThread: Thread? = null
        var nativeSessionId: String? = null
        @Volatile var nativeExitCode: Int = 0
        @Volatile var pumpFailed = false

        fun add(process: Process) {
            processes.add(process)
            // No archive command takes interactive input.
            runCatching { process.outputStream.close() }
            stderrReaders += kotlin.concurrent.thread(isDaemon = true, name = "RootStreamErr") {
                runCatching {
                    process.errorStream.bufferedReader().use { reader ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            synchronized(stderr) {
                                // tar --totals and the final failure reason are at the end.
                                // Preserve the first diagnostic and a bounded tail for Binder.
                                val overflow = stderr.length + n - 60000
                                if (overflow > 0) stderr.delete(4096, 4096 + overflow)
                                stderr.append(buf, 0, n)
                            }
                        }
                    }
                }
            }
        }

        fun stop() {
            nativeSessionId?.let { runCatching { NativeLib.cancelPackSession(it) } }
            // Only the native writer closes its fd. Closing it here could let
            // another simultaneous archive reuse it before the final write.
            for (child in processes.asReversed()) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= 26) child.destroyForcibly() else child.destroy()
                }
            }
            runCatching { pumpOutput?.close() }
        }

        // Retain compatibility for Android 7 and devices denying /proc/self/fd.
        fun relay(process: Process, output: ParcelFileDescriptor) {
            pumpOutput = output
            pump = kotlin.concurrent.thread(isDaemon = true, name = "RootStreamOut") {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(output).use { out ->
                        process.inputStream.use { input -> input.copyTo(out, 256 * 1024) }
                    }
                } catch (e: Exception) {
                    pumpFailed = true
                    synchronized(stderr) { stderr.append("\nStream relay failed: ${e.message}") }
                    stop()
                }
            }
        }

        // Called after the archive output has reached EOF, never while the
        // stream is being transferred. Bound a child that closed stdout but
        // failed to exit without imposing a time limit on large backups.
        private fun waitAfterEof(process: Process, deadline: Long): Int {
            while (true) {
                try {
                    return process.exitValue()
                } catch (_: IllegalThreadStateException) {
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                        stop()
                        synchronized(stderr) { stderr.append("\nArchive command timed out after EOF") }
                        return -1
                    }
                    Thread.sleep(25L)
                }
            }
        }

        fun waitForExit(): Int = try {
            val deadline = android.os.SystemClock.elapsedRealtime() + 60_000L
            var code = 0
            nativeThread?.let {
                it.join(60_000L)
                if (it.isAlive) {
                    stop()
                    code = -1
                } else if (nativeExitCode != 0 && code == 0) {
                    code = nativeExitCode
                }
            }
            for (process in processes) {
                val status = waitAfterEof(process, deadline)
                if (status != 0 && code == 0) code = status
            }
            pump?.let {
                it.join(5000)
                if (it.isAlive) {
                    stop()
                    code = -1
                }
            }
            stderrReaders.forEach { it.join(5000) }
            if (pumpFailed) -1 else code
        } catch (_: InterruptedException) {
            stop()
            Thread.currentThread().interrupt()
            -1
        }
    }

    private val streamingSessions = java.util.concurrent.ConcurrentHashMap<String, StreamingSession>()

    private fun growPipe(end: ParcelFileDescriptor): Int = runCatching {
        if (NativeLib.ensureLoaded()) NativeLib.growBackupPipe(end.fd) else -1
    }.getOrDefault(-1)

    override fun startStreamingCommand(
        sessionId: String,
        binDir: String,
        shellScript: String,
        compressor: String,
    ): ParcelFileDescriptor {
        fun command(script: String) = ProcessBuilder(
            "nsenter", "--mount=/proc/1/ns/mnt", "--", "$binDir/busybox", "sh", "-c",
            "set -o pipefail; $script",
        ).apply {
            val env = environment()
            env["PATH"] = "$binDir:${env["PATH"] ?: "/system/bin"}"
        }

        val session = StreamingSession()
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        val outputSize = growPipe(writeEnd)
        var packSize = -1
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                // ProcessBuilder opens the /proc/self/fd aliases in this process
                // before exec. The child receives ordinary stdin/stdout FDs.
                val middle = if (compressor.isEmpty()) null else ParcelFileDescriptor.createPipe()
                try {
                    if (middle != null) packSize = growPipe(middle[1])
                    // Test both redirections before the packer emits any archive data.
                    if (middle != null) {
                        session.add(
                            command("exec $compressor")
                                .redirectInput(File("/proc/self/fd/${middle[0].fd}"))
                                .redirectOutput(File("/proc/self/fd/${writeEnd.fd}"))
                                .start()
                        )
                    }
                    val packOut = middle?.get(1) ?: writeEnd
                    session.add(command(shellScript).redirectOutput(File("/proc/self/fd/${packOut.fd}")).start())
                    // Parent copies must close immediately or the app never sees EOF.
                    writeEnd.close()
                } catch (e: Exception) {
                    // Never start a second packer after a child has started.
                    if (session.processes.isNotEmpty() || (e !is IOException && e !is SecurityException)) throw e
                } finally {
                    middle?.forEach { runCatching { it.close() } }
                }
            }
            if (session.processes.isEmpty()) {
                val script = if (compressor.isEmpty()) shellScript else "($shellScript) | $compressor"
                val process = command(script).start()
                session.add(process)
                session.relay(process, writeEnd)
                packSize = -1
            }
            val route = if (session.pump == null) "direct" else "relay"
            android.util.Log.i("DataBackupStream", "stdout=$route outputPipe=$outputSize packPipe=$packSize")
            check(streamingSessions.putIfAbsent(sessionId, session) == null) { "Duplicate stream session" }
            return readEnd
        } catch (failure: Throwable) {
            session.stop()
            runCatching { writeEnd.close() }
            runCatching { readEnd.close() }
            throw failure
        }
    }

    override fun startNativeTarCommand(
        sessionId: String,
        binDir: String,
        srcDir: String,
        srcName: String,
        exclusions: List<String>,
        followSymlinks: Boolean,
        compressor: String,
        prefetchThreads: Int,
        archiveCount: Int,
    ): ParcelFileDescriptor {
        if (!NativeLib.ensureLoaded()) {
            val excl = exclusions.filter { it.isNotBlank() }.joinToString(" ") { "--exclude=$it" }
            val h = if (followSymlinks) "-h" else ""
            val escapedDir = "'" + srcDir.replace("'", "'\\''") + "'"
            val escapedName = "'" + srcName.replace("'", "'\\''") + "'"
            val tarCmd = listOf(
                "tar", "--totals", "--blocking-factor=512",
                "--warning=no-file-changed", "--warning=no-file-removed",
                excl, h, "-cpf", "-", "-C", escapedDir, "--", escapedName
            ).filter { it.isNotBlank() }.joinToString(" ")
            return startStreamingCommand(sessionId, binDir, "($tarCmd; rc=\$?; [ \$rc -eq 0 ] || [ \$rc -eq 1 ])", compressor)
        }

        val session = StreamingSession()
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        val outputSize = growPipe(writeEnd)
        var packSize = -1
        var middle: Array<ParcelFileDescriptor>? = null
        try {
            val targetWriteEnd: ParcelFileDescriptor
            if (compressor.isNotEmpty() && Build.VERSION.SDK_INT >= 26) {
                middle = ParcelFileDescriptor.createPipe()
                packSize = growPipe(middle[1])
                val compProc = ProcessBuilder(
                    "nsenter", "--mount=/proc/1/ns/mnt", "--", "$binDir/busybox", "sh", "-c",
                    "set -o pipefail; exec $compressor",
                ).apply {
                    val env = environment()
                    env["PATH"] = "$binDir:${env["PATH"] ?: "/system/bin"}"
                }
                    .redirectInput(File("/proc/self/fd/${middle[0].fd}"))
                    .redirectOutput(File("/proc/self/fd/${writeEnd.fd}"))
                    .start()
                session.add(compProc)
                // Parent no longer needs zstd's stdin or final writeEnd once forked
                runCatching { middle[0].close() }
                runCatching { writeEnd.close() }
                targetWriteEnd = middle[1]
            } else if (compressor.isNotEmpty()) {
                throw IOException("Native fast tar with compressor requires API 26+")
            } else {
                targetWriteEnd = writeEnd
            }

            session.nativeSessionId = sessionId
            val exclArray = exclusions.toTypedArray()
            val threads = prefetchThreads.coerceIn(2, 8)
            session.nativeThread = kotlin.concurrent.thread(isDaemon = true, name = "NativeFastTar") {
                try {
                    val res = NativeLib.packDirectoryToFd(
                        sessionId = sessionId,
                        srcDir = srcDir,
                        srcName = srcName,
                        exclusions = exclArray,
                        followSymlinks = followSymlinks,
                        outFd = targetWriteEnd.fd,
                        prefetchThreads = threads,
                        archiveCount = archiveCount.coerceIn(1, 4),
                    )
                    if (res.startsWith("OK:")) {
                        synchronized(session.stderr) {
                            session.stderr.append(res.removePrefix("OK:")).append('\n')
                        }
                        session.nativeExitCode = 0
                    } else {
                        synchronized(session.stderr) {
                            session.stderr.append("NativeFastTar ").append(res).append('\n')
                        }
                        session.nativeExitCode = 2
                    }
                } catch (e: Throwable) {
                    synchronized(session.stderr) {
                        session.stderr.append("NativeFastTar exception: ").append(e.message ?: e).append('\n')
                    }
                    session.nativeExitCode = 2
                } finally {
                    runCatching { targetWriteEnd.close() }
                }
            }
            android.util.Log.i("DataBackupStream", "nativeFastTar=true threads=$threads archives=$archiveCount outputPipe=$outputSize packPipe=$packSize")
            check(streamingSessions.putIfAbsent(sessionId, session) == null) { "Duplicate stream session" }
            return readEnd
        } catch (failure: Throwable) {
            session.stop()
            middle?.forEach { runCatching { it.close() } }
            runCatching { writeEnd.close() }
            runCatching { readEnd.close() }
            throw failure
        }
    }

    override fun waitStreamingCommand(sessionId: String): Int = streamingSessions[sessionId]?.waitForExit() ?: -1

    override fun getStreamingCommandStderr(sessionId: String): String {
        val session = streamingSessions.remove(sessionId) ?: return ""
        return synchronized(session.stderr) { session.stderr.toString() }
    }

    override fun killStreamingCommand(sessionId: String): String {
        val session = streamingSessions.remove(sessionId) ?: return ""
        session.stop()
        return synchronized(session.stderr) { session.stderr.toString() }
    }

    private val tetherTuning = UsbTetherTuning { cmd ->
        runCatching {
            val proc = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            proc.inputStream.use { it.readBytes() }
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    @Synchronized
    fun close() {
        streamingSessions.keys.forEach { killStreamingCommand(it) }
        tetherTuning.close()
    }

    private fun findActiveUsbTether(): Pair<String, String>? {
        val enumIfaces = runCatching { java.net.NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        while (enumIfaces.hasMoreElements()) {
            val ni = enumIfaces.nextElement() ?: continue
            val isUp = runCatching { ni.isUp }.getOrDefault(false)
            if (!isUp) continue
            val name = ni.name ?: continue
            val lower = name.lowercase()
            if (lower == "usb_adb" || lower.startsWith("usb_adb_")) continue
            if (!lower.startsWith("ncm") && !lower.startsWith("rndis") && !lower.startsWith("usb")) continue
            val addrs = ni.inetAddresses ?: continue
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    val host = addr.hostAddress ?: continue
                    return name to host
                }
            }
        }
        return null
    }

    @Synchronized
    override fun ensureUsbHighSpeedTether(preferNcm: Boolean): String {
        findActiveUsbTether()?.let { (iface, ip) ->
            tetherTuning.tuneInterface(iface)
            return "already:$iface:$ip"
        }
        val tetheringManager = runCatching { systemContext.getSystemService("tethering") }.getOrNull()
            ?: return "err:no_tethering_service"
        val tmClass = tetheringManager.javaClass
        val tetherNcm = runCatching { tmClass.getField("TETHERING_NCM").getInt(null) }.getOrDefault(4)
        val tetherUsb = runCatching { tmClass.getField("TETHERING_USB").getInt(null) }.getOrDefault(1)
        val scopeLocal = runCatching { tmClass.getField("CONNECTIVITY_SCOPE_LOCAL").getInt(null) }.getOrDefault(2)
        val scopeGlobal = runCatching { tmClass.getField("CONNECTIVITY_SCOPE_GLOBAL").getInt(null) }.getOrDefault(1)
        val attempts = if (preferNcm) {
            listOf(tetherNcm to scopeLocal, tetherUsb to scopeLocal, tetherUsb to scopeGlobal)
        } else {
            listOf(tetherUsb to scopeLocal, tetherUsb to scopeGlobal, tetherNcm to scopeLocal)
        }

        val requestClass = runCatching { Class.forName("android.net.TetheringManager\$TetheringRequest") }.getOrNull()
            ?: return "err:no_tethering_request_class"
        val builderClass = runCatching { Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder") }.getOrNull()
            ?: return "err:no_tethering_builder_class"
        val callbackClass = runCatching { Class.forName("android.net.TetheringManager\$StartTetheringCallback") }.getOrNull()
            ?: return "err:no_tethering_callback_class"
        val startMethod = runCatching {
            tmClass.getMethod(
                "startTethering",
                requestClass,
                java.util.concurrent.Executor::class.java,
                callbackClass,
            )
        }.getOrNull() ?: return "err:no_start_tethering_method"

        val errors = mutableListOf<String>()
        for ((type, scope) in attempts) {
            if (type == tetherNcm) tetherTuning.prepareNcm() else tetherTuning.restoreNcm()
            val failedCode = java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)
            val attemptRes = runCatching {
                val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(type)
                runCatching { builderClass.getMethod("setConnectivityScope", Int::class.javaPrimitiveType).invoke(builder, scope) }
                runCatching { builderClass.getMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType).invoke(builder, true) }
                runCatching { builderClass.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType).invoke(builder, false) }
                val request = builderClass.getMethod("build").invoke(builder)
                val callbackProxy = java.lang.reflect.Proxy.newProxyInstance(
                    callbackClass.classLoader,
                    arrayOf(callbackClass),
                ) { proxy, method, args ->
                    when (method.name) {
                        "onTetheringFailed" -> {
                            failedCode.set((args?.getOrNull(0) as? Int) ?: -1)
                        }
                        "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                        "equals" -> return@newProxyInstance proxy === args?.getOrNull(0)
                        "toString" -> return@newProxyInstance "DataBackupStartTetheringCallback"
                    }
                    null
                }
                startMethod.invoke(
                    tetheringManager,
                    request,
                    java.util.concurrent.Executor { it.run() },
                    callbackProxy,
                )
                val startMs = android.os.SystemClock.elapsedRealtime()
                while (android.os.SystemClock.elapsedRealtime() - startMs < 4_500L) {
                    findActiveUsbTether()?.let { (iface, ip) ->
                        tetherTuning.tuneInterface(iface)
                        android.util.Log.i("DataBackupUsbTether", "started type=$type scope=$scope iface=$iface ip=$ip")
                        return "started:$iface:$ip"
                    }
                    val code = failedCode.get()
                    if (code != Int.MIN_VALUE && android.os.SystemClock.elapsedRealtime() - startMs >= 600L) {
                        errors.add("type=$type,scope=$scope,code=$code")
                        break
                    }
                    Thread.sleep(200L)
                }
                if (failedCode.get() == Int.MIN_VALUE) {
                    errors.add("type=$type,scope=$scope,timeout")
                }
                android.util.Log.i("DataBackupUsbTether", "attempt type=$type scope=$scope callback=${failedCode.get()}")
            }
            attemptRes.onFailure { e ->
                val msg = e.cause?.message ?: e.message ?: e.javaClass.simpleName
                errors.add("type=$type,scope=$scope,err=$msg")
                android.util.Log.w("DataBackupUsbTether", "attempt failed type=$type scope=$scope: $msg")
            }
            findActiveUsbTether()?.let { (iface, ip) ->
                tetherTuning.tuneInterface(iface)
                return "started:$iface:$ip"
            }
        }
        tetherTuning.restoreNcm()
        return "failed:${errors.joinToString("; ")}"
    }

    @Synchronized
    override fun stopUsbHighSpeedTether(): Boolean {
        // NCM -> RNDIS switches keep the transfer's memory lease alive.
        val tetheringManager = runCatching { systemContext.getSystemService("tethering") }.getOrNull() ?: return false
        val tmClass = tetheringManager.javaClass
        val tetherNcm = runCatching { tmClass.getField("TETHERING_NCM").getInt(null) }.getOrDefault(4)
        val tetherUsb = runCatching { tmClass.getField("TETHERING_USB").getInt(null) }.getOrDefault(1)
        val stopMethod = runCatching { tmClass.getMethod("stopTethering", Int::class.javaPrimitiveType) }.getOrNull() ?: return false
        tetherTuning.restoreInterfaces()
        var ok = false
        for (type in listOf(tetherNcm, tetherUsb)) {
            if (runCatching { stopMethod.invoke(tetheringManager, type) }.isSuccess) {
                ok = true
            }
        }
        val startMs = android.os.SystemClock.elapsedRealtime()
        while (ok && android.os.SystemClock.elapsedRealtime() - startMs < 2_000L) {
            if (findActiveUsbTether() == null) break
            Thread.sleep(150L)
        }
        val active = findActiveUsbTether()
        if (active == null) tetherTuning.restoreNcm() else tetherTuning.tuneInterface(active.first)
        return ok && active == null
    }

    @Synchronized
    override fun setUsbTetherMemoryGuard(enable: Boolean): Boolean =
        setUsbTetherMemoryGuardEx(enable, false)

    @Synchronized
    override fun setUsbTetherMemoryGuardEx(enable: Boolean, aggressive: Boolean): Boolean {
        if (enable) findActiveUsbTether()?.let { (iface, _) -> tetherTuning.tuneInterface(iface) }
        val ok = if (enable) tetherTuning.acquire(aggressive) else tetherTuning.release()
        android.util.Log.i("DataBackupUsbTether", "vmGuard enable=$enable aggressive=$aggressive ok=$ok ${tetherTuning.status()}")
        return ok
    }

    private val fourKiBPages by lazy {
        runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) == 4096L }.getOrDefault(false)
    }

    override fun getUsbLinkCounters(): String = UsbTetherDiagnostics.linkCounters { iface, dropped ->
        if (fourKiBPages) tetherTuning.observeNcm(iface, dropped) else null
    }

    override fun getUsbTetherDiagnostics(): String {
        val snap = UsbTetherDiagnostics.snapshotEx()
        tetherTuning.maybeRefreshGuard(snap.order4plus, snap.usbDropDelta)
        return "${snap.text} vmGuard(${tetherTuning.status()})"
    }
}
