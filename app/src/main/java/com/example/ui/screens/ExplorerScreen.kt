package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.data.DriveEntity
import com.example.data.FileSortOption
import com.example.data.RemoteFile
import com.example.data.naturalCompare
import com.example.protocol.PathUtils
import com.example.ui.components.EmptyStateView
import com.example.ui.components.PillBadge
import com.example.ui.components.driveAccentColor
import com.example.ui.components.fileIconAndTint
import com.example.ui.components.formatBytes
import com.example.ui.components.formatRelativeDate
import com.example.ui.theme.AirTeal
import com.example.ui.theme.JetBrainsMono
import com.example.ui.viewmodel.ExplorerUiState
import com.example.ui.viewmodel.ImagePreviewState
import com.example.ui.viewmodel.TextEditorState

@Composable
fun ExplorerScreen(
    drives: List<DriveEntity>,
    state: ExplorerUiState,
    editorState: TextEditorState?,
    imagePreview: ImagePreviewState?,
    confirmBeforeDelete: Boolean,
    onSelectDrive: (DriveEntity) -> Unit,
    onNavigatePath: (String) -> Unit,
    onNavigateUp: () -> Boolean,
    onRefresh: () -> Unit,
    onSearchChange: (String) -> Unit,
    onSortChange: (FileSortOption) -> Unit,
    onToggleGrid: () -> Unit,
    onToggleSelect: (String) -> Unit,
    onClearSelection: () -> Unit,
    onOpenFile: (DriveEntity, RemoteFile) -> Unit,
    onCreateFolder: (DriveEntity, String) -> Unit,
    onCreateTextFile: (DriveEntity, String, String) -> Unit,
    onRename: (DriveEntity, RemoteFile, String) -> Unit,
    onDelete: (DriveEntity, List<RemoteFile>) -> Unit,
    onCopyOrMove: (DriveEntity, List<RemoteFile>, Boolean) -> Unit,
    onPaste: (DriveEntity) -> Unit,
    onClearClipboard: () -> Unit,
    onImportUri: (DriveEntity, Uri) -> Unit,
    onPinOffline: (DriveEntity, RemoteFile) -> Unit,
    onShare: (DriveEntity, RemoteFile) -> Unit,
    onSaveEditor: (String) -> Unit,
    onDismissEditor: () -> Unit,
    onDismissImage: () -> Unit,
    onGoToDrives: () -> Unit,
    modifier: Modifier = Modifier
) {
    val mountedDrives = remember(drives) { drives.filter { it.isMounted } }
    val activeDrive = remember(mountedDrives, state.activeDriveId) {
        mountedDrives.firstOrNull { it.id == state.activeDriveId } ?: mountedDrives.firstOrNull()
    }

    BackHandler(enabled = state.selectedPaths.isNotEmpty() || state.currentPath != "/") {
        if (state.selectedPaths.isNotEmpty()) {
            onClearSelection()
        } else {
            onNavigateUp()
        }
    }

    var showCreateMenu by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RemoteFile?>(null) }
    var deleteTargets by remember { mutableStateOf<List<RemoteFile>?>(null) }

    // Zero-permission system file picker & Android Photo Picker
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && activeDrive != null) onImportUri(activeDrive, uri)
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && activeDrive != null) onImportUri(activeDrive, uri)
    }

    val displayedFiles = remember(state.files, state.searchQuery, state.sortOption) {
        val filtered = if (state.searchQuery.isBlank()) state.files
        else state.files.filter { it.name.contains(state.searchQuery.trim(), ignoreCase = true) }

        val dirs = filtered.filter { it.isDirectory }
        val files = filtered.filter { !it.isDirectory }
        val comparator: Comparator<RemoteFile> = when (state.sortOption) {
            FileSortOption.NAME_ASC -> Comparator { a, b -> naturalCompare(a.name, b.name) }
            FileSortOption.NAME_DESC -> Comparator { a, b -> naturalCompare(b.name, a.name) }
            FileSortOption.SIZE_DESC -> compareByDescending<RemoteFile> { it.sizeBytes }.thenComparator { a, b -> naturalCompare(a.name, b.name) }
            FileSortOption.DATE_DESC -> compareByDescending<RemoteFile> { it.lastModifiedMs }.thenComparator { a, b -> naturalCompare(a.name, b.name) }
            FileSortOption.TYPE -> compareBy<RemoteFile> { it.extension }.thenComparator { a, b -> naturalCompare(a.name, b.name) }
        }
        dirs.sortedWith(comparator) + files.sortedWith(comparator)
    }

    val canWrite = activeDrive != null && !activeDrive.readOnly && activeDrive.protocolEnum.supportsWrite

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        floatingActionButton = {
            if (activeDrive != null && canWrite) {
                Box {
                    FloatingActionButton(
                        onClick = { showCreateMenu = true },
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.testTag("explorer_add_fab")
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = "Create or import")
                    }
                    DropdownMenu(expanded = showCreateMenu, onDismissRequest = { showCreateMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_new_folder)) },
                            leadingIcon = { Icon(Icons.Filled.CreateNewFolder, null) },
                            onClick = { showCreateMenu = false; showNewFolderDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_new_file)) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.NoteAdd, null) },
                            onClick = { showCreateMenu = false; showNewFileDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_import_file)) },
                            leadingIcon = { Icon(Icons.Filled.UploadFile, null) },
                            onClick = {
                                showCreateMenu = false
                                filePicker.launch(arrayOf("*/*"))
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_import_photo)) },
                            leadingIcon = { Icon(Icons.Filled.PhotoLibrary, null) },
                            onClick = {
                                showCreateMenu = false
                                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = innerPadding.calculateBottomPadding()),
            contentAlignment = Alignment.TopCenter
        ) {
            if (activeDrive == null) {
                EmptyStateView(
                    icon = Icons.Filled.FolderOpen,
                    title = "No mounted drives",
                    subtitle = "Mount or add a drive on the Drives tab to browse and edit files.",
                    actionLabel = "Go to Drives",
                    onAction = onGoToDrives
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 780.dp)
                ) {
                    // Drive switcher strip
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        mountedDrives.forEach { d ->
                            val selected = d.id == activeDrive.id
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectDrive(d) },
                                label = { Text("${d.normalizedLetter} ${d.name}", maxLines = 1) },
                                modifier = Modifier.testTag("switch_drive_chip_${d.id}")
                            )
                        }
                    }

                    // Breadcrumb + Toolbar
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val crumbs = PathUtils.breadcrumbs(state.currentPath)
                                crumbs.forEachIndexed { idx, (label, path) ->
                                    if (idx > 0) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                    val display = if (idx == 0) activeDrive.normalizedLetter else label
                                    Text(
                                        text = display,
                                        fontFamily = JetBrainsMono,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (idx == crumbs.lastIndex) FontWeight.Bold else FontWeight.Normal,
                                        color = if (idx == crumbs.lastIndex) driveAccentColor(activeDrive.accentIndex)
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { onNavigatePath(path) }
                                            .padding(horizontal = 6.dp, vertical = 10.dp)
                                    )
                                }
                            }
                            IconButton(onClick = { showSearchBar = !showSearchBar }) {
                                Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.cd_search))
                            }
                            Box {
                                IconButton(onClick = { showSortMenu = true }) {
                                    Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(R.string.cd_sort))
                                }
                                DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                    FileSortOption.entries.forEach { opt ->
                                        DropdownMenuItem(
                                            text = { Text(opt.label) },
                                            onClick = {
                                                showSortMenu = false
                                                onSortChange(opt)
                                            }
                                        )
                                    }
                                }
                            }
                            IconButton(onClick = onToggleGrid) {
                                Icon(
                                    if (state.isGridView) Icons.AutoMirrored.Filled.ViewList else Icons.Filled.GridView,
                                    contentDescription = stringResource(R.string.cd_view_toggle)
                                )
                            }
                            IconButton(onClick = onRefresh) {
                                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.cd_refresh))
                            }
                        }
                    }

                    AnimatedVisibility(visible = showSearchBar) {
                        OutlinedTextField(
                            value = state.searchQuery,
                            onValueChange = onSearchChange,
                            placeholder = { Text("Filter files in current folder...") },
                            singleLine = true,
                            leadingIcon = { Icon(Icons.Filled.Search, null) },
                            trailingIcon = {
                                IconButton(onClick = { onSearchChange(""); showSearchBar = false }) {
                                    Icon(Icons.Filled.Close, contentDescription = "Close search")
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .testTag("explorer_search_input")
                        )
                    }

                    // Selection action bar
                    AnimatedVisibility(visible = state.selectedPaths.isNotEmpty()) {
                        val selectedFiles = displayedFiles.filter { it.path in state.selectedPaths }
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(onClick = onClearSelection) {
                                    Icon(Icons.Filled.Close, contentDescription = "Clear selection")
                                }
                                Text(
                                    text = "${selectedFiles.size} selected",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { onCopyOrMove(activeDrive, selectedFiles, false) }) {
                                    Icon(Icons.Filled.ContentCopy, contentDescription = "Copy")
                                }
                                if (canWrite) {
                                    IconButton(onClick = { onCopyOrMove(activeDrive, selectedFiles, true) }) {
                                        Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = "Move")
                                    }
                                    IconButton(onClick = {
                                        if (confirmBeforeDelete) deleteTargets = selectedFiles
                                        else onDelete(activeDrive, selectedFiles)
                                    }) {
                                        Icon(Icons.Filled.DeleteOutline, contentDescription = "Delete", tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }

                    // Clipboard cross-drive paste bar
                    AnimatedVisibility(visible = state.clipboard != null) {
                        state.clipboard?.let { clip ->
                            Surface(
                                color = AirTeal.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Filled.ContentPaste, null, tint = AirTeal, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${if (clip.isMove) "Move" else "Copy"} ${clip.files.size} from ${clip.sourceDriveLabel}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    TextButton(onClick = onClearClipboard) { Text("Cancel") }
                                    Button(
                                        onClick = { onPaste(activeDrive) },
                                        enabled = canWrite,
                                        modifier = Modifier.testTag("paste_clipboard_button")
                                    ) { Text("Paste Here") }
                                }
                            }
                        }
                    }

                    if (state.isLoading) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                    } else {
                        Spacer(Modifier.height(6.dp))
                    }

                    when {
                        state.error != null -> {
                            EmptyStateView(
                                icon = Icons.Filled.FolderOpen,
                                title = "Unable to list folder",
                                subtitle = state.error,
                                actionLabel = "Retry",
                                onAction = onRefresh
                            )
                        }
                        displayedFiles.isEmpty() && !state.isLoading -> {
                            EmptyStateView(
                                icon = Icons.Filled.FolderOpen,
                                title = stringResource(R.string.empty_folder_title),
                                subtitle = stringResource(R.string.empty_folder_subtitle),
                                actionLabel = if (canWrite) "New Folder" else null,
                                onAction = if (canWrite) ({ showNewFolderDialog = true }) else null
                            )
                        }
                        state.isGridView -> {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 116.dp),
                                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 116.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(displayedFiles, key = { it.path }) { item ->
                                    FileGridTile(
                                        file = item,
                                        isSelected = item.path in state.selectedPaths,
                                        canWrite = canWrite,
                                        onClick = {
                                            if (state.selectedPaths.isNotEmpty()) onToggleSelect(item.path)
                                            else onOpenFile(activeDrive, item)
                                        },
                                        onLongClick = { onToggleSelect(item.path) }
                                    )
                                }
                            }
                        }
                        else -> {
                            LazyColumn(
                                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 116.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(displayedFiles, key = { it.path }) { item ->
                                    FileListRow(
                                        file = item,
                                        isSelected = item.path in state.selectedPaths,
                                        canWrite = canWrite,
                                        onClick = {
                                            if (state.selectedPaths.isNotEmpty()) onToggleSelect(item.path)
                                            else onOpenFile(activeDrive, item)
                                        },
                                        onLongClick = { onToggleSelect(item.path) },
                                        onRename = { renameTarget = item },
                                        onCopy = { onCopyOrMove(activeDrive, listOf(item), false) },
                                        onMove = { onCopyOrMove(activeDrive, listOf(item), true) },
                                        onPinOffline = { onPinOffline(activeDrive, item) },
                                        onShare = { onShare(activeDrive, item) },
                                        onDelete = {
                                            if (confirmBeforeDelete) deleteTargets = listOf(item)
                                            else onDelete(activeDrive, listOf(item))
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Dialogs
    if (showNewFolderDialog && activeDrive != null) {
        SingleNameDialog(
            title = "New Folder",
            label = "Folder name",
            initialValue = "",
            confirmLabel = "Create",
            onConfirm = { onCreateFolder(activeDrive, it); showNewFolderDialog = false },
            onDismiss = { showNewFolderDialog = false }
        )
    }

    if (showNewFileDialog && activeDrive != null) {
        SingleNameDialog(
            title = "New Text File",
            label = "File name (e.g. notes.md)",
            initialValue = "note.txt",
            confirmLabel = "Create",
            onConfirm = { onCreateTextFile(activeDrive, it, ""); showNewFileDialog = false },
            onDismiss = { showNewFileDialog = false }
        )
    }

    renameTarget?.let { target ->
        if (activeDrive != null) {
            SingleNameDialog(
                title = "Rename",
                label = "New name",
                initialValue = target.name,
                confirmLabel = "Rename",
                onConfirm = { onRename(activeDrive, target, it); renameTarget = null },
                onDismiss = { renameTarget = null }
            )
        }
    }

    deleteTargets?.let { targets ->
        if (activeDrive != null) {
            AlertDialog(
                onDismissRequest = { deleteTargets = null },
                title = { Text("Delete ${targets.size} item(s)?") },
                text = { Text("This permanently deletes the selected item(s) from ${activeDrive.normalizedLetter} ${activeDrive.name}.") },
                confirmButton = {
                    Button(onClick = { onDelete(activeDrive, targets); deleteTargets = null }) {
                        Text(stringResource(R.string.action_delete))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { deleteTargets = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    }

    editorState?.let { ed ->
        InPlaceTextEditorDialog(
            state = ed,
            onSave = onSaveEditor,
            onDismiss = onDismissEditor
        )
    }

    imagePreview?.let { img ->
        Dialog(onDismissRequest = onDismissImage, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = img.file.name,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(onClick = { onShare(img.drive, img.file) }) {
                            Icon(Icons.Filled.Share, contentDescription = "Share", tint = Color.White)
                        }
                        IconButton(onClick = onDismissImage) {
                            Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Image(
                            bitmap = img.bitmap.asImageBitmap(),
                            contentDescription = img.file.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(12.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileListRow(
    file: RemoteFile,
    isSelected: Boolean,
    canWrite: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRename: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onPinOffline: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val (icon, tint) = fileIconAndTint(file)
    var menuOpen by remember { mutableStateOf(false) }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
            else MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .testTag("file_row_${file.name}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isSelected) Icons.Filled.CheckCircle else icon,
                    contentDescription = stringResource(R.string.cd_file_icon),
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else tint,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (file.isPinnedOffline) {
                        Icon(
                            Icons.Filled.OfflinePin,
                            contentDescription = "Pinned offline",
                            tint = AirTeal,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val primaryMeta = if (file.isDirectory) {
                        if (file.folderSizeCalculated) {
                            val countPart = file.childFileCount?.let { c ->
                                "$c ${if (c == 1) "file" else "files"} • "
                            }.orEmpty()
                            "Folder • $countPart${formatBytes(file.sizeBytes)}"
                        } else {
                            "Folder • calculating..."
                        }
                    } else {
                        formatBytes(file.sizeBytes)
                    }
                    Text(
                        text = if (file.lastModifiedMs > 0L) "$primaryMeta • ${formatRelativeDate(file.lastModifiedMs)}" else primaryMeta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (file.isEditableText) {
                        PillBadge(
                            text = "EDIT",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.cd_more_options))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Copy") },
                        leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                        onClick = { menuOpen = false; onCopy() }
                    )
                    if (canWrite) {
                        DropdownMenuItem(
                            text = { Text("Move") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.DriveFileMove, null) },
                            onClick = { menuOpen = false; onMove() }
                        )
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Filled.DriveFileRenameOutline, null) },
                            onClick = { menuOpen = false; onRename() }
                        )
                    }
                    if (!file.isDirectory) {
                        DropdownMenuItem(
                            text = { Text(if (file.isPinnedOffline) "Unpin Offline" else "Pin Offline") },
                            leadingIcon = { Icon(Icons.Filled.OfflinePin, null) },
                            onClick = { menuOpen = false; onPinOffline() }
                        )
                        DropdownMenuItem(
                            text = { Text("Share / Open With") },
                            leadingIcon = { Icon(Icons.Filled.Share, null) },
                            onClick = { menuOpen = false; onShare() }
                        )
                    }
                    if (canWrite) {
                        DropdownMenuItem(
                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Filled.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                            onClick = { menuOpen = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileGridTile(
    file: RemoteFile,
    isSelected: Boolean,
    canWrite: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val (icon, tint) = fileIconAndTint(file)
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = file.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (file.isDirectory) {
                    if (file.folderSizeCalculated) formatBytes(file.sizeBytes) else "Folder"
                } else formatBytes(file.sizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SingleNameDialog(
    title: String,
    label: String,
    initialValue: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(label) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(text) }, enabled = text.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

@Composable
private fun InPlaceTextEditorDialog(
    state: TextEditorState,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(state.file.path) { mutableStateOf(state.content) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Filled.Close, contentDescription = "Close editor")
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.file.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${state.drive.normalizedLetter}${state.file.path}${if (state.isReadOnly) " (Read-Only)" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!state.isReadOnly) {
                            Button(
                                onClick = { onSave(text) },
                                enabled = !state.isSaving,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .testTag("editor_save_button")
                            ) {
                                Text(if (state.isSaving) "Saving..." else "Save")
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (!state.isReadOnly) text = it },
                    readOnly = state.isReadOnly,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMono),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp)
                        .testTag("editor_text_field")
                )
            }
        }
    }
}
