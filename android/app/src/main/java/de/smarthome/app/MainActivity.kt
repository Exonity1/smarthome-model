@file:OptIn(ExperimentalLayoutApi::class)

package de.smarthome.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import de.smarthome.app.ai.AssistantViewModel
import de.smarthome.app.ui.AssistantScreen
import de.smarthome.app.ui.SmartHomeScreen
import de.smarthome.app.ui.SmartHomeTheme

class MainActivity : ComponentActivity() {

    private val blePermissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SmartHomeTheme {
                val vm: SmartHomeViewModel = viewModel()
                val assistant: AssistantViewModel = viewModel(
                    factory = viewModelFactory { initializer { AssistantViewModel(application, vm) } }
                )
                val context = LocalContext.current

                fun hasPermissions() = blePermissions.all {
                    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
                }

                // Bluetooth einschalten lassen
                val enableBluetooth = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) {
                    if (vm.ble.isBluetoothEnabled) vm.connect()
                }

                // Berechtigungen abfragen
                val requestPermissions = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { result ->
                    if (result.values.all { it }) {
                        if (vm.ble.isBluetoothEnabled) vm.connect()
                        else enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    }
                }

                val connect: () -> Unit = {
                    when {
                        !hasPermissions() -> requestPermissions.launch(blePermissions)
                        !vm.ble.isBluetoothEnabled ->
                            enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                        else -> vm.connect()
                    }
                }

                // Beim Start automatisch verbinden
                LaunchedEffect(Unit) { connect() }

                // 0 = Steuerung (Handbedienung), 1 = Assistent (KI)
                var tab by rememberSaveable { mutableIntStateOf(0) }

                Scaffold(
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = {
                        // Leiste ausblenden, solange die Tastatur offen ist
                        if (!WindowInsets.isImeVisible) {
                            NavigationBar {
                                NavigationBarItem(
                                    selected = tab == 0,
                                    onClick = { tab = 0 },
                                    icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                                    label = { Text("Steuerung") },
                                )
                                NavigationBarItem(
                                    selected = tab == 1,
                                    onClick = { tab = 1 },
                                    icon = { Icon(Icons.Filled.Face, contentDescription = null) },
                                    label = { Text("Assistent") },
                                )
                            }
                        }
                    },
                ) { p ->
                    Box(Modifier.padding(p).consumeWindowInsets(p)) {
                        when (tab) {
                            0 -> SmartHomeScreen(vm = vm, onConnect = connect)
                            else -> {
                                val aState by assistant.state.collectAsStateWithLifecycle()
                                val home by vm.ui.collectAsStateWithLifecycle()
                                AssistantScreen(
                                    state = aState,
                                    home = home,
                                    onSend = assistant::send,
                                    onStop = assistant::stop,
                                    onNewChat = assistant::newChat,
                                    onConnect = connect,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
