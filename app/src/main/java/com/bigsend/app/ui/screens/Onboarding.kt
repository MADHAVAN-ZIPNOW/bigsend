package com.bigsend.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bigsend.app.R

/** Pure helpers: which permissions BigSend asks for on a given Android version (so they can be unit-tested). */
object PermissionHelper {
    /** Android 13+ has a dedicated "Nearby devices" permission; older versions need Location for Wi-Fi Direct. */
    fun nearbyPermission(sdkInt: Int): String =
        if (sdkInt >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

    /** True on Android 12 and older, where the nearby step is really the Location permission. */
    fun nearbyIsLocation(sdkInt: Int): Boolean = sdkInt < 33

    /** Notifications are a runtime permission only from Android 13. */
    fun needsNotificationPermission(sdkInt: Int): Boolean = sdkInt >= 33

    /** Everything the onboarding asks for, in order: nearby (or location), camera, then notifications if needed. */
    fun needed(sdkInt: Int): List<String> = buildList {
        add(nearbyPermission(sdkInt))
        add(Manifest.permission.CAMERA)
        if (needsNotificationPermission(sdkInt)) add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private const val PAGES = 3
private val MinTouch = 48.dp

/** Three-page first-run flow. [onFinish] is called once, when the user finishes or skips. Never blocks the app. */
@Composable
fun Onboarding(onFinish: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    BackHandler(enabled = page > 0) { page-- }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ob_page_of, page + 1, PAGES), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onFinish, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_skip)) }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                when (page) {
                    0 -> PagePromise()
                    1 -> PageHowTo()
                    else -> PagePermissions()
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (page > 0) OutlinedButton(onClick = { page-- }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_back)) }
                Spacer(Modifier.weight(1f))
                if (page < PAGES - 1) Button(onClick = { page++ }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_next)) }
                else Button(onClick = onFinish, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_finish)) }
            }
        }
    }
}

@Composable
private fun Heading(text: String) =
    Text(text, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })

@Composable
private fun PagePromise() {
    Spacer(Modifier.height(16.dp))
    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
    Heading(stringResource(R.string.ob1_title))
    Text(stringResource(R.string.ob1_body), style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun PageHowTo() {
    Heading(stringResource(R.string.ob2_title))
    val steps = listOf(R.string.ob2_step1, R.string.ob2_step2, R.string.ob2_step3)
    steps.forEachIndexed { i, res ->
        val text = stringResource(res)
        val spoken = stringResource(R.string.ob_step_number, i + 1, text)
        // One merged, readable item per step; the visible number circle is not read separately.
        Row(
            Modifier.fillMaxWidth().heightIn(min = MinTouch).clearAndSetSemantics { contentDescription = spoken },
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Text("${i + 1}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
            }
            Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun PagePermissions() {
    val sdk = Build.VERSION.SDK_INT
    Heading(stringResource(R.string.ob3_title))
    Text(stringResource(R.string.ob3_intro))
    val isLocation = PermissionHelper.nearbyIsLocation(sdk)
    PermissionCard(
        perms = listOf(PermissionHelper.nearbyPermission(sdk)),
        title = if (isLocation) R.string.ob_location_title else R.string.ob_nearby_title,
        why = if (isLocation) R.string.ob_location_why else R.string.ob_nearby_why,
        whatFails = R.string.ob_denied_nearby,
    )
    PermissionCard(listOf(Manifest.permission.CAMERA), R.string.ob_camera_title, R.string.ob_camera_why, R.string.ob_denied_camera)
    if (PermissionHelper.needsNotificationPermission(sdk))
        PermissionCard(listOf(Manifest.permission.POST_NOTIFICATIONS), R.string.ob_notif_title, R.string.ob_notif_why, R.string.ob_denied_notif)
}

private enum class PermState { Idle, Granted, Skipped, Denied, Blocked }

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/** One permission explained BEFORE it is asked. Allow / Not now; on denial says what will not work; Open settings if blocked for good. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionCard(perms: List<String>, @StringRes title: Int, @StringRes why: Int, @StringRes whatFails: Int) {
    val ctx = LocalContext.current
    fun allGranted() = perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    var state by remember { mutableStateOf(if (allGranted()) PermState.Granted else PermState.Idle) }
    // The user may come back from the system settings screen: re-check.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && allGranted()) state = PermState.Granted
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        state = if (allGranted()) PermState.Granted else {
            val act = ctx.findActivity()
            // After a denial, "no rationale" means Android will not show the prompt again.
            val blocked = act != null && perms.any { p ->
                ContextCompat.checkSelfPermission(ctx, p) != PackageManager.PERMISSION_GRANTED &&
                    !ActivityCompat.shouldShowRequestPermissionRationale(act, p)
            }
            if (blocked) PermState.Blocked else PermState.Denied
        }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Text(stringResource(why))
            when (state) {
                PermState.Granted -> Text(stringResource(R.string.ob_granted), color = MaterialTheme.colorScheme.primary)
                PermState.Skipped -> Text(stringResource(R.string.ob_skipped), style = MaterialTheme.typography.bodySmall)
                PermState.Denied, PermState.Blocked -> {
                    Text(stringResource(whatFails), color = MaterialTheme.colorScheme.error)
                    if (state == PermState.Blocked) {
                        Text(stringResource(R.string.ob_blocked), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                        }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_open_settings)) }
                    }
                }
                PermState.Idle -> {}
            }
            if (state != PermState.Granted && state != PermState.Blocked) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { launcher.launch(perms.toTypedArray()) }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_allow)) }
                    if (state == PermState.Idle) TextButton(onClick = { state = PermState.Skipped }, modifier = Modifier.heightIn(min = MinTouch)) { Text(stringResource(R.string.ob_not_now)) }
                }
            }
        }
    }
}
