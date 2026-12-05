package com.bigsend.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.bigsend.app.BuildConfig
import com.bigsend.app.R

/** The "new version" popup. Shows over any screen as soon as an update is found. */
@Composable
fun UpdateDialog(vm: UpdateViewModel) {
    val s by vm.state.collectAsState()
    val info = s.available ?: return
    if (s.dismissed && s.progress == null) return
    val busy = s.progress != null
    AlertDialog(
        onDismissRequest = { if (!busy) vm.later() },
        title = { Text(stringResource(R.string.update_title)) },
        text = {
            Column {
                Text(stringResource(R.string.update_ready, info.versionName.ifEmpty { "#" + info.versionCode }, BuildConfig.VERSION_NAME))
                if (info.notes.isNotBlank()) Text(info.notes, Modifier.padding(top = 8.dp))
                if (busy) {
                    Text(stringResource(R.string.update_downloading), Modifier.padding(top = 8.dp))
                    val pct = ((s.progress ?: 0f) * 100).toInt().coerceIn(0, 100)
                    val desc = stringResource(R.string.update_downloading_description, pct)
                    LinearProgressIndicator(progress = { s.progress ?: 0f }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = desc })
                }
                s.message?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
                Text(stringResource(R.string.update_kept), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(onClick = vm::updateNow, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (s.message != null) stringResource(R.string.update_try_again) else stringResource(R.string.update_now))
            }
        },
        dismissButton = { if (!busy) TextButton(onClick = vm::later, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.update_later)) } },
    )
}
