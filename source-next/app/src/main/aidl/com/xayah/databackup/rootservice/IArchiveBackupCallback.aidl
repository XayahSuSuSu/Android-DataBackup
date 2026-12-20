package com.xayah.databackup.rootservice;

interface IArchiveBackupCallback {
    void onProgress(long bytesWritten, long speed, float progress);
}
