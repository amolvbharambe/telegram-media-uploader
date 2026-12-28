package com.telegram.uploader.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.work.*
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask
import com.telegram.uploader.network.TelegramApiClient
import com.telegram.uploader.ui.components.HelpQuestionButton
import com.telegram.uploader.ui.components.SelectedMedia
import com.telegram.uploader.ui.components.SelectedMediaRow
import com.telegram.uploader.ui.components.formatBytes
import com.telegram.uploader.ui.theme.*
import com.telegram.uploader.utils.FileSplitter
import com.telegram.uploader.worker.UploadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadScreen(
    initialUris: List<Uri> = emptyList(),
    onNavigateToQueue: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dbHelper = remember { AppDatabaseHelper.getInstance(context) }
    val telegramClient = remember { TelegramApiClient.getInstance() }

    var selectedList by remember { mutableStateOf(listOf<SelectedMedia>()) }
    var targetChat by remember { mutableStateOf(dbHelper.getSetting("default_target_chat", "")) }
    var chatTitle by remember { mutableStateOf(dbHelper.getSetting("default_chat_title", "")) }
    var caption by remember { mutableStateOf("") }
    var mediaType by remember { mutableStateOf("auto") } // "auto", "video", "audio", "photo", "document"
    var forceDocument by remember { mutableStateOf(false) }
    var autoSkipDuplicates by remember { mutableStateOf(true) }
    var autoSplitEnabled by remember { mutableStateOf(true) }
    var splitPreset by remember { mutableStateOf("bot48") } // "bot48" (phone Bot API) or "free1900" (export 1.9 GB parts)
    var sortOrder by remember { mutableStateOf(dbHelper.getSetting("upload_sort_order", "selected")) }
    var isSplitting by remember { mutableStateOf(false) }

    var dialogsList by remember { mutableStateOf(dbHelper.getKnownDialogs()) }
    var hiddenDialogsCount by remember { mutableStateOf(dbHelper.getHiddenDialogsCount()) }
    var dialogsExpanded by remember { mutableStateOf(false) }
    var isFetchingDialogs by remember { mutableStateOf(false) }
    var isAddingDialog by remember { mutableStateOf(false) }
    var isCheckingDuplicates by remember { mutableStateOf(false) }
    var showDuplicateDialog by remember { mutableStateOf(false) }
    var pendingRemoveDialogId by remember { mutableStateOf<String?>(null) }

    suspend fun refreshDialogs(showFeedback: Boolean = false) {
        if (isFetchingDialogs) return
        val botToken = dbHelper.getSetting("bot_token", "")
        var macUrl = dbHelper.getSetting("mac_server_url", "").trim()
        isFetchingDialogs = true
        try {
            val cached = dbHelper.getKnownDialogs()
            if (cached.isNotEmpty()) dialogsList = cached

            var liveDialogs: List<TelegramDialog> = emptyList()
            var liveCount = 0
            var macDialogsCount = 0
            var macFilesCount = 0
            var syncedWithCloud = false
            var lastError: String? = null

            if (botToken.isNotEmpty()) {
                val recentChats = dbHelper.getRecentTargetChats().toMutableList()
                val typedTarget = targetChat.trim()
                if (typedTarget.isNotEmpty() && typedTarget !in recentChats) {
                    recentChats.add(0, typedTarget)
                }
                val res = telegramClient.getRecentDialogs(botToken, recentChats) { migrations ->
                    dbHelper.markDialogsMigrated(migrations)
                }
                if (res.isSuccess) {
                    liveDialogs = res.getOrDefault(emptyList())
                    liveCount = liveDialogs.size
                    if (liveDialogs.isNotEmpty()) {
                        dbHelper.saveKnownDialogs(liveDialogs, unhide = false)
                    }
                } else {
                    lastError = res.exceptionOrNull()?.message
                }

                val syncChannelId = dbHelper.getSetting("sync_channel_id", "").trim()
                if (syncChannelId.isNotEmpty()) {
                    val cloudRes = telegramClient.syncWithTelegramCloud(botToken, syncChannelId, dbHelper)
                    cloudRes.onSuccess { cData ->
                        syncedWithCloud = true
                        macDialogsCount = maxOf(macDialogsCount, cData.dialogsCount)
                        macFilesCount = maxOf(macFilesCount, cData.completedFilesCount)
                        dbHelper.saveSetting("cloud_sync_status", "✅ ${cData.message}")
                    }.onFailure { ex ->
                        if (lastError == null) lastError = ex.message
                    }
                }
            }

            // Sync bidirectionally with Mac server (using saved URL or automatic local mDNS discovery)
            var syncedWithMac = false
            if (macUrl.isNotEmpty()) {
                val macRes = telegramClient.syncWithDesktopServer(macUrl, liveDialogs)
                macRes.onSuccess { syncData ->
                    syncedWithMac = true
                    dbHelper.markDialogsMigrated(syncData.migrations)
                    if (syncData.dialogs.isNotEmpty()) {
                        dbHelper.saveKnownDialogs(syncData.dialogs, unhide = false)
                        macDialogsCount = syncData.dialogs.size
                    }
                    if (syncData.completedFiles.isNotEmpty()) {
                        dbHelper.saveSyncedFiles(syncData.completedFiles)
                        macFilesCount = syncData.completedFiles.size
                    }
                }.onFailure { ex ->
                    if (lastError == null) lastError = ex.message
                }
            }

            if (!syncedWithMac) {
                val discoveredUrl = telegramClient.discoverDesktopServer(context, timeoutMs = 1200L)
                if (!discoveredUrl.isNullOrBlank() && discoveredUrl != macUrl) {
                    val discRes = telegramClient.syncWithDesktopServer(discoveredUrl, liveDialogs)
                    discRes.onSuccess { syncData ->
                        macUrl = syncData.normalizedBaseUrl
                        dbHelper.saveSetting("mac_server_url", syncData.normalizedBaseUrl)
                        dbHelper.markDialogsMigrated(syncData.migrations)
                        if (syncData.dialogs.isNotEmpty()) {
                            dbHelper.saveKnownDialogs(syncData.dialogs, unhide = false)
                            macDialogsCount = syncData.dialogs.size
                        }
                        if (syncData.completedFiles.isNotEmpty()) {
                            dbHelper.saveSyncedFiles(syncData.completedFiles)
                            macFilesCount = syncData.completedFiles.size
                        }
                        syncedWithMac = true
                    }
                }
            }

            dialogsList = dbHelper.getKnownDialogs()
            val typedTarget = targetChat.trim()
            if (typedTarget.isEmpty() && dialogsList.isNotEmpty()) {
                targetChat = dialogsList.first().id
                chatTitle = dialogsList.first().title
            } else if (typedTarget.isNotEmpty()) {
                val matched = dialogsList.find { it.id == typedTarget }
                if (matched != null) chatTitle = matched.title
            }

            if (selectedList.isNotEmpty() && targetChat.isNotEmpty()) {
                checkDuplicates(context, dbHelper, targetChat, selectedList) { updated ->
                    selectedList = updated
                }
            }

            if (showFeedback) {
                val msg = when {
                    botToken.isEmpty() && !syncedWithMac && dialogsList.isEmpty() ->
                        "Connect your Bot Token in Settings or start your Mac app on the same Wi-Fi."
                    macDialogsCount > 0 || liveCount > 0 ->
                        "Groups refreshed (${dialogsList.size} visible" +
                            (if (macFilesCount > 0) ", $macFilesCount synced files" else "") + ")"
                    lastError != null -> "Sync note: $lastError"
                    else -> "No new groups found. Add bot to group (or send /start in older groups) & tap Refresh."
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        } finally {
            hiddenDialogsCount = dbHelper.getHiddenDialogsCount()
            isFetchingDialogs = false
        }
    }

    suspend fun addManualDialog(inputTarget: String) {
        val clean = inputTarget.trim()
        if (clean.isEmpty()) {
            Toast.makeText(context, "Enter Chat ID (-100...) or @channel first", Toast.LENGTH_SHORT).show()
            return
        }
        val botToken = dbHelper.getSetting("bot_token", "")
        if (botToken.isEmpty()) {
            Toast.makeText(context, "Connect your Bot Token in Settings first", Toast.LENGTH_SHORT).show()
            return
        }
        isAddingDialog = true
        try {
            val res = telegramClient.resolveChat(botToken, clean)
            res.onSuccess { resolved ->
                dbHelper.saveKnownDialogs(listOf(resolved), unhide = true)
                dialogsList = dbHelper.getKnownDialogs()
                hiddenDialogsCount = dbHelper.getHiddenDialogsCount()
                targetChat = resolved.id
                chatTitle = resolved.title
                dbHelper.saveSetting("default_target_chat", resolved.id)
                dbHelper.saveSetting("default_chat_title", resolved.title)
                Toast.makeText(context, "Added & selected: ${resolved.title}", Toast.LENGTH_SHORT).show()
            }.onFailure { ex ->
                val err = ex.message ?: "Group/channel not found"
                Toast.makeText(context, "Could not add '$clean': $err", Toast.LENGTH_LONG).show()
            }
        } finally {
            isAddingDialog = false
        }
    }

    fun removeSelectedDialog(dialogId: String) {
        val clean = dialogId.trim()
        if (clean.isEmpty()) return
        val removedLabel = dialogsList.find { it.id == clean }?.title ?: clean
        dbHelper.hideKnownDialog(clean)
        dialogsList = dbHelper.getKnownDialogs()
        hiddenDialogsCount = dbHelper.getHiddenDialogsCount()
        val next = dialogsList.firstOrNull()
        targetChat = next?.id ?: ""
        chatTitle = next?.title ?: ""
        dbHelper.saveSetting("default_target_chat", targetChat)
        dbHelper.saveSetting("default_chat_title", chatTitle)
        Toast.makeText(context, "Removed '$removedLabel' from dropdown", Toast.LENGTH_SHORT).show()
    }

    // Media Pickers
    val photoVideoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val extracted = uris.map { uri -> extractMediaInfo(context, uri) }
            selectedList = (selectedList + extracted).distinctBy { it.name + it.size }
            checkDuplicates(context, dbHelper, targetChat, selectedList) { updated ->
                selectedList = updated
            }
        }
    }

    val documentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val extracted = uris.map { uri -> extractMediaInfo(context, uri) }
            selectedList = (selectedList + extracted).distinctBy { it.name + it.size }
            checkDuplicates(context, dbHelper, targetChat, selectedList) { updated ->
                selectedList = updated
            }
        }
    }

    // Handle incoming share sheet URIs
    LaunchedEffect(initialUris) {
        if (initialUris.isNotEmpty()) {
            val extracted = initialUris.map { uri -> extractMediaInfo(context, uri) }
            selectedList = (selectedList + extracted).distinctBy { it.name + it.size }
            checkDuplicates(context, dbHelper, targetChat, selectedList) { updated ->
                selectedList = updated
            }
        }
    }

    // Load recent & persistent Telegram dialogs on start
    LaunchedEffect(Unit) {
        refreshDialogs()
    }

    // Duplicate check on target chat change
    LaunchedEffect(targetChat) {
        if (targetChat.isNotEmpty() && selectedList.isNotEmpty()) {
            checkDuplicates(context, dbHelper, targetChat, selectedList) { updated ->
                selectedList = updated
            }
        }
    }

    val duplicateCount = selectedList.count { it.isDuplicate }
    val totalBytes = selectedList.sumOf { it.size }
    val previewList = remember(selectedList, sortOrder) { sortMediaList(selectedList, sortOrder) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TelegramDarkBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Section 1: Media Selection Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Select Media to Upload",
                            color = TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("select_media")
                    }
                    Text(
                        text = "Videos, Photos, Audio or Documents (lossless & streamable)",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                photoVideoPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                )
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("🖼 Pick Photos/Videos", fontSize = 12.sp)
                        }

                        OutlinedButton(
                            onClick = {
                                documentPicker.launch(arrayOf("*/*"))
                            },
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("📄 Browse Files", fontSize = 12.sp, color = TelegramLightBlue)
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    var isJoining by remember { mutableStateOf(false) }
                    val joinPicker = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.OpenMultipleDocuments()
                    ) { uris ->
                        if (uris.isNotEmpty()) {
                            scope.launch {
                                isJoining = true
                                try {
                                    val res = com.telegram.uploader.utils.JoinPartsHelper.joinSelectedPartsToDownloads(context, uris)
                                    val verNote = if (res.verified) " • SHA-256 verified ✓" else ""
                                    Toast.makeText(
                                        context,
                                        "Rebuilt ${res.fileName} (${formatBytes(res.totalBytes)})$verNote → ${res.savedLocation}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } catch (e: Exception) {
                                    Toast.makeText(context, "Join failed: ${e.message}", Toast.LENGTH_LONG).show()
                                } finally {
                                    isJoining = false
                                }
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = { joinPicker.launch(arrayOf("*/*")) },
                        enabled = !isJoining,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (isJoining) "⏳ Joining Split Parts..." else "🧩 Join Downloaded Split Parts (.part001 + RESTORE_INFO)",
                            fontSize = 11.sp,
                            color = TelegramLightBlue
                        )
                    }

                    // Duplicate warning banner
                    if (duplicateCount > 0) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(AccentAmber.copy(alpha = 0.15f))
                                .border(1.dp, AccentAmber.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "⚠️ $duplicateCount file${if (duplicateCount > 1) "s" else ""} already in group",
                                color = AccentAmber,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Button(
                                onClick = {
                                    selectedList = selectedList.filter { !it.isDuplicate }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = AccentAmber),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text("⚡ Skip Duplicates", fontSize = 11.sp, color = TelegramDarkBg)
                            }
                        }
                    }

                    // Selected files summary
                    if (selectedList.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${selectedList.size} file${if (selectedList.size > 1) "s" else ""} queued (${formatBytes(totalBytes)})",
                                color = TelegramLightBlue,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            TextButton(onClick = { selectedList = emptyList() }) {
                                Text("Clear All", color = AccentRed, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // Upload Sequence / Sort Order directly inside Select Media card
        item {
            val sortOptions = listOf(
                "selected" to "As Added",
                "date_asc" to "Date ↑",
                "date_desc" to "Date ↓",
                "name_asc" to "A → Z",
                "name_desc" to "Z → A",
                "size_asc" to "Size ↑",
                "size_desc" to "Size ↓"
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TelegramCardBg)
                    .border(1.dp, TelegramBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "🔢 Upload Sequence (Sort Order)",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    HelpQuestionButton("sort_order")
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    sortOptions.forEach { (key, label) ->
                        FilterChip(
                            selected = sortOrder == key,
                            onClick = {
                                sortOrder = key
                                dbHelper.saveSetting("upload_sort_order", key)
                            },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }
            }
        }

        // List of selected files (previewed in chosen upload sequence with #1, #2, #3...)
        if (previewList.isNotEmpty()) {
            itemsIndexed(previewList) { idx, item ->
                SelectedMediaRow(
                    item = item,
                    sequenceNumber = idx + 1,
                    onRemove = {
                        selectedList = selectedList.filterNot { it.uriString == item.uriString && it.name == item.name }
                    }
                )
            }
        }

        // Section 2: Destination & Options Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Destination Chat / Group *",
                                color = TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            HelpQuestionButton("destination_chat")
                        }
                        TextButton(
                            onClick = { showDuplicateDialog = true },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("🔍 Check Duplicates", fontSize = 11.sp, color = TelegramLightBlue)
                        }
                    }

                    // Full-width Telegram dialogs dropdown
                    ExposedDropdownMenuBox(
                        expanded = dialogsExpanded,
                        onExpandedChange = { dialogsExpanded = !dialogsExpanded },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 8.dp)
                    ) {
                        OutlinedTextField(
                            value = dialogsList.find { it.id == targetChat }?.let { "👥 ${it.title}" }
                                ?: if (dialogsList.isEmpty()) "No saved groups yet" else "-- Select Telegram Group --",
                            onValueChange = {},
                            readOnly = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dialogsExpanded) },
                            modifier = Modifier
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth(),
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = TelegramBlue,
                                unfocusedBorderColor = TelegramBorder,
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary
                            )
                        )
                        ExposedDropdownMenu(
                            expanded = dialogsExpanded,
                            onDismissRequest = { dialogsExpanded = false },
                            modifier = Modifier.background(TelegramCardBg)
                        ) {
                            dialogsList.forEach { dialog ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "${if (dialog.type == "channel") "📢" else "👥"} ${dialog.title}",
                                            color = TextPrimary,
                                            fontSize = 13.sp
                                        )
                                    },
                                    onClick = {
                                        targetChat = dialog.id
                                        chatTitle = dialog.title
                                        dialogsExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    // Action buttons row below dropdown: Refresh Groups & Remove Selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch { refreshDialogs(showFeedback = true) }
                            },
                            enabled = !isFetchingDialogs,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = if (isFetchingDialogs) "⏳ Refreshing..." else "🔄 Refresh Groups",
                                fontSize = 12.sp,
                                color = TelegramLightBlue
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                val clean = targetChat.trim()
                                if (clean.isEmpty()) {
                                    Toast.makeText(context, "Select a group to remove", Toast.LENGTH_SHORT).show()
                                } else {
                                    pendingRemoveDialogId = clean
                                }
                            },
                            enabled = targetChat.trim().isNotEmpty() && !isFetchingDialogs,
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text("🗑 Remove", fontSize = 12.sp, color = AccentRed)
                        }
                    }

                    if (hiddenDialogsCount > 0) {
                        TextButton(
                            onClick = {
                                val restored = dbHelper.unhideAllDialogs()
                                hiddenDialogsCount = dbHelper.getHiddenDialogsCount()
                                dialogsList = dbHelper.getKnownDialogs()
                                if (targetChat.isEmpty() && dialogsList.isNotEmpty()) {
                                    targetChat = dialogsList.first().id
                                    chatTitle = dialogsList.first().title
                                }
                                Toast.makeText(context, "Restored $restored hidden group(s)", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            modifier = Modifier.padding(bottom = 4.dp)
                        ) {
                            Text(
                                text = "👁 Restore $hiddenDialogsCount Hidden Group(s)",
                                fontSize = 12.sp,
                                color = TelegramLightBlue
                            )
                        }
                    }

                    // Chat selection or manual entry + Add button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = targetChat,
                            onValueChange = { newVal ->
                                targetChat = newVal
                                chatTitle = dialogsList.find { it.id == newVal.trim() }?.title ?: ""
                            },
                            label = { Text("Target Chat ID or @channel") },
                            placeholder = { Text("e.g. -100123456789 or @mychannel") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = TelegramBlue,
                                unfocusedBorderColor = TelegramBorder,
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary
                            )
                        )

                        OutlinedButton(
                            onClick = {
                                scope.launch { addManualDialog(targetChat) }
                            },
                            enabled = targetChat.trim().isNotEmpty() && !isAddingDialog,
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 16.dp)
                        ) {
                            Text(if (isAddingDialog) "..." else "➕ Add", fontSize = 13.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Caption
                    OutlinedTextField(
                        value = caption,
                        onValueChange = { caption = it },
                        label = { Text("Caption (Optional)") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TelegramBlue,
                            unfocusedBorderColor = TelegramBorder,
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Send as Raw Document (Original Quality) toggle
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Upload Options",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        HelpQuestionButton("upload_options")
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { forceDocument = !forceDocument }
                    ) {
                        Checkbox(
                            checked = forceDocument,
                            onCheckedChange = { forceDocument = it },
                            colors = CheckboxDefaults.colors(checkedColor = TelegramBlue)
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(
                                text = "📄 Send as Original File / Document",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Preserves full resolution & quality (Hi-Res/50MP & HEIC photos auto-use this)",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // Auto-skip duplicates checkbox
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { autoSkipDuplicates = !autoSkipDuplicates }
                    ) {
                        Checkbox(
                            checked = autoSkipDuplicates,
                            onCheckedChange = { autoSkipDuplicates = it },
                            colors = CheckboxDefaults.colors(checkedColor = TelegramBlue)
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(
                                text = "🛡️ Auto-skip duplicate files",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Skips files already delivered to this destination",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // Auto-Split Oversized Files option
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { autoSplitEnabled = !autoSplitEnabled }
                    ) {
                        Checkbox(
                            checked = autoSplitEnabled,
                            onCheckedChange = { autoSplitEnabled = it },
                            colors = CheckboxDefaults.colors(checkedColor = TelegramBlue)
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(
                                text = "✂️ Auto-split oversized files",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "48 MB parts for direct Phone upload, or ~1.9 GB parts saved for Free Telegram on Mac",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                    }

                    if (autoSplitEnabled) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { splitPreset = "bot48" },
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (splitPreset == "bot48") TelegramBlue.copy(alpha = 0.2f) else TelegramSecondaryBg
                                ),
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "📱 48 MB (Phone Bot)",
                                    fontSize = 11.sp,
                                    color = if (splitPreset == "bot48") TelegramLightBlue else TextSecondary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            OutlinedButton(
                                onClick = { splitPreset = "free1900" },
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (splitPreset == "free1900") TelegramBlue.copy(alpha = 0.2f) else TelegramSecondaryBg
                                ),
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "💾 1.9 GB (Free TG Export)",
                                    fontSize = 11.sp,
                                    color = if (splitPreset == "free1900") TelegramLightBlue else TextSecondary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    // Streaming indicator
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(AccentGreen.copy(alpha = 0.12f))
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("▶️", fontSize = 14.sp)
                        Text(
                            text = "Instant Streaming Enabled: Videos stream inline in Telegram.",
                            color = AccentGreen,
                            fontSize = 11.sp
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // Queue Upload or Export 1.9 GB Split Parts Button
                    Button(
                        onClick = {
                            if (selectedList.isEmpty()) {
                                Toast.makeText(context, "Please select at least one media file", Toast.LENGTH_SHORT).show()
                                return@Button
                            }

                            if (autoSplitEnabled && splitPreset == "free1900") {
                                scope.launch {
                                    isSplitting = true
                                    try {
                                        var exportedTotal = 0
                                        val orderedMedia = sortMediaList(selectedList, sortOrder)
                                        for (media in orderedMedia) {
                                            if (media.size <= FileSplitter.FREE_TELEGRAM_1900_MB_BYTES) continue
                                            val parts = FileSplitter.exportSplitPartsToDownloads(
                                                context = context,
                                                uri = Uri.parse(media.uriString),
                                                originalName = media.name,
                                                totalSize = media.size,
                                                mediaType = media.mediaType,
                                                forceDocument = forceDocument,
                                                maxPartBytes = FileSplitter.FREE_TELEGRAM_1900_MB_BYTES
                                            )
                                            exportedTotal += parts.size
                                        }
                                        val msg = if (exportedTotal > 0) {
                                            "Saved $exportedTotal part(s) (<= 1.9 GB each) to Downloads/TelegramUploader!"
                                        } else {
                                            "Selected files are already <= 1.9 GB (no splitting needed)."
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "Split failed: ${e.message}", Toast.LENGTH_LONG).show()
                                    } finally {
                                        isSplitting = false
                                    }
                                }
                                return@Button
                            }

                            if (targetChat.trim().isEmpty()) {
                                Toast.makeText(context, "Please enter a destination chat ID", Toast.LENGTH_SHORT).show()
                                return@Button
                            }

                            val botToken = dbHelper.getSetting("bot_token", "")
                            if (botToken.isEmpty()) {
                                Toast.makeText(context, "Please configure your Bot Token in Settings first", Toast.LENGTH_LONG).show()
                                return@Button
                            }

                            // Save default chat and remember chat in persistent cache
                            val cleanChat = targetChat.trim()
                            dbHelper.saveSetting("default_target_chat", cleanChat)
                            dbHelper.saveSetting("default_chat_title", chatTitle)
                            if (dialogsList.none { it.id == cleanChat }) {
                                dbHelper.saveKnownDialogs(
                                    listOf(
                                        TelegramDialog(
                                            id = cleanChat,
                                            title = chatTitle.ifBlank { cleanChat },
                                            type = "group"
                                        )
                                    )
                                )
                            }

                            scope.launch {
                                isSplitting = true
                                try {
                                    var queuedCount = 0
                                    var skippedCount = 0
                                    var splitPartsTotal = 0

                                    val orderedMedia = sortMediaList(selectedList, sortOrder)
                                    val batchSessionId = com.telegram.uploader.utils.SessionReportWriter.makeSessionId()
                                    val createdSessionTasks = mutableListOf<UploadTask>()
                                    var seqIdx = 0
                                    for (media in orderedMedia) {
                                        seqIdx++
                                        if (autoSkipDuplicates && media.isDuplicate) {
                                            skippedCount++
                                            continue
                                        }

                                        val parts = if (autoSplitEnabled && media.size > FileSplitter.BOT_API_SAFE_BYTES) {
                                            FileSplitter.splitForPhoneUpload(
                                                context = context,
                                                uri = Uri.parse(media.uriString),
                                                originalName = media.name,
                                                totalSize = media.size,
                                                mimeType = media.mimeType,
                                                mediaType = media.mediaType,
                                                forceDocument = forceDocument,
                                                maxPartBytes = FileSplitter.BOT_API_SAFE_BYTES
                                            )
                                        } else {
                                            val stagedUri = withContext(Dispatchers.IO) {
                                                FileSplitter.stagePickerUriToCacheIfNeeded(
                                                    context = context,
                                                    uri = Uri.parse(media.uriString),
                                                    safeName = media.name,
                                                    expectedSize = media.size
                                                )
                                            }
                                            listOf(
                                                com.telegram.uploader.utils.SplitPartResult(
                                                    uriString = stagedUri,
                                                    fileName = media.name,
                                                    fileSize = media.size,
                                                    mimeType = media.mimeType,
                                                    mediaType = media.mediaType,
                                                    forceDocument = forceDocument,
                                                    partIndex = 1,
                                                    totalParts = 1,
                                                    isBinaryPart = false,
                                                    sourceName = media.name
                                                )
                                            )
                                        }

                                        if (parts.size > 1) splitPartsTotal += parts.size
                                        val baseCaption = caption.trim()
                                        val binaryParts = parts.filter { it.isBinaryPart }
                                        val enqueueList = if (binaryParts.size > 1) {
                                            try {
                                                parts + FileSplitter.writeRestoreInfoForBinaryParts(context, media.name, binaryParts)
                                            } catch (_: Exception) {
                                                parts
                                            }
                                        } else {
                                            parts
                                        }
                                        for (part in enqueueList) {
                                            val partCaption = when {
                                                part.fileName.endsWith(".RESTORE_INFO.txt", ignoreCase = true) ->
                                                    "[Restore Info] ${part.sourceName} — SHA-256 & 1-line join commands"
                                                part.totalParts > 1 -> {
                                                    val prefix = "[Part ${part.partIndex}/${part.totalParts}]"
                                                    if (baseCaption.isNotEmpty()) "$prefix $baseCaption" else "$prefix ${part.sourceName}"
                                                }
                                                else -> baseCaption
                                            }
                                            val task = UploadTask(
                                                uriString = part.uriString,
                                                fileName = part.fileName,
                                                fileSize = part.fileSize,
                                                mimeType = part.mimeType,
                                                mediaType = part.mediaType,
                                                forceDocument = part.forceDocument,
                                                targetChat = cleanChat,
                                                chatTitle = chatTitle,
                                                caption = partCaption,
                                                sessionId = batchSessionId,
                                                sequenceOrder = if (part.totalParts > 1) (seqIdx * 100 + part.partIndex) else seqIdx
                                            )
                                            val insertedId = dbHelper.insertTask(task)
                                            createdSessionTasks.add(task.copy(id = insertedId))
                                            queuedCount++
                                        }
                                    }

                                    if (createdSessionTasks.isNotEmpty()) {
                                        try {
                                            com.telegram.uploader.utils.SessionReportWriter.writeSessionReport(
                                                context, batchSessionId, createdSessionTasks
                                            )
                                        } catch (_: Exception) {}
                                    }

                                    // Ensure worker runs newly queued tasks even if user previously paused queue
                                    UploadWorker.isQueuePausedFlag = false
                                    dbHelper.saveSetting("queue_paused", "false")
                                    if (queuedCount > 0) {
                                        UploadWorker.enqueueWork(context)
                                    }

                                    val splitNote = if (splitPartsTotal > 0) " ($splitPartsTotal split parts)" else ""
                                    val toastMsg = if (skippedCount > 0) {
                                        "Queued $queuedCount item(s)$splitNote ($skippedCount duplicate(s) skipped)"
                                    } else {
                                        "Queued $queuedCount item(s)$splitNote for background upload!"
                                    }
                                    Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()

                                    selectedList = emptyList()
                                    onNavigateToQueue()
                                } catch (e: Exception) {
                                    Toast.makeText(context, "Could not prepare upload: ${e.message}", Toast.LENGTH_LONG).show()
                                } finally {
                                    isSplitting = false
                                }
                            }
                        },
                        enabled = !isSplitting,
                        colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text(
                            text = when {
                                isSplitting -> "✂️ Splitting & Preparing..."
                                autoSplitEnabled && splitPreset == "free1900" -> "💾 Split & Save 1.9 GB Parts"
                                else -> "🚀 Start / Queue Upload"
                            },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }

    // Duplicate Scanner Dialog (with Delete Extra Copy for indexed duplicates with saved message IDs)
    if (showDuplicateDialog) {
        var dupRefreshTick by remember { mutableStateOf(0) }
        var deletingKey by remember { mutableStateOf<String?>(null) }
        val knownInGroup = remember(targetChat, dupRefreshTick) { dbHelper.getKnownSignaturesByChat(targetChat) }
        val localCount = knownInGroup.count { it.telegramMessageId != null }
        val duplicateGroups = remember(knownInGroup) {
            knownInGroup
                .filter { it.fileName.isNotBlank() }
                .groupBy { "${it.fileName.trim().lowercase()}|${it.fileSize}" }
                .values
                .filter { grp -> grp.mapNotNull { it.telegramMessageId }.distinct().size >= 2 }
                .map { grp ->
                    val uniqueMsgs = grp.mapNotNull { it.telegramMessageId }.distinct().sorted()
                    Triple(grp.first().fileName, grp.first().fileSize, uniqueMsgs)
                }
        }
        AlertDialog(
            onDismissRequest = { showDuplicateDialog = false },
            title = {
                Text("🔍 Group Media Scanner", fontWeight = FontWeight.Bold, color = TextPrimary)
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Destination: $targetChat",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                    Text(
                        text = "Total Indexed in this Group: ${knownInGroup.size} files ($localCount with msg ID)",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TelegramLightBlue
                    )
                    if (duplicateGroups.isNotEmpty()) {
                        Text(
                            text = "Duplicate Copies Found (${duplicateGroups.size}):",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = AccentAmber
                        )
                        duplicateGroups.take(6).forEach { (fname, fsize, msgIds) ->
                            val extraMsgIds = msgIds.drop(1)
                            val rowKey = "$fname|$fsize"
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(TelegramSecondaryBg)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "$fname (${formatBytes(fsize)})",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimary
                                )
                                Text(
                                    text = "Msg IDs: ${msgIds.joinToString(", ") { "#$it" }}",
                                    fontSize = 10.sp,
                                    color = TextSecondary
                                )
                                Button(
                                    onClick = {
                                        val token = dbHelper.getSetting("bot_token", "")
                                        if (token.isEmpty()) {
                                            Toast.makeText(context, "Connect Bot Token in Settings first.", Toast.LENGTH_SHORT).show()
                                            return@Button
                                        }
                                        deletingKey = rowKey
                                        scope.launch {
                                            var deleted = 0
                                            var lastErr: String? = null
                                            for (mid in extraMsgIds) {
                                                val res = telegramClient.deleteMessage(token, targetChat, mid)
                                                if (res.isSuccess) deleted++ else lastErr = res.exceptionOrNull()?.message
                                            }
                                            deletingKey = null
                                            dupRefreshTick++
                                            val msg = when {
                                                deleted == extraMsgIds.size -> "Deleted $deleted extra duplicate message(s)!"
                                                deleted > 0 -> "Deleted $deleted/${extraMsgIds.size}; error: ${lastErr ?: "permission denied"}"
                                                else -> "Delete failed (bot needs Admin Delete permission & <48h age): ${lastErr ?: "denied"}"
                                            }
                                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        }
                                    },
                                    enabled = deletingKey != rowKey,
                                    colors = ButtonDefaults.buttonColors(containerColor = AccentRed.copy(alpha = 0.85f)),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = if (deletingKey == rowKey) "Deleting..." else "🗑 Delete Extra Copy (${extraMsgIds.size})",
                                        fontSize = 10.sp,
                                        color = TextPrimary
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "No indexed duplicate message IDs found in this group.",
                            fontSize = 12.sp,
                            color = AccentGreen
                        )
                    }
                    Text(
                        text = "Note: Telegram's Bot API cannot read unseen older chat history; checks use local + synced Mac/Cloud records.",
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDuplicateDialog = false }) {
                    Text("Close", color = TelegramBlue)
                }
            },
            containerColor = TelegramCardBg
        )
    }

    pendingRemoveDialogId?.let { remId ->
        val remLabel = dialogsList.find { it.id == remId }?.title ?: remId
        AlertDialog(
            onDismissRequest = { pendingRemoveDialogId = null },
            title = { Text("Remove Group from Dropdown?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Text(
                    text = "Remove \"$remLabel\" from this list? Your uploaded history stays safe and you can restore it anytime.",
                    fontSize = 13.sp,
                    color = TextSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRemoveDialogId = null
                        removeSelectedDialog(remId)
                    }
                ) {
                    Text("Remove", color = AccentRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoveDialogId = null }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = TelegramCardBg
        )
    }
}

private fun extractMediaInfo(context: Context, uri: Uri): SelectedMedia {
    try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: Exception) {}

    var name = "file_${System.currentTimeMillis()}"
    var size: Long = 0
    var lastModified: Long = 0L
    val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"

    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
        val docModIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val mediaModIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
        if (cursor.moveToFirst()) {
            if (nameIndex != -1) name = cursor.getString(nameIndex) ?: name
            if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            if (docModIndex != -1 && !cursor.isNull(docModIndex)) {
                lastModified = cursor.getLong(docModIndex)
            } else if (mediaModIndex != -1 && !cursor.isNull(mediaModIndex)) {
                val rawMod = cursor.getLong(mediaModIndex)
                lastModified = if (rawMod in 1L..9_999_999_999L) rawMod * 1000L else rawMod
            }
        }
    }

    if (size <= 0L) {
        size = try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.coerceAtLeast(0L) } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    if (!name.contains('.')) {
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.lowercase()
        if (!ext.isNullOrBlank()) {
            name = "$name.$ext"
        }
    }

    val lowerName = name.lowercase()
    val mediaType = when {
        mimeType.startsWith("video/") || lowerName.endsWith(".mp4") || lowerName.endsWith(".mkv") || lowerName.endsWith(".mov") || lowerName.endsWith(".webm") -> "video"
        mimeType.startsWith("image/") || lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") || lowerName.endsWith(".png") || lowerName.endsWith(".webp") || lowerName.endsWith(".gif") || lowerName.endsWith(".heic") || lowerName.endsWith(".heif") || lowerName.endsWith(".dng") || lowerName.endsWith(".avif") -> "photo"
        mimeType.startsWith("audio/") || lowerName.endsWith(".mp3") || lowerName.endsWith(".m4a") || lowerName.endsWith(".flac") || lowerName.endsWith(".wav") || lowerName.endsWith(".ogg") || lowerName.endsWith(".opus") || lowerName.endsWith(".aac") || lowerName.endsWith(".wma") || lowerName.endsWith(".aiff") || lowerName.endsWith(".aif") || lowerName.endsWith(".alac") || lowerName.endsWith(".ape") || lowerName.endsWith(".wv") -> "audio"
        else -> "document"
    }

    return SelectedMedia(
        uriString = uri.toString(),
        name = name,
        size = size,
        mimeType = mimeType,
        mediaType = mediaType,
        lastModified = lastModified
    )
}

private fun naturalCompare(a: String, b: String): Int {
    val tokenRegex = Regex("(\\d+|\\D+)")
    val tokensA = tokenRegex.findAll(a.lowercase()).map { it.value }.toList()
    val tokensB = tokenRegex.findAll(b.lowercase()).map { it.value }.toList()
    val len = minOf(tokensA.size, tokensB.size)
    for (i in 0 until len) {
        val ta = tokensA[i]
        val tb = tokensB[i]
        val na = ta.toBigIntegerOrNull()
        val nb = tb.toBigIntegerOrNull()
        val diff = if (na != null && nb != null) na.compareTo(nb) else ta.compareTo(tb)
        if (diff != 0) return diff
    }
    return tokensA.size.compareTo(tokensB.size)
}

private fun sortMediaList(items: List<SelectedMedia>, sortOrder: String): List<SelectedMedia> {
    return when (sortOrder) {
        "name_asc" -> items.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        "name_desc" -> items.sortedWith { a, b -> naturalCompare(b.name, a.name) }
        "date_asc" -> items.sortedWith { a, b ->
            val d = a.lastModified.compareTo(b.lastModified)
            if (d != 0) d else naturalCompare(a.name, b.name)
        }
        "date_desc" -> items.sortedWith { a, b ->
            val d = b.lastModified.compareTo(a.lastModified)
            if (d != 0) d else naturalCompare(a.name, b.name)
        }
        "size_asc" -> items.sortedWith { a, b ->
            val s = a.size.compareTo(b.size)
            if (s != 0) s else naturalCompare(a.name, b.name)
        }
        "size_desc" -> items.sortedWith { a, b ->
            val s = b.size.compareTo(a.size)
            if (s != 0) s else naturalCompare(a.name, b.name)
        }
        else -> items
    }
}

private fun isFaststartEquivalentSize(fileName: String, sizeA: Long, sizeB: Long): Boolean {
    if (sizeA <= 0L || sizeB <= 0L) return false
    val lower = fileName.trim().lowercase()
    if (!lower.endsWith(".mp4") && !lower.endsWith(".mov") && !lower.endsWith(".m4v")) {
        return false
    }
    val diff = abs(sizeA - sizeB)
    val tolerance = max(512L * 1024L, (max(sizeA, sizeB) * 0.02).toLong())
    return diff <= tolerance
}

private fun checkDuplicates(
    context: Context,
    db: AppDatabaseHelper,
    targetChat: String,
    items: List<SelectedMedia>,
    onResult: (List<SelectedMedia>) -> Unit
) {
    if (targetChat.isEmpty()) {
        onResult(items.map { it.copy(isDuplicate = false, duplicateReason = "") })
        return
    }

    val existing = db.getKnownSignaturesByChat(targetChat)
    val byName = existing.groupBy { it.fileName.trim().lowercase() }

    val updated = items.map { item ->
        val normName = item.name.trim().lowercase()
        val candidates = byName[normName].orEmpty()
        val exactMatch = candidates.firstOrNull { sig ->
            sig.fileSize == item.size || sig.originalFileSize == item.size
        }
        val faststartMatch = if (exactMatch == null) {
            candidates.firstOrNull { sig ->
                isFaststartEquivalentSize(normName, item.size, sig.fileSize)
            }
        } else {
            null
        }

        when {
            exactMatch != null -> {
                val msgPart = exactMatch.telegramMessageId?.let { " (Message #$it)" } ?: ""
                item.copy(isDuplicate = true, duplicateReason = "Already delivered to this group$msgPart")
            }
            faststartMatch != null -> {
                val msgPart = faststartMatch.telegramMessageId?.let { " (Message #$it)" } ?: ""
                item.copy(isDuplicate = true, duplicateReason = "Already uploaded$msgPart, quick-start remuxed")
            }
            else -> item.copy(isDuplicate = false, duplicateReason = "")
        }
    }
    onResult(updated)
}
