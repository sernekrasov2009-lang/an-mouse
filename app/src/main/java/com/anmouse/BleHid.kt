package com.anmouse

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID

/**
 * BLE HID over GATT (HOGP) transport: the phone acts as a BLE peripheral that
 * exposes a standard HID Service (0x1812) with a relative mouse report.
 *
 * Works without root and, unlike classic BluetoothHidDevice, does not depend on
 * the vendor's HID Device profile implementation. The phone advertises as
 * "an mouse"; the PC connects from its Bluetooth "Add device" dialog.
 */
@Suppress("DEPRECATION")
internal object BleHid {
    private const val PREFS = "an_mouse_ui"
    private const val KEY_ORIGINAL_NAME = "ble_original_name"
    private const val ADAPTER_NAME = "an mouse"
    private const val CLICK_HOLD_MS = 60L
    private const val SERVICE_ADD_TIMEOUT_MS = 3000L
    private const val RE_ADVERTISE_DELAY_MS = 400L
    private val ADV_RETRY_DELAYS_MS = longArrayOf(500L, 1200L, 2500L)

    private const val PROTOCOL_BOOT: Byte = 0x00
    private const val PROTOCOL_REPORT: Byte = 0x01

    private const val MANUFACTURER_NAME = "an mouse"
    private const val MODEL_NUMBER = "an mouse touchpad"

    private fun btUuid(shortUuid: Int): UUID = UUID.fromString(
        "0000" + String.format(Locale.ROOT, "%04x", shortUuid) + "-0000-1000-8000-00805f9b34fb"
    )

    private val HID_SERVICE_UUID: UUID = btUuid(0x1812)
    private val DEVICE_INFO_SERVICE_UUID: UUID = btUuid(0x180A)

    private val HID_INFO_UUID: UUID = btUuid(0x2A4A)
    private val REPORT_MAP_UUID: UUID = btUuid(0x2A4B)
    private val CONTROL_POINT_UUID: UUID = btUuid(0x2A4C)
    private val REPORT_UUID: UUID = btUuid(0x2A4D)
    private val PROTOCOL_MODE_UUID: UUID = btUuid(0x2A4E)
    private val BOOT_MOUSE_INPUT_UUID: UUID = btUuid(0x2A33)
    private val CCCD_UUID: UUID = btUuid(0x2902)
    private val REPORT_REFERENCE_UUID: UUID = btUuid(0x2908)

    private val MANUFACTURER_NAME_UUID: UUID = btUuid(0x2A29)
    private val MODEL_NUMBER_UUID: UUID = btUuid(0x2A24)
    private val PNP_ID_UUID: UUID = btUuid(0x2A50)

    // HID Information: bcdHID 1.11, country 0, flags 0x02 (normally connectable).
    private val HID_INFO_VALUE = byteArrayOf(0x11, 0x01, 0x00, 0x02)
    // Report Reference: report ID 0, report type 1 (input).
    private val REPORT_REFERENCE_VALUE = byteArrayOf(0x00, 0x01)
    // PnP ID: vendor ID source (USB), vendor 0x0912, product 0x0100, version 0x0001.
    private val PNP_ID_VALUE = byteArrayOf(0x02, 0x09, 0x12, 0x01, 0x00, 0x00, 0x01)

    /** Base connection state consumed by the HidController facade. */
    var state by mutableStateOf(HidController.State())
        private set

    /** Technical log of GATT/advertising events, shown in diagnostics. */
    var diagnostics: String = ""
        private set

    /** Invoked when the BLE transport cannot start (no advertiser, GATT failure…). */
    var onRegistrationFailed: (() -> Unit)? = null

    private var initialized = false
    private var appContext: Context? = null
    private var mainHandler: Handler? = null
    private var manager: BluetoothManager? = null
    private var adapter: BluetoothAdapter? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    private var hidService: BluetoothGattService? = null
    private var devInfoService: BluetoothGattService? = null
    private var reportChar: BluetoothGattCharacteristic? = null
    private var bootChar: BluetoothGattCharacteristic? = null
    private var protocolChar: BluetoothGattCharacteristic? = null
    private var reportCccd: BluetoothGattDescriptor? = null
    private var bootCccd: BluetoothGattDescriptor? = null

    private var wanted = false
    private var starting = false
    private var servicesAdded = false
    private var advertising = false
    private var advRetryPending = false
    private var advAttempt = 0
    private var advRejectedCode = -1
    private var lastError: String = ""

    private var connectedDevice: BluetoothDevice? = null
    private var protocolMode: Byte = PROTOCOL_REPORT
    private var notifyEnabled = false
    private var pressedButtons = 0
    private var clickGeneration = 0
    private var currentReport: ByteArray = ByteArray(4)
    private var currentBootReport: ByteArray = ByteArray(3)

    private var serviceWatchdog: Runnable? = null
    private var advRetryRunnable: Runnable? = null
    private var reAdvertiseRunnable: Runnable? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> onBluetoothTurnedOn()
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> onBluetoothTurnedOff()
                else -> Unit
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            mainHandler?.post {
                advertising = true
                advRetryPending = false
                advAttempt = 0
                diagAdd("ble: advertising started")
                if (connectedDevice == null) {
                    state = state.copy(
                        registered = true,
                        error = null,
                        waitingForHost = true
                    )
                }
            }
        }

        override fun onStartFailure(errorCode: Int) {
            mainHandler?.post {
                advertising = false
                diagAdd("ble: advertise failed (code $errorCode)")
                handleAdvertiseFailure(errorCode)
            }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            mainHandler?.post { handleServiceAdded(status, service) }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            mainHandler?.post {
                when (newState) {
                    BluetoothGatt.STATE_CONNECTED -> handleConnected(device)
                    BluetoothGatt.STATE_DISCONNECTED -> handleDisconnected(device)
                    else -> Unit
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            mainHandler?.post {
                val value = characteristic.value ?: ByteArray(0)
                val status = if (offset > value.size) {
                    BluetoothGatt.GATT_INVALID_OFFSET
                } else {
                    BluetoothGatt.GATT_SUCCESS
                }
                sendResponse(device, requestId, status, offset, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            mainHandler?.post {
                handleCharacteristicWrite(device, requestId, characteristic, responseNeeded, value)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            mainHandler?.post {
                val value = descriptor.value ?: ByteArray(0)
                val status = if (offset > value.size) {
                    BluetoothGatt.GATT_INVALID_OFFSET
                } else {
                    BluetoothGatt.GATT_SUCCESS
                }
                sendResponse(device, requestId, status, offset, value)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            mainHandler?.post {
                handleDescriptorWrite(device, requestId, descriptor, responseNeeded, value)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            // Notifications are best effort; movement reports are stateless.
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            mainHandler?.post { diagAdd("ble: mtu $mtu") }
        }
    }

    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        mainHandler = Handler(Looper.getMainLooper())
        val mgr = app.getSystemService(BluetoothManager::class.java)
        manager = mgr
        val btAdapter = mgr?.adapter
        if (btAdapter == null) {
            initialized = true
            state = HidController.State(initialized = true, bluetoothAvailable = false)
            return
        }
        adapter = btAdapter
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(app, systemReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        initialized = true
        state = HidController.State(
            initialized = true,
            bluetoothAvailable = true,
            bluetoothEnabled = safeIsEnabled()
        )
    }

    /** Starts advertising the BLE HID peripheral while this transport is selected. */
    fun start() {
        if (!initialized) return
        wanted = true
        val enabled = safeIsEnabled()
        if (!enabled) {
            state = state.copy(bluetoothEnabled = false)
            return
        }
        if (!state.bluetoothEnabled) state = state.copy(bluetoothEnabled = true)
        if (connectedDevice != null) return
        if (gattServer != null && servicesAdded) {
            if (!advertising) startAdvertising()
            return
        }
        if (starting) return
        startServer()
    }

    /** Stops advertising, closes the GATT server and restores the adapter name. */
    fun stop() {
        wanted = false
        cancelTimers()
        teardownServer()
        restoreAdapterName()
        connectedDevice = null
        pressedButtons = 0
        clickGeneration += 1
        protocolMode = PROTOCOL_REPORT
        notifyEnabled = false
        currentReport = ByteArray(4)
        currentBootReport = ByteArray(3)
        advAttempt = 0
        lastError = ""
        state = state.copy(
            bluetoothEnabled = safeIsEnabled(),
            registered = false,
            connectionState = BluetoothGatt.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null,
            waitingForHost = false
        )
    }

    /** Called by the UI once permissions are granted and Bluetooth is enabled. */
    fun ensureRegistered() {
        if (!initialized) return
        val enabled = safeIsEnabled()
        if (enabled != state.bluetoothEnabled) {
            state = state.copy(bluetoothEnabled = enabled)
        }
        if (!wanted || !enabled) return
        val ctx = appContext ?: return
        if (!hasBlePermissions(ctx)) return
        if (connectedDevice != null) return
        if (gattServer == null && !starting) {
            startServer()
        } else if (gattServer != null && servicesAdded && !advertising && !advRetryPending) {
            startAdvertising()
        }
    }

    /** Explicit user request; clears a previous error and restarts everything. */
    fun retryRegistration() {
        if (!initialized) return
        val ctx = appContext ?: return
        if (!safeIsEnabled() || !hasBlePermissions(ctx)) return
        cancelTimers()
        teardownServer()
        advAttempt = 0
        advRejectedCode = -1
        lastError = ""
        state = state.copy(
            error = null,
            registered = false,
            connectionState = BluetoothGatt.STATE_DISCONNECTED,
            waitingForHost = false
        )
        diagAdd("ble: manual retry")
        startServer()
    }

    // ---------------------------------------------------------------------
    // GATT server lifecycle
    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startServer() {
        if (!initialized || !wanted || starting) return
        if (gattServer != null) return
        val ctx = appContext ?: return
        val mgr = manager ?: return
        if (!safeIsEnabled()) {
            state = state.copy(bluetoothEnabled = false)
            return
        }
        if (!hasBlePermissions(ctx)) {
            diagAdd("ble: missing Bluetooth permission")
            return
        }
        starting = true
        lastError = ""
        diagAdd("ble: opening GATT server")
        renameForAdvertising()
        val server = try {
            mgr.openGattServer(ctx, gattCallback)
        } catch (e: SecurityException) {
            diagAdd("ble: openGattServer permission denied")
            starting = false
            fail("Нет разрешения Bluetooth. Разрешите доступ в настройках приложения.")
            return
        } catch (e: Throwable) {
            diagAdd("ble: openGattServer threw ${e.javaClass.simpleName}")
            starting = false
            fail("Не удалось открыть BLE GATT-сервер на этом телефоне")
            return
        }
        if (server == null) {
            starting = false
            diagAdd("ble: openGattServer=null")
            fail("BLE HID недоступен на этом телефоне")
            return
        }
        gattServer = server
        if (!buildServices()) {
            starting = false
            teardownServer()
            fail("Не удалось собрать BLE HID-сервис")
            return
        }
        val hid = hidService
        val dis = devInfoService
        val hidAdded = try {
            hid != null && server.addService(hid)
        } catch (e: Throwable) {
            diagAdd("ble: addService hid threw ${e.javaClass.simpleName}")
            false
        }
        val disAdded = try {
            dis != null && server.addService(dis)
        } catch (_: Throwable) {
            false
        }
        diagAdd("ble: addService hid=$hidAdded info=$disAdded")
        if (!hidAdded) {
            starting = false
            teardownServer()
            fail("Не удалось добавить BLE HID-сервис на этом телефоне")
            return
        }
        scheduleServiceWatchdog()
    }

    private fun buildServices(): Boolean {
        val hid = BluetoothGattService(HID_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val hidInfo = BluetoothGattCharacteristic(
            HID_INFO_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = HID_INFO_VALUE }

        val reportMap = BluetoothGattCharacteristic(
            REPORT_MAP_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = MouseReport.DESCRIPTOR_3_BUTTON }

        val controlPoint = BluetoothGattCharacteristic(
            CONTROL_POINT_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val proto = BluetoothGattCharacteristic(
            PROTOCOL_MODE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        ).apply { value = byteArrayOf(PROTOCOL_REPORT) }

        val report = BluetoothGattCharacteristic(
            REPORT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = currentReport }

        val reportRef = BluetoothGattDescriptor(
            REPORT_REFERENCE_UUID,
            BluetoothGattDescriptor.PERMISSION_READ
        ).apply { value = REPORT_REFERENCE_VALUE }

        val reportCccdDesc = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        ).apply { value = byteArrayOf(0x00, 0x00) }

        val boot = BluetoothGattCharacteristic(
            BOOT_MOUSE_INPUT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = currentBootReport }

        val bootCccdDesc = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        ).apply { value = byteArrayOf(0x00, 0x00) }

        report.addDescriptor(reportRef)
        report.addDescriptor(reportCccdDesc)
        boot.addDescriptor(bootCccdDesc)

        val hidOk = hid.addCharacteristic(hidInfo) &&
            hid.addCharacteristic(reportMap) &&
            hid.addCharacteristic(controlPoint) &&
            hid.addCharacteristic(proto) &&
            hid.addCharacteristic(report) &&
            hid.addCharacteristic(boot)

        val info = BluetoothGattService(DEVICE_INFO_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val manufacturer = BluetoothGattCharacteristic(
            MANUFACTURER_NAME_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = MANUFACTURER_NAME.toByteArray(Charsets.UTF_8) }
        val model = BluetoothGattCharacteristic(
            MODEL_NUMBER_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = MODEL_NUMBER.toByteArray(Charsets.UTF_8) }
        val pnp = BluetoothGattCharacteristic(
            PNP_ID_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = PNP_ID_VALUE }
        val infoOk = info.addCharacteristic(manufacturer) &&
            info.addCharacteristic(model) &&
            info.addCharacteristic(pnp)

        hidService = hid
        devInfoService = info
        protocolChar = proto
        reportChar = report
        bootChar = boot
        reportCccd = reportCccdDesc
        bootCccd = bootCccdDesc
        return hidOk && infoOk
    }

    private fun handleServiceAdded(status: Int, service: BluetoothGattService) {
        if (service.uuid != HID_SERVICE_UUID) return
        if (!wanted || gattServer == null) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            diagAdd("ble: HID service add failed (status $status)")
            starting = false
            teardownServer()
            fail("Не удалось добавить BLE HID-сервис на этом телефоне")
            return
        }
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        serviceWatchdog = null
        starting = false
        servicesAdded = true
        diagAdd("ble: HID service added")
        startAdvertising()
    }

    private fun scheduleServiceWatchdog() {
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        val runnable = Runnable {
            if (starting && !servicesAdded && wanted) {
                diagAdd("ble: service add timed out")
                starting = false
                teardownServer()
                fail("BLE-сервис не ответил при запуске")
            }
        }
        serviceWatchdog = runnable
        mainHandler?.postDelayed(runnable, SERVICE_ADD_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        if (!initialized || !wanted) return
        if (connectedDevice != null) return
        if (gattServer == null || !servicesAdded) return
        if (advertising || advRetryPending) return
        val ctx = appContext ?: return
        if (!safeIsEnabled()) {
            state = state.copy(bluetoothEnabled = false)
            return
        }
        if (!hasBlePermissions(ctx)) {
            diagAdd("ble: missing advertise permission")
            return
        }
        val btAdapter = adapter ?: return
        val adv = try {
            btAdapter.bluetoothLeAdvertiser
        } catch (_: Throwable) {
            null
        }
        if (adv == null) {
            diagAdd("ble: bluetoothLeAdvertiser=null")
            fail("BLE-реклама недоступна на этом телефоне")
            return
        }
        advertiser = adv
        try {
            adv.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
            // No advertisement was running.
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(HID_SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        val accepted = try {
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
            true
        } catch (e: SecurityException) {
            diagAdd("ble: startAdvertising permission denied")
            false
        } catch (e: Throwable) {
            diagAdd("ble: startAdvertising threw ${e.javaClass.simpleName}")
            false
        }
        diagAdd("ble: startAdvertising requested=$accepted")
        if (!accepted) {
            handleAdvertiseFailure(-1)
        }
    }

    private fun handleAdvertiseFailure(errorCode: Int) {
        if (!wanted) return
        advRejectedCode = errorCode
        if (advAttempt < ADV_RETRY_DELAYS_MS.size) {
            val delay = ADV_RETRY_DELAYS_MS[advAttempt]
            advAttempt += 1
            advRetryPending = true
            diagAdd("ble: advertising retry $advAttempt in $delay ms")
            advRetryRunnable?.let { mainHandler?.removeCallbacks(it) }
            val runnable = Runnable {
                advRetryRunnable = null
                advRetryPending = false
                if (wanted && connectedDevice == null) startAdvertising()
            }
            advRetryRunnable = runnable
            mainHandler?.postDelayed(runnable, delay)
            return
        }
        advRetryPending = false
        val reason = when (errorCode) {
            AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "слишком большой пакет рекламы"
            AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "занято слишком много BLE-реклам"
            AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "реклама уже запущена"
            AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "внутренняя ошибка Bluetooth"
            AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "телефон не поддерживает BLE-рекламу"
            else -> "код ошибки $errorCode"
        }
        diagAdd("ble: advertising failed — $reason")
        fail("Не удалось включить BLE HID-режим: $reason")
    }

    private fun handleConnected(device: BluetoothDevice) {
        val current = connectedDevice
        if (current != null) {
            if (current.address == device.address) return
            diagAdd("ble: ignoring second host")
            return
        }
        cancelTimers()
        advertising = false
        connectedDevice = device
        protocolMode = PROTOCOL_REPORT
        notifyEnabled = false
        pressedButtons = 0
        clickGeneration += 1
        currentReport = ByteArray(4)
        currentBootReport = ByteArray(3)
        reportChar?.value = currentReport
        bootChar?.value = currentBootReport
        reportCccd?.value = byteArrayOf(0x00, 0x00)
        bootCccd?.value = byteArrayOf(0x00, 0x00)
        protocolChar?.value = byteArrayOf(PROTOCOL_REPORT)
        diagAdd("ble: host connected")
        state = state.copy(
            registered = true,
            connectionState = BluetoothGatt.STATE_CONNECTED,
            deviceName = safeName(device),
            deviceAddress = device.address,
            pendingName = null,
            pendingAddress = null,
            error = null,
            waitingForHost = false
        )
    }

    private fun handleDisconnected(device: BluetoothDevice?) {
        val current = connectedDevice ?: return
        if (device != null && current.address != device.address) return
        connectedDevice = null
        pressedButtons = 0
        clickGeneration += 1
        protocolMode = PROTOCOL_REPORT
        notifyEnabled = false
        currentReport = ByteArray(4)
        currentBootReport = ByteArray(3)
        reportChar?.value = currentReport
        bootChar?.value = currentBootReport
        reportCccd?.value = byteArrayOf(0x00, 0x00)
        bootCccd?.value = byteArrayOf(0x00, 0x00)
        diagAdd("ble: host disconnected")
        state = state.copy(
            connectionState = BluetoothGatt.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null,
            waitingForHost = wanted && servicesAdded
        )
        scheduleReAdvertise()
    }

    private fun scheduleReAdvertise() {
        if (!wanted || gattServer == null || !servicesAdded) return
        reAdvertiseRunnable?.let { mainHandler?.removeCallbacks(it) }
        val runnable = Runnable {
            reAdvertiseRunnable = null
            if (wanted && connectedDevice == null && gattServer != null && servicesAdded) {
                startAdvertising()
            }
        }
        reAdvertiseRunnable = runnable
        mainHandler?.postDelayed(runnable, RE_ADVERTISE_DELAY_MS)
    }

    private fun handleCharacteristicWrite(
        device: BluetoothDevice,
        requestId: Int,
        characteristic: BluetoothGattCharacteristic,
        responseNeeded: Boolean,
        value: ByteArray
    ) {
        var status = BluetoothGatt.GATT_SUCCESS
        when (characteristic.uuid) {
            PROTOCOL_MODE_UUID -> {
                if (value.isNotEmpty()) {
                    protocolMode = if (value[0] == PROTOCOL_BOOT) PROTOCOL_BOOT else PROTOCOL_REPORT
                    protocolChar?.value = byteArrayOf(protocolMode)
                    diagAdd("ble: protocol mode ${if (protocolMode == PROTOCOL_BOOT) "boot" else "report"}")
                }
            }

            CONTROL_POINT_UUID -> {
                // 0 = suspend, 1 = exit suspend; nothing to do for a stateless mouse.
            }

            else -> status = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
        }
        if (responseNeeded) {
            sendResponse(device, requestId, status, 0, ByteArray(0))
        }
    }

    private fun handleDescriptorWrite(
        device: BluetoothDevice,
        requestId: Int,
        descriptor: BluetoothGattDescriptor,
        responseNeeded: Boolean,
        value: ByteArray
    ) {
        var status = BluetoothGatt.GATT_SUCCESS
        if (descriptor.uuid == CCCD_UUID) {
            val enabled = value.size >= 2 && (value[0].toInt() and 0x01) != 0
            notifyEnabled = enabled
            val stored = if (enabled) byteArrayOf(0x01, 0x00) else byteArrayOf(0x00, 0x00)
            reportCccd?.value = stored
            bootCccd?.value = stored
            diagAdd("ble: notifications ${if (enabled) "enabled" else "disabled"}")
        } else {
            status = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
        }
        if (responseNeeded) {
            sendResponse(device, requestId, status, 0, ByteArray(0))
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendResponse(
        device: BluetoothDevice,
        requestId: Int,
        status: Int,
        offset: Int,
        value: ByteArray
    ) {
        try {
            gattServer?.sendResponse(device, requestId, status, offset, value)
        } catch (_: Throwable) {
            // The connection may have dropped while preparing the response.
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownServer() {
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        serviceWatchdog = null
        advRetryRunnable?.let { mainHandler?.removeCallbacks(it) }
        advRetryRunnable = null
        reAdvertiseRunnable?.let { mainHandler?.removeCallbacks(it) }
        reAdvertiseRunnable = null
        advRetryPending = false
        starting = false
        servicesAdded = false
        advertising = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
            // Advertising was not running.
        }
        advertiser = null
        val server = gattServer
        gattServer = null
        if (server != null) {
            try {
                server.clearServices()
            } catch (_: Throwable) {
                // Services may already be cleared by the stack.
            }
            try {
                server.close()
            } catch (_: Throwable) {
                // Server may already be closed.
            }
        }
        hidService = null
        devInfoService = null
        reportChar = null
        bootChar = null
        protocolChar = null
        reportCccd = null
        bootCccd = null
        connectedDevice = null
        notifyEnabled = false
        protocolMode = PROTOCOL_REPORT
        pressedButtons = 0
        clickGeneration += 1
    }

    private fun cancelTimers() {
        advRetryRunnable?.let { mainHandler?.removeCallbacks(it) }
        advRetryRunnable = null
        reAdvertiseRunnable?.let { mainHandler?.removeCallbacks(it) }
        reAdvertiseRunnable = null
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        serviceWatchdog = null
        advRetryPending = false
    }

    private fun fail(message: String) {
        lastError = message
        diagAdd("ble: failed — $message")
        state = state.copy(
            registered = false,
            connectionState = BluetoothGatt.STATE_DISCONNECTED,
            waitingForHost = false,
            error = message
        )
        onRegistrationFailed?.invoke()
    }

    private fun onBluetoothTurnedOn() {
        state = state.copy(bluetoothEnabled = true)
        if (wanted) {
            cancelTimers()
            teardownServer()
            advAttempt = 0
            lastError = ""
            state = state.copy(error = null, registered = false, waitingForHost = false)
            if (hasBlePermissions(requireContext())) {
                startServer()
            }
        }
    }

    private fun onBluetoothTurnedOff() {
        cancelTimers()
        teardownServer()
        state = state.copy(
            bluetoothEnabled = false,
            registered = false,
            connectionState = BluetoothGatt.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null,
            waitingForHost = false
        )
    }

    // ---------------------------------------------------------------------
    // Adapter name management (so the PC sees "an mouse")
    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun renameForAdvertising() {
        val ctx = appContext ?: return
        val btAdapter = adapter ?: return
        if (!hasConnectPermission(ctx) || !hasAdvertisePermission(ctx)) return
        val current = try {
            btAdapter.name
        } catch (_: Throwable) {
            null
        }
        if (current.isNullOrBlank()) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (current != ADAPTER_NAME) {
            if (!prefs.contains(KEY_ORIGINAL_NAME)) {
                prefs.edit().putString(KEY_ORIGINAL_NAME, current).apply()
            }
            val renamed = try {
                btAdapter.name = ADAPTER_NAME
            } catch (_: Throwable) {
                false
            }
            diagAdd("ble: adapter renamed=$renamed")
        }
    }

    @SuppressLint("MissingPermission")
    private fun restoreAdapterName() {
        val ctx = appContext ?: return
        val btAdapter = adapter ?: return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val original = prefs.getString(KEY_ORIGINAL_NAME, null) ?: return
        if (original.isBlank() || original == ADAPTER_NAME) {
            prefs.edit().remove(KEY_ORIGINAL_NAME).apply()
            return
        }
        if (!safeIsEnabled() || !hasConnectPermission(ctx)) return
        val current = try {
            btAdapter.name
        } catch (_: Throwable) {
            null
        }
        if (current == ADAPTER_NAME) {
            val restored = try {
                btAdapter.name = original
            } catch (_: Throwable) {
                false
            }
            diagAdd("ble: adapter renamed back=$restored")
        }
        prefs.edit().remove(KEY_ORIGINAL_NAME).apply()
    }

    // ---------------------------------------------------------------------
    // Mouse API
    // ---------------------------------------------------------------------

    /** Drops the current BLE connection (if any); advertising resumes afterwards. */
    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!initialized) return
        cancelPendingClick()
        val device = connectedDevice
        if (device == null) {
            state = state.copy(
                connectionState = BluetoothGatt.STATE_DISCONNECTED,
                deviceName = null,
                deviceAddress = null,
                pendingName = null,
                pendingAddress = null,
                error = null,
                waitingForHost = wanted && servicesAdded
            )
            return
        }
        val server = gattServer
        val requested = if (server != null) {
            try {
                server.cancelConnection(device)
                true
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        diagAdd("ble: cancelConnection=$requested")
        // Reset locally right away; the stack's disconnect callback is idempotent.
        handleDisconnected(device)
    }

    /** Sends a left (button = 1) or right (button = 2) click with a short press duration. */
    fun click(button: Int) {
        if (!state.isConnected) return
        clickGeneration += 1
        val generation = clickGeneration
        if (pressedButtons != 0) {
            sendMouse(0, 0, 0, 0)
            pressedButtons = 0
        }
        if (sendMouse(button, 0, 0, 0)) {
            pressedButtons = button
            mainHandler?.postDelayed({
                if (pressedButtons != 0 && generation == clickGeneration) {
                    sendMouse(0, 0, 0, 0)
                    pressedButtons = 0
                }
            }, CLICK_HOLD_MS)
        }
    }

    fun cancelPendingClick() {
        clickGeneration += 1
        if (pressedButtons != 0) {
            sendMouse(0, 0, 0, 0)
            pressedButtons = 0
        }
    }

    /** Moves the pointer by relative counts, splitting values that exceed the HID range. */
    fun moveBy(dxCounts: Int, dyCounts: Int) {
        if (!state.isConnected || (dxCounts == 0 && dyCounts == 0)) return
        var dx = dxCounts
        var dy = dyCounts
        var guard = 0
        while ((dx != 0 || dy != 0) && guard < 64) {
            val stepX = dx.coerceIn(-127, 127)
            val stepY = dy.coerceIn(-127, 127)
            // Keep a button held by a pending click down while the finger moves.
            if (!sendMouse(pressedButtons, stepX, stepY, 0)) break
            dx -= stepX
            dy -= stepY
            guard += 1
        }
    }

    /** Sends wheel notches: positive scrolls up, negative scrolls down. */
    fun scrollBy(notches: Int) {
        if (!state.isConnected || notches == 0) return
        var remaining = notches
        var guard = 0
        while (remaining != 0 && guard < 32) {
            val step = remaining.coerceIn(-127, 127)
            if (!sendMouse(pressedButtons, 0, 0, step)) break
            remaining -= step
            guard += 1
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun notifyChar(characteristic: BluetoothGattCharacteristic?, value: ByteArray): Boolean {
        val server = gattServer ?: return false
        val device = connectedDevice ?: return false
        if (characteristic == null) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, characteristic, false, value) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.value = value
                server.notifyCharacteristicChanged(device, characteristic, false)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun sendMouse(buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        if (!state.isConnected) return false
        val buttonByte = (buttons and 0xFF).toByte()
        val dxByte = dx.coerceIn(-127, 127).toByte()
        val dyByte = dy.coerceIn(-127, 127).toByte()
        val wheelByte = wheel.coerceIn(-127, 127).toByte()
        val report = byteArrayOf(buttonByte, dxByte, dyByte, wheelByte)
        val bootReport = byteArrayOf(buttonByte, dxByte, dyByte)
        currentReport = report
        currentBootReport = bootReport
        reportChar?.value = report
        bootChar?.value = bootReport
        if (!notifyEnabled) return false
        return if (protocolMode == PROTOCOL_BOOT) {
            notifyChar(bootChar, bootReport) || notifyChar(reportChar, report)
        } else {
            notifyChar(reportChar, report) || notifyChar(bootChar, bootReport)
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice?): String {
        if (device == null) return "Компьютер"
        return try {
            val name = device.name?.takeIf { it.isNotBlank() }
            val alias = if (name == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                device.alias?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            name ?: alias ?: "Компьютер"
        } catch (_: Throwable) {
            "Компьютер"
        }
    }

    private fun safeIsEnabled(): Boolean = try {
        adapter?.isEnabled == true
    } catch (_: Throwable) {
        false
    }

    private fun hasConnectPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasAdvertisePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasBlePermissions(context: Context): Boolean =
        hasConnectPermission(context) && hasAdvertisePermission(context)

    private fun diagAdd(line: String) {
        val lines = (diagnostics.lines() + line).filter { it.isNotBlank() }.takeLast(18)
        diagnostics = lines.joinToString("\n")
    }

    private fun requireContext(): Context = appContext
        ?: throw IllegalStateException("BleHid.init() must be called first")
}
