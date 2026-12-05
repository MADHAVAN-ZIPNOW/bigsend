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
        enableEdgeToEdge()
        setContent { BigSendTheme { AppRoot() } }
        if (savedInstanceState == null) handleShare(intent)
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
