package com.anmouse.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.anmouse.DeviceItem
import com.anmouse.HidController
import com.anmouse.MouseSettings

@Preview(
    name = "Setup",
    showBackground = true,
    widthDp = 412,
    heightDp = 915,
    backgroundColor = 0xFF070A0E
)
@Composable
fun SettingsSetupPreview() {
    AnMouseTheme {
        SettingsScreen(
            settings = MouseSettings(),
            onSettingsChange = {},
            hidState = HidController.State(
                initialized = true,
                bluetoothEnabled = true,
                registered = true,
                connectionState = android.bluetooth.BluetoothHidDevice.STATE_DISCONNECTED,
                transport = HidController.TRANSPORT_AUTO,
                activeTransport = HidController.TRANSPORT_CLASSIC,
                diagnostics = SAMPLE_DIAGNOSTICS
            ),
            hasPermissions = true,
            permissionDenied = false,
            bondedDevices = listOf(
                DeviceItem("DESKTOP-4F2K9A", "00:1A:7D:DA:71:13", bonded = true),
                DeviceItem("HOME-PC", "A4:5E:60:1B:22:90", bonded = true)
            ),
            discoveredDevices = listOf(
                DeviceItem("LAPTOP-7Q2M", "8C:85:90:44:1F:02", bonded = false, rssi = -57)
            ),
            isDiscovering = false,
            scanMessage = null,
            onRequestPermissions = {},
            onOpenAppSettings = {},
            onEnableBluetooth = {},
            onToggleScan = {},
            onMakeDiscoverable = {},
            onConnect = {},
            onDisconnect = {},
            onRetryHid = {},
            onTransportChange = {},
            onStart = {}
        )
    }
}

@Preview(
    name = "Connected",
    showBackground = true,
    widthDp = 412,
    heightDp = 915,
    backgroundColor = 0xFF070A0E
)
@Composable
fun SettingsConnectedPreview() {
    AnMouseTheme {
        SettingsScreen(
            settings = MouseSettings(
                sensitivity = 1.6f,
                dynamics = 1.0f,
                rippleEnabled = true,
                trailEnabled = true,
                backgroundColor = 0xFF0F3D5E.toInt()
            ),
            onSettingsChange = {},
            hidState = HidController.State(
                initialized = true,
                bluetoothEnabled = true,
                registered = true,
                connectionState = android.bluetooth.BluetoothHidDevice.STATE_CONNECTED,
                deviceName = "DESKTOP-4F2K9A",
                deviceAddress = "00:1A:7D:DA:71:13",
                transport = HidController.TRANSPORT_AUTO,
                activeTransport = HidController.TRANSPORT_CLASSIC,
                diagnostics = SAMPLE_DIAGNOSTICS
            ),
            hasPermissions = true,
            permissionDenied = false,
            bondedDevices = emptyList(),
            discoveredDevices = emptyList(),
            isDiscovering = false,
            scanMessage = null,
            onRequestPermissions = {},
            onOpenAppSettings = {},
            onEnableBluetooth = {},
            onToggleScan = {},
            onMakeDiscoverable = {},
            onConnect = {},
            onDisconnect = {},
            onRetryHid = {},
            onTransportChange = {},
            onStart = {}
        )
    }
}

@Preview(
    name = "BLE fallback",
    showBackground = true,
    widthDp = 412,
    heightDp = 1180,
    backgroundColor = 0xFF070A0E
)
@Composable
fun SettingsBleFallbackPreview() {
    AnMouseTheme {
        SettingsScreen(
            settings = MouseSettings(),
            onSettingsChange = {},
            hidState = HidController.State(
                initialized = true,
                bluetoothEnabled = true,
                registered = true,
                connectionState = android.bluetooth.BluetoothHidDevice.STATE_DISCONNECTED,
                transport = HidController.TRANSPORT_AUTO,
                activeTransport = HidController.TRANSPORT_BLE,
                waitingForHost = true,
                notice = "Классический HID недоступен на этом телефоне — включён BLE HID.",
                diagnostics = SAMPLE_BLE_DIAGNOSTICS
            ),
            hasPermissions = true,
            permissionDenied = false,
            bondedDevices = emptyList(),
            discoveredDevices = emptyList(),
            isDiscovering = false,
            scanMessage = null,
            onRequestPermissions = {},
            onOpenAppSettings = {},
            onEnableBluetooth = {},
            onToggleScan = {},
            onMakeDiscoverable = {},
            onConnect = {},
            onDisconnect = {},
            onRetryHid = {},
            onTransportChange = {},
            onStart = {},
            initiallyShowDiagnostics = true
        )
    }
}

@Preview(
    name = "BLE error",
    showBackground = true,
    widthDp = 412,
    heightDp = 1000,
    backgroundColor = 0xFF070A0E
)
@Composable
fun SettingsBleErrorPreview() {
    AnMouseTheme {
        SettingsScreen(
            settings = MouseSettings(),
            onSettingsChange = {},
            hidState = HidController.State(
                initialized = true,
                bluetoothEnabled = true,
                registered = false,
                connectionState = android.bluetooth.BluetoothHidDevice.STATE_DISCONNECTED,
                transport = HidController.TRANSPORT_BLE,
                activeTransport = HidController.TRANSPORT_BLE,
                error = "Не удалось включить BLE HID-режим: телефон не поддерживает BLE-рекламу",
                diagnostics = SAMPLE_BLE_DIAGNOSTICS
            ),
            hasPermissions = true,
            permissionDenied = false,
            bondedDevices = emptyList(),
            discoveredDevices = emptyList(),
            isDiscovering = false,
            scanMessage = null,
            onRequestPermissions = {},
            onOpenAppSettings = {},
            onEnableBluetooth = {},
            onToggleScan = {},
            onMakeDiscoverable = {},
            onConnect = {},
            onDisconnect = {},
            onRetryHid = {},
            onTransportChange = {},
            onStart = {},
            initiallyShowDiagnostics = true
        )
    }
}

@Preview(
    name = "BLE connected",
    showBackground = true,
    widthDp = 412,
    heightDp = 915,
    backgroundColor = 0xFF070A0E
)
@Composable
fun SettingsBleConnectedPreview() {
    AnMouseTheme {
        SettingsScreen(
            settings = MouseSettings(),
            onSettingsChange = {},
            hidState = HidController.State(
                initialized = true,
                bluetoothEnabled = true,
                registered = true,
                connectionState = android.bluetooth.BluetoothHidDevice.STATE_CONNECTED,
                deviceName = "DESKTOP-4F2K9A",
                deviceAddress = "00:1A:7D:DA:71:13",
                transport = HidController.TRANSPORT_BLE,
                activeTransport = HidController.TRANSPORT_BLE,
                diagnostics = SAMPLE_BLE_DIAGNOSTICS
            ),
            hasPermissions = true,
            permissionDenied = false,
            bondedDevices = emptyList(),
            discoveredDevices = emptyList(),
            isDiscovering = false,
            scanMessage = null,
            onRequestPermissions = {},
            onOpenAppSettings = {},
            onEnableBluetooth = {},
            onToggleScan = {},
            onMakeDiscoverable = {},
            onConnect = {},
            onDisconnect = {},
            onRetryHid = {},
            onTransportChange = {},
            onStart = {}
        )
    }
}

@Preview(
    name = "Full",
    showBackground = true,
    widthDp = 412,
    heightDp = 2320,
    backgroundColor = 0xFF070A0E
)
@Composable
fun SettingsFullPreview() {
    AnMouseTheme {
        SettingsScreen(
            settings = MouseSettings(
                sensitivity = 1.45f,
                dynamics = 0.95f,
                haptic = true,
                invertScroll = true,
                rippleEnabled = true,
                rippleScale = 1.15f,
                trailEnabled = true,
                trailLength = 0.42f,
                backgroundColor = 0xFF1E1B4B.toInt(),
                effectColorMode = MouseSettings.EFFECT_ACCENT
            ),
            onSettingsChange = {},
            hidState = HidController.State(
                initialized = true,
                bluetoothEnabled = true,
                registered = true,
                connectionState = android.bluetooth.BluetoothHidDevice.STATE_CONNECTED,
                deviceName = "DESKTOP-4F2K9A",
                deviceAddress = "00:1A:7D:DA:71:13",
                transport = HidController.TRANSPORT_AUTO,
                activeTransport = HidController.TRANSPORT_CLASSIC,
                diagnostics = SAMPLE_DIAGNOSTICS
            ),
            hasPermissions = true,
            permissionDenied = false,
            bondedDevices = emptyList(),
            discoveredDevices = emptyList(),
            isDiscovering = false,
            scanMessage = null,
            onRequestPermissions = {},
            onOpenAppSettings = {},
            onEnableBluetooth = {},
            onToggleScan = {},
            onMakeDiscoverable = {},
            onConnect = {},
            onDisconnect = {},
            onRetryHid = {},
            onTransportChange = {},
            onStart = {}
        )
    }
}

private const val SAMPLE_DIAGNOSTICS =
    "mode: auto (active: classic)\n" +
        "phone: Xiaomi rain, Android 13 (SDK 33)\n" +
        "— classic —\n" +
        "classic: attempt 1/2 (combo/3btn)\n" +
        "classic: registerApp=true (combo/3btn), waiting for callback\n" +
        "classic: registered (combo/3btn)\n" +
        "classic: connected to 71:13"

private const val SAMPLE_BLE_DIAGNOSTICS =
    "mode: auto (active: ble)\n" +
        "phone: samsung SM-A266B, Android 16 (SDK 36)\n" +
        "— classic —\n" +
        "classic: attempt 1/2 (combo/3btn)\n" +
        "classic: registerApp=true (combo/3btn), waiting for callback\n" +
        "classic: no onAppStatusChanged within 4000 ms\n" +
        "classic: attempt 2/2 (combo/3btn/qos)\n" +
        "classic: registerApp=false (combo/3btn/qos)\n" +
        "classic: failed — Не удалось включить режим HID-мыши на этом телефоне (registerApp=false)\n" +
        "— ble —\n" +
        "ble: opening GATT server\n" +
        "ble: adapter renamed=true\n" +
        "ble: addService 1812 requested=true\n" +
        "ble: service 1812 added status=0\n" +
        "ble: addService 180A requested=true\n" +
        "ble: service 180A added status=0\n" +
        "ble: services ready\n" +
        "ble: startAdvertising requested=true\n" +
        "ble: advertising started\n" +
        "ble: host connected (bond=2)\n" +
        "ble: report notifications enabled\n" +
        "ble: keyboard report notifications enabled"
