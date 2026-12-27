package com.xayah.core.data.repository

/** Existing rows stay untouched unless the user explicitly reselects an inactive folder. */
enum class BackupFolderStatus { NEW, INACTIVE, SELECTED, BLOCKED }

data class BackupFolder(val path: String, val status: BackupFolderStatus, val containsLocalOutput: Boolean = false) {
    val canAdd: Boolean
        get() = path != "/" && (status == BackupFolderStatus.NEW || status == BackupFolderStatus.INACTIVE)
}

data class BackupFolderChoices(
    val parent: BackupFolder,
    val children: List<BackupFolder>,
    val selectedAncestor: String?,
)

internal data class StoredFolder(val id: Long, val path: String, val name: String, val status: BackupFolderStatus)
internal data class FolderAddition(val path: String, val name: String, val existingId: Long? = null)

internal fun normalizeFolderPath(path: String): String? {
    if (!path.startsWith('/') || '\u0000' in path) return null
    val parts = path.split('/').filter { it.isNotEmpty() }
    if (parts.any { it == "." || it == ".." }) return null
    return parts.joinToString(separator = "/", prefix = "/")
}

/** Resolve common Android aliases for comparisons only. Keep the path chosen by the picker for backup. */
private fun folderKey(path: String): String = when {
    path == "/sdcard" || path.startsWith("/sdcard/") -> "/storage/emulated/0" + path.removePrefix("/sdcard")
    path == "/storage/self/primary" || path.startsWith("/storage/self/primary/") ->
        "/storage/emulated/0" + path.removePrefix("/storage/self/primary")
    path == "/data/media/0" || path.startsWith("/data/media/0/") -> "/storage/emulated/0" + path.removePrefix("/data/media/0")
    else -> path
}

fun containsBackupOutput(source: String, destination: String): Boolean {
    val root = folderKey(normalizeFolderPath(source) ?: return false)
    val output = folderKey(normalizeFolderPath(destination) ?: return false)
    return root == "/" || output == root || output.startsWith("$root/")
}

internal class BackupFolderIndex(private val stored: List<StoredFolder>, localOutput: String? = null) {
    private val output = localOutput?.let(::normalizeFolderPath)?.let(::folderKey)
    private val byPath = buildMap<String, StoredFolder> {
        for (row in stored) {
            val key = folderKey(normalizeFolderPath(row.path) ?: continue)
            // Legacy databases can have duplicate paths. Never bypass a blocked or selected row.
            if ((get(key)?.status?.ordinal ?: -1) < row.status.ordinal) put(key, row)
        }
    }

    private fun folder(path: String): BackupFolder {
        val key = folderKey(path)
        return BackupFolder(
            path, byPath[key]?.status ?: BackupFolderStatus.NEW,
            output != null && (output == key || output.startsWith("$key/")),
        )
    }

    fun choices(parent: String, paths: List<String>): BackupFolderChoices {
        val prefix = if (parent == "/") "/" else "$parent/"
        val children = paths.asSequence()
            .mapNotNull(::normalizeFolderPath)
            .filter { it.startsWith(prefix) && it.length > prefix.length && it.indexOf('/', prefix.length) < 0 }
            .distinctBy(::folderKey)
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
            .map(::folder)
            .toList()
        val key = folderKey(parent)
        val ancestor = byPath.entries.firstOrNull { (path, row) ->
            row.status == BackupFolderStatus.SELECTED && (key == path || key.startsWith("$path/"))
        }?.value?.path
        return BackupFolderChoices(folder(parent), children, ancestor)
    }

    fun plan(paths: List<String>): List<FolderAddition> {
        val usedNames = stored.mapTo(hashSetOf()) { it.name.lowercase() }
        val nextSuffix = hashMapOf<String, Int>()
        val seen = hashSetOf<String>()
        return buildList {
            for (raw in paths) {
                val path = normalizeFolderPath(raw) ?: continue
                val key = folderKey(path)
                if (path == "/" || !seen.add(key)) continue
                val old = byPath[key]
                if (old != null) {
                    if (old.status == BackupFolderStatus.INACTIVE) add(FolderAddition(old.path, old.name, old.id))
                    continue
                }
                val base = path.substringAfterLast('/')
                val nameKey = base.lowercase()
                var name = base
                var suffix = nextSuffix[nameKey] ?: 0
                while (!usedNames.add(name.lowercase())) name = "${base}_${suffix++}"
                nextSuffix[nameKey] = suffix
                add(FolderAddition(path, name))
            }
        }
    }
}
