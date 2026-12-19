package app.remotetv.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.remotetv.android.RemoteTvApp

enum class Screen { REMOTE, SETUP, SETTINGS }

class MainActivity : ComponentActivity() {
    private val vm: RemoteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Start saved-session connection at earliest activity entry, before Compose initializes.
        (application as RemoteTvApp).holder.startSavedInBackground("activity_create")
        setContent { RemoteTheme { App(vm) } }
    }

    // Foreground recovery + AI keepalive policy; in the background nothing is sent.
    override fun onStart() {
        super.onStart()
        (application as RemoteTvApp).holder.onForeground()
    }

    override fun onStop() {
        (application as RemoteTvApp).holder.onBackground()
        super.onStop()
    }
}

@Composable
fun RemoteTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    MaterialTheme(colorScheme = scheme ?: darkColorScheme(), content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: RemoteViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(if (settings.tvHost.isNullOrBlank()) Screen.SETUP else Screen.REMOTE) }
    BackHandler(enabled = screen != Screen.REMOTE) { screen = Screen.REMOTE }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(when (screen) { Screen.REMOTE -> "Remote TV"; Screen.SETUP -> "Pairing"; Screen.SETTINGS -> "Settings" }) },
                navigationIcon = {
                    if (screen != Screen.REMOTE) IconButton(onClick = { screen = Screen.REMOTE }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to remote")
                    }
                },
                actions = {
                    if (screen == Screen.REMOTE) {
                        IconButton(onClick = { screen = Screen.SETUP }) { Icon(Icons.Filled.Link, contentDescription = "Pairing") }
                        IconButton(onClick = { screen = Screen.SETTINGS }) { Icon(Icons.Filled.Settings, contentDescription = "Settings") }
                    }
                },
            )
        },
    ) { pad ->
        val m = Modifier.padding(pad)
        when (screen) {
            Screen.REMOTE -> RemoteScreen(
                vm = vm,
                modifier = m,
                onOpenSetup = { screen = Screen.SETUP },
                onOpenSettings = { screen = Screen.SETTINGS },
            )
            Screen.SETUP -> SetupScreen(vm, m, onDone = { screen = Screen.REMOTE })
            Screen.SETTINGS -> SettingsScreen(vm, m)
        }
    }
}
