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
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.Locale
import java.util.UUID

/**
 * BLE HID over GATT (HOGP) transport: the phone acts as a BLE peripheral that
 * exposes a standard HID Service (0x1812) with a relative mouse report.
 *
 * Works without root and, unlike classic BluetoothHidDevice, does not depend on
 * the vendor's HID Device profile implementation. The phone advertises as
 * "an mouse"; the PC connects from its Bluetooth "Add device" dialog.
 *
 * GATT services are added strictly one at a time: the Android framework keeps
 * a single pending service (mPendingService) and overwrites it on every
 * addService() call, so calling addService() twice in a row drops the first
 * onServiceAdded() callback and the setup times out.
 */
@Suppress("DEPRECATION")
internal object BleHid {
    private const val PREFS = "an_mouse_ui"
    private const val KEY_ORIGINAL_NAME = "ble_original_name"
    private const val ADAPTER_NAME = "an mouse"
    private const val CLICK_HOLD_MS = 60L
    private const val SERVICE_ADD_TIMEOUT_MS = 6000L
    private const val RE_ADVERTISE_DELAY_MS = 400L
    private val ADV_RETRY_DELAYS_MS = longArrayOf(500L, 1200L, 2500L)

    private const val PROTOCOL_BOOT: Byte = 0x00
    private const val PROTOCOL_REPORT: Byte = 0x01

    private const val STAGE_IDLE = 0
    private const val STAGE_HID = 1
    private const val STAGE_INFO = 2
    private const val STAGE_BATTERY = 3
    private const val STAGE_DONE = 4

    private const val MANUFACTURER_NAME = "an mouse"
    private const val MODEL_NUMBER = "an mouse touchpad"
    private const val SERIAL_NUMBER = "ANMOUSE-0001"

    private fun btUuid(shortUuid: Int): UUID = UUID.fromString(
        "0000" + String.format(Locale.ROOT, "%04x", shortUuid) + "-0000-1000-8000-00805f9b34fb"
    )

    private val HID_SERVICE_UUID: UUID = btUuid(0x1812)
    private val DEVICE_INFO_SERVICE_UUID: UUID = btUuid(0x180A)
    private val BATTERY_SERVICE_UUID: UUID = btUuid(0x180F)

    private val HID_INFO_UUID: UUID = btUuid(0x2A4A)
    private val REPORT_MAP_UUID: UUID = btUuid(0x2A4B)
    private val CONTROL_POINT_UUID: UUID = btUuid(0x2A4C)
    private val REPORT_UUID: UUID = btUuid(0x2A4D)
    private val PROTOCOL_MODE_UUID: UUID = btUuid(0x2A4E)
    private val CCCD_UUID: UUID = btUuid(0x2902)
    private val REPORT_REFERENCE_UUID: UUID = btUuid(0x2908)

    private val MANUFACTURER_NAME_UUID: UUID = btUuid(0x2A29)
    private val MODEL_NUMBER_UUID: UUID = btUuid(0x2A24)
    private val SERIAL_NUMBER_UUID: UUID = btUuid(0x2A25)
    private val PNP_ID_UUID: UUID = btUuid(0x2A50)

    private val BATTERY_LEVEL_UUID: UUID = btUuid(0x2A19)

    // HID Information: bcdHID 1.11, country 0, flags 0x03 (RemoteWake + NormallyConnectable).
    private val HID_INFO_VALUE = byteArrayOf(0x11, 0x01, 0x00, 0x03)
    // Report Map: composite 3-button mouse (ID 1) + keyboard modifier collection (ID 2).
    private val REPORT_MAP_VALUE: ByteArray = MouseReport.DESCRIPTOR_COMBO_3_BUTTON.copyOf()
    // Report Reference: report ID + report type 1 (input).
    private val MOUSE_REPORT_REFERENCE_VALUE =
        byteArrayOf(MouseReport.REPORT_ID_MOUSE.toByte(), 0x01)
    private val KEYBOARD_REPORT_REFERENCE_VALUE =
        byteArrayOf(MouseReport.REPORT_ID_KEYBOARD.toByte(), 0x01)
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
    private var batteryService: BluetoothGattService? = null
    private var reportChar: BluetoothGattCharacteristic? = null
    private var keyReportChar: BluetoothGattCharacteristic? = null
    private var protocolChar: BluetoothGattCharacteristic? = null
    private var reportCccd: BluetoothGattDescriptor? = null
    private var keyCccd: BluetoothGattDescriptor? = null
    private var batteryCccd: BluetoothGattDescriptor? = null

    private var wanted = false
    private var starting = false
    private var servicesAdded = false
    private var addStage = STAGE_IDLE
    private var pendingServiceUuid: UUID? = null
    private var serverGeneration = 0
    private var advertising = false
    private var advRetryPending = false
    private var advAttempt = 0
    private var advRejectedCode = -1
    private var lastError: String = ""

    private var connectedDevice: BluetoothDevice? = null
    private var protocolMode: Byte = PROTOCOL_REPORT
    private var reportNotifyEnabled = false
    private var keyNotifyEnabled = false
    private var reportCccdValue: ByteArray = byteArrayOf(0x00, 0x00)
    private var keyCccdValue: ByteArray = byteArrayOf(0x00, 0x00)
    private var batteryCccdValue: ByteArray = byteArrayOf(0x00, 0x00)
    private var pressedButtons = 0
    private var clickGeneration = 0
    private var currentReport: ByteArray = ByteArray(4)
    private var currentKeyReport: ByteArray = ByteArray(8)
    private var ctrlHeld = false
    private var zoomSkipLogged = false

    private var serviceWatchdog: Runnable? = null
    private var advRetryRunnable: Runnable? = null
    private var reAdvertiseRunnable: Runnable? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                        BluetoothAdapter.STATE_ON -> onBluetoothTurnedOn()
                        BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> onBluetoothTurnedOff()
                        else -> Unit
                    }
                }

                BluetoothDevice.ACTION_PAIRING_REQUEST -> handlePairingRequest(intent)
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> handleBondStateChanged(intent)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            mainHandler?.post {
                if (!wanted || connectedDevice != null) return@post
                advertising = true
                advRetryPending = false
                advAttempt = 0
                diagAdd("ble: advertising started")
                state = state.copy(
                    registered = true,
                    error = null,
                    waitingForHost = true
                )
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

    /**
     * Builds a fresh GATT callback bound to a server generation so callbacks
     * from a closed/restarted server can never touch the new state.
     */
    private fun createGattCallback(gen: Int) = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            mainHandler?.post {
                if (gen == serverGeneration) handleServiceAdded(gen, status, service)
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            mainHandler?.post {
                if (gen != serverGeneration) return@post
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
                if (gen == serverGeneration) {
                    handleCharacteristicRead(device, requestId, offset, characteristic)
                }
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
                if (gen == serverGeneration) {
                    handleCharacteristicWrite(
                        device, requestId, characteristic, responseNeeded, value
                    )
                }
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            mainHandler?.post {
                if (gen == serverGeneration) {
                    handleDescriptorRead(device, requestId, offset, descriptor)
                }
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
                if (gen == serverGeneration) {
                    handleDescriptorWrite(device, requestId, descriptor, responseNeeded, value)
                }
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            mainHandler?.post {
                if (gen == serverGeneration) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            // Notifications are best effort; movement reports are stateless.
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            mainHandler?.post {
                if (gen == serverGeneration) diagAdd("ble: mtu $mtu")
            }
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
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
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
        clickGeneration += 1
        protocolMode = PROTOCOL_REPORT
        resetReports()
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

    /** Clears every transient input-report state (mouse buttons, Ctrl modifier, CCCDs). */
    private fun resetReports() {
        reportNotifyEnabled = false
        keyNotifyEnabled = false
        reportCccdValue = byteArrayOf(0x00, 0x00)
        keyCccdValue = byteArrayOf(0x00, 0x00)
        batteryCccdValue = byteArrayOf(0x00, 0x00)
        pressedButtons = 0
        ctrlHeld = false
        currentReport = ByteArray(4)
        currentKeyReport = ByteArray(8)
        reportChar?.value = currentReport.copyOf()
        keyReportChar?.value = currentKeyReport.copyOf()
        reportCccd?.value = byteArrayOf(0x00, 0x00)
        keyCccd?.value = byteArrayOf(0x00, 0x00)
        batteryCccd?.value = byteArrayOf(0x00, 0x00)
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
    // GATT server lifecycle (services are added strictly sequentially)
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
        addStage = STAGE_IDLE
        pendingServiceUuid = null
        lastError = ""
        diagAdd("ble: opening GATT server")
        renameForAdvertising()
        serverGeneration += 1
        val gen = serverGeneration
        val server = try {
            mgr.openGattServer(ctx, createGattCallback(gen))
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
        requestServiceAdd(gen, STAGE_HID)
    }

    private fun buildServices(): Boolean {
        val encryptedRead = BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
        val encryptedWrite = BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
        val encryptedReadWrite = encryptedRead or encryptedWrite

        val hid = BluetoothGattService(HID_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val hidInfo = BluetoothGattCharacteristic(
            HID_INFO_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            encryptedRead
        ).apply { value = HID_INFO_VALUE }

        val reportMap = BluetoothGattCharacteristic(
            REPORT_MAP_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            encryptedRead
        ).apply { value = REPORT_MAP_VALUE.copyOf() }

        val controlPoint = BluetoothGattCharacteristic(
            CONTROL_POINT_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            encryptedWrite
        ).apply { writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE }

        val proto = BluetoothGattCharacteristic(
            PROTOCOL_MODE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            encryptedReadWrite
        ).apply {
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            value = byteArrayOf(PROTOCOL_REPORT)
        }

        val report = BluetoothGattCharacteristic(
            REPORT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            encryptedRead
        ).apply { value = currentReport.copyOf() }

        val reportRef = BluetoothGattDescriptor(
            REPORT_REFERENCE_UUID,
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        ).apply { value = MOUSE_REPORT_REFERENCE_VALUE }

        val reportCccdDesc = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        ).apply { value = byteArrayOf(0x00, 0x00) }

        report.addDescriptor(reportRef)
        report.addDescriptor(reportCccdDesc)

        // Second Report characteristic (Report ID 2): keyboard modifiers only,
        // used to hold Left Ctrl during pinch-to-zoom.
        val keyReport = BluetoothGattCharacteristic(
            REPORT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            encryptedRead
        ).apply { value = currentKeyReport.copyOf() }

        val keyReportRef = BluetoothGattDescriptor(
            REPORT_REFERENCE_UUID,
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        ).apply { value = KEYBOARD_REPORT_REFERENCE_VALUE }

        val keyCccdDesc = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        ).apply { value = byteArrayOf(0x00, 0x00) }

        keyReport.addDescriptor(keyReportRef)
        keyReport.addDescriptor(keyCccdDesc)

        val hidOk = hid.addCharacteristic(hidInfo) &&
            hid.addCharacteristic(reportMap) &&
            hid.addCharacteristic(controlPoint) &&
            hid.addCharacteristic(proto) &&
            hid.addCharacteristic(report) &&
            hid.addCharacteristic(keyReport)

        val info = BluetoothGattService(DEVICE_INFO_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val manufacturer = BluetoothGattCharacteristic(
            MANUFACTURER_NAME_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            encryptedRead
        ).apply { value = MANUFACTURER_NAME.toByteArray(Charsets.UTF_8) }
        val model = BluetoothGattCharacteristic(
            MODEL_NUMBER_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            encryptedRead
        ).apply { value = MODEL_NUMBER.toByteArray(Charsets.UTF_8) }
        val serial = BluetoothGattCharacteristic(
            SERIAL_NUMBER_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            encryptedRead
        ).apply { value = SERIAL_NUMBER.toByteArray(Charsets.UTF_8) }
        val pnp = BluetoothGattCharacteristic(
            PNP_ID_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            encryptedRead
        ).apply { value = PNP_ID_VALUE }
        val infoOk = info.addCharacteristic(manufacturer) &&
            info.addCharacteristic(model) &&
            info.addCharacteristic(serial) &&
            info.addCharacteristic(pnp)

        val battery = BluetoothGattService(BATTERY_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val batteryLevel = BluetoothGattCharacteristic(
            BATTERY_LEVEL_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            encryptedRead
        ).apply { value = byteArrayOf(readBatteryLevel()) }
        val batteryCccdDesc = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        ).apply { value = byteArrayOf(0x00, 0x00) }
        batteryLevel.addDescriptor(batteryCccdDesc)
        val batteryOk = battery.addCharacteristic(batteryLevel)

        if (!hidOk || !infoOk) return false

        hidService = hid
        devInfoService = info
        batteryService = if (batteryOk) battery else null
        protocolChar = proto
        reportChar = report
        reportCccd = reportCccdDesc
        keyReportChar = keyReport
        keyCccd = keyCccdDesc
        batteryCccd = if (batteryOk) batteryCccdDesc else null
        return true
    }

    @SuppressLint("MissingPermission")
    private fun requestServiceAdd(gen: Int, stage: Int) {
        val server = gattServer
        if (gen != serverGeneration || server == null || !wanted) return
        val service = when (stage) {
            STAGE_HID -> hidService
            STAGE_INFO -> devInfoService
            STAGE_BATTERY -> batteryService
            else -> null
        }
        if (service == null) {
            // Optional service was not built; continue with the next stage.
            when (stage) {
                STAGE_INFO -> requestServiceAdd(gen, STAGE_BATTERY)
                STAGE_BATTERY -> finishServiceSetup(gen)
                else -> failServiceAdd(gen, "Не удалось собрать BLE HID-сервис")
            }
            return
        }
        val uuid = service.uuid
        addStage = stage
        pendingServiceUuid = uuid
        resetServiceWatchdog(gen)
        val accepted = try {
            server.addService(service)
        } catch (e: Throwable) {
            diagAdd("ble: addService ${shortUuid(uuid)} threw ${e.javaClass.simpleName}")
            false
        }
        diagAdd("ble: addService ${shortUuid(uuid)} requested=$accepted")
        if (!accepted) {
            // The stack will not call onServiceAdded; process the failure ourselves.
            handleServiceAddResult(gen, stage, uuid, BluetoothGatt.GATT_FAILURE)
        }
    }

    private fun handleServiceAdded(gen: Int, status: Int, service: BluetoothGattService) {
        if (!wanted || gattServer == null) return
        val pending = pendingServiceUuid
        if (pending == null || pending != service.uuid) {
            diagAdd("ble: unexpected onServiceAdded ${shortUuid(service.uuid)} status=$status")
            return
        }
        handleServiceAddResult(gen, addStage, service.uuid, status)
    }

    private fun handleServiceAddResult(gen: Int, stage: Int, uuid: UUID, status: Int) {
        if (gen != serverGeneration) return
        if (stage != addStage || pendingServiceUuid != uuid) return
        pendingServiceUuid = null
        val ok = status == BluetoothGatt.GATT_SUCCESS
        diagAdd("ble: service ${shortUuid(uuid)} added status=$status")
        when (stage) {
            STAGE_HID -> {
                if (!ok) {
                    failServiceAdd(gen, "Не удалось добавить BLE HID-сервис на этом телефоне")
                    return
                }
                requestServiceAdd(gen, STAGE_INFO)
            }

            STAGE_INFO -> requestServiceAdd(gen, STAGE_BATTERY)
            STAGE_BATTERY -> finishServiceSetup(gen)
        }
    }

    private fun finishServiceSetup(gen: Int) {
        if (gen != serverGeneration) return
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        serviceWatchdog = null
        pendingServiceUuid = null
        addStage = STAGE_DONE
        starting = false
        servicesAdded = true
        diagAdd("ble: services ready")
        if (wanted) startAdvertising()
    }

    private fun resetServiceWatchdog(gen: Int) {
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        val runnable = Runnable {
            if (gen == serverGeneration && wanted && starting) {
                val stageName = when (addStage) {
                    STAGE_HID -> "HID"
                    STAGE_INFO -> "Device Info"
                    STAGE_BATTERY -> "Battery"
                    else -> "?"
                }
                diagAdd("ble: service add timed out at $stageName")
                addStage = STAGE_IDLE
                pendingServiceUuid = null
                starting = false
                teardownServer()
                fail("BLE-сервис не ответил при запуске")
            }
        }
        serviceWatchdog = runnable
        mainHandler?.postDelayed(runnable, SERVICE_ADD_TIMEOUT_MS)
    }

    private fun failServiceAdd(gen: Int, message: String) {
        if (gen != serverGeneration) return
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        serviceWatchdog = null
        addStage = STAGE_IDLE
        pendingServiceUuid = null
        starting = false
        teardownServer()
        fail(message)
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
        renameForAdvertising()
        try {
            adv.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
            // No advertisement was running.
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Put the device name and all service UUIDs into the main advertising
        // packet (25 bytes total): Windows matches HOGP devices from it directly
        // without waiting for a scan response.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(HID_SERVICE_UUID))
            .addServiceUuid(ParcelUuid(DEVICE_INFO_SERVICE_UUID))
            .addServiceUuid(ParcelUuid(BATTERY_SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(HID_SERVICE_UUID))
            .addServiceUuid(ParcelUuid(DEVICE_INFO_SERVICE_UUID))
            .addServiceUuid(ParcelUuid(BATTERY_SERVICE_UUID))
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
        if (!wanted || connectedDevice != null) return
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
        clickGeneration += 1
        resetReports()
        zoomSkipLogged = false
        protocolChar?.value = byteArrayOf(PROTOCOL_REPORT)
        diagAdd("ble: host connected (bond=${bondStateName(safeBondState(device))})")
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
        clickGeneration += 1
        protocolMode = PROTOCOL_REPORT
        resetReports()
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

    private fun handleCharacteristicRead(
        device: BluetoothDevice,
        requestId: Int,
        offset: Int,
        characteristic: BluetoothGattCharacteristic
    ) {
        val uuid = characteristic.uuid
        val value = valueForCharacteristic(characteristic)
        if (uuid == REPORT_MAP_UUID) {
            diagAdd("ble: read report map offset=$offset size=${value.size}")
        } else if (uuid == HID_INFO_UUID || uuid == PNP_ID_UUID) {
            diagAdd("ble: read ${shortUuid(uuid)} offset=$offset")
        }
        respondSliced(device, requestId, offset, value)
    }

    private fun valueForCharacteristic(characteristic: BluetoothGattCharacteristic): ByteArray =
        when (characteristic.uuid) {
            HID_INFO_UUID -> HID_INFO_VALUE
            REPORT_MAP_UUID -> REPORT_MAP_VALUE
            PROTOCOL_MODE_UUID -> byteArrayOf(protocolMode)
            REPORT_UUID -> if (isKeyboardReportChar(characteristic)) currentKeyReport else currentReport
            CONTROL_POINT_UUID -> ByteArray(1)
            MANUFACTURER_NAME_UUID -> MANUFACTURER_NAME.toByteArray(Charsets.UTF_8)
            MODEL_NUMBER_UUID -> MODEL_NUMBER.toByteArray(Charsets.UTF_8)
            SERIAL_NUMBER_UUID -> SERIAL_NUMBER.toByteArray(Charsets.UTF_8)
            PNP_ID_UUID -> PNP_ID_VALUE
            BATTERY_LEVEL_UUID -> byteArrayOf(readBatteryLevel())
            else -> characteristic.value ?: ByteArray(0)
        }

    private fun handleDescriptorRead(
        device: BluetoothDevice,
        requestId: Int,
        offset: Int,
        descriptor: BluetoothGattDescriptor
    ) {
        val value = when {
            descriptor.uuid == REPORT_REFERENCE_UUID ->
                if (isKeyboardReportChar(descriptor.characteristic)) {
                    KEYBOARD_REPORT_REFERENCE_VALUE
                } else {
                    MOUSE_REPORT_REFERENCE_VALUE
                }

            descriptor.uuid == CCCD_UUID && isKeyboardReportCccd(descriptor) -> keyCccdValue
            descriptor.uuid == CCCD_UUID && isReportCccd(descriptor) -> reportCccdValue
            descriptor.uuid == CCCD_UUID && isBatteryCccd(descriptor) -> batteryCccdValue
            else -> descriptor.value ?: ByteArray(0)
        }
        respondSliced(device, requestId, offset, value)
    }

    private fun respondSliced(
        device: BluetoothDevice,
        requestId: Int,
        offset: Int,
        value: ByteArray
    ) {
        if (offset < 0 || offset > value.size) {
            sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, ByteArray(0))
            return
        }
        // The stack sends the passed array as-is (the offset is not applied for
        // Read Blob responses), so slice the remaining bytes ourselves.
        val payload = value.copyOfRange(offset, value.size)
        sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, payload)
    }

    private fun isKeyboardReportChar(characteristic: BluetoothGattCharacteristic?): Boolean {
        if (characteristic == null) return false
        if (characteristic === keyReportChar) return true
        val ref = characteristic.getDescriptor(REPORT_REFERENCE_UUID)?.value
        return ref != null && ref.isNotEmpty() &&
            ref[0].toInt() == MouseReport.REPORT_ID_KEYBOARD
    }

    private fun isKeyboardReportCccd(descriptor: BluetoothGattDescriptor): Boolean =
        descriptor === keyCccd || isKeyboardReportChar(descriptor.characteristic)

    private fun isReportCccd(descriptor: BluetoothGattDescriptor): Boolean =
        (descriptor === reportCccd || descriptor.characteristic?.uuid == REPORT_UUID) &&
            !isKeyboardReportChar(descriptor.characteristic)

    private fun isBatteryCccd(descriptor: BluetoothGattDescriptor): Boolean =
        descriptor === batteryCccd || descriptor.characteristic?.uuid == BATTERY_LEVEL_UUID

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
                    protocolMode = if (value[0].toInt() == PROTOCOL_BOOT.toInt()) {
                        PROTOCOL_BOOT
                    } else {
                        PROTOCOL_REPORT
                    }
                    protocolChar?.value = byteArrayOf(protocolMode)
                    diagAdd("ble: protocol mode ${if (protocolMode == PROTOCOL_BOOT) "boot" else "report"}")
                }
            }

            CONTROL_POINT_UUID -> {
                val suspend = value.isNotEmpty() && value[0].toInt() == 0
                diagAdd("ble: control point ${if (suspend) "suspend" else "exit suspend"}")
            }

            REPORT_UUID -> {
                // Input reports are read/notified only; accept writes silently.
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
            val stored = if (enabled) byteArrayOf(0x01, 0x00) else byteArrayOf(0x00, 0x00)
            when {
                isKeyboardReportCccd(descriptor) -> {
                    keyNotifyEnabled = enabled
                    keyCccdValue = stored
                    keyCccd?.value = stored
                    diagAdd("ble: keyboard report notifications ${if (enabled) "enabled" else "disabled"}")
                }

                isReportCccd(descriptor) -> {
                    reportNotifyEnabled = enabled
                    reportCccdValue = stored
                    reportCccd?.value = stored
                    diagAdd("ble: report notifications ${if (enabled) "enabled" else "disabled"}")
                }

                isBatteryCccd(descriptor) -> {
                    batteryCccdValue = stored
                    batteryCccd?.value = stored
                    diagAdd("ble: battery notifications ${if (enabled) "enabled" else "disabled"}")
                }

                else -> {
                    descriptor.value = stored
                    diagAdd("ble: notifications ${if (enabled) "enabled" else "disabled"}")
                }
            }
        } else {
            status = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
        }
        if (responseNeeded) {
            sendResponse(device, requestId, status, 0, ByteArray(0))
        }
    }

    private fun handlePairingRequest(intent: Intent) {
        val device = IntentCompat.getParcelableExtra(
            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
        ) ?: return
        val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
        // Confirming a pairing request programmatically requires the signature-level
        // BLUETOOTH_PRIVILEGED permission, so a regular app must leave the system
        // pairing dialog in charge. Just log the event for diagnostics.
        diagAdd("ble: pairing request variant=$variant (system dialog)")
    }

    private fun handleBondStateChanged(intent: Intent) {
        val device = IntentCompat.getParcelableExtra(
            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
        ) ?: return
        val current = connectedDevice ?: return
        if (current.address != device.address) return
        val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
        diagAdd("ble: bond ${bondStateName(state)}")
    }

    @SuppressLint("MissingPermission")
    private fun safeBondState(device: BluetoothDevice): Int = try {
        device.bondState
    } catch (_: Throwable) {
        BluetoothDevice.BOND_NONE
    }

    private fun bondStateName(state: Int): String = when (state) {
        BluetoothDevice.BOND_BONDED -> "bonded"
        BluetoothDevice.BOND_BONDING -> "bonding"
        BluetoothDevice.BOND_NONE -> "none"
        else -> "state=$state"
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
        serverGeneration += 1
        serviceWatchdog?.let { mainHandler?.removeCallbacks(it) }
        serviceWatchdog = null
        advRetryRunnable?.let { mainHandler?.removeCallbacks(it) }
        advRetryRunnable = null
        reAdvertiseRunnable?.let { mainHandler?.removeCallbacks(it) }
        reAdvertiseRunnable = null
        advRetryPending = false
        starting = false
        servicesAdded = false
        addStage = STAGE_IDLE
        pendingServiceUuid = null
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
        batteryService = null
        reportChar = null
        keyReportChar = null
        protocolChar = null
        reportCccd = null
        keyCccd = null
        batteryCccd = null
        connectedDevice = null
        protocolMode = PROTOCOL_REPORT
        resetReports()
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

    /**
     * Presses and holds [button] without auto-release (drag lock), or releases
     * the held button. Returns true when the requested state was applied.
     */
    fun holdButton(button: Int, hold: Boolean): Boolean {
        if (!state.isConnected) return false
        clickGeneration += 1
        if (!hold) {
            if (pressedButtons != 0) {
                sendMouse(0, 0, 0, 0)
                pressedButtons = 0
            }
            return true
        }
        if (pressedButtons != 0 && pressedButtons != button) {
            sendMouse(0, 0, 0, 0)
            pressedButtons = 0
        }
        if (pressedButtons == button) return true
        if (sendMouse(button, 0, 0, 0)) {
            pressedButtons = button
            return true
        }
        return false
    }

    fun cancelPendingClick() {
        clickGeneration += 1
        if (pressedButtons != 0) {
            sendMouse(0, 0, 0, 0)
            pressedButtons = 0
        }
        if (ctrlHeld) {
            ctrlHeld = false
            sendKeyboard(0)
        }
    }

    /**
     * Holds or releases Left Ctrl in the keyboard report while pinch-to-zoom is
     * active. Returns true when the modifier is held as requested; false means
     * the host has not enabled keyboard report notifications (zoom unavailable).
     */
    fun setZoomModifier(hold: Boolean): Boolean {
        if (!state.isConnected) return false
        if (hold) {
            if (ctrlHeld) return true
            if (!keyNotifyEnabled) {
                if (!zoomSkipLogged) {
                    zoomSkipLogged = true
                    diagAdd("ble: zoom unavailable (keyboard report notifications off)")
                }
                return false
            }
            if (!sendKeyboard(MouseReport.MODIFIER_LEFT_CTRL)) return false
            ctrlHeld = true
            return true
        }
        if (!ctrlHeld) return true
        ctrlHeld = false
        sendKeyboard(0)
        return true
    }

    /** Pinch zoom: wheel notches sent while Left Ctrl is held (Ctrl + wheel). */
    fun zoomBy(notches: Int) {
        if (!state.isConnected || !ctrlHeld || notches == 0) return
        var remaining = notches
        var guard = 0
        while (remaining != 0 && guard < 32) {
            val step = remaining.coerceIn(-127, 127)
            if (!sendMouse(pressedButtons, 0, 0, step)) break
            remaining -= step
            guard += 1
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
        currentReport = report
        reportChar?.value = report.copyOf()
        if (!reportNotifyEnabled) return false
        return notifyChar(reportChar, report)
    }

    /**
     * Sends an 8-byte keyboard report carrying only modifier bits (no key
     * codes). Used to hold Left Ctrl around pinch-to-zoom wheel reports.
     */
    private fun sendKeyboard(modifierMask: Int): Boolean {
        if (!state.isConnected) return false
        val report = ByteArray(8)
        report[0] = (modifierMask and 0xFF).toByte()
        currentKeyReport = report
        keyReportChar?.value = report.copyOf()
        return notifyChar(keyReportChar, report)
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun readBatteryLevel(): Byte {
        val ctx = appContext ?: return 100
        val bm = ctx.getSystemService(BatteryManager::class.java) ?: return 100
        val capacity = try {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Throwable) {
            -1
        }
        val level = if (capacity in 0..100) capacity else 100
        return level.toByte()
    }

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

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().uppercase(Locale.ROOT)
        return if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805F9B34FB")) {
            s.substring(4, 8)
        } else {
            s
        }
    }

    private fun diagAdd(line: String) {
        val lines = (diagnostics.lines() + line).filter { it.isNotBlank() }.takeLast(30)
        diagnostics = lines.joinToString("\n")
    }

    private fun requireContext(): Context = appContext
        ?: throw IllegalStateException("BleHid.init() must be called first")
}
