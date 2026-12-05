package com.bigsend.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.bigsend.app.ui.NearbyViewModel
import com.bigsend.app.ui.UpdateViewModel
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.bigsend.app.R
import com.bigsend.app.data.*
import com.bigsend.app.ui.AppViewModel

internal fun statusRes(s: TransferStatus): Int = when (s) {
    TransferStatus.QUEUED -> R.string.status_queued
    TransferStatus.SCHEDULED -> R.string.status_scheduled
    TransferStatus.CONNECTING -> R.string.status_connecting
    TransferStatus.WAITING_FOR_APPROVAL -> R.string.status_waiting_approval
    TransferStatus.TRANSFERRING -> R.string.status_transferring
    TransferStatus.WAITING_FOR_SIGNAL -> R.string.status_waiting_signal
    TransferStatus.RETRYING -> R.string.status_retrying
    TransferStatus.PAUSED -> R.string.status_paused
    TransferStatus.VERIFYING -> R.string.status_verifying
    TransferStatus.COMPLETED -> R.string.status_completed
    TransferStatus.FAILED -> R.string.status_failed
    TransferStatus.CANCELLED -> R.string.status_cancelled
    TransferStatus.RECEIVED -> R.string.status_received
    TransferStatus.RESTORING -> R.string.status_restoring
    TransferStatus.DELIVERED -> R.string.status_delivered
}

@Composable
private fun statusText(s: TransferStatus) = stringResource(statusRes(s))

private val MinTouch = 48.dp

@Composable
private fun Page(title: String, scroll: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    // Pages that hold a LazyColumn must not scroll themselves (nested infinite height).
    val base = Modifier.fillMaxSize().then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier)
    Column(base.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        content()
    }
}

@Composable
fun SendScreen(vm: AppViewModel, nearby: NearbyViewModel, openProgress: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.enqueue(uris)   // stay here: the Send button below turns on when the file is Queued
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> if (tree != null) vm.enqueueFolder(tree) }
    val folderNote by vm.folderNote.collectAsState()
    val total = vm.active.collectAsState().value.sumOf { it.fileSize }
    Page(stringResource(R.string.nav_send), scroll = true) {
        Text(stringResource(R.string.send_intro))
        val queue by vm.active.collectAsState()
        val ready = queue.count { it.direction == Direction.SEND && it.status == TransferStatus.QUEUED && it.fileSha256 != null }
        val waiting = queue.count { it.direction == Direction.SEND && it.status == TransferStatus.VERIFYING }
        NearbyHostPane(nearby, ready, waiting)
        Button(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth().heightIn(min = MinTouch)) {
            Text(stringResource(R.string.send_choose_files))
        }
        OutlinedButton(onClick = { folderPicker.launch(null) }, modifier = Modifier.fillMaxWidth().heightIn(min = MinTouch)) {
            Text(stringResource(R.string.send_choose_folder))
        }
        folderNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (total > 0) Text(stringResource(R.string.send_in_queue, formatBytes(total)))
        PreflightCard(vm)
    }
}

/** Before sending: original size, estimated size after compression, estimated time at the measured speed, estimated mobile data. */
@Composable
private fun PreflightCard(vm: AppViewModel) {
    val queue by vm.active.collectAsState()
    val settings by vm.settings.collectAsState()
    val link by vm.link.collectAsState()
    LaunchedEffect(Unit) { vm.refreshLink() }
    val files = queue.filter { it.direction == Direction.SEND && it.status == TransferStatus.QUEUED && it.fileSha256 != null }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val ctx = LocalContext.current
            Text(stringResource(R.string.preflight_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            val measured = settings.speedFor(link.type.name)
            val mbps = measured ?: link.profile.typicalMBps
            val mbpsText = "%.0f".format(mbps)
            val conn = if (link.metered) stringResource(R.string.preflight_connection_metered, link.type.label)
                else stringResource(R.string.preflight_connection, link.type.label)
            val speed = if (measured != null) stringResource(R.string.preflight_speed_measured, mbpsText)
                else stringResource(R.string.preflight_speed_typical, mbpsText)
            Text(stringResource(R.string.common_two_parts, conn, speed), style = MaterialTheme.typography.bodySmall)
            link.profile.hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (files.isEmpty()) Text(stringResource(R.string.preflight_choose))
            else {
                val original = files.sumOf { it.fileSize }
                val wire = files.sumOf { if (it.estWireBytes > 0) it.estWireBytes else it.fileSize }
                val secs = wire / 1e6 / mbps
                Text(stringResource(R.string.preflight_original, formatBytes(original)))
                Text(if (wire < original * 0.98) stringResource(R.string.preflight_send_saved, formatBytes(wire), formatBytes(original - wire))
                    else stringResource(R.string.preflight_send_same, formatBytes(wire)))
                Text(stringResource(R.string.preflight_time, formatDuration(ctx, secs), mbpsText))
                Text(if (link.metered || link.type == com.bigsend.app.net.LinkType.MOBILE) stringResource(R.string.preflight_data, formatBytes(wire))
                    else stringResource(R.string.preflight_data_none))
                files.forEach { f -> f.compressionNote?.let { Text(stringResource(R.string.common_name_note, f.fileName, it), style = MaterialTheme.typography.bodySmall) } }
                Text(stringResource(R.string.preflight_note), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal fun formatDuration(ctx: android.content.Context, sec: Double): String = when {
    sec < 1 -> ctx.getString(R.string.duration_under_second)
    sec < 90 -> ctx.getString(R.string.duration_seconds, sec.toInt())
    sec < 5400 -> ctx.getString(R.string.duration_minutes, (sec / 60).toInt())
    else -> ctx.getString(R.string.duration_hours, "%.1f".format(sec / 3600))
}

@Composable
fun ReceiveScreen(nearby: NearbyViewModel) {
    Page(stringResource(R.string.nav_receive), scroll = true) {
        Text(stringResource(R.string.receive_intro))
        NearbyJoinPane(nearby)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProgressScreen(vm: AppViewModel) {
    val items by vm.active.collectAsState()
    Page(stringResource(R.string.nav_progress)) {
        if (items.isEmpty()) Text(stringResource(R.string.progress_empty))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.id }) { t ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(t.fileName, style = MaterialTheme.typography.titleMedium)
                        val phase = t.status in listOf(TransferStatus.VERIFYING, TransferStatus.DELIVERED) && t.phasePct >= 0
                        val statusLabel = statusText(t.status)
                        val statusLine = if (phase) stringResource(R.string.status_with_percent, statusLabel, t.phasePct) else statusLabel
                        Text(stringResource(R.string.progress_detail, statusLine, formatBytes(t.bytesDone), formatBytes(t.fileSize)))
                        val frac = if (phase) t.phasePct / 100f else if (t.fileSize == 0L) 0f else t.bytesDone.toFloat() / t.fileSize
                        val desc = stringResource(R.string.progress_description, statusLabel, (frac * 100).toInt().coerceIn(0, 100))
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().semantics { contentDescription = desc }
                        )
                        t.compressionNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { vm.setPriority(t.id, t.priority + 1) }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.progress_send_first)) }
                            TextButton(onClick = { vm.cancel(t.id) }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.common_cancel)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryScreen(vm: AppViewModel) {
    val items by vm.history.collectAsState()
    Page(stringResource(R.string.nav_history)) {
        if (items.isEmpty()) Text(stringResource(R.string.history_empty))
        else TextButton(onClick = { vm.clearHistory() }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.history_clear)) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.id }) { t ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(t.fileName, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.common_two_parts, statusText(t.status), formatBytes(t.fileSize)))
                        t.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (t.status == TransferStatus.COMPLETED) t.compressionNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (t.status != TransferStatus.COMPLETED)
                            TextButton(onClick = { vm.retry(t.id) }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.history_retry)) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: AppViewModel, updates: UpdateViewModel) {
    val u by updates.state.collectAsState()
    val s by vm.settings.collectAsState()
    val mobile by vm.mobileBytes.collectAsState()
    val wifi by vm.wifiBytes.collectAsState()
    Page(stringResource(R.string.nav_settings), scroll = true) {
        SwitchRow(stringResource(R.string.settings_auto_update), s.autoUpdateCheck) { v -> vm.updateSettings { it.copy(autoUpdateCheck = v) } }
        FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { updates.check(manual = true) }, enabled = !u.checking, modifier = Modifier.heightIn(min = MinTouch)) {
                Text(if (u.checking) stringResource(R.string.common_checking) else stringResource(R.string.settings_check_updates))
            }
            Text(stringResource(R.string.settings_version, com.bigsend.app.BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall)
        }
        u.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        SaveLocation(vm, s)
        SwitchRow(stringResource(R.string.settings_wifi_only), s.wifiOnly) { v -> vm.updateSettings { it.copy(wifiOnly = v) } }
        SwitchRow(stringResource(R.string.settings_data_saver), s.dataSaver) { v -> vm.updateSettings { it.copy(dataSaver = v) } }
        SwitchRow(stringResource(R.string.settings_ask_mobile), s.askBeforeMobile) { v -> vm.updateSettings { it.copy(askBeforeMobile = v) } }
        SwitchRow(stringResource(R.string.settings_low_end), s.lowEndMode) { v -> vm.updateSettings { it.copy(lowEndMode = v) } }
        SwitchRow(stringResource(R.string.settings_multipath), s.multipath) { v -> vm.updateSettings { it.copy(multipath = v) } }
        SwitchRow(stringResource(R.string.settings_compression), s.compressionAuto) { v -> vm.updateSettings { it.copy(compressionAuto = v) } }
        val partsLabel = if (s.inFlight == 0) stringResource(R.string.settings_parts_auto) else stringResource(R.string.settings_parts_value, s.inFlight)
        Text(partsLabel)
        Slider(value = s.inFlight.toFloat(), valueRange = 0f..8f, steps = 7, onValueChange = { v -> vm.updateSettings { it.copy(inFlight = v.toInt()) } },
            modifier = Modifier.heightIn(min = MinTouch).semantics { contentDescription = partsLabel })
        SwitchRow(stringResource(R.string.settings_deep_check), s.deepVerify) { v -> vm.updateSettings { it.copy(deepVerify = v) } }
        SwitchRow(stringResource(R.string.settings_adaptive), s.adaptive) { v -> vm.updateSettings { it.copy(adaptive = v) } }
        SwitchRow(stringResource(R.string.settings_lossy_video), s.lossyVideo) { v -> vm.updateSettings { it.copy(lossyVideo = v) } }
        val expiryLabel = stringResource(R.string.settings_code_expiry, s.codeExpiryMinutes)
        Text(expiryLabel)
        Slider(
            value = s.codeExpiryMinutes.toFloat(), valueRange = 1f..60f,
            onValueChange = { v -> vm.updateSettings { it.copy(codeExpiryMinutes = v.toInt()) } },
            modifier = Modifier.heightIn(min = MinTouch).semantics { contentDescription = expiryLabel }
        )
        Text(stringResource(R.string.settings_data_used, formatBytes(wifi), formatBytes(mobile)))
        SelfTestCard(vm)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelfTestCard(vm: AppViewModel) {
    val ctx = LocalContext.current
    val result by vm.selfTest.collectAsState()
    val running by vm.selfTestRunning.collectAsState()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.selftest_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text(stringResource(R.string.selftest_body), style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = vm::runSelfTest, enabled = !running, modifier = Modifier.heightIn(min = MinTouch)) {
                    Text(if (running) stringResource(R.string.common_checking) else stringResource(R.string.selftest_run))
                }
                OutlinedButton(onClick = { vm.shareReport()?.let { ctx.startActivity(it) } }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.common_share_report)) }
                TextButton(onClick = { vm.clearReport(); vm.selfTest.value = null }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.common_clear)) }
            }
            result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouch)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** Where received files go: Downloads, Gallery, a chosen folder (system folder picker, permission kept) or BigSend's own folder. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SaveLocation(vm: AppViewModel, s: Settings) {
    val ctx = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            vm.updateSettings { it.copy(saveTarget = "FOLDER", saveFolderUri = tree.toString()) }
        }
    }
    Text(stringResource(R.string.settings_save_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf("DOWNLOADS" to R.string.save_downloads, "GALLERY" to R.string.save_gallery, "APP" to R.string.save_app).forEach { (k, label) ->
            FilterChip(selected = s.saveTarget == k, onClick = { vm.updateSettings { it.copy(saveTarget = k) } }, label = { Text(stringResource(label)) }, modifier = Modifier.heightIn(min = MinTouch))
        }
        FilterChip(selected = s.saveTarget == "FOLDER", onClick = { picker.launch(null) }, label = { Text(stringResource(if (s.saveTarget == "FOLDER" && s.saveFolderUri.isNotEmpty()) R.string.save_folder_chosen else R.string.save_pick_folder)) }, modifier = Modifier.heightIn(min = MinTouch))
    }
}
