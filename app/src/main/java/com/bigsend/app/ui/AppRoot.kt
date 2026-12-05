package com.bigsend.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.*
import com.bigsend.app.R
import com.bigsend.app.data.SettingsStore
import com.bigsend.app.ui.screens.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class Dest(val route: String, @StringRes val label: Int, val icon: ImageVector) {
    Send("send", R.string.nav_send, Icons.Default.Upload),
    Receive("receive", R.string.nav_receive, Icons.Default.Download),
    Progress("progress", R.string.nav_progress, Icons.Default.Sync),
    History("history", R.string.nav_history, Icons.Default.History),
    Settings("settings", R.string.nav_settings, Icons.Default.Settings),
}

@Composable
fun AppRoot(vm: AppViewModel = viewModel(), nearby: NearbyViewModel = viewModel(), updates: UpdateViewModel = viewModel()) {
    // null = the saved setting has not been read yet (avoids flashing the onboarding for people who already saw it).
    val appCtx = LocalContext.current.applicationContext
    val store = remember { SettingsStore(appCtx) }
    val onboardingDone by remember { store.flow.map<_, Boolean?> { it.onboardingDone } }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    when (onboardingDone) {
        null -> Box(Modifier.fillMaxSize())
        false -> Onboarding(onFinish = { scope.launch { store.update { it.copy(onboardingDone = true) } } })
        true -> MainScaffold(vm, nearby, updates)
    }
}

@Composable
private fun MainScaffold(vm: AppViewModel, nearby: NearbyViewModel, updates: UpdateViewModel) {
    val nav = rememberNavController()
    UpdateDialog(updates)
    val backStack by nav.currentBackStackEntryAsState()
    val current = backStack?.destination?.route
    Scaffold(
        bottomBar = {
            NavigationBar {
                Dest.entries.forEach { d ->
                    NavigationBarItem(
                        selected = current == d.route,
                        onClick = {
                            nav.navigate(d.route) {
                                popUpTo(nav.graph.startDestinationId) { saveState = true }
                                launchSingleTop = true; restoreState = true
                            }
                        },
                        // The label sits right next to the icon, so the icon itself is decorative.
                        icon = { Icon(d.icon, contentDescription = null) }, label = { Text(stringResource(d.label)) }
                    )
                }
            }
        }
    ) { pad ->
        NavHost(nav, startDestination = Dest.Send.route, modifier = Modifier.padding(pad)) {
            composable(Dest.Send.route) { SendScreen(vm, nearby) { nav.navigate(Dest.Progress.route) } }
            composable(Dest.Receive.route) { ReceiveScreen(nearby) }
            composable(Dest.Progress.route) { ProgressScreen(vm) }
            composable(Dest.History.route) { HistoryScreen(vm) }
            composable(Dest.Settings.route) { SettingsScreen(vm, updates) }
        }
    }
}
