package com.xayah.databackup.rootservice;

import com.xayah.databackup.parcelables.ArchiveOperationResultParcelable;
import com.xayah.databackup.parcelables.BytesParcelable;
import com.xayah.databackup.parcelables.FilePathParcelable;
import com.xayah.databackup.parcelables.StatFsParcelable;
import com.xayah.databackup.rootservice.IApkInstallerConnection;
import com.xayah.databackup.rootservice.IArchiveBackupCallback;
import com.xayah.databackup.rootservice.IRestoreCallback;
import com.xayah.databackup.rootservice.IRusticBackupCallback;

interface IRemoteRootService {
    void testConnection();
    ParcelFileDescriptor getInstalledAppInfos();
    ParcelFileDescriptor getInstalledAppStorages();
    List<UserInfo> getUsers();
    List<BytesParcelable> getPrivilegedConfiguredNetworks();
    int[] addNetworks(in List<BytesParcelable> configs);
    StatFsParcelable readStatFs(String path);
    List<FilePathParcelable> listFilePaths(String path, boolean listFiles, boolean listDirs);
    ParcelFileDescriptor readText(String path);
    void writeText(String path, in ParcelFileDescriptor pfd);
    long calculateTreeSize(String path);
    List<String> getPackageSourceDir(String packageName, int userId);
    ArchiveOperationResultParcelable packageAndCompressArchive(String outputPath, in String[] inputArgs, IArchiveBackupCallback callback);
    boolean mkdirs(String path);
    boolean exists(String path);
    boolean deleteRecursively(String path);
    boolean copyRecursively(String source, String target, boolean overwrite);

    // Rustic
    void initRusticRepository(String repositoryPath, String password);
    boolean rusticRepositoryExists(String repositoryPath);
    void validateRusticRepository(String repositoryPath, String password);
    ParcelFileDescriptor createRusticSnapshot(String repositoryPath, String password, in ParcelFileDescriptor sources, in List<String> tags, IRusticBackupCallback callback);
    ParcelFileDescriptor readRusticSnapshotTextFiles(String repositoryPath, String password, String snapshotId, in List<String> paths);
    ParcelFileDescriptor deleteRusticSnapshot(String repositoryPath, String password, String snapshotId);
    ParcelFileDescriptor listRusticSnapshots(String repositoryPath, String password);
    void restoreRusticSnapshot(String repositoryPath, String password, String snapshotId, String destinationPath);
    void checkRusticRepository(String repositoryPath, String password);
    void restoreRusticAppApk(String repositoryPath, String password, String snapshotId, String packageName, int userId, in List<String> apkPaths);
    void restoreRusticAppInternalData(String repositoryPath, String password, String snapshotId, String packageName, int userId, int sourceUserId, in List<String> internalDataPaths);
    void restoreRusticAppExternalData(String repositoryPath, String password, String snapshotId, String packageName, int userId, int sourceUserId, in List<String> externalDataPaths);
    List<String> restoreRusticNetworks(String repositoryPath, String password, String snapshotId, in List<String> networkIds, IRestoreCallback callback);
    List<String> restoreRusticMessages(String repositoryPath, String password, String snapshotId, in List<String> messageIds, IRestoreCallback callback);

    void restoreArchiveApp(String archivePath, String packageName, int userId, in List<String> paths);
    List<String> restoreArchiveNetworks(String archivePath, in List<String> networkIds, IRestoreCallback callback);
    List<String> restoreArchiveMessages(String archivePath, in List<String> messageIds, IRestoreCallback callback);

    IApkInstallerConnection openApkInstallSession(String action, IBinder owner);
    void closeApkInstallSession(String action);
    @nullable String getApkInstallSource(String packageName, int userId);

    ParcelFileDescriptor readContacts();
    ParcelFileDescriptor readCallLogs();
    ParcelFileDescriptor readSms();
    ParcelFileDescriptor readMms();
    List<String> restoreArchiveContacts(String archivePath, in List<String> ids, IRestoreCallback callback);
    List<String> restoreArchiveCallLogs(String archivePath, in List<String> ids, IRestoreCallback callback);
    List<String> restoreRusticContacts(String repositoryPath, String password, String snapshotId, in List<String> ids, IRestoreCallback callback);
    List<String> restoreRusticCallLogs(String repositoryPath, String password, String snapshotId, in List<String> ids, IRestoreCallback callback);
    void requireWifiBackupAccessForCurrentUser();
    void requireMessageBackupAccessForCurrentUser();

    // ZygiskGuard
    boolean isZygiskGuardAvailable();
    String acquireZygiskGuardSession(String packageName, int userId, IBinder owner);
    void stopAppAndWait(String sessionToken);
    boolean isZygiskGuardSessionValid(String sessionToken);
    void releaseZygiskGuardSession(String sessionToken);
    @nullable byte[] snapshotDirectoryState(String path);
    void commitAppDataArchive(String outputPath, String attemptId);
}
