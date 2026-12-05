package com.bigsend.app.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.Locale

private val Context.ds by preferencesDataStore("settings")

data class Settings(
    val wifiOnly: Boolean = false,
    val dataSaver: Boolean = false,
    val askBeforeMobile: Boolean = true,
    val lowEndMode: Boolean = false,
    val multipath: Boolean = false,
    val lossyVideo: Boolean = false, // always default OFF
    val codeExpiryMinutes: Int = 10,
    val autoUpdateCheck: Boolean = true,
    /** Smart compression (zstd / lossless JPEG XL). Off = every file is sent as-is. */
    val compressionAuto: Boolean = true,
    /** Chunks in flight at the start, 1..8. 0 = automatic: 3-4 depending on the kind of link. */
    val inFlight: Int = 0,
    val adaptive: Boolean = true,
    /** Re-read the saved file in the background after "done" and compare with the original hash. Off by default. */
    val deepVerify: Boolean = false,
    /** Where received files go: SaveTarget name (DOWNLOADS, GALLERY, FOLDER, APP). */
    val saveTarget: String = "DOWNLOADS",
    /** Folder the user picked (system folder picker URI) when saveTarget is FOLDER. */
    val saveFolderUri: String = "",
    /** Last measured MB/s per link type, "WIFI_5GHZ=22.5;HOTSPOT=6.1". Local only; used for estimates. */
    val linkSpeeds: String = "",
    /** First-run onboarding has been shown (finished or skipped). */
    val onboardingDone: Boolean = false,
) {
    fun speedFor(type: String): Double? = linkSpeeds.split(';').firstNotNullOfOrNull {
        it.split('=').takeIf { p -> p.size == 2 && p[0] == type }?.get(1)?.toDoubleOrNull()
    }
    fun withSpeed(type: String, mbps: Double): Settings {
        val m = linkSpeeds.split(';').mapNotNull { it.split('=').takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap().toMutableMap()
        m[type] = String.format(Locale.US, "%.2f", mbps)
        return copy(linkSpeeds = m.entries.joinToString(";") { "${it.key}=${it.value}" })
    }
}

class SettingsStore(private val context: Context) {
    private object K {
        val wifiOnly = booleanPreferencesKey("wifiOnly")
        val dataSaver = booleanPreferencesKey("dataSaver")
        val askMobile = booleanPreferencesKey("askBeforeMobile")
        val lowEnd = booleanPreferencesKey("lowEnd")
        val multipath = booleanPreferencesKey("multipath")
        val lossy = booleanPreferencesKey("lossyVideo")
        val expiry = intPreferencesKey("codeExpiryMinutes")
        val autoUpdate = booleanPreferencesKey("autoUpdateCheck")
        val compression = booleanPreferencesKey("compressionAuto")
        val inFlight = intPreferencesKey("inFlight")
        val adaptive = booleanPreferencesKey("adaptive")
        val deepVerify = booleanPreferencesKey("deepVerify")
        val saveTarget = stringPreferencesKey("saveTarget")
        val saveFolder = stringPreferencesKey("saveFolderUri")
        val speeds = stringPreferencesKey("linkSpeeds")
        val onboardingDone = booleanPreferencesKey("onboardingDone")
    }

    private fun read(p: Preferences) = Settings(
        wifiOnly = p[K.wifiOnly] ?: false,
        dataSaver = p[K.dataSaver] ?: false,
        askBeforeMobile = p[K.askMobile] ?: true,
        lowEndMode = p[K.lowEnd] ?: false,
        multipath = p[K.multipath] ?: false,
        lossyVideo = p[K.lossy] ?: false,
        codeExpiryMinutes = p[K.expiry] ?: 10,
        autoUpdateCheck = p[K.autoUpdate] ?: true,
        compressionAuto = p[K.compression] ?: true,
        inFlight = (p[K.inFlight] ?: 0).coerceIn(0, 8),
        adaptive = p[K.adaptive] ?: true,
        deepVerify = p[K.deepVerify] ?: false,
        saveTarget = p[K.saveTarget] ?: "DOWNLOADS",
        saveFolderUri = p[K.saveFolder] ?: "",
        linkSpeeds = p[K.speeds] ?: "",
        onboardingDone = p[K.onboardingDone] ?: false,
    )

    val flow: Flow<Settings> = context.ds.data.map(::read)

    suspend fun update(block: (Settings) -> Settings) {
        context.ds.edit { p ->
            val s = block(read(p))
            p[K.wifiOnly] = s.wifiOnly; p[K.dataSaver] = s.dataSaver; p[K.askMobile] = s.askBeforeMobile
            p[K.lowEnd] = s.lowEndMode; p[K.multipath] = s.multipath; p[K.lossy] = s.lossyVideo
            p[K.expiry] = s.codeExpiryMinutes; p[K.autoUpdate] = s.autoUpdateCheck
            p[K.compression] = s.compressionAuto; p[K.inFlight] = s.inFlight.coerceIn(0, 8); p[K.adaptive] = s.adaptive; p[K.deepVerify] = s.deepVerify; p[K.saveTarget] = s.saveTarget; p[K.saveFolder] = s.saveFolderUri; p[K.speeds] = s.linkSpeeds
            p[K.onboardingDone] = s.onboardingDone
        }
    }
}

fun formatBytes(b: Long): String {
    if (b < 1024) return "$b B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = b / 1024.0
    var i = 0
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return String.format(Locale.US, "%.1f %s", v, units[i])
}
