package com.efira.app.ui.modem

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.EfsEdits
import com.efira.app.modem.qc.EfsEntry
import com.efira.app.modem.qc.EfsExport
import com.efira.app.modem.qc.EfsFailure
import com.efira.app.modem.qc.EfsImport
import com.efira.app.modem.qc.EfsListing
import com.efira.app.modem.qc.EfsOrder
import com.efira.app.modem.qc.EfsSpace
import com.efira.app.modem.qc.EfsStat
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EFS file browser. Folders save as a zip, files as they are. With the editor unlocked, entries can be created, edited
 * (text or hex), replaced, re-permissioned and removed; every change goes through the editor, which backs up the
 * previous state.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.EfsFiles(modem: ModemMonitor, visible: Boolean, editor: EfsEditor, place: EfsPlace) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var path by place::path
    var file by place::file
    var making by place::making
    var listing by remember { mutableStateOf<EfsListing?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var turn by remember { mutableStateOf(0) }
    var query by place::query
    var order by place::order
    // A name being requested: for a new folder (true) or a new file (false).
    var naming by remember(path) { mutableStateOf<Boolean?>(null) }
    var name by remember(path) { mutableStateOf("") }
    var sure by remember(path) { mutableStateOf(false) }
    var zipping by remember { mutableStateOf<Int?>(null) }
    var space by remember { mutableStateOf<EfsSpace?>(null) }
    // Folder permissions being edited, starting from its current ones; null when not editing.
    var permitting by remember(path) { mutableStateOf<String?>(null) }

    LaunchedEffect(visible, path, turn) {
        if (!visible) return@LaunchedEffect
        loading = true
        error = null
        listing = null
        space = null
        listing = try {
            modem.efsList(path)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = describe(context, failure)
            null
        }
        loading = false
        space = modem.efsSpace()
    }
    fun child(of: String) = (if (path.endsWith("/")) path else "$path/") + of

    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null || zipping != null) return@rememberLauncherForActivityResult
        val folder = path
        zipping = 0
        scope.launch {
            val title = context.getString(R.string.efs_save_zip)
            try {
                val saved = context.contentResolver.openOutputStream(uri)?.use { out -> modem.efsZip(folder, out) { zipping = it } } ?: throw java.io.IOException("the file could not be opened")
                editor.say(EfsReport(
                    context.getString(R.string.efs_done_zip, folder, saved.files),
                    note = saved.unread.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.efs_zip_unread, it.size) },
                ))
            } catch (failure: Exception) {
                editor.say(EfsReport(title, error = failure.message ?: failure.javaClass.simpleName))
            }
            zipping = null
        }
    }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val folder = path
        scope.launch {
            val picked = runCatching { readPicked(context, uri) }.getOrElse {
                editor.say(EfsReport(context.getString(R.string.efs_upload), error = it.message ?: it.javaClass.simpleName))
                return@launch
            }
            val target = (if (folder.endsWith("/")) folder else "$folder/") + picked.first
            // Under the NV items a small file is an item, unless a regular file of that name exists.
            val there = listing?.entries?.firstOrNull { it.name == picked.first }
            val item = there?.item ?: (target.startsWith(ITEMS) && picked.second.size in 1..ITEM_GUESS)
            editor.run(context.getString(R.string.efs_done_written, target, picked.second.size), { turn++ }) {
                modem.efsWrite(target, picked.second, item)
                null
            }
        }
    }

    // System Back goes up a folder before leaving the page.
    BackHandler(visible && file == null && path != "/") { path = parent(path); query = "" }
    val open = file
    if (open != null) {
        EfsFileView(
            modem, open, listing?.entries?.firstOrNull { child(it.name) == open }.takeUnless { making }, making, visible, editor,
            onBack = { file = null; making = false },
            onChanged = { making = false; turn++ },
            onGone = { file = null; making = false; turn++ },
        )
        return
    }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (place in PLACES) ChoicePill(path == place, place, { path = place; query = "" })
    }
    PathRow(path, loading, back = if (path != "/") { { path = parent(path); query = "" } } else null)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        AppTextField(
            query, { query = it }, stringResource(R.string.efs_search_hint), Modifier.weight(1f), icon = R.drawable.ic_search,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false), textStyle = AppType.sm,
        )
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier.size(46.dp).border(1.dp, colors.input, RoundedCornerShape(10.dp))
                .pressable({ order = EfsOrder.entries[(order.ordinal + 1) % EfsOrder.entries.size] }, shape = RoundedCornerShape(10.dp), pressedScale = 0.94f),
            contentAlignment = Alignment.Center,
        ) { AppIcon(R.drawable.ic_swap_vertical, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.efs_sort)) }
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    error?.let { Problem(it) }

    val all = listing?.entries.orEmpty()
    val shown = remember(listing, query, order) { EfsExport.shown(all, query, order) }
    val by = stringResource(when (order) { EfsOrder.NAME -> R.string.efs_sort_name; EfsOrder.SIZE -> R.string.efs_sort_size; EfsOrder.DATE -> R.string.efs_sort_date })
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        if (listing != null) item {
            val room = space?.let { stringResource(R.string.efs_space, efsSize(it.left), efsSize(it.total)) }
            EfsNote(
                zipping?.let { stringResource(R.string.efs_zip_progress, it) }
                    ?: listOfNotNull(if (shown.size == all.size) stringResource(R.string.efs_entries, all.size, by) else stringResource(R.string.efs_entries_found, shown.size, all.size, by), room).joinToString(" · "),
                Modifier.padding(top = 2.dp),
            )
        }
        if (listing?.cut == true) item { Problem(stringResource(R.string.efs_cut)) }
        if (listing != null) item {
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp).animateContentSize(tween(EFS_SIZE_MS)),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SmallButton(stringResource(R.string.efs_save_zip), enabled = zipping == null && all.isNotEmpty()) { saveZip.launch(zipName(path)) }
                WhileUnlocked(editor.unlocked) {
                    SmallButton(stringResource(R.string.efs_new_folder), enabled = !editor.busy) { naming = true.takeUnless { naming == true }; name = "" }
                }
                WhileUnlocked(editor.unlocked) {
                    SmallButton(stringResource(R.string.efs_new_file), enabled = !editor.busy) { naming = false.takeUnless { naming == false }; name = "" }
                }
                WhileUnlocked(editor.unlocked) {
                    SmallButton(stringResource(R.string.efs_upload), enabled = !editor.busy) { upload.launch(arrayOf("*/*")) }
                }
                WhileUnlocked(editor.unlocked && path != "/") {
                    SmallButton(stringResource(R.string.efs_permissions), enabled = !editor.busy) {
                        val folder = path
                        if (permitting != null) permitting = null else scope.launch {
                            val now = runCatching { modem.efsStat(folder) }.getOrNull()
                            if (path == folder) permitting = now?.let { efsMode(it.permissions) }.orEmpty()
                        }
                    }
                }
                WhileUnlocked(editor.unlocked && path != "/") {
                    SmallButton(stringResource(if (sure) R.string.efs_delete_sure else R.string.efs_delete_folder), enabled = !editor.busy, danger = sure) {
                        if (!sure) {
                            sure = true
                        } else {
                            val folder = path
                            editor.run(context.getString(R.string.efs_done_deleted, folder), { path = parent(folder) }) {
                                context.getString(R.string.efs_done_deleted_tree, modem.efsRemove(folder))
                            }
                        }
                    }
                }
            }
        }
        val permissions = permitting
        if (permissions != null && editor.unlocked) item {
            PermissionsRow(permissions, !editor.busy) { mode ->
                val folder = path
                permitting = null
                editor.run(context.getString(R.string.efs_done_mode, folder, efsMode(mode)), { turn++ }) {
                    modem.efsChmod(folder, mode)
                    null
                }
            }
        }
        val asked = naming
        if (asked != null && editor.unlocked) item {
            val usable = name.isNotBlank() && '/' !in name && name != "." && name != ".."
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                AppTextField(
                    name, { name = it }, stringResource(R.string.efs_name_hint), Modifier.weight(1f), textStyle = AppType.monoSm,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                )
                Spacer(Modifier.width(8.dp))
                AppButton(stringResource(R.string.efs_create), {
                    val target = child(name.trim())
                    naming = null
                    if (asked) {
                        editor.run(context.getString(R.string.efs_done_folder, target), { turn++ }) {
                            modem.efsMakeFolder(target)
                            null
                        }
                    } else {
                        making = true
                        file = target
                    }
                }, height = 40.dp, enabled = usable && !editor.busy)
            }
        }
        if (listing != null && all.isEmpty()) item { EfsNote(stringResource(R.string.modem_caps_efs_empty)) }
        items(shown, key = { it.name }) { entry ->
            Row(
                Modifier.fillMaxWidth().pressable({
                    if (entry.directory) { path = child(entry.name); query = "" } else file = child(entry.name)
                }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when {
                        entry.directory -> "▸"
                        entry.linked -> "↗"
                        entry.item -> "•"
                        else -> "·"
                    },
                    style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.width(18.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(entry.name, style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    entry.link?.let { Text("→ $it", style = AppType.monoXs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                val dated = EfsExport.dated(entry)
                val tail = when {
                    order == EfsOrder.DATE && dated > 0 -> efsDate(dated)
                    entry.directory -> ""
                    else -> "${entry.size} B"
                }
                if (tail.isNotEmpty()) Text(tail, style = AppType.monoXs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp))
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.EfsFileView(
    modem: ModemMonitor, path: String, listed: EfsEntry?, making: Boolean, visible: Boolean, editor: EfsEditor,
    onBack: () -> Unit, onChanged: () -> Unit, onGone: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var content by remember(path) { mutableStateOf<ByteArray?>(null) }
    var told by remember(path) { mutableStateOf<EfsStat?>(null) }
    var missing by remember(path) { mutableStateOf(false) }
    var loading by remember(path) { mutableStateOf(false) }
    var error by remember(path) { mutableStateOf<String?>(null) }
    var editing by remember(path) { mutableStateOf(making) }
    var bytesShown by remember(path) { mutableStateOf(false) }
    var sure by remember(path) { mutableStateOf(false) }
    var permitting by remember(path) { mutableStateOf(false) }
    var turn by remember(path) { mutableStateOf(0) }

    LaunchedEffect(visible, path, turn) {
        if (!visible || (making && turn == 0)) return@LaunchedEffect
        loading = true
        error = null
        try {
            // The folder listing's stat the first time; after a change the modem is asked.
            val stat = listed?.takeIf { turn == 0 }?.let { EfsStat(it.mode, it.size, it.modified, it.link) } ?: modem.efsStat(path)
            told = stat
            content = modem.efsRead(path, VIEW_MAX, stat?.size?.takeIf { it >= 0 })
            missing = content == null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            content = null
            error = describe(context, failure)
        }
        loading = false
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = content
        if (uri == null || bytes == null) return@rememberLauncherForActivityResult
        scope.launch {
            val title = context.getString(R.string.efs_done_saved, path.substringAfterLast('/'))
            val failure = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw java.io.IOException("the file could not be opened") }.exceptionOrNull() }
            editor.say(EfsReport(title, error = failure?.let { it.message ?: it.javaClass.simpleName }))
        }
    }
    val replace = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val picked = runCatching { readPicked(context, uri) }.getOrElse {
                editor.say(EfsReport(context.getString(R.string.efs_replace), error = it.message ?: it.javaClass.simpleName))
                return@launch
            }
            editor.run(context.getString(R.string.efs_done_written, path, picked.second.size), { turn++; onChanged() }) {
                modem.efsWrite(path, picked.second, told?.item ?: false)
                null
            }
        }
    }

    val bytes = content
    // Back leaves the field first (abandoning a file being created), then the file.
    val leaveField = { if (making && bytes == null) onBack() else editing = false }
    BackHandler(visible) { if (editing && editor.unlocked) leaveField() else onBack() }
    PathRow(path, loading || editor.busy, onBack)
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    error?.let { Problem(it) }
    if (editing && editor.unlocked && !loading) {
        EfsFileEditor(
            modem, path, bytes, told?.item, editor,
            onCancel = leaveField,
            onSaved = { editing = false; turn++; onChanged() },
        )
        return
    }
    // Shown as text when it is text, or text except for a few control bytes (readableText).
    val text = remember(bytes) { bytes?.let { exactText(it) ?: readableText(it) } }
    val lines = remember(bytes) { bytes?.let(::hexLines).orEmpty() }
    val sum = remember(bytes) { bytes?.let { java.security.MessageDigest.getInstance("SHA-256").digest(it).joinToString("") { b -> "%02x".format(b) } } }
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        if (missing) item { EfsNote(stringResource(R.string.modem_caps_efs_default)) }
        if (bytes != null) {
            val stat = told
            item {
                val kind = when {
                    stat?.link != null -> stringResource(R.string.efs_kind_link, stat.link)
                    stat?.item == true -> stringResource(R.string.efs_kind_item)
                    else -> stringResource(R.string.efs_kind_file)
                }
                val written = stat?.modified?.takeIf { it > EfsEntry.UNDATED }?.let { stringResource(R.string.efs_modified, efsDate(it)) }
                val mode = stat?.takeIf { it.mode != 0 }?.let { stringResource(R.string.efs_mode, efsMode(it.permissions)) }
                EfsNote(listOfNotNull(stringResource(R.string.modem_caps_efs_size, bytes.size) + number(bytes), kind, mode, written).joinToString(" · "))
                if (stat != null && stat.size > bytes.size) Problem(stringResource(R.string.efs_part, bytes.size, stat.size))
            }
            sum?.let { digest ->
                item {
                    SelectionContainer {
                        Text("SHA-256 $digest", style = AppType.monoXs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
                    }
                }
            }
        }
        item {
            val writable = editor.unlocked && !loading && told?.link == null
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).animateContentSize(tween(EFS_SIZE_MS)),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (bytes != null) SmallButton(stringResource(R.string.efs_save)) { save.launch(path.substringAfterLast('/')) }
                if (bytes != null && text != null) SmallButton(stringResource(if (bytesShown) R.string.efs_view_text else R.string.efs_view_hex)) { bytesShown = !bytesShown }
                WhileUnlocked(writable) {
                    SmallButton(stringResource(if (missing) R.string.efs_new_file else R.string.efs_edit), enabled = !editor.busy) { editing = true }
                }
                WhileUnlocked(writable && bytes != null) {
                    SmallButton(stringResource(R.string.efs_replace), enabled = !editor.busy) { replace.launch(arrayOf("*/*")) }
                }
                WhileUnlocked(writable && bytes != null) {
                    SmallButton(stringResource(R.string.efs_permissions), enabled = !editor.busy) { permitting = !permitting }
                }
                WhileUnlocked(writable && bytes != null) {
                    SmallButton(stringResource(if (sure) R.string.efs_delete_sure else R.string.efs_delete), enabled = !editor.busy, danger = sure) {
                        if (!sure) sure = true else editor.run(context.getString(R.string.efs_done_deleted, path), { onGone() }) {
                            modem.efsRemove(path)
                            null
                        }
                    }
                }
            }
        }
        if (permitting && editor.unlocked && bytes != null) item {
            PermissionsRow(told?.takeIf { it.mode != 0 }?.let { efsMode(it.permissions) }.orEmpty(), !editor.busy) { mode ->
                permitting = false
                editor.run(context.getString(R.string.efs_done_mode, path, efsMode(mode)), { turn++; onChanged() }) {
                    modem.efsChmod(path, mode)
                    null
                }
            }
        }
        if (bytes != null) {
            if (text != null && !bytesShown) {
                item {
                    SelectionContainer {
                        Text(text, style = AppType.monoXs, color = colors.foreground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    }
                }
            } else {
                items(lines.size) { index -> Text(lines[index], style = AppType.monoXs, color = colors.foreground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 1.dp)) }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/**
 * A file's content in an edit field: text when it is text (also a new file outside the NV items), else hex, switchable
 * while the input allows; written as an NV item file or a regular one. Hex is edited a page at a time (one 60 KiB hex
 * field takes over half a second per keystroke on an SM7250): [whole] holds all bytes, the field the [held] bytes from
 * [from], merged back on page change and on write.
 */
@Composable
private fun ColumnScope.EfsFileEditor(
    modem: ModemMonitor, path: String, original: ByteArray?, wasItem: Boolean?, editor: EfsEditor, onCancel: () -> Unit, onSaved: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val startText = remember(original) { original?.let(::exactText) }
    var hex by remember(original) { mutableStateOf(if (original == null) path.startsWith(ITEMS) else (startText == null && original.isNotEmpty()) || original.size > EDIT_TEXT_MAX) }
    var whole by remember(original) { mutableStateOf(original?.takeIf { hex } ?: ByteArray(0)) }
    var from by remember(original) { mutableStateOf(0) }
    var held by remember(original) { mutableStateOf(minOf(HEX_PAGE, whole.size)) }
    var input by remember(original) { mutableStateOf(if (hex) hexText(whole.copyOf(held)) else startText.orEmpty()) }
    var item by remember(original) { mutableStateOf(wasItem ?: path.startsWith(ITEMS)) }
    var bad by remember(original) { mutableStateOf(false) }
    val keyboard = WindowInsets.ime.asPaddingValues().calculateBottomPadding()

    /** The input as bytes to write (the hex page merged into the rest); null while it isn't valid hex. */
    fun typed(): ByteArray? {
        if (!hex) return input.toByteArray(Charsets.UTF_8)
        val page = if (input.isBlank()) ByteArray(0) else EfsImport.bytes(input) ?: return null
        return whole.copyOfRange(0, from) + page + whole.copyOfRange(from + held, whole.size)
    }

    /** Loads the hex page containing [at] into the field. */
    fun page(bytes: ByteArray, at: Int) {
        whole = bytes
        from = at.coerceIn(0, maxOf(0, bytes.size - 1)) / HEX_PAGE * HEX_PAGE
        held = minOf(HEX_PAGE, bytes.size - from)
        input = hexText(bytes.copyOfRange(from, from + held))
        bad = false
    }

    /** Switches page, keeping this page's input; not while it isn't valid hex. */
    fun turn(to: (ByteArray) -> Int) {
        val bytes = typed()
        if (bytes == null) bad = true else page(bytes, to(bytes))
    }

    val long = original != null && original.size > EDIT_HEX_MAX
    if (long) {
        Problem(stringResource(R.string.efs_edit_too_long, original.size))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) {
            AppButton(stringResource(R.string.efs_cancel), onCancel, kind = ButtonKind.OUTLINE, height = 36.dp)
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // Switch to the other representation, where one exists.
        ChoicePill(!hex, stringResource(R.string.efs_view_text), {
            val bytes = typed()
            val text = bytes?.let { if (it.isEmpty()) "" else exactText(it) }
            // Text longer than one field holds stays in hex pages.
            if (hex && text != null && bytes.size <= EDIT_TEXT_MAX) { input = text; hex = false; bad = false } else if (hex && text == null) bad = true
        })
        ChoicePill(hex, stringResource(R.string.efs_view_hex), {
            if (!hex) { page(input.toByteArray(Charsets.UTF_8), 0); hex = true }
        })
    }
    if (hex && (whole.size > HEX_PAGE || from > 0)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SmallButton("«", enabled = from > 0) { turn { 0 } }
            SmallButton("‹", enabled = from > 0) { turn { from - HEX_PAGE } }
            Text(
                stringResource(R.string.efs_edit_page, "%04x".format(from), "%04x".format(maxOf(from, from + held - 1)), whole.size),
                style = AppType.monoXs, color = colors.mutedForeground, maxLines = 1, modifier = Modifier.weight(1f),
            )
            SmallButton("›", enabled = from + held < whole.size) { turn { from + HEX_PAGE } }
            SmallButton("»", enabled = from + held < whole.size) { turn { it.size - 1 } }
        }
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp)) {
        BasicTextField(
            input, { input = it; bad = false },
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 96.dp).background(colors.background, RoundedCornerShape(10.dp))
                .border(1.dp, if (bad) colors.destructive else colors.input, RoundedCornerShape(10.dp)).padding(12.dp),
            textStyle = AppType.monoSm.copy(color = colors.foreground),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            decorationBox = { inner ->
                Box {
                    if (input.isEmpty()) Text(stringResource(if (hex) R.string.efs_edit_hex_hint else R.string.efs_edit_text_hint), style = AppType.monoSm, color = colors.mutedForeground)
                    inner()
                }
            },
        )
        if (bad) Text(stringResource(R.string.efs_edit_bad_hex), style = AppType.xs, color = colors.destructive, modifier = Modifier.padding(top = 4.dp))
    }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = maxOf(LocalCapsBottom.current, keyboard + 8.dp))) {
        Row(
            Modifier.fillMaxWidth().pressable({ item = !item }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.efs_edit_item), style = AppType.sm, color = colors.foreground)
                Text(stringResource(R.string.efs_edit_item_note), style = AppType.xs, color = colors.mutedForeground)
            }
            Spacer(Modifier.width(10.dp))
            AppSwitch(item, onToggle = { item = !item })
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            AppButton(stringResource(R.string.efs_cancel), onCancel, kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !editor.busy)
            AppButton(stringResource(R.string.efs_write), {
                val bytes = typed()
                if (bytes == null) {
                    bad = true
                } else {
                    editor.run(context.getString(R.string.efs_done_written, path, bytes.size), { onSaved() }) {
                        modem.efsWrite(path, bytes, item)
                        null
                    }
                }
            }, height = 36.dp, enabled = !editor.busy, loading = editor.busy)
        }
    }
}

@Composable
private fun PermissionsRow(start: String, enabled: Boolean, onSet: (Int) -> Unit) {
    var typed by remember(start) { mutableStateOf(start) }
    val mode = typed.trim().takeIf { it.length in 1..4 && it.all { digit -> digit in '0'..'7' } }?.toInt(8)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        AppTextField(
            typed, { typed = it }, stringResource(R.string.efs_permissions_hint), Modifier.weight(1f), textStyle = AppType.monoSm,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        Spacer(Modifier.width(8.dp))
        AppButton(stringResource(R.string.efs_set), { mode?.let(onSet) }, height = 40.dp, enabled = enabled && mode != null)
    }
}

@Composable
internal fun PathRow(path: String, loading: Boolean, back: (() -> Unit)?) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 16.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(36.dp).then(if (back != null) Modifier.pressable(back, shape = CircleShape, pressedScale = 0.9f) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (back != null) AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_forcing_back))
        }
        Text(path, style = AppType.monoSm, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (loading) Spinner(colors.mutedForeground)
    }
}

@Composable
internal fun SmallButton(text: String, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    if (danger) {
        val colors = appColors
        Box(
            Modifier.height(32.dp).background(colors.destructive.copy(alpha = 0.16f), RoundedCornerShape(10.dp)).border(1.dp, colors.destructive, RoundedCornerShape(10.dp))
                .pressable(onClick, enabled, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) { Text(text, style = AppType.smMedium, color = colors.destructive, maxLines = 1) }
    } else {
        AppButton(text, onClick, kind = ButtonKind.OUTLINE, height = 32.dp, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp))
    }
}

private val PLACES = listOf("/", "/nv/item_files/modem", "/nv/item_files/ims", "/policyman", "/rfc", "/mcfg")
private const val ITEMS = "/nv/item_files/"

/** Largest file read for display or saving: the editor's backup limit. */
private const val VIEW_MAX = EfsEdits.FILE_MAX

/** A phone file this small placed under the NV items is treated as an item. */
private const val ITEM_GUESS = 2048

/** Largest file editable as text (all in the field; longer text is edited as hex) and as hex (paged). */
private const val EDIT_TEXT_MAX = 65_536
private const val EDIT_HEX_MAX = 262_144
private const val HEX_PAGE = 4_096

private fun parent(path: String): String = path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }

/** The zip name offered for a folder: "efs-policyman.zip", "efs.zip" for the root. */
private fun zipName(path: String): String = "efs" + path.trimEnd('/').replace('/', '-') + ".zip"

private fun describe(context: Context, failure: Exception): String = when {
    failure is EfsFailure && failure.errno == 2 -> context.getString(R.string.modem_caps_efs_absent)
    else -> context.getString(R.string.modem_caps_read_failed, failure.message ?: failure.javaClass.simpleName)
}

/** A file picked on the phone: name and bytes; throws when it exceeds the editor's limit. */
internal suspend fun readPicked(context: Context, uri: Uri): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
    var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
    }
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > EfsEdits.FILE_MAX) throw java.io.IOException(context.getString(R.string.efs_too_long, out.size()))
        }
        out.toByteArray()
    } ?: throw java.io.IOException("the file could not be opened")
    name.replace('/', '_') to bytes
}

/** Bytes as hex for the field, eight per line like the file view (sixteen don't fit a phone's width). */
private fun hexText(bytes: ByteArray): String = bytes.asList().chunked(8).joinToString("\n") { line -> line.joinToString(" ") { "%02x".format(it) } }

/** A small item as its likely number: " · = 16" (one, two or four bytes, little-endian). */
private fun number(bytes: ByteArray): String {
    if (bytes.size !in listOf(1, 2, 4)) return ""
    var value = 0L
    for (i in bytes.indices.reversed()) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
    return " · = $value"
}

/** Permission bits as four octal digits. */
internal fun efsMode(permissions: Int): String = permissions.toString(8).padStart(4, '0')

/** A byte count in the most readable unit: "812 B", "356 KiB", "2.5 MiB". */
internal fun efsSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KiB"
    else -> String.format(Locale.US, "%.1f MiB", bytes / 1048576.0)
}

/** A file's time in the views' format. */
internal fun efsDate(seconds: Long): String = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date(seconds * 1000))
