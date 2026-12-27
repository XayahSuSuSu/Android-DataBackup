package com.xayah.feature.main.cloud

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xayah.core.hfx.FileBrowserSession.Entry
import com.xayah.core.hfx.NetInterfaceDiscoverer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
internal fun FileBrowserDialog(dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val browser = remember(context, scope) { FileBrowserState(context, scope) }
    var tree by remember { mutableStateOf<Uri?>(null) }
    var address by remember { mutableStateOf("127.0.0.1") }
    var port by remember { mutableStateOf("5741") }
    DisposableEffect(browser) { onDispose { browser.stop() } }

    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.dbf_close))
                    }
                    Text(
                        text = stringResource(if (browser.connected) R.string.dbf_connected else R.string.dbf_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (browser.running) {
                        TextButton(onClick = { browser.stop() }) { Text(stringResource(R.string.dbf_stop)) }
                    }
                }
                if (browser.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (browser.status.isNotEmpty()) {
                    Text(
                        browser.status, modifier = Modifier.padding(vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (browser.connected) {
                    if (address != "127.0.0.1") {
                        Text(
                            stringResource(R.string.dbf_peer, browser.peerAddress.orEmpty()),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    ComputerFiles(browser)
                } else {
                    ConnectionPanel(browser, tree, { tree = it }, address, { address = it }, port, { port = it })
                }
            }
        }
    }
}

@Composable
private fun ConnectionPanel(
    browser: FileBrowserState,
    tree: Uri?, choose: (Uri?) -> Unit,
    address: String, select: (String) -> Unit,
    port: String, editPort: (String) -> Unit,
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) choose(it)
    }
    var interfaces by remember { mutableStateOf(emptyList<NetInterfaceDiscoverer.DiscoveredInterface>()) }
    LaunchedEffect(browser.running) {
        if (!browser.running) interfaces = withContext(Dispatchers.IO) { NetInterfaceDiscoverer.discoverAll() }
    }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val usb = address == "127.0.0.1"
        if (browser.listening) {
            Text(stringResource(R.string.dbf_waiting), style = MaterialTheme.typography.titleLarge)
            Text(
                if (usb) stringResource(R.string.dbf_hint, "adb", port)
                else stringResource(R.string.dbf_wifi_hint, address, port),
                style = MaterialTheme.typography.titleMedium,
            )
        } else if (browser.running) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Text(stringResource(R.string.dbf_share), style = MaterialTheme.typography.titleMedium)
        Text(tree?.let { DocumentsContract.getTreeDocumentId(it) } ?: stringResource(R.string.dbf_none))
        if (!browser.running) {
            Row {
                OutlinedButton(onClick = {
                    try { picker.launch(tree) } catch (e: Exception) { browser.failed(e) }
                }) { Text(stringResource(R.string.dbf_choose)) }
                if (tree != null) {
                    TextButton(onClick = { choose(null) }) { Text(stringResource(R.string.dbf_clear)) }
                }
            }
            Text(stringResource(R.string.dbf_transport), style = MaterialTheme.typography.titleMedium)
            interfaces.forEach { item ->
                Row(
                    Modifier.fillMaxWidth().clickable { select(item.ipAddress) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = address == item.ipAddress, onClick = { select(item.ipAddress) })
                    Text("${item.name}  ·  ${item.ipAddress}")
                }
            }
            OutlinedTextField(
                value = port,
                onValueChange = { editPort(it.filter { ch -> ch in '0'..'9' }.take(5)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        if (!usb) {
            Text(
                stringResource(R.string.dbf_network_warning),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(stringResource(R.string.dbf_security), style = MaterialTheme.typography.bodyMedium)
        if (!browser.running) {
            val number = port.toIntOrNull() ?: 0
            Button(
                onClick = { browser.start(address, number, tree) },
                modifier = Modifier.fillMaxWidth(),
                enabled = number in 1..65535 && interfaces.any { it.ipAddress == address },
            ) { Text(stringResource(R.string.dbf_start)) }
        }
    }
}

@Composable
private fun ComputerFiles(browser: FileBrowserState) {
    var pending by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val source = pending
        val target = result.data?.data
        pending = null
        if (source != null && target != null && result.resultCode == Activity.RESULT_OK) browser.save(source, target)
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(browser.path) { scroll.scrollToItem(0) }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            enabled = !browser.busy && browser.path.isNotEmpty(),
            onClick = { browser.list(browser.path.substringBeforeLast('/', "")) },
        ) { Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.dbf_up)) }
        Text("/${browser.path}", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        IconButton(enabled = !browser.busy, onClick = { browser.list(browser.path) }) {
            Icon(Icons.Rounded.Refresh, stringResource(R.string.dbf_reload))
        }
    }
    Text(
        stringResource(R.string.dbf_browse_hint), modifier = Modifier.padding(vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (!browser.busy && browser.files.isEmpty()) Text(stringResource(R.string.dbf_empty))
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    LazyColumn(state = scroll) {
        items(browser.files) { entry ->
            FileRow(
                entry, date, enabled = !browser.busy,
                onClick = { if (entry.directory) browser.list(browser.child(entry)) else browser.view(entry) },
                onSave = {
                    pending = browser.child(entry)
                    try {
                        save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = fileMimeType(entry.name).takeUnless { it == "*/*" } ?: "application/octet-stream"
                            putExtra(Intent.EXTRA_TITLE, entry.name)
                        })
                    } catch (e: Exception) {
                        pending = null
                        browser.failed(e)
                    }
                },
            )
        }
    }
}

@Composable
private fun FileRow(entry: Entry, date: DateFormat, enabled: Boolean, onClick: () -> Unit, onSave: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (entry.directory) Icons.Rounded.Folder else Icons.Outlined.Description,
            contentDescription = null, tint = MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f)) {
            Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val size = if (entry.directory) stringResource(R.string.dbf_folder)
            else Formatter.formatFileSize(LocalContext.current, entry.size)
            Text(
                if (entry.modified > 0) "$size  ·  ${date.format(Date(entry.modified))}" else size,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!entry.directory) {
            IconButton(enabled = enabled, onClick = onSave) {
                Icon(Icons.Rounded.Download, stringResource(R.string.dbf_save))
            }
        }
    }
}
