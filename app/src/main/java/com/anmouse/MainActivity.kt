package com.anmouse

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.anmouse.ui.AnMouseTheme
import com.anmouse.ui.SettingsScreen

data class DeviceItem(
    val name: String,
    val address: String,
    val bonded: Boolean,
    val rssi: Int? = null
)

class MainActivity : ComponentActivity() {

    private val settingsStore by lazy { SettingsStore(this) }
    private val uiPrefs by lazy { getSharedPreferences("an_mouse_ui", Context.MODE_PRIVATE) }

    private var adapter: BluetoothAdapter? = null
    private var receiverRegistered = false

    private var settings by mutableStateOf(MouseSettings())
    private var discovered by mutableStateOf<List<DeviceItem>>(emptyList())
    private var bonded by mutableStateOf<List<DeviceItem>>(emptyList())
    private var isDiscovering by mutableStateOf(false)
    private var hasPermissions by mutableStateOf(false)
    private var permissionDenied by mutableStateOf(false)
    private var scanMessage by mutableStateOf<String?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissions()
        if (hasPermissions) {
            permissionDenied = false
            refreshBonded()
            HidController.ensureRegistered()
        } else {
            permissionDenied = true
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshAfterBluetoothChange()
    }

    private val discoverableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_CANCELED) {
            scanMessage = "Телефон виден для ПК 2 минуты. Найдите его в Bluetooth на компьютере и подключите."
        } else {
            scanMessage = "Телефон не стал видимым. Попробуйте ещё раз."
        }
    }

    private val scanReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> isDiscovering = true
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> isDiscovering = false
                BluetoothDevice.ACTION_FOUND -> {
                    if (!hasPermissions) return
                    val device = IntentCompat.getParcelableExtra(
                        intent,
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java
                    ) ?: return
                    val rawName = try {
                        device.name
                    } catch (_: Throwable) {
                        null
                    }
                    val name = rawName?.takeIf { it.isNotBlank() } ?: return
                    val rssiRaw = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    val item = DeviceItem(
                        name = name,
                        address = device.address,
                        bonded = device.bondState == BluetoothDevice.BOND_BONDED,
                        rssi = rssiRaw.takeIf { it != Short.MIN_VALUE.toInt() }
                    )
                    discovered = (discovered.filterNot { it.address == item.address } + item)
                        .sortedByDescending { it.rssi ?: Int.MIN_VALUE }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> refreshBonded()
                BluetoothAdapter.ACTION_STATE_CHANGED -> refreshAfterBluetoothChange()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HidController.init(applicationContext)
        adapter = getSystemService(BluetoothManager::class.java)?.adapter
        settings = settingsStore.load()

        refreshPermissions()
        if (hasPermissions) {
            refreshBonded()
            HidController.ensureRegistered()
        }

        setContent {
            AnMouseTheme {
                SettingsScreen(
                    settings = settings,
                    onSettingsChange = { updated ->
                        settings = updated
                        settingsStore.save(updated)
                    },
                    hidState = HidController.state,
                    hasPermissions = hasPermissions,
                    permissionDenied = permissionDenied,
                    bondedDevices = bonded,
                    discoveredDevices = discovered,
                    isDiscovering = isDiscovering,
                    scanMessage = scanMessage,
                    onRequestPermissions = { requestBluetoothPermissions() },
                    onOpenAppSettings = { openAppSettings() },
                    onEnableBluetooth = { requestEnableBluetooth() },
                    onToggleScan = { toggleScan() },
                    onMakeDiscoverable = { makeDiscoverable() },
                    onConnect = { item -> connectTo(item) },
                    onDisconnect = {
                        scanMessage = null
                        HidController.disconnect()
                    },
                    onRetryHid = { HidController.retryRegistration() },
                    onTransportChange = { mode ->
                        if (isDiscovering) stopScan()
                        scanMessage = null
                        HidController.setTransport(mode)
                    },
                    onStart = {
                        if (HidController.state.isConnected) {
                            startActivity(Intent(this, TouchpadActivity::class.java))
                        }
                    }
                )
            }
        }

        // Ask once on the very first launch and once more after an update that
        // needs a new permission (BLUETOOTH_ADVERTISE for BLE HID); afterwards
        // the card's button is used.
        window.decorView.post {
            val askedBefore = uiPrefs.getBoolean(KEY_ASKED_PERMISSIONS, false)
            val needsAdvertise = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) !=
                PackageManager.PERMISSION_GRANTED
            val shouldAskAdvertise = needsAdvertise && !uiPrefs.getBoolean(KEY_ASKED_ADVERTISE, false)
            if (!hasPermissions && (!askedBefore || shouldAskAdvertise)) {
                uiPrefs.edit()
                    .putBoolean(KEY_ASKED_PERMISSIONS, true)
                    .putBoolean(KEY_ASKED_ADVERTISE, true)
                    .apply()
                requestBluetoothPermissions()
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onStart() {
        super.onStart()
        registerScanReceiver()
        refreshPermissions()
        if (hasPermissions) {
            refreshBonded()
            HidController.ensureRegistered()
        }
        if (isDiscovering && adapter?.isDiscovering != true) {
            isDiscovering = false
        }
    }

    override fun onStop() {
        if (isDiscovering) {
            stopScan()
        }
        unregisterScanReceiver()
        super.onStop()
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun refreshPermissions() {
        hasPermissions = requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBluetoothPermissions() {
        refreshPermissions()
        if (hasPermissions) {
            permissionDenied = false
            refreshBonded()
            HidController.ensureRegistered()
            return
        }
        try {
            permissionLauncher.launch(requiredPermissions())
        } catch (_: Throwable) {
            permissionDenied = true
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        } catch (_: Throwable) {
            scanMessage = "Не удалось открыть настройки приложения"
        }
    }

    private fun requestEnableBluetooth() {
        try {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: Throwable) {
            scanMessage = "Не удалось открыть системный запрос Bluetooth"
        }
    }

    private fun makeDiscoverable() {
        if (!hasPermissions) {
            requestBluetoothPermissions()
            return
        }
        if (HidController.state.bluetoothEnabled != true) {
            scanMessage = "Сначала включите Bluetooth"
            return
        }
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
        }
        try {
            discoverableLauncher.launch(intent)
        } catch (_: Throwable) {
            scanMessage = "Не удалось сделать телефон видимым"
        }
    }

    private fun refreshAfterBluetoothChange() {
        if (HidController.state.bluetoothEnabled) {
            if (hasPermissions) {
                refreshBonded()
                HidController.ensureRegistered()
            }
        } else {
            discovered = emptyList()
            isDiscovering = false
            scanMessage = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBonded() {
        if (!hasPermissions) {
            bonded = emptyList()
            return
        }
        val devices = try {
            adapter?.bondedDevices
        } catch (_: Throwable) {
            null
        }
        bonded = devices.orEmpty()
            .map { device ->
                DeviceItem(
                    name = HidController.safeDeviceName(device),
                    address = device.address,
                    bonded = true
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    @SuppressLint("MissingPermission")
    private fun toggleScan() {
        if (isDiscovering) {
            stopScan()
            return
        }
        if (!hasPermissions) {
            requestBluetoothPermissions()
            return
        }
        if (!HidController.state.bluetoothEnabled) {
            scanMessage = "Сначала включите Bluetooth"
            return
        }
        val btAdapter = adapter
        if (btAdapter == null) {
            scanMessage = "Bluetooth недоступен на этом устройстве"
            return
        }
        discovered = emptyList()
        scanMessage = null
        try {
            if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
            val started = btAdapter.startDiscovery()
            isDiscovering = started
            if (!started) {
                scanMessage = "Не удалось запустить поиск. Проверьте, что Bluetooth включён, и попробуйте снова."
            }
        } catch (_: SecurityException) {
            isDiscovering = false
            scanMessage = "Нет разрешения на поиск Bluetooth-устройств"
        } catch (_: Throwable) {
            isDiscovering = false
            scanMessage = "Не удалось запустить поиск устройств"
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        try {
            if (adapter?.isDiscovering == true) {
                adapter?.cancelDiscovery()
            }
        } catch (_: Throwable) {
            // Discovery may already be stopped.
        }
        isDiscovering = false
    }

    private fun connectTo(item: DeviceItem) {
        if (!hasPermissions) {
            requestBluetoothPermissions()
            return
        }
        if (!HidController.state.bluetoothEnabled) {
            requestEnableBluetooth()
            return
        }
        stopScan()
        scanMessage = null
        permissionDenied = false
        val device = try {
            adapter?.getRemoteDevice(item.address)
        } catch (_: Throwable) {
            null
        }
        if (device == null) {
            scanMessage = "Не удалось открыть устройство «${item.name}». Запустите поиск заново."
            return
        }
        HidController.connect(device)
    }

    private fun registerScanReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, scanReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
    }

    private fun unregisterScanReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(scanReceiver)
        } catch (_: Throwable) {
            // Already unregistered by the framework.
        }
        receiverRegistered = false
    }

    companion object {
        private const val KEY_ASKED_PERMISSIONS = "asked_bt_permissions"
        private const val KEY_ASKED_ADVERTISE = "asked_bt_advertise"
    }
}
