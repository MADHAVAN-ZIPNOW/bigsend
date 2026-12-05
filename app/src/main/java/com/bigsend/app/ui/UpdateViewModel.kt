package com.bigsend.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bigsend.app.BuildConfig
import com.bigsend.app.data.SettingsStore
import com.bigsend.app.update.UpdateInfo
import com.bigsend.app.update.Updater
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UpdateUi(
    val checking: Boolean = false, val available: UpdateInfo? = null, val dismissed: Boolean = false,
    val progress: Float? = null, val message: String? = null,
)

class UpdateViewModel(app: Application) : AndroidViewModel(app) {
    val state = MutableStateFlow(UpdateUi())
    private val settings = SettingsStore(app)
    private var job: Job? = null
    val enabled get() = BuildConfig.UPDATE_URL.isNotEmpty()

    init {
        viewModelScope.launch { if (enabled && settings.flow.first().autoUpdateCheck) check(manual = false) }
    }

    /** [manual] = the user tapped "Check for updates", so say "up to date" / errors out loud. */
    fun check(manual: Boolean) {
        if (!enabled) { if (manual) state.update { it.copy(message = "Updates aren't set up in this build.") }; return }
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            state.update { it.copy(checking = true, message = null) }
            try {
                val info = Updater.check(BuildConfig.UPDATE_URL, BuildConfig.VERSION_CODE)
                state.update { it.copy(checking = false, available = info, dismissed = false,
                    message = if (manual && info == null) "You have the latest version (${BuildConfig.VERSION_NAME})." else null) }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                state.update { it.copy(checking = false, message = if (manual) "Couldn't check for updates. Are you online?" else null) }
            }
        }
    }

    fun later() = state.update { it.copy(dismissed = true) }

    fun updateNow() {
        val info = state.value.available ?: return
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            state.update { it.copy(progress = 0f, message = null) }
            try {
                val apk = Updater.download(getApplication(), info) { done, total ->
                    state.update { it.copy(progress = if (total > 0) done.toFloat() / total else 0f) }
                }
                state.update { it.copy(progress = null) }
                Updater.install(getApplication(), apk)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                state.update { it.copy(progress = null, message = e.message ?: "The update failed. Try again.") }
            }
        }
    }
}
