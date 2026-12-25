package dk.benjy.ytdlp.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dk.benjy.ytdlp.DownloadManager
import dk.benjy.ytdlp.JobState
import dk.benjy.ytdlp.Library
import dk.benjy.ytdlp.MediaItem
import dk.benjy.ytdlp.Mode
import dk.benjy.ytdlp.Players
import dk.benjy.ytdlp.formatDuration
import kotlinx.coroutines.launch

private enum class Filter(val label: String) { ALL("All"), VIDEO("Video"), AUDIO("Audio") }

/** What the name dialog is for. */
private sealed interface NameRequest {
    data class NewGroup(val items: List<MediaItem>, val fromSelection: Boolean = false) : NameRequest
    data class Rename(val group: String) : NameRequest
}

private const val DRAG_LABEL = "yt-dlp-media"

@Composable
fun LibraryScreen() {
    val items by Library.items.collectAsStateWithLifecycle()
    val groups by Library.groups.collectAsStateWithLifecycle()
    val jobs by DownloadManager.jobs.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf(Filter.ALL) }
    var search by remember { mutableStateOf("") }
    var openGroup by rememberSaveable { mutableStateOf<String?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Uri>()) }
    var pendingDelete by remember { mutableStateOf<MediaItem?>(null) }
    var confirmDeleteSelection by remember { mutableStateOf(false) }
    var nameRequest by remember { mutableStateOf<NameRequest?>(null) }
    var groupToDelete by remember { mutableStateOf<String?>(null) }
    var moveRequest by remember { mutableStateOf<List<MediaItem>?>(null) }
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val context = LocalContext.current

    // Refresh when shown, when the app regains focus, and when a download finishes.
    val focused = LocalWindowInfo.current.isWindowFocused
    val finishedCount = jobs.count { it.state == JobState.FINISHED }
    LaunchedEffect(focused, finishedCount) { Library.refresh() }

    // A group that was renamed or deleted (here or in a file manager): go back.
    LaunchedEffect(groups) {
        if (openGroup != null && groups.none { it == openGroup }) openGroup = null
    }

    // Android asks the user before the app may move files it didn't create itself
    // (for example after reinstalling). Then the change is repeated.
    var retryAfterGrant by remember { mutableStateOf<(suspend () -> Library.Outcome)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val again = retryAfterGrant
        retryAfterGrant = null
        if (result.resultCode == Activity.RESULT_OK && again != null) {
            scope.launch { report(again(), snackbar) }
        }
    }
    fun runChange(op: suspend () -> Library.Outcome) {
        scope.launch {
            val outcome = op()
            if (outcome.needsPermission.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                retryAfterGrant = op
                val sender = MediaStore.createWriteRequest(context.contentResolver, outcome.needsPermission).intentSender
                permissionLauncher.launch(IntentSenderRequest.Builder(sender).build())
            } else {
                report(outcome, snackbar)
            }
        }
    }
    fun moveTo(moving: List<MediaItem>, group: String?) {
        if (moving.isNotEmpty()) runChange { Library.move(moving, group) }
    }
    fun endSelection() {
        selecting = false
        selected = emptySet()
    }
    fun itemsFor(uris: List<Uri>) = items.filter { it.uri in uris }

    BackHandler(enabled = selecting || openGroup != null) {
        if (selecting) endSelection() else openGroup = null
    }

    val query = search.trim()
    val searching = query.isNotEmpty()
    val visible = items
        .filter { openGroup == null || it.group == openGroup }
        .filter {
            when (filter) {
                Filter.ALL -> true
                Filter.VIDEO -> it.kind == Mode.VIDEO
                Filter.AUDIO -> it.kind == Mode.AUDIO
            }
        }
        .filter {
            !searching || it.title.contains(query, ignoreCase = true) ||
                (it.channel?.contains(query, ignoreCase = true) == true) ||
                (it.group?.contains(query, ignoreCase = true) == true)
        }
    val selectedItems = items.filter { it.uri in selected }
    val showGroups = openGroup == null && !searching && !selecting

    Column(Modifier.fillMaxSize()) {
        // Title bar: normal, inside a group, or selecting.
        when {
            selecting -> Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { endSelection() }) { Icon(Icons.Filled.Close, "Done") }
                Text(if (selected.isEmpty()) "Select videos" else "${selected.size} selected",
                    Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = { moveRequest = selectedItems }, enabled = selected.isNotEmpty()) {
                    Icon(Icons.Filled.DriveFileMove, "Move to group")
                }
                IconButton(onClick = { confirmDeleteSelection = true }, enabled = selected.isNotEmpty()) {
                    Icon(Icons.Filled.Delete, "Delete")
                }
            }
            openGroup != null -> {
                val group = openGroup!!
                var menu by remember { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { openGroup = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Text(group, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { selecting = true }) { Text("Select") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Rename group") }, leadingIcon = { Icon(Icons.Filled.Edit, null) },
                                onClick = { menu = false; nameRequest = NameRequest.Rename(group) })
                            DropdownMenuItem(text = { Text("Delete group") }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
                                onClick = { menu = false; groupToDelete = group })
                        }
                    }
                }
            }
            else -> Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Library", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold)
                TextButton(onClick = { selecting = true }, enabled = items.isNotEmpty()) { Text("Select") }
                IconButton(onClick = { nameRequest = NameRequest.NewGroup(emptyList()) }) {
                    Icon(Icons.Filled.CreateNewFolder, "New group")
                }
            }
        }

        LazyColumn(Modifier.fillMaxSize()) {
            item {
                OutlinedTextField(
                    value = search, onValueChange = { search = it },
                    placeholder = { Text("Search title, channel or group") },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Filter.entries.forEach { f ->
                        FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.label) })
                    }
                }
            }

            if (showGroups && groups.isNotEmpty()) {
                item { SectionHeader("Groups") }
                items(groups, key = { "group:$it" }) { group ->
                    GroupRow(
                        name = group,
                        members = items.filter { it.group == group },
                        onOpen = { openGroup = group },
                        onRename = { nameRequest = NameRequest.Rename(group) },
                        onDelete = { groupToDelete = group },
                        onDropped = { uris -> moveTo(itemsFor(uris).filter { it.group != group }, group) },
                    )
                }
                item {
                    SettingFooter("Long-press a video and drag it onto a group to move it there, or onto another video to start a new group.")
                }
            }

            if (openGroup == null && !selecting && !searching) {
                item { SectionHeader(if (groups.isEmpty()) "Videos" else "All videos") }
            }

            if (visible.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            when {
                                items.isEmpty() -> "No downloads yet.\nFinished downloads appear here."
                                openGroup != null && !searching -> "This group is empty.\nIn the Library, drag videos onto it, or use ⋮ › Move to group."
                                else -> "Nothing matches."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(visible, key = { it.uri.toString() }) { item ->
                MediaRow(
                    item = item,
                    showGroup = openGroup == null,
                    selecting = selecting,
                    selected = item.uri in selected,
                    onToggle = { selected = if (item.uri in selected) selected - item.uri else selected + item.uri },
                    onDelete = { pendingDelete = item },
                    onMove = { moveRequest = listOf(item) },
                    onDropped = { uris ->
                        val dragged = itemsFor(uris).filter { it.uri != item.uri }
                        val target = item.group
                        when {
                            dragged.isEmpty() -> {}
                            // Onto a grouped video: join its group.
                            target != null -> moveTo(dragged.filter { it.group != target }, target)
                            // Onto an ungrouped video: a new group with both.
                            else -> nameRequest = NameRequest.NewGroup(listOf(item) + dragged)
                        }
                    },
                )
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    // ---- Dialogs ----

    pendingDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete “${item.title}”?") },
            text = { Text("The file is removed from your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        if (!Library.delete(item)) snackbar.showSnackbar("Couldn't delete the file.")
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
        )
    }

    if (confirmDeleteSelection) {
        val doomed = selectedItems
        AlertDialog(
            onDismissRequest = { confirmDeleteSelection = false },
            title = { Text(if (doomed.size == 1) "Delete 1 file?" else "Delete ${doomed.size} files?") },
            text = { Text("They're removed from your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteSelection = false
                    endSelection()
                    scope.launch {
                        val failed = doomed.count { !Library.delete(it) }
                        if (failed > 0) snackbar.showSnackbar("Couldn't delete $failed of them.")
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteSelection = false }) { Text("Cancel") } },
        )
    }

    nameRequest?.let { request ->
        GroupNameDialog(
            request = request,
            onDismiss = { nameRequest = null },
            onConfirm = { text ->
                nameRequest = null
                when (request) {
                    is NameRequest.NewGroup -> {
                        val group = Library.createGroup(text)
                        moveTo(request.items, group)
                        if (request.fromSelection) endSelection()
                    }
                    is NameRequest.Rename -> {
                        val new = Library.uniqueGroupName(text, except = request.group)
                        if (openGroup == request.group) openGroup = new
                        runChange { Library.renameGroup(request.group, new) }
                    }
                }
            },
        )
    }

    groupToDelete?.let { group ->
        val count = items.count { it.group == group }
        AlertDialog(
            onDismissRequest = { groupToDelete = null },
            title = { Text("Delete the group “$group”?") },
            text = {
                Text(if (count == 0) "The group is empty."
                else "Keep the videos to move them back out of the group, or delete them too.")
            },
            confirmButton = {
                Row {
                    if (count > 0) {
                        TextButton(onClick = {
                            groupToDelete = null
                            runChange { Library.deleteGroup(group, deleteFiles = true) }
                        }) { Text(if (count == 1) "Delete video too" else "Delete $count videos too", color = MaterialTheme.colorScheme.error) }
                    }
                    TextButton(onClick = {
                        groupToDelete = null
                        runChange { Library.deleteGroup(group, deleteFiles = false) }
                    }) {
                        Text(if (count > 0) "Keep videos" else "Delete",
                            color = if (count > 0) Color.Unspecified else MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { groupToDelete = null }) { Text("Cancel") } },
        )
    }

    moveRequest?.let { moving ->
        val current = moving.map { it.group }.toSet()
        AlertDialog(
            onDismissRequest = { moveRequest = null },
            title = { Text(if (moving.size == 1) "Move to group" else "Move ${moving.size} to group") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MoveOption(Icons.Filled.CreateNewFolder, "New group…") {
                        moveRequest = null
                        nameRequest = NameRequest.NewGroup(moving, fromSelection = selecting)
                    }
                    groups.filterNot { current.size == 1 && it in current }.forEach { group ->
                        MoveOption(Icons.Filled.Folder, group) {
                            moveRequest = null
                            moveTo(moving.filter { it.group != group }, group)
                            if (selecting) endSelection()
                        }
                    }
                    if (current.any { it != null }) {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        MoveOption(Icons.Filled.FolderOff, "Remove from group") {
                            moveRequest = null
                            moveTo(moving.filter { it.group != null }, null)
                            if (selecting) endSelection()
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { moveRequest = null }) { Text("Cancel") } },
        )
    }
}

private suspend fun report(outcome: Library.Outcome, snackbar: SnackbarHostState) {
    val n = outcome.failed + outcome.needsPermission.size
    if (n > 0) snackbar.showSnackbar(if (n == 1) "Couldn't move 1 file." else "Couldn't move $n files.")
}

@Composable
private fun MoveOption(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun GroupNameDialog(request: NameRequest, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val initial = remember(request) {
        when (request) {
            is NameRequest.Rename -> request.group
            // Suggest the channel when all the videos share one.
            is NameRequest.NewGroup -> request.items.mapNotNull { it.channel }.toSet().singleOrNull() ?: ""
        }
    }
    var text by remember(request) { mutableStateOf(initial) }
    val count = (request as? NameRequest.NewGroup)?.items?.size ?: 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (request is NameRequest.Rename) "Rename group" else "New group") },
        text = {
            Column {
                if (count > 0) {
                    Text(if (count == 1) "The video will be moved into it." else "$count videos will be moved into it.",
                        Modifier.padding(bottom = 8.dp))
                }
                OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("Name") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) {
                Text(if (request is NameRequest.Rename) "Rename" else "Create")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Accepts videos dragged from the list (their content URIs as plain text). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.mediaDropTarget(enabled: Boolean, onHover: (Boolean) -> Unit, onDropped: (List<Uri>) -> Unit): Modifier {
    val drop by rememberUpdatedState(onDropped)
    val hover by rememberUpdatedState(onHover)
    val target = remember {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                hover(false)
                val clip = event.toAndroidDragEvent().clipData ?: return false
                val uris = (0 until clip.itemCount).mapNotNull { i ->
                    clip.getItemAt(i).text?.toString()?.takeIf { it.startsWith("content://") }?.let(Uri::parse)
                }
                if (uris.isEmpty()) return false
                drop(uris)
                return true
            }
            override fun onEntered(event: DragAndDropEvent) = hover(true)
            override fun onExited(event: DragAndDropEvent) = hover(false)
            override fun onEnded(event: DragAndDropEvent) = hover(false)
        }
    }
    if (!enabled) return this
    return dragAndDropTarget(
        shouldStartDragAndDrop = { event -> event.mimeTypes().contains(ClipDescription.MIMETYPE_TEXT_PLAIN) },
        target = target,
    )
}

@Composable
private fun GroupRow(
    name: String,
    members: List<MediaItem>,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDropped: (List<Uri>) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var hovering by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .mediaDropTarget(true, onHover = { hovering = it }, onDropped = onDropped)
            .background(if (hovering) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Mosaic(members, Modifier.width(128.dp).height(72.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Folder, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                if (hovering) "Drop to move here" else if (members.size == 1) "1 item" else "${members.size} items",
                style = MaterialTheme.typography.bodySmall,
                color = if (hovering) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Filled.Edit, null) },
                    onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Delete group") }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
                    onClick = { menu = false; onDelete() })
            }
        }
    }
}

/** Up to four thumbnails of a group's videos. */
@Composable
private fun Mosaic(members: List<MediaItem>, modifier: Modifier) {
    val shown = members.take(4)
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))) {
        if (shown.isEmpty()) {
            Icon(Icons.Filled.Folder, null, Modifier.align(Alignment.Center).size(32.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val rows = if (shown.size <= 2) listOf(shown) else listOf(shown.take(2), shown.drop(2))
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                rows.forEach { row ->
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        row.forEach { item ->
                            Thumbnail(item.kind, Modifier.weight(1f).fillMaxHeight(), file = item.thumbnail,
                                mediaUri = if (item.thumbnail == null) item.uri else null)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaRow(
    item: MediaItem,
    showGroup: Boolean,
    selecting: Boolean,
    selected: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onMove: () -> Unit,
    onDropped: (List<Uri>) -> Unit,
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var hovering by remember { mutableStateOf(false) }
    // Long-press and drag a video onto a group, or onto another video.
    val drag = if (selecting) Modifier else Modifier.dragAndDropSource {
        detectDragGesturesAfterLongPress(
            onDragStart = {
                startTransfer(DragAndDropTransferData(ClipData.newPlainText(DRAG_LABEL, item.uri.toString())))
            },
            onDrag = { change, _ -> change.consume() },
        )
    }
    Row(
        Modifier.fillMaxWidth()
            .then(drag)
            .mediaDropTarget(!selecting, onHover = { hovering = it }, onDropped = onDropped)
            .background(
                when {
                    hovering -> MaterialTheme.colorScheme.primaryContainer
                    selected -> MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surface
                }
            )
            .clickable { if (selecting) onToggle() else Players.play(context, item.uri, item.mimeType) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            Checkbox(checked = selected, onCheckedChange = { onToggle() })
            Spacer(Modifier.width(4.dp))
        }
        Box {
            Thumbnail(item.kind, Modifier.width(128.dp).height(72.dp), file = item.thumbnail,
                mediaUri = if (item.thumbnail == null) item.uri else null)
            KindBadge(item.kind, Modifier.align(Alignment.TopStart).padding(4.dp))
            item.durationText?.let {
                Text(
                    it, color = Color.White, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            item.channel?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (hovering) {
                Text(if (item.group != null) "Drop to add to “${item.group}”" else "Drop to make a group",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            } else if (showGroup && item.group != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Folder, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(4.dp))
                    Text(item.group, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(
                listOfNotNull(
                    item.extension,
                    Formatter.formatShortFileSize(context, item.size),
                    item.info?.sponsorSecondsRemoved?.let { "cut ${formatDuration(it)}" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!selecting) {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Play") }, leadingIcon = { Icon(Icons.Filled.PlayArrow, null) },
                        onClick = { menu = false; Players.play(context, item.uri, item.mimeType) })
                    DropdownMenuItem(text = { Text("Move to group…") }, leadingIcon = { Icon(Icons.Filled.DriveFileMove, null) },
                        onClick = { menu = false; onMove() })
                    DropdownMenuItem(text = { Text("Share") }, leadingIcon = { Icon(Icons.Filled.Share, null) },
                        onClick = { menu = false; Players.share(context, item.uri, item.mimeType) })
                    item.info?.webpageUrl?.let { url ->
                        DropdownMenuItem(text = { Text("Open on YouTube") }, leadingIcon = { Icon(Icons.Filled.OpenInNew, null) },
                            onClick = { menu = false; Players.openWeb(context, url) })
                    }
                    DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
                        onClick = { menu = false; onDelete() })
                }
            }
        }
    }
}
