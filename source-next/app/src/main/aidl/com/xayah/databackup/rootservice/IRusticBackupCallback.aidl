package com.xayah.databackup.rootservice;

interface IRusticBackupCallback {
    void onSourceChanged(String sourcePath, boolean isReading);
    void onCommitting();
    void onProgress(long bytesWritten, long speed, float progress);
}
