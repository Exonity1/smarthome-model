package de.smarthome.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class ConnectionState { DISCONNECTED, SCANNING, CONNECTING, CONNECTED }

/**
 * Bluetooth-LE-Verbindung zum ESP32 ueber den Nordic UART Service.
 *
 * - [send] schickt einen Textbefehl (z. B. "LED:255,0,0").
 * - [lines] liefert jede Meldung des ESP32 als eigene Zeile.
 * - [events] liefert Statusmeldungen fuer die Anzeige (Suche, Verbunden, ...).
 *
 * Alle Bluetooth-Operationen laufen nacheinander auf dem Main-Thread,
 * weil Android immer nur eine GATT-Operation gleichzeitig erlaubt.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class SmartHomeBle(context: Context) {

    companion object {
        const val DEVICE_NAME = "SmartHome"
        val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val RX_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // App -> ESP32
        val TX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // ESP32 -> App
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val SCAN_TIMEOUT_MS = 15_000L
        private const val WRITE_TIMEOUT_MS = 1_500L
        private const val MTU = 185
    }

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 256)
    val lines: SharedFlow<String> = _lines.asSharedFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeBusy = false
    private var writeRetries = 0
    private val rxBuffer = StringBuilder()
    private var scanning = false

    val isBluetoothEnabled: Boolean
        get() = adapter?.isEnabled == true

    // ------------------------------------------------------------------
    //  Oeffentliche Funktionen
    // ------------------------------------------------------------------

    fun connect() {
        if (_state.value != ConnectionState.DISCONNECTED) return
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !isBluetoothEnabled) {
            event("Bluetooth ist ausgeschaltet")
            return
        }
        _state.value = ConnectionState.SCANNING
        event("Suche nach $DEVICE_NAME …")
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        scanner.startScan(null, settings, scanCallback)
        main.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
    }

    fun disconnect() {
        stopScan()
        val g = gatt
        reset()
        g?.disconnect()
        g?.close()
    }

    /** Befehl an den ESP32 senden. Befehle werden der Reihe nach verschickt. */
    fun send(command: String) {
        val data = (command + "\n").toByteArray(Charsets.UTF_8)
        main.post {
            writeQueue.addLast(data)
            pump()
        }
    }

    // ------------------------------------------------------------------
    //  Suche
    // ------------------------------------------------------------------

    private fun stopScan() {
        main.removeCallbacks(scanTimeout)
        if (scanning) {
            scanning = false
            try {
                adapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (_: Exception) {
            }
        }
    }

    private val scanTimeout = Runnable {
        if (_state.value == ConnectionState.SCANNING) {
            stopScan()
            _state.value = ConnectionState.DISCONNECTED
            event("$DEVICE_NAME nicht gefunden – ist der ESP32 eingeschaltet?")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord
            val name = record?.deviceName ?: result.device.name
            val hasService = record?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (name == DEVICE_NAME || hasService) {
                main.post {
                    if (scanning) {
                        stopScan()
                        connectTo(result.device)
                    }
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                main.removeCallbacks(scanTimeout)
                _state.value = ConnectionState.DISCONNECTED
                event("Suche fehlgeschlagen (Fehler $errorCode)")
            }
        }
    }

    // ------------------------------------------------------------------
    //  Verbindung
    // ------------------------------------------------------------------

    private fun connectTo(device: BluetoothDevice) {
        _state.value = ConnectionState.CONNECTING
        event("Verbinde mit $DEVICE_NAME …")
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun reset() {
        main.removeCallbacks(writeWatchdog)
        gatt = null
        rxChar = null
        writeQueue.clear()
        writeBusy = false
        writeRetries = 0
        rxBuffer.setLength(0)
        _state.value = ConnectionState.DISCONNECTED
    }

    private fun onReady() {
        if (_state.value == ConnectionState.CONNECTED) return
        _state.value = ConnectionState.CONNECTED
        event("Verbunden mit $DEVICE_NAME")
        send("STATUS")
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) {
                    g.close()
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    // Groessere Pakete erlauben, dann Dienste suchen
                    if (!g.requestMtu(MTU)) g.discoverServices()
                } else {
                    val warVerbunden = _state.value != ConnectionState.DISCONNECTED
                    reset()
                    g.close()
                    if (warVerbunden) event("Verbindung getrennt")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post { g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                val service = g.getService(SERVICE_UUID)
                val tx = service?.getCharacteristic(TX_UUID)
                rxChar = service?.getCharacteristic(RX_UUID)
                if (service == null || tx == null || rxChar == null) {
                    event("Gerät hat keinen SmartHome-Dienst")
                    disconnect()
                    return@post
                }
                g.setCharacteristicNotification(tx, true)
                val cccd = tx.getDescriptor(CCCD_UUID)
                if (cccd == null) {
                    onReady()
                    return@post
                }
                val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, value)
                } else {
                    cccd.value = value
                    g.writeDescriptor(cccd)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { onReady() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                main.removeCallbacks(writeWatchdog)
                writeBusy = false
                pump()
            }
        }

        // Android 13+
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleData(value)
        }

        // Android 12
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                c.value?.let { handleData(it) }
            }
        }
    }

    // ------------------------------------------------------------------
    //  Empfangen und Senden
    // ------------------------------------------------------------------

    /** Empfangene Bytes sammeln und an jedem Zeilenumbruch eine Meldung ausgeben. */
    private fun handleData(value: ByteArray) {
        val text = String(value, Charsets.UTF_8)
        main.post {
            rxBuffer.append(text)
            while (true) {
                val i = rxBuffer.indexOf("\n")
                if (i < 0) break
                val line = rxBuffer.substring(0, i).trim()
                rxBuffer.delete(0, i + 1)
                if (line.isNotEmpty()) _lines.tryEmit(line)
            }
            if (rxBuffer.length > 1024) rxBuffer.setLength(0)
        }
    }

    private val writeWatchdog = Runnable {
        // Keine Bestaetigung bekommen: naechsten Befehl trotzdem senden
        writeBusy = false
        pump()
    }

    private fun pump() {
        if (writeBusy || _state.value != ConnectionState.CONNECTED) return
        val g = gatt ?: return
        val c = rxChar ?: return
        val data = writeQueue.removeFirstOrNull() ?: return

        writeBusy = true
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = data
            g.writeCharacteristic(c)
        }

        if (ok) {
            writeRetries = 0
            main.postDelayed(writeWatchdog, WRITE_TIMEOUT_MS)
        } else {
            // Stack ist gerade beschaeftigt: kurz warten und erneut versuchen
            writeBusy = false
            if (writeRetries++ < 10) writeQueue.addFirst(data)
            else writeRetries = 0
            main.postDelayed({ pump() }, 50)
        }
    }

    private fun event(text: String) {
        _events.tryEmit(text)
    }
}
