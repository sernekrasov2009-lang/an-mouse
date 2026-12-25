package com.anmouse

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.concurrent.Executor

/**
 * Owns the Android Bluetooth HID Device profile and exposes a tiny mouse API.
 *
 * The phone registers itself as a HID mouse (3 buttons + wheel, boot-compatible
 * report descriptor). A paired PC sees it as a regular HID mouse; all reports
 * are relative, so no root or accessibility service is needed.
 */
object HidController {
    private const val APP_NAME = "an mouse"
    private const val APP_DESCRIPTION = "Bluetooth touchpad"
    private const val APP_PROVIDER = "an mouse"
    private const val DISCONNECT_TIMEOUT_MS = 2500L

    private val MOUSE_REPORT_DESCRIPTOR: ByteArray = intArrayOf(
        0x05, 0x01,             // Usage Page (Generic Desktop)
        0x09, 0x02,             // Usage (Mouse)
        0xA1, 0x01,             // Collection (Application)
        0x09, 0x01,             //   Usage (Pointer)
        0xA1, 0x00,             //   Collection (Physical)
        0x05, 0x09,             //     Usage Page (Button)
        0x19, 0x01,             //     Usage Minimum (Button 1)
        0x29, 0x03,             //     Usage Maximum (Button 3)
        0x15, 0x00,             //     Logical Minimum (0)
        0x25, 0x01,             //     Logical Maximum (1)
        0x95, 0x03,             //     Report Count (3)
        0x75, 0x01,             //     Report Size (1)
        0x81, 0x02,             //     Input (Data, Variable, Absolute) - buttons
        0x95, 0x01,             //     Report Count (1)
        0x75, 0x05,             //     Report Size (5)
        0x81, 0x01,             //     Input (Constant) - padding
        0x05, 0x01,             //     Usage Page (Generic Desktop)
        0x09, 0x30,             //     Usage (X)
        0x09, 0x31,             //     Usage (Y)
        0x09, 0x38,             //     Usage (Wheel)
        0x15, 0x81,             //     Logical Minimum (-127)
        0x25, 0x7F,             //     Logical Maximum (127)
        0x75, 0x08,             //     Report Size (8)
        0x95, 0x03,             //     Report Count (3)
        0x81, 0x06,             //     Input (Data, Variable, Relative) - X, Y, Wheel
        0xC0,                   //   End Collection
        0xC0                    // End Collection
    ).map { it.toByte() }.toByteArray()

    data class State(
        val initialized: Boolean = false,
        val bluetoothAvailable: Boolean = true,
        val bluetoothEnabled: Boolean = false,
        val registered: Boolean = false,
        val connectionState: Int = BluetoothHidDevice.STATE_DISCONNECTED,
        /** Name of the host PC currently connected. */
        val deviceName: String? = null,
        val deviceAddress: String? = null,
        /** Target PC while bonding / connecting. */
        val pendingName: String? = null,
        val pendingAddress: String? = null,
        val error: String? = null
    ) {
        val isConnected: Boolean
            get() = registered && connectionState == BluetoothHidDevice.STATE_CONNECTED
    }

    var state by mutableStateOf(State())
        private set

    private var initialized = false
    private var appContext: Context? = null
    private var mainHandler: Handler? = null
    private var mainExecutor: Executor? = null
    private var adapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var registering = false
    private var connectedDevice: BluetoothDevice? = null
    private var connectingDevice: BluetoothDevice? = null
    private var pendingConnectDevice: BluetoothDevice? = null
    private var pendingBondDevice: BluetoothDevice? = null

    private var buttonDown = false
    private var clickGeneration = 0
    private var bootProtocol = false

    private val releaseRunnable = Runnable {
        if (buttonDown) {
            sendMouse(0, 0, 0, 0)
            buttonDown = false
        }
    }

    /** Fallback for stacks that never deliver STATE_DISCONNECTED after our disconnect() request. */
    private val disconnectWatchdog = Runnable {
        if (state.connectionState != BluetoothHidDevice.STATE_DISCONNECTING) return@Runnable
        connectedDevice = null
        connectingDevice = null
        bootProtocol = false
        buttonDown = false
        clickGeneration += 1
        state = state.copy(
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null
        )
    }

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

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> handleBondStateChanged(intent)
            }
        }
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            mainHandler?.post {
                if (profile != BluetoothProfile.HID_DEVICE) return@post
                if (!safeIsEnabled()) {
                    closeProxy(proxy)
                    registering = false
                    return@post
                }
                val hid = proxy as? BluetoothHidDevice
                if (hid == null) {
                    closeProxy(proxy)
                    registering = false
                    updateError("Bluetooth HID недоступен на этом устройстве")
                    return@post
                }
                hidDevice = hid
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    APP_NAME,
                    APP_DESCRIPTION,
                    APP_PROVIDER,
                    BluetoothHidDevice.SUBCLASS1_MOUSE,
                    MOUSE_REPORT_DESCRIPTOR
                )
                val started = try {
                    hid.registerApp(
                        sdp,
                        null,
                        null,
                        mainExecutor ?: ContextCompat.getMainExecutor(requireContext()),
                        hidCallback
                    )
                } catch (_: SecurityException) {
                    updateError("Нет разрешения Bluetooth. Разрешите доступ в настройках приложения.")
                    false
                } catch (_: Throwable) {
                    updateError("Не удалось включить режим HID-мыши на этом телефоне")
                    false
                }
                if (!started) {
                    registering = false
                    closeHidProxy()
                    if (state.error == null) {
                        updateError("Не удалось включить режим HID-мыши на этом телефоне")
                    }
                }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            mainHandler?.post {
                if (profile != BluetoothProfile.HID_DEVICE) return@post
                hidDevice = null
                registering = false
                connectedDevice = null
                connectingDevice = null
                bootProtocol = false
                buttonDown = false
                clickGeneration += 1
                val attemptAlive = pendingBondDevice != null || pendingConnectDevice != null
                state = state.copy(
                    registered = false,
                    connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                    deviceName = null,
                    deviceAddress = null,
                    pendingName = if (attemptAlive) state.pendingName else null,
                    pendingAddress = if (attemptAlive) state.pendingAddress else null
                )
                if (attemptAlive && safeIsEnabled() && hasConnectPermission(requireContext())) {
                    register()
                }
            }
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, plugged: Boolean) {
            mainHandler?.post { handleAppStatusChanged(plugged, pluggedDevice) }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, newState: Int) {
            mainHandler?.post { handleConnectionStateChanged(device, newState) }
        }

        @SuppressLint("MissingPermission")
        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            mainHandler?.post {
                val disconnected = try {
                    hidDevice?.disconnect(device) == true
                } catch (_: Throwable) {
                    false
                }
                if (!disconnected) {
                    handleConnectionStateChanged(device, BluetoothHidDevice.STATE_DISCONNECTED)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            mainHandler?.post {
                try {
                    if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                        val report = ByteArray(if (bufferSize in 1..8) bufferSize else 4)
                        hidDevice?.replyReport(device, type, id, report)
                    } else {
                        hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                    }
                } catch (_: Throwable) {
                    // Report requests are optional for a relative mouse; ignore failures.
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            mainHandler?.post {
                try {
                    hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                } catch (_: Throwable) {
                    // No output/feature reports are implemented.
                }
            }
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            mainHandler?.post {
                if (isCurrentTarget(device)) {
                    bootProtocol = protocol == BluetoothHidDevice.PROTOCOL_BOOT_MODE
                }
            }
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) {
            // No interrupt channel is used.
        }
    }

    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        mainHandler = Handler(Looper.getMainLooper())
        mainExecutor = ContextCompat.getMainExecutor(app)
        val manager = app.getSystemService(BluetoothManager::class.java)
        val btAdapter = manager?.adapter
        if (btAdapter == null) {
            initialized = true
            state = State(initialized = true, bluetoothAvailable = false)
            return
        }
        adapter = btAdapter
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(app, systemReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        initialized = true
        state = State(
            initialized = true,
            bluetoothAvailable = true,
            bluetoothEnabled = safeIsEnabled()
        )
        if (state.bluetoothEnabled && hasConnectPermission(app)) {
            register()
        }
    }

    /** Called by the UI once permissions are granted and Bluetooth is enabled. */
    fun ensureRegistered() {
        if (!initialized) return
        val enabled = safeIsEnabled()
        if (enabled != state.bluetoothEnabled) {
            state = state.copy(bluetoothEnabled = enabled)
        }
        if (enabled && hasConnectPermission(requireContext())) {
            register()
        }
    }

    /** Explicit user request; unlike ensureRegistered it clears a previous error and retries. */
    fun retryRegistration() {
        if (!initialized || !safeIsEnabled() || !hasConnectPermission(requireContext())) return
        if (state.registered) return
        if (hidDevice != null) {
            closeHidProxy()
        }
        registering = false
        state = state.copy(error = null)
        register()
    }

    private fun register() {
        if (registeredOrInFlight()) return
        val ctx = appContext ?: return
        val btAdapter = adapter ?: return
        if (!safeIsEnabled()) {
            state = state.copy(bluetoothEnabled = false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        registering = true
        val requested = try {
            btAdapter.getProfileProxy(ctx, serviceListener, BluetoothProfile.HID_DEVICE)
        } catch (_: Throwable) {
            false
        }
        if (!requested) {
            registering = false
            updateError("Bluetooth HID недоступен на этом телефоне")
        }
    }

    private fun registeredOrInFlight(): Boolean =
        state.registered || registering || hidDevice != null

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        if (!initialized) return
        if (!safeIsEnabled()) {
            updateError("Сначала включите Bluetooth")
            return
        }
        val name = safeDeviceName(device)
        state = state.copy(error = null, pendingName = name, pendingAddress = device.address)
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            startBond(device)
        } else {
            connectBonded(device, knownBonded = true)
        }
    }

    private fun startBond(device: BluetoothDevice) {
        pendingBondDevice = device
        pendingConnectDevice = null
        val name = safeDeviceName(device)
        state = state.copy(pendingName = name, pendingAddress = device.address, error = null)
        val started = try {
            device.createBond()
        } catch (_: SecurityException) {
            updateError("Нет разрешения Bluetooth")
            false
        } catch (_: Throwable) {
            false
        }
        if (!started) {
            pendingBondDevice = null
            if (state.error == null) {
                state = state.copy(
                    pendingName = null,
                    pendingAddress = null,
                    error = "Не удалось начать сопряжение с «$name». Попробуйте ещё раз."
                )
            }
        }
    }

    private fun handleBondStateChanged(intent: Intent) {
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            ?: return
        val pending = pendingBondDevice ?: return
        if (device.address != pending.address) return
        when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
            BluetoothDevice.BOND_BONDING -> {
                state = state.copy(
                    pendingName = safeDeviceName(device),
                    pendingAddress = device.address,
                    error = null
                )
            }

            BluetoothDevice.BOND_BONDED -> {
                pendingBondDevice = null
                state = state.copy(
                    pendingName = safeDeviceName(device),
                    pendingAddress = device.address,
                    error = null
                )
                connectBonded(device, knownBonded = true)
            }

            BluetoothDevice.BOND_NONE -> {
                pendingBondDevice = null
                state = state.copy(
                    pendingName = null,
                    pendingAddress = null,
                    error = "Сопряжение с «${safeDeviceName(device)}» не удалось или было отменено"
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectBonded(device: BluetoothDevice, knownBonded: Boolean = false) {
        if (!knownBonded && device.bondState != BluetoothDevice.BOND_BONDED) {
            startBond(device)
            return
        }
        if (!state.registered || hidDevice == null) {
            // HID registration may still be finishing (or permissions were just granted).
            pendingConnectDevice = device
            state = state.copy(
                pendingName = safeDeviceName(device),
                pendingAddress = device.address,
                error = null
            )
            register()
            return
        }
        pendingConnectDevice = null
        pendingBondDevice = null
        val name = safeDeviceName(device)
        connectingDevice = device
        val started = try {
            hidDevice?.connect(device) == true
        } catch (_: SecurityException) {
            updateError("Нет разрешения Bluetooth")
            false
        } catch (_: Throwable) {
            false
        }
        if (started) {
            // The state callback can arrive before connect() returns; never downgrade CONNECTED.
            if (state.connectionState != BluetoothHidDevice.STATE_CONNECTED) {
                state = state.copy(
                    connectionState = BluetoothHidDevice.STATE_CONNECTING,
                    pendingName = name,
                    pendingAddress = device.address,
                    error = null
                )
            }
        } else {
            if (connectingDevice?.address == device.address) connectingDevice = null
            if (state.error == null) {
                state = state.copy(
                    connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                    pendingName = null,
                    pendingAddress = null,
                    error = "Не удалось подключиться к «$name». Убедитесь, что Bluetooth на ПК включён."
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!initialized) return
        if (pendingBondDevice != null) {
            if (Build.VERSION.SDK_INT >= 37) {
                try {
                    pendingBondDevice?.cancelBondProcess()
                } catch (_: Throwable) {
                    // Best effort only.
                }
            }
            pendingBondDevice = null
        }
        pendingConnectDevice = null
        mainHandler?.removeCallbacks(disconnectWatchdog)

        val connected = connectedDevice
        val target = connected
            ?: connectingDevice
            ?: state.deviceAddress?.let { remoteDevice(it) }
            ?: state.pendingAddress?.let { remoteDevice(it) }

        cancelPendingClick()
        if (target == null) {
            state = state.copy(
                connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                deviceName = null,
                deviceAddress = null,
                pendingName = null,
                pendingAddress = null,
                error = null
            )
            return
        }
        val wasConnected = connected?.address == target.address
        val requested = if (wasConnected) {
            try {
                hidDevice?.disconnect(target) == true
            } catch (_: Throwable) {
                false
            }
        } else {
            // A connect attempt is still in flight; ask the stack to drop it if possible.
            try {
                hidDevice?.disconnect(target)
            } catch (_: Throwable) {
                // Ignored: local state is reset below regardless.
            }
            false
        }
        if (wasConnected && requested) {
            state = state.copy(
                connectionState = BluetoothHidDevice.STATE_DISCONNECTING,
                pendingName = state.deviceName ?: safeDeviceName(target),
                pendingAddress = null,
                error = null
            )
            mainHandler?.postDelayed(disconnectWatchdog, DISCONNECT_TIMEOUT_MS)
        } else {
            // Cancel of an in-flight attempt or the stack refused to disconnect: reset locally.
            if (connectingDevice?.address == target.address) connectingDevice = null
            if (connectedDevice?.address == target.address) connectedDevice = null
            bootProtocol = false
            buttonDown = false
            clickGeneration += 1
            state = state.copy(
                connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                deviceName = null,
                deviceAddress = null,
                pendingName = null,
                pendingAddress = null,
                error = null
            )
        }
    }

    /** Sends a left (button = 1) or right (button = 2) click with a short press duration. */
    fun click(button: Int) {
        if (!state.isConnected) return
        clickGeneration += 1
        val generation = clickGeneration
        if (buttonDown) {
            sendMouse(0, 0, 0, 0)
            buttonDown = false
        }
        if (sendMouse(button, 0, 0, 0)) {
            buttonDown = true
            mainHandler?.postDelayed({
                if (buttonDown && generation == clickGeneration) {
                    sendMouse(0, 0, 0, 0)
                    buttonDown = false
                }
            }, 42L)
        }
    }

    fun cancelPendingClick() {
        clickGeneration += 1
        if (buttonDown) {
            sendMouse(0, 0, 0, 0)
            buttonDown = false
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
            if (!sendMouse(0, stepX, stepY, 0)) break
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
            if (!sendMouse(0, 0, 0, step)) break
            remaining -= step
            guard += 1
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendMouse(buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        if (!state.isConnected) return false
        val hid = hidDevice ?: return false
        val device = connectedDevice ?: return false
        val buttonByte = (buttons and 0xFF).toByte()
        val dxByte = dx.coerceIn(-127, 127).toByte()
        val dyByte = dy.coerceIn(-127, 127).toByte()
        // Boot protocol mice use a 3-byte report (buttons, X, Y) without the wheel byte.
        val report = if (bootProtocol) {
            byteArrayOf(buttonByte, dxByte, dyByte)
        } else {
            byteArrayOf(buttonByte, dxByte, dyByte, wheel.coerceIn(-127, 127).toByte())
        }
        return try {
            hid.sendReport(device, 0, report)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleAppStatusChanged(plugged: Boolean, pluggedDevice: BluetoothDevice?) {
        registering = false
        if (!plugged) {
            connectedDevice = null
            connectingDevice = null
            bootProtocol = false
            buttonDown = false
            clickGeneration += 1
            state = state.copy(
                registered = false,
                connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                deviceName = null,
                deviceAddress = null
            )
            return
        }
        state = state.copy(registered = true, error = null)
        val alreadyConnected = try {
            hidDevice?.connectedDevices?.firstOrNull()
        } catch (_: Throwable) {
            null
        }
        if (alreadyConnected != null) {
            handleConnected(alreadyConnected)
            return
        }
        val pending = pendingConnectDevice
        if (pending != null) {
            pendingConnectDevice = null
            connectBonded(pending, knownBonded = true)
        } else if (pluggedDevice != null) {
            handleConnected(pluggedDevice)
        }
    }

    private fun handleConnectionStateChanged(device: BluetoothDevice, newState: Int) {
        when (newState) {
            BluetoothHidDevice.STATE_CONNECTED -> handleConnected(device)

            BluetoothHidDevice.STATE_CONNECTING -> {
                // Never downgrade an established connection because of a stray event.
                if (state.connectionState == BluetoothHidDevice.STATE_CONNECTED) return
                connectedDevice = null
                connectingDevice = device
                pendingConnectDevice = null
                state = state.copy(
                    connectionState = BluetoothHidDevice.STATE_CONNECTING,
                    pendingName = safeDeviceName(device),
                    pendingAddress = device.address,
                    error = null
                )
            }

            BluetoothHidDevice.STATE_DISCONNECTING -> {
                val isCurrent = connectedDevice?.address == device.address ||
                    state.deviceAddress == device.address
                if (!isCurrent) return
                state = state.copy(
                    connectionState = BluetoothHidDevice.STATE_DISCONNECTING,
                    pendingName = state.deviceName ?: safeDeviceName(device),
                    pendingAddress = null
                )
            }

            BluetoothHidDevice.STATE_DISCONNECTED -> handleDisconnected(device)
        }
    }

    private fun handleConnected(device: BluetoothDevice) {
        val name = safeDeviceName(device)
        mainHandler?.removeCallbacks(disconnectWatchdog)
        connectedDevice = device
        connectingDevice = null
        pendingConnectDevice = null
        pendingBondDevice = null
        buttonDown = false
        state = state.copy(
            connectionState = BluetoothHidDevice.STATE_CONNECTED,
            deviceName = name,
            deviceAddress = device.address,
            pendingName = null,
            pendingAddress = null,
            error = null
        )
    }

    private fun handleDisconnected(device: BluetoothDevice) {
        val address = device.address
        val isConnectedDevice = connectedDevice?.address == address || state.deviceAddress == address
        val isConnectingDevice = connectingDevice?.address == address
        val isPendingConnect = pendingConnectDevice?.address == address
        val isPendingBond = pendingBondDevice?.address == address
        val isPendingTarget = state.pendingAddress == address

        // While bonding or waiting for HID registration the stack may emit stale
        // disconnect events for the target; keep the attempt alive until it resolves.
        if ((isPendingConnect || isPendingBond) && !isConnectedDevice) return
        // Ignore events that belong to some other device (for example, an old
        // connection finishing its teardown after a new attempt has started).
        if (!isConnectedDevice && !isConnectingDevice && !isPendingTarget) return

        mainHandler?.removeCallbacks(disconnectWatchdog)
        if (isConnectingDevice) connectingDevice = null
        if (isConnectedDevice) {
            connectedDevice = null
            buttonDown = false
            clickGeneration += 1
            bootProtocol = false
        }

        val failedConnect = isConnectingDevice && !isConnectedDevice
        val error = when {
            failedConnect -> "Не удалось подключиться к «${safeDeviceName(device)}». Убедитесь, что Bluetooth на ПК включён, и повторите попытку."
            isConnectedDevice -> null
            else -> state.error
        }
        state = state.copy(
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = error
        )
    }

    private fun onBluetoothTurnedOn() {
        mainHandler?.removeCallbacks(disconnectWatchdog)
        pendingConnectDevice = null
        pendingBondDevice = null
        connectedDevice = null
        connectingDevice = null
        bootProtocol = false
        buttonDown = false
        clickGeneration += 1
        state = state.copy(
            bluetoothEnabled = true,
            registered = false,
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null
        )
        if (hasConnectPermission(requireContext())) {
            register()
        }
    }

    private fun onBluetoothTurnedOff() {
        mainHandler?.removeCallbacks(disconnectWatchdog)
        pendingConnectDevice = null
        pendingBondDevice = null
        connectedDevice = null
        connectingDevice = null
        bootProtocol = false
        registering = false
        buttonDown = false
        clickGeneration += 1
        closeHidProxy()
        state = state.copy(
            bluetoothEnabled = false,
            registered = false,
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null
        )
    }

    @SuppressLint("MissingPermission")
    private fun closeHidProxy() {
        val hid = hidDevice
        hidDevice = null
        if (hid != null) {
            try {
                hid.unregisterApp()
            } catch (_: Throwable) {
                // The proxy may already be gone.
            }
            adapter?.let { closeProxy(hid) }
        }
    }

    private fun closeProxy(proxy: BluetoothProfile) {
        try {
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy)
        } catch (_: Throwable) {
            // Ignore proxy teardown races.
        }
    }

    /** Clears transient attempt state and shows an error in the connection card. */
    private fun updateError(message: String) {
        pendingConnectDevice = null
        pendingBondDevice = null
        connectingDevice = null
        state = state.copy(error = message, pendingName = null, pendingAddress = null)
    }

    private fun remoteDevice(address: String): BluetoothDevice? = try {
        adapter?.getRemoteDevice(address)
    } catch (_: Throwable) {
        null
    }

    private fun isCurrentTarget(device: BluetoothDevice?): Boolean {
        if (device == null) return false
        val address = try {
            device.address
        } catch (_: Throwable) {
            return false
        }
        return connectedDevice?.address == address ||
            connectingDevice?.address == address ||
            pendingConnectDevice?.address == address ||
            pendingBondDevice?.address == address ||
            state.deviceAddress == address ||
            state.pendingAddress == address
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

    @SuppressLint("MissingPermission")
    fun safeDeviceName(device: BluetoothDevice?): String {
        if (device == null) return "ПК"
        return try {
            val name = device.name?.takeIf { it.isNotBlank() }
            val alias = if (name == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                device.alias?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            name ?: alias ?: device.address
        } catch (_: Throwable) {
            device.address
        }
    }

    private fun requireContext(): Context = appContext
        ?: throw IllegalStateException("HidController.init() must be called first")
}
