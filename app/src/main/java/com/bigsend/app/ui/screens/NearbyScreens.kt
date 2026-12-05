package com.bigsend.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.bigsend.app.R
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bigsend.app.nearby.Kind
import com.bigsend.app.pairing.PairingCode
import com.bigsend.app.ui.NearbyViewModel
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

fun nearbyPermissions(): List<String> =
    if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

/** Explains WHY before asking, and offers app settings if the user has blocked the permission. */
@Composable
fun PermissionGate(perms: List<String>, title: String, rationale: String, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    fun allGranted() = perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    var granted by remember { mutableStateOf(allGranted()) }
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = true; granted = allGranted()
    }
    if (granted) { content(); return }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Text(rationale)
            Button(onClick = { launcher.launch(perms.toTypedArray()) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.perm_allow)) }
            if (asked) {
                Text(stringResource(R.string.perm_blocked_hint), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.perm_open_settings)) }
            }
        }
    }
}

@Composable
private fun nearbyWhy() = stringResource(if (Build.VERSION.SDK_INT >= 33) R.string.perm_nearby_why_new else R.string.perm_nearby_why_old)

@Composable
fun NearbyHostPane(vm: NearbyViewModel, readyFiles: Int, waitingFiles: Int) {
    val s by vm.host.collectAsState()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.host_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            if (!s.running && !s.paired) {
                PermissionGate(nearbyPermissions(), stringResource(R.string.perm_nearby_title), nearbyWhy()) {
                    Button(onClick = vm::startHosting, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.host_show_code)) }
                }
                s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } else {
                Text(s.step)
                s.note?.let { Text(it, color = if (s.paired) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error) }
                s.qr?.let { Image(it.asImageBitmap(), stringResource(R.string.host_qr_description), Modifier.size(240.dp)) }
                if (s.code.isNotEmpty() && !s.paired) {
                    Text(PairingCode.display(s.code), style = MaterialTheme.typography.headlineMedium)
                    val i = s.info
                    if (i != null) {
                        Text(stringResource(when (i.kind) {
                            Kind.WIFI_DIRECT -> R.string.host_route_direct
                            Kind.HOTSPOT -> R.string.host_route_hotspot
                            Kind.LAN -> R.string.host_route_lan }), style = MaterialTheme.typography.bodySmall)
                        if (i.ssid != null) Text(stringResource(R.string.host_wifi_info, i.ssid.toString(), i.pass.toString()), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.host_address, i.ips.firstOrNull() ?: "?", s.port.toString()), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (s.paired) {
                    s.checkCode?.let { Text(stringResource(R.string.common_check_code_value, it)) }
                    Button(onClick = vm::sendQueued, enabled = readyFiles > 0, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(if (readyFiles > 0) LocalContext.current.resources.getQuantityString(R.plurals.host_send_files, readyFiles, readyFiles) else stringResource(R.string.host_send_choose_first))
                    }
                    s.slowHint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    SpeedTestRow(vm)
                    if (readyFiles == 0) Text(
                        if (waitingFiles > 0) stringResource(R.string.host_still_checking)
                        else stringResource(R.string.host_choose_hint),
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = vm::stopHosting, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (s.paired) stringResource(R.string.common_disconnect) else stringResource(R.string.common_cancel)) }
            }
        }
    }
    s.meteredWarning?.let { w ->
        AlertDialog(
            onDismissRequest = vm::dismissMetered,
            title = { Text(stringResource(R.string.metered_title)) },
            text = { Text(w) },
            confirmButton = { Button(onClick = vm::confirmMetered, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.metered_send_anyway)) } },
            dismissButton = { TextButton(onClick = vm::dismissMetered, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_not_now)) } },
        )
    }
    val approval = s.approval
    if (approval != null && s.checkCode != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.approve_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.common_check_code))
                    Text(s.checkCode!!, style = MaterialTheme.typography.displaySmall)
                    Text(stringResource(R.string.approve_warning))
                }
            },
            confirmButton = { Button(onClick = { vm.decide(true) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.approve_yes)) } },
            dismissButton = { TextButton(onClick = { vm.decide(false) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.approve_deny)) } },
        )
    }
}

@Composable
fun NearbyJoinPane(vm: NearbyViewModel) {
    val s by vm.join.collectAsState()
    var code by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (s.paired) {
            Text(stringResource(R.string.join_connected), style = MaterialTheme.typography.titleMedium)
            s.checkCode?.let { Text(stringResource(R.string.join_check_matches, it)) }
            s.note?.let { Text(it) }
            Text(stringResource(R.string.join_saved), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = vm::leave, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_disconnect)) }
            return@Column
        }
        if (s.busy) {
            Text(s.step)
            s.checkCode?.let {
                Text(stringResource(R.string.common_check_code)); Text(it, style = MaterialTheme.typography.displaySmall)
                Text(stringResource(R.string.join_sender_compares))
            }
            val connecting = stringResource(R.string.join_connecting_description)
            LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = connecting })
            OutlinedButton(onClick = vm::leave, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_cancel)) }
            return@Column
        }
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (scanning) {
            val scannerDesc = stringResource(R.string.join_scanner_description)
            PermissionGate(listOf(Manifest.permission.CAMERA) + nearbyPermissions(), stringResource(R.string.perm_camera_nearby_title),
                stringResource(R.string.perm_camera_why, nearbyWhy())) {
                QrScanner(Modifier.fillMaxWidth().height(300.dp).semantics { contentDescription = scannerDesc }) { text -> scanning = false; vm.joinWith(text) }
            }
            OutlinedButton(onClick = { scanning = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.join_close_camera)) }
        } else {
            Button(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.join_scan)) }
        }

        HorizontalDivider()
        OutlinedTextField(
            value = code, onValueChange = { code = it.filter { c -> c.isLetterOrDigit() || c == '-' }.take(11).uppercase() },
            label = { Text(stringResource(R.string.join_type_code)) }, singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = address, onValueChange = { address = it.take(25) },
            label = { Text(stringResource(R.string.join_address)) }, singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        Text(stringResource(R.string.join_hint), style = MaterialTheme.typography.bodySmall)
        Button(onClick = { vm.joinWith(code, address) }, enabled = code.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.join_button)) }
    }
}

/** CameraX preview + ZXing decode of the luminance plane (no Google Play services needed). One result, then stops reporting. */
@Composable
fun QrScanner(modifier: Modifier, onResult: (String) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val done = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { executor.shutdown() } }
    AndroidView(modifier = modifier, factory = { c ->
        PreviewView(c).also { pv ->
            val fut = ProcessCameraProvider.getInstance(c)
            fut.addListener({
                val provider = fut.get()
                val preview = Preview.Builder().build().also { it.surfaceProvider = pv.surfaceProvider }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                val reader = MultiFormatReader().apply {
                    setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true))
                }
                analysis.setAnalyzer(executor) { img -> decode(reader, img)?.let { t ->
                    if (done.compareAndSet(false, true)) pv.post { onResult(t) } } }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }, ContextCompat.getMainExecutor(c))
        }
    })
}

private fun decode(reader: MultiFormatReader, img: ImageProxy): String? = try {
    val plane = img.planes[0]; val w = img.width; val h = img.height; val stride = plane.rowStride
    val buf = plane.buffer; val data = ByteArray(w * h)
    for (row in 0 until h) { buf.position(row * stride); buf.get(data, row * w, w) }
    val src = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
    reader.decodeWithState(BinaryBitmap(HybridBinarizer(src))).text
} catch (e: NotFoundException) { null } catch (e: Exception) { null } finally { reader.reset(); img.close() }

@Composable
private fun SpeedTestRow(vm: NearbyViewModel) {
    val b by vm.bench.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { vm.runBenchmark(64) }, enabled = !b.running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(if (b.running) stringResource(R.string.speed_running) else stringResource(R.string.speed_start))
        }
        if (b.running) Text(b.progress, style = MaterialTheme.typography.bodySmall)
        b.result?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { com.bigsend.app.ui.BenchReport.shareIntent(ctx)?.let(ctx::startActivity) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_share_report)) }
                TextButton(onClick = vm::clearBench, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_hide)) }
            }
        }
    }
}
