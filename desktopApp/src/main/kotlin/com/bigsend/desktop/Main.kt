@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.bigsend.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.awt.FileDialog
import java.awt.Frame
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import javax.swing.JFileChooser

fun main() = application {
    val settings = remember { DesktopSettings() }
    val appScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    val chunks = remember { FileChunkDao(File(settings.dataDir, "state")) }
    val sender = remember { DesktopSender(appScope, chunks, settings) }
    val receiver = remember { DesktopReceiver(appScope, chunks, settings) }
    var visible by remember { mutableStateOf(true) }
    val trayState = rememberTrayState()
    val icon = remember { BitmapPainter(trayImage().toComposeImageBitmap()) }

    Tray(icon = icon, state = trayState, tooltip = "BigSend", onAction = { visible = true }, menu = {
        Item("Open BigSend", onClick = { visible = true })
        Item("Quit", onClick = ::exitApplication)
    })
    Window(onCloseRequest = { if (settings.minimizeToTray && (sender.ui.value.running || receiver.ui.value.running)) visible = false else exitApplication() },
        visible = visible, title = "BigSend", state = rememberWindowState(width = 900.dp, height = 760.dp)) {
        MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF1B5E9E))) { Surface(Modifier.fillMaxSize()) { App(settings, sender, receiver) } }
    }
}

private fun trayImage(): BufferedImage = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB).also { img ->
    val g = img.createGraphics(); g.color = java.awt.Color(0x1B, 0x5E, 0x9E); g.fillRoundRect(2, 2, 60, 60, 16, 16)
    g.color = java.awt.Color.WHITE; g.fillPolygon(intArrayOf(32, 16, 26, 26, 38, 38, 48), intArrayOf(12, 30, 30, 50, 50, 30, 30), 7); g.dispose()
}

@Composable
private fun App(settings: DesktopSettings, sender: DesktopSender, receiver: DesktopReceiver) {
    var tab by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab) {
            listOf("Send", "Receive", "Settings", "Help").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, fontSize = 16.sp) }) }
        }
        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            when (tab) { 0 -> SendTab(sender); 1 -> ReceiveTab(receiver, settings); 2 -> SettingsTab(settings); else -> HelpTab() }
        }
    }
}

private fun pickFiles(): List<File> {
    val d = FileDialog(null as Frame?, "Choose files to send", FileDialog.LOAD).apply { isMultipleMode = true; isVisible = true }
    return d.files?.toList() ?: emptyList()
}
private fun pickFolder(title: String): File? = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = title }.let { if (it.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) it.selectedFile else null }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SendTab(sender: DesktopSender) {
    val ui by sender.ui.collectAsState()
    var chosen by remember { mutableStateOf<List<File>>(emptyList()) }
    var hover by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Send files", fontSize = 24.sp)
        if (!ui.running && !ui.finished) {
            Box(Modifier.fillMaxWidth().height(140.dp).background(if (hover) Color(0xFFD6E8FA) else Color(0xFFF0F5FA))
                .dragAndDropTarget(shouldStartDragAndDrop = { true }, target = object : DragAndDropTarget {
                    override fun onEntered(event: DragAndDropEvent) { hover = true }
                    override fun onExited(event: DragAndDropEvent) { hover = false }
                    override fun onDrop(event: DragAndDropEvent): Boolean {
                        hover = false
                        val t = event.awtTransferable
                        if (!t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) return false
                        val files = (t.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>() ?: return false
                        chosen = chosen + files; return true
                    }
                }), contentAlignment = Alignment.Center) { Text("Drop files or a folder here", fontSize = 18.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { chosen = chosen + pickFiles() }) { Text("Choose files…") }
                OutlinedButton(onClick = { pickFolder("Choose a folder to send")?.let { chosen = chosen + it } }) { Text("Choose a folder…") }
                if (chosen.isNotEmpty()) TextButton(onClick = { chosen = emptyList() }) { Text("Clear") }
            }
            val (items, skipped) = remember(chosen) { Items.expand(chosen) }
            if (items.isNotEmpty()) {
                Text("${items.size} file(s), ${formatSize(items.sumOf { it.file.length() })}" + if (skipped > 0) " · $skipped skipped (empty, unreadable or unsafe names)" else "")
                Button(onClick = { sender.start(items) }) { Text("Show code and wait for the other device", fontSize = 16.sp) }
            }
        } else {
            Text(ui.step, fontSize = 18.sp)
            if (ui.code.isNotEmpty() && ui.checkCode == null && !ui.finished && ui.files.all { it.status == "Waiting" }) CodePanel(ui)
            ui.files.forEach { f -> FileRow(f) }
            ui.note?.let { Text(it) }
            ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = { sender.cancel(); chosen = emptyList() }) { Text(if (ui.finished) "Send more" else "Cancel") }
        }
    }
    ui.approval?.let { ap -> AlertDialog(onDismissRequest = {}, title = { Text("Allow this device?") },
        text = { Text("Check that the other device shows the same number:\n\n${ui.checkCode}", fontSize = 22.sp) },
        confirmButton = { Button(onClick = { sender.decide(true) }) { Text("Same number: allow") } },
        dismissButton = { OutlinedButton(onClick = { sender.decide(false) }) { Text("Not the same: refuse") } }) }
}

@Composable
private fun CodePanel(ui: SendUi) {
    Card(Modifier.fillMaxWidth()) { Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        val qr = remember(ui.qrText) { qrImage(ui.qrText) }
        Image(BitmapPainter(qr), "QR code for the other device to scan", Modifier.size(200.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("On the other device choose Receive and type this code, or scan the QR:")
            Text(ui.code, fontSize = 36.sp)
            Text("If it cannot find this computer, type this address: " + ui.ips.joinToString(" or ") { "$it:${ui.port}" }, fontSize = 14.sp)
        }
    } }
}

private fun qrImage(text: String) = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 400, 400).let { m ->
    BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB).also { img -> for (x in 0 until 400) for (y in 0 until 400) img.setRGB(x, y, if (m[x, y]) 0 else 0xFFFFFF) }.toComposeImageBitmap()
}

@Composable
private fun FileRow(f: FileState) {
    Column(Modifier.fillMaxWidth()) {
        Text("${f.name} · ${f.status}")
        LinearProgressIndicator(progress = { if (f.size == 0L) 0f else (f.done.toFloat() / f.size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ReceiveTab(receiver: DesktopReceiver, settings: DesktopSettings) {
    val ui by receiver.ui.collectAsState()
    var code by remember { mutableStateOf("") }; var addr by remember { mutableStateOf("") }; var showAddr by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Receive files", fontSize = 24.sp)
        if (!ui.running) {
            OutlinedTextField(code, { code = it }, label = { Text("Code from the sender (10 letters and digits)") }, singleLine = true, modifier = Modifier.width(420.dp))
            if (showAddr) OutlinedTextField(addr, { addr = it }, label = { Text("Address from the sender's screen, like 192.168.1.20:40123") }, singleLine = true, modifier = Modifier.width(520.dp))
            else TextButton(onClick = { showAddr = true }) { Text("It can't find the sender: type an address instead") }
            Button(onClick = { receiver.start(code, if (showAddr) addr else "") }, enabled = code.isNotBlank()) { Text("Connect and receive", fontSize = 16.sp) }
            Text("Files are saved in ${settings.receiveDir.path}", fontSize = 14.sp)
        } else Text(ui.step, fontSize = 18.sp)
        ui.checkCode?.let { Text("Check that the sender shows this number: $it", fontSize = 22.sp) }
        ui.files.forEach { FileRow(it) }
        ui.note?.let { Text(it) }
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (ui.running || ui.error != null || ui.files.isNotEmpty()) OutlinedButton(onClick = { receiver.cancel() }) { Text(if (ui.running) "Cancel" else "Done") }
    }
}

@Composable
private fun SettingsTab(settings: DesktopSettings) {
    var dir by remember { mutableStateOf(settings.receiveDir.path) }; var comp by remember { mutableStateOf(settings.compression) }; var tray by remember { mutableStateOf(settings.minimizeToTray) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Settings", fontSize = 24.sp)
        Text("Receive folder: $dir")
        OutlinedButton(onClick = { pickFolder("Choose the receive folder")?.let { settings.receiveDir = it; dir = it.path } }) { Text("Change folder…") }
        Row(verticalAlignment = Alignment.CenterVertically) { Switch(comp, { comp = it; settings.compression = it }); Spacer(Modifier.width(8.dp)); Text("Compress files when it saves time (text, documents)") }
        Row(verticalAlignment = Alignment.CenterVertically) { Switch(tray, { tray = it; settings.minimizeToTray = it }); Spacer(Modifier.width(8.dp)); Text("Keep running in the tray when I close the window during a transfer") }
        Text("Your data stays on this computer. No account, no ads, no tracking.", fontSize = 14.sp)
    }
}

@Composable
private fun HelpTab() {
    val exe = remember { ProcessHandle.current().info().command().orElse("C:\\Program Files\\BigSend\\BigSend.exe") }
    val cmd = "netsh advfirewall firewall add rule name=\"BigSend\" dir=in action=allow program=\"$exe\" enable=yes profile=private"
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Help", fontSize = 24.sp)
        Text("Windows firewall", fontSize = 18.sp)
        Text("The first time BigSend waits for a phone, Windows asks about the firewall. Tick \"Private networks\" and press Allow. If you pressed Cancel by mistake, open a Command Prompt as administrator and paste this:")
        SelectionContainer { Text(cmd, fontSize = 13.sp, modifier = Modifier.background(Color(0xFFF0F0F0)).padding(8.dp)) }
        Text("Phone and computer on the same Wi-Fi", fontSize = 18.sp)
        Text("Both must be on the same Wi-Fi or cable. Guest Wi-Fi and some routers block devices from talking to each other (\"client isolation\"). If the code is not found, type the address shown on the sender's screen, or use a hotspot below.")
        Text("Phone hotspot", fontSize = 18.sp)
        Text("Turn on the hotspot on the phone, join it from this computer, then send or receive as usual. Mobile data is not used for the transfer itself, only the phone's own hotspot link.")
        Text("Computer hotspot", fontSize = 18.sp)
        Text("Windows Settings > Network & internet > Mobile hotspot > On. Join it from the phone (the password is shown there), then use the code. The computer's address on that hotspot is usually 192.168.137.1.")
        Text("Very long folder paths", fontSize = 18.sp)
        Text("Windows can fail on paths longer than about 260 characters. BigSend shortens long file names to fit; choose a short receive folder such as C:\\BigSend if you send deeply nested folders.")
    }
}

private fun formatSize(b: Long): String = when { b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0); b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0); b >= 1024 -> "%.0f KB".format(b / 1024.0); else -> "$b B" }
