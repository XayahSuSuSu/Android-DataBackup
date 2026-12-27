package com.xayah.feature.main.cloud

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.xayah.core.hfx.FileBrowserSession
import com.xayah.core.hfx.FileBrowserSession.Entry
import com.xayah.core.hfx.FileBrowserSession.Opened
import java.io.FileNotFoundException
import java.io.IOException

/** Resolve names through the selected tree's provider, never as local paths or document IDs. */
internal class PhoneTreeShare(
    private val resolver: ContentResolver,
    private val tree: Uri?,
) : FileBrowserSession.Share {
    private data class Node(val id: String, val entry: Entry, val knownSize: Boolean)

    private val root = tree?.let { DocumentsContract.getTreeDocumentId(it) }
    private val projection = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
    )
    private var lastPath: String? = null
    private var lastChildren = emptyMap<String, Node>()

    // One query per directory supplies all the metadata in one pass. Retain only the
    // most recent directory, so opening a listed file needs no second directory scan.
    private fun children(id: String): Map<String, Node> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(checkNotNull(tree), id)
        val nodes = LinkedHashMap<String, Node>()
        val rows = resolver.query(uri, projection, null, null, null) ?: throw IOException("Cannot read folder")
        rows.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name || '\u0000' in name) continue
                val directory = it.getString(2) == Document.MIME_TYPE_DIR
                val entry = Entry(name, directory, if (directory) 0 else it.getLong(3).coerceAtLeast(0), it.getLong(4))
                val node = Node(it.getString(0), entry, !it.isNull(3) && it.getLong(3) >= 0)
                if (nodes.put(name, node) != null) throw IOException("Duplicate file name: $name")
                if (nodes.size > FileBrowserSession.MAX_ENTRIES) throw IOException("Directory entry limit exceeded")
            }
        }
        return nodes
    }

    private fun resolve(path: String): Node {
        val parent = path.substringBeforeLast('/', "")
        if (parent == lastPath) return lastChildren[path.substringAfterLast('/')] ?: throw FileNotFoundException(path)
        var id = root ?: throw FileNotFoundException(path)
        var node: Node? = null
        for (part in path.split('/')) {
            if (node?.entry?.directory == false) throw FileNotFoundException(path)
            node = children(id)[part] ?: throw FileNotFoundException(path)
            id = node.id
        }
        return node ?: throw FileNotFoundException(path)
    }

    override fun list(path: String): List<Entry> {
        if (tree == null && path.isEmpty()) return emptyList()
        val id = if (path.isEmpty()) checkNotNull(root) else {
            val folder = resolve(path)
            if (!folder.entry.directory) throw FileNotFoundException(path)
            folder.id
        }
        lastChildren = children(id)
        lastPath = path
        return lastChildren.values.map { it.entry }
    }

    override fun open(path: String): Opened {
        val node = resolve(path)
        if (node.entry.directory) throw FileNotFoundException(path)
        val uri = DocumentsContract.buildDocumentUriUsingTree(checkNotNull(tree), node.id)
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(path)
        val size = fd.statSize.takeIf { it >= 0 } ?: if (node.knownSize) node.entry.size else -1L
        return Opened(ParcelFileDescriptor.AutoCloseInputStream(fd), size, node.entry.modified)
    }
}
