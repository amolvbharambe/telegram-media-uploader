package com.telegram.uploader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.data.model.UploadTask
import com.telegram.uploader.ui.components.formatBytes
import com.telegram.uploader.ui.screens.QueueScreen
import com.telegram.uploader.ui.screens.SettingsScreen
import com.telegram.uploader.ui.screens.UploadScreen
import com.telegram.uploader.ui.theme.*
import com.telegram.uploader.utils.FileSplitter
import com.telegram.uploader.utils.UploadPrepManager
import com.telegram.uploader.worker.UploadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {

    private val sharedUrisState = mutableStateOf<List<Uri>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        handleShareIntent(intent)

        setContent {
            val dbHelper = remember { AppDatabaseHelper.getInstance(this) }
            var themeMode by remember { mutableStateOf(dbHelper.getSetting("theme_mode", "dark")) }
            var accentPreset by remember { mutableStateOf(dbHelper.getSetting("accent_preset", "telegram")) }
            var customAccentHex by remember { mutableStateOf(dbHelper.getSetting("accent_hex", "#24A1DE")) }
            var keepActiveInSight by remember { mutableStateOf(dbHelper.getSetting("keep_active_in_sight", "true") == "true") }
            var activeUploadingTask by remember { mutableStateOf<UploadTask?>(null) }
            val prepState by UploadPrepManager.state.collectAsState()
            TelegramUploaderTheme(
                themeMode = themeMode,
                accentPreset = accentPreset,
                customAccentHex = customAccentHex
            ) {
                var selectedTab by remember { mutableStateOf(0) }
                val sharedUris by sharedUrisState
                var isQueuePaused by remember { mutableStateOf(dbHelper.getSetting("queue_paused", "false") == "true") }
                var pausedCount by remember { mutableStateOf(dbHelper.getPausedTasksCount()) }
                var activeCount by remember { mutableStateOf(dbHelper.getActiveAndPendingTasks().size) }
                var completedCount by remember { mutableStateOf(dbHelper.getCompletedTasksCount()) }
                var completedBytes by remember { mutableStateOf(dbHelper.getCompletedBytesTotal()) }
                var isTopBarPinned by remember { mutableStateOf(dbHelper.getSetting("pin_top_bar", "true") == "true") }
                val scrollBehavior = if (isTopBarPinned) {
                    TopAppBarDefaults.pinnedScrollBehavior()
                } else {
                    TopAppBarDefaults.enterAlwaysScrollBehavior()
                }

                val notifPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) {}

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    if (dbHelper.getSetting("queue_paused", "false") != "true" &&
                        dbHelper.getActiveAndPendingTasks().isNotEmpty()
                    ) {
                        UploadWorker.ensureWorkScheduled(this@MainActivity)
                    }
                    // Safely reclaim orphaned temp split/export files (>10 min old, unreferenced by active/paused tasks)
                    if (!UploadPrepManager.state.value.isPreparing) {
                        withContext(Dispatchers.IO) {
                            val activeUris = dbHelper.getAllTasks()
                                .filter { it.status in setOf("pending", "uploading", "retrying", "paused") }
                                .map { it.uriString }
                                .toSet()
                            FileSplitter.cleanupOrphanedTempFiles(applicationContext, activeUris)
                        }
                    }
                    // Poll only while Activity is STARTED so background CPU stays idle
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            themeMode = dbHelper.getSetting("theme_mode", "dark")
                            accentPreset = dbHelper.getSetting("accent_preset", "telegram")
                            customAccentHex = dbHelper.getSetting("accent_hex", "#24A1DE")
                            keepActiveInSight = dbHelper.getSetting("keep_active_in_sight", "true") == "true"
                            isQueuePaused = dbHelper.getSetting("queue_paused", "false") == "true"
                            pausedCount = dbHelper.getPausedTasksCount()
                            val pendingList = dbHelper.getActiveAndPendingTasks()
                            activeCount = pendingList.size
                            activeUploadingTask = pendingList.firstOrNull { it.status == "uploading" }
                            completedCount = dbHelper.getCompletedTasksCount()
                            completedBytes = dbHelper.getCompletedBytesTotal()
                            delay(800)
                        }
                    }
                }

                Scaffold(
                    modifier = if (!isTopBarPinned) {
                        Modifier.nestedScroll(scrollBehavior.nestedScrollConnection)
                    } else {
                        Modifier
                    },
                    topBar = {
                        Column(modifier = Modifier.background(TelegramCardBg)) {
                            TopAppBar(
                                scrollBehavior = scrollBehavior,
                                title = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text("🚀", fontSize = 18.sp)
                                        Text(
                                            text = "TG Uploader",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp,
                                            color = TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                actions = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.padding(end = 6.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                val next = !isTopBarPinned
                                                isTopBarPinned = next
                                                dbHelper.saveSetting("pin_top_bar", next.toString())
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    if (next) "Top stats & options pinned" else "Top bar unpinned",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text(
                                                text = if (isTopBarPinned) "📌" else "📍",
                                                fontSize = 12.sp
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val count = UploadWorker.pauseAll(this@MainActivity, dbHelper)
                                                isQueuePaused = true
                                                pausedCount = dbHelper.getPausedTasksCount()
                                                activeCount = 0
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "Paused ($count upload(s)). Ready to shift or finish later!",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                            enabled = !isQueuePaused || activeCount > 0,
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text(
                                                text = if (isQueuePaused && activeCount == 0) "⏸ Paused" else "⏸ Pause",
                                                fontSize = 11.sp,
                                                color = if (isQueuePaused && activeCount == 0) AccentPurple else AccentAmber,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                val count = UploadWorker.resumeAll(this@MainActivity, dbHelper)
                                                isQueuePaused = false
                                                pausedCount = dbHelper.getPausedTasksCount()
                                                activeCount = dbHelper.getActiveAndPendingTasks().size
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "Resuming ${if (count > 0) "$count upload(s)" else "queue"}!",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                            enabled = isQueuePaused || pausedCount > 0,
                                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text(
                                                text = if (pausedCount > 0) "▶ ($pausedCount)" else "▶ Resume",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                },
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = TelegramCardBg,
                                    scrolledContainerColor = TelegramCardBg,
                                    titleContentColor = TextPrimary
                                )
                            )
                            if (isTopBarPinned) {
                                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(TelegramDarkBg.copy(alpha = 0.72f))
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (pausedCount > 0 && activeCount == 0) "⏸ Paused: $pausedCount" else "⚡ Active: $activeCount",
                                        color = if (pausedCount > 0 && activeCount == 0) AccentPurple else TelegramLightBlue,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "✅ Done: $completedCount",
                                        color = AccentGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "📦 Sent: ${formatBytes(completedBytes)}",
                                        color = TextPrimary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            if (prepState.isPreparing) {
                                HorizontalDivider(color = TelegramBlue.copy(alpha = 0.5f), thickness = 1.dp)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(TelegramBlue.copy(alpha = 0.14f))
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "✂️ ${prepState.statusText.ifBlank { "Preparing upload..." }}",
                                        color = TextPrimary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth().height(4.dp),
                                        color = TelegramBlue,
                                        trackColor = TelegramSecondaryBg
                                    )
                                }
                            } else {
                                val liveTask = activeUploadingTask
                                if (keepActiveInSight && liveTask != null) {
                                    HorizontalDivider(color = TelegramBlue.copy(alpha = 0.5f), thickness = 1.dp)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(TelegramBlue.copy(alpha = 0.12f))
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "📌 ${liveTask.fileName}",
                                                color = TextPrimary,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            val speedLabel = UploadWorker.formatSpeedAndEta(liveTask.id)
                                            Text(
                                                text = if (speedLabel.isNotEmpty()) "$speedLabel • ${liveTask.progressPercent}%" else "${liveTask.progressPercent}%",
                                                color = TelegramLightBlue,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                            TextButton(
                                                onClick = {
                                                    UploadWorker.requestPauseTask(liveTask.id)
                                                    dbHelper.pauseTask(liveTask.id)
                                                    activeUploadingTask = null
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(22.dp)
                                            ) {
                                                Text("⏸", fontSize = 11.sp, color = AccentAmber)
                                            }
                                        }
                                        LinearProgressIndicator(
                                            progress = { liveTask.progressPercent / 100f },
                                            modifier = Modifier.fillMaxWidth().height(4.dp),
                                            color = TelegramBlue,
                                            trackColor = TelegramSecondaryBg
                                        )
                                    }
                                }
                            }
                        }
                    },
                    bottomBar = {
                        NavigationBar(
                            containerColor = TelegramCardBg,
                            contentColor = TextPrimary
                        ) {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.CloudUpload, contentDescription = "Upload") },
                                label = { Text("Upload", fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = TelegramBlue,
                                    selectedTextColor = TelegramBlue,
                                    unselectedIconColor = TextSecondary,
                                    unselectedTextColor = TextSecondary,
                                    indicatorColor = TelegramBlue.copy(alpha = 0.15f)
                                )
                            )

                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = {
                                    Icon(Icons.Default.List, contentDescription = "Queue")
                                },
                                label = { Text("Queue", fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = TelegramBlue,
                                    selectedTextColor = TelegramBlue,
                                    unselectedIconColor = TextSecondary,
                                    unselectedTextColor = TextSecondary,
                                    indicatorColor = TelegramBlue.copy(alpha = 0.15f)
                                )
                            )

                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                label = { Text("Settings", fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = TelegramBlue,
                                    selectedTextColor = TelegramBlue,
                                    unselectedIconColor = TextSecondary,
                                    unselectedTextColor = TextSecondary,
                                    indicatorColor = TelegramBlue.copy(alpha = 0.15f)
                                )
                            )
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .background(TelegramDarkBg)
                    ) {
                        when (selectedTab) {
                            0 -> UploadScreen(
                                initialUris = sharedUris,
                                onInitialUrisConsumed = { sharedUrisState.value = emptyList() },
                                onNavigateToQueue = {
                                    sharedUrisState.value = emptyList()
                                    selectedTab = 1
                                }
                            )
                            1 -> QueueScreen()
                            2 -> SettingsScreen()
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val type = intent.type

        if (Intent.ACTION_SEND == action && type != null) {
            val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            if (uri != null) {
                sharedUrisState.value = listOf(uri)
            }
        } else if (Intent.ACTION_SEND_MULTIPLE == action && type != null) {
            val uris: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (!uris.isNullOrEmpty()) {
                sharedUrisState.value = uris
            }
        }
    }
}
