package com.xayah.feature.main.cloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.xayah.core.common.util.BuildConfigUtil
import com.xayah.core.hfx.FileBrowserSession
import com.xayah.core.hfx.FileBrowserSession.Entry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal fun fileMimeType(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"

/** Owned by the dialog. Socket workers never write to a newer browsing session's UI. */
internal class FileBrowserState(private val context: Context, private val scope: CoroutineScope) {
    private var session by mutableStateOf<FileBrowserSession?>(null)
    val running get() = session != null
    var listening by mutableStateOf(false)
        private set
    var peerAddress by mutableStateOf<String?>(null)
        private set
    val connected get() = peerAddress != null
    var busy by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set
    var path by mutableStateOf("")
        private set
    var files by mutableStateOf<List<Entry>>(emptyList())
        private set

    fun start(address: String, port: Int, tree: Uri?) {
        if (running) return
        status = ""
        val connection = FileBrowserSession(address, port, PhoneTreeShare(context.contentResolver, tree))
        session = connection
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    connection.run(object : FileBrowserSession.Listener {
                        override fun onReady(port: Int) {
                            scope.launch { if (session === connection && !connected) listening = true }
                        }

                        override fun onConnected(address: String) {
                            scope.launch {
                                if (session === connection) {
                                    listening = false
                                    peerAddress = address
                                    list("")
                                }
                            }
                        }
                    })
                }
                if (session === connection) status = context.getString(R.string.dbf_disconnected)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session === connection) failed(e)
            } finally {
                if (session === connection) stop(clearMessage = false)
            }
        }
    }

    fun stop(clearMessage: Boolean = true) {
        session?.close()
        session = null
        listening = false
        peerAddress = null
        busy = false
        path = ""
        files = emptyList()
        if (clearMessage) status = ""
    }

    fun failed(e: Exception) {
        status = context.getString(R.string.dbf_failed, e.localizedMessage ?: e.javaClass.simpleName)
    }

    private fun <T> request(io: (FileBrowserSession) -> T, complete: (T) -> Unit) {
        val connection = session ?: return
        if (busy || !connected) return
        status = ""
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { io(connection) }
                if (session === connection) complete(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session === connection) failed(e)
            } finally {
                if (session === connection) busy = false
            }
        }
    }

    fun list(folder: String) {
        request({ connection ->
            connection.list(folder).apply {
                sortWith(compareByDescending<Entry> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            }
        }) {
            path = folder
            files = it
        }
    }

    fun child(entry: Entry) = if (path.isEmpty()) entry.name else "$path/${entry.name}"

    private fun progress(connection: FileBrowserSession) = FileBrowserSession.Progress { copied, size ->
        scope.launch {
            if (session === connection && busy) {
                status = context.getString(
                    R.string.dbf_transfer, Formatter.formatFileSize(context, copied), Formatter.formatFileSize(context, size),
                )
            }
        }
    }

    fun save(remote: String, destination: Uri) {
        request({ connection ->
            val resolver = context.contentResolver
            try {
                val output = resolver.openOutputStream(destination, "w") ?: throw IOException("Cannot write file")
                output.use { connection.download(remote, it, progress(connection)) }
            } catch (e: Exception) {
                // This URI was just created through ACTION_CREATE_DOCUMENT.
                runCatching { resolver.delete(destination, null, null) }
                throw e
            }
        }) {
            status = context.getString(R.string.dbf_downloaded, remote.substringAfterLast('/'))
        }
    }

    fun view(entry: Entry) {
        val remote = child(entry)
        request({ connection ->
            val cache = File(context.cacheDir, "pc-view").apply { mkdirs() }
            // Keep the current preview available to an external viewer until the next open.
            cache.listFiles()?.forEach { it.delete() }
            val extension = entry.name.substringAfterLast('.', "").take(20).filter { it.isLetterOrDigit() }
            val temp = File.createTempFile("view-", if (extension.isEmpty()) ".bin" else ".$extension", cache)
            try {
                temp.outputStream().use { connection.download(remote, it, progress(connection)) }
                val provider = "com.xayah.core.provider.FileSharingProvider.${BuildConfigUtil.FLAVOR_feature.lowercase()}"
                FileProvider.getUriForFile(context, provider, temp)
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
        }) { uri ->
            status = ""
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, fileMimeType(entry.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { status = context.getString(R.string.dbf_open_error) }
        }
    }
}
