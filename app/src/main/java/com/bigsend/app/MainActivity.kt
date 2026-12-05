package com.bigsend.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.bigsend.app.ui.AppRoot
import com.bigsend.app.ui.theme.BigSendTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReport.pending(this)?.let { showCrash(it); return }
        enableEdgeToEdge()
        setContent { BigSendTheme { AppRoot() } }
        if (savedInstanceState == null) handleShare(intent)
    }

    /** Plain views on purpose (no Compose): shows what crashed last time so it can be sent to the developer. */
    private fun showCrash(text: String) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val msg = android.widget.TextView(this).apply { this.text = text; textSize = 12f; setTextIsSelectable(true); setPadding(pad, pad, pad, pad) }
        val title = android.widget.TextView(this).apply { this.text = "BigSend closed unexpectedly last time. Please send a screenshot of this to the developer."; textSize = 16f; setPadding(pad, pad * 2, pad, 0) }
        val retry = android.widget.Button(this).apply { this.text = "Clear and try again"; setOnClickListener { CrashReport.clear(this@MainActivity); recreate() } }
        val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; addView(title); addView(retry); addView(msg) }
        setContentView(android.widget.ScrollView(this).apply { addView(col) })
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent); handleShare(intent)
    }

    private val appVm: com.bigsend.app.ui.AppViewModel by lazy { androidx.lifecycle.ViewModelProvider(this)[com.bigsend.app.ui.AppViewModel::class.java] }

    /** "Share → BigSend" from another app: queue the files like the picker does. */
    private fun handleShare(i: android.content.Intent?) {
        val uris = ShareIntents.uris(i)
        if (uris.isNotEmpty()) appVm.enqueue(uris)
    }
}
