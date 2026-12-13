package com.xayah.libnative

object NativeLib {
    /**
     * see [android.h](https://cs.android.com/android/platform/superproject/+/android-17.0.0_r1:external/selinux/libselinux/include/selinux/android.h;l=72)
     */
    const val SELINUX_ANDROID_RESTORECON_RECURSE = 4

    /**
     * see [android.h](https://cs.android.com/android/platform/superproject/+/android-17.0.0_r1:external/selinux/libselinux/include/selinux/android.h;l=73)
     */
    const val SELINUX_ANDROID_RESTORECON_FORCE = 8

    external fun calculateTreeSize(path: String): Long
    external fun getUidGid(path: String): IntArray

    /**
     * Fingerprints directory metadata without following symlinks or crossing devices.
     * Returns 48 little-endian bytes (entry count including the root, regular file bytes,
     * two XORs and two sums), or null if the tree could not be fully scanned.
     * Access times and file contents are excluded. A fresh change may require waiting one coarse clock tick
     * so that a subsequent same-size write receives a distinct timestamp.
     */
    external fun snapshotDirectoryState(path: String): ByteArray?

    /**
     * Checks /proc for live processes other than the caller. Requires visibility of the target UID.
     *
     * @param uid Full Linux UID, including the Android user ID.
     * @return 1 if active, 0 if absent, or -1 on invalid input or scan failure.
     */
    external fun hasActiveProcessForUid(uid: Int): Int

    /**
     * Restores app data ownership, including cache, per-SDK and PCC GID rules.
     * Requires root, a stopped app and stable paths. Pass per-SDK roots, not SDK package containers.
     *
     * @param uid Full destination app, sandbox or PCC UID, including the Android user ID.
     * @param previousUid UID on restored files; pass uid for GID-only repair.
     * @return 0 on success, -1 on failure; partial changes may remain.
     */
    external fun chownAppDir(path: String, uid: Int, previousUid: Int): Int

    /**
     * Write the inode of a specific child file into the given xattr on the
     * parent directory. This allows you to find the child later, even if its
     * name is encrypted.
     */
    external fun writePathInode(parent: String, name: String, inodeXattr: String): Int

    /**
     * Restores the SELinux context of the given path.
     *
     * @param flags Bitwise OR of SELINUX_ANDROID_RESTORECON_* flags.
     * @return 0 on success, -1 on failure. Success does not necessarily mean the context was changed.
     * @throws UnsupportedOperationException if the native symbol cannot be resolved.
     */
    external fun selinuxAndroidRestorecon(path: String, flags: Int): Int

    /**
     * Restores SELinux contexts for an app data directory using its seinfo and UID.
     *
     * @param seinfo SELinux information associated with the app.
     * @param uid Full Linux UID, including the Android user ID component; not just the appId.
     * @param flags Bitwise OR of SELINUX_ANDROID_RESTORECON_* flags.
     * @return 0 on success, -1 on failure. Success does not necessarily mean the contexts were changed.
     * @throws UnsupportedOperationException if the native symbol cannot be resolved.
     */
    external fun selinuxAndroidRestoreconPkgdir(path: String, seinfo: String, uid: Int, flags: Int): Int
}
