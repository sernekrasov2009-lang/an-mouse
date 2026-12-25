package com.anmouse

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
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
 * Classic Bluetooth HID Device transport (BluetoothHidDevice profile).
 *
 * Registers the phone as a boot-compatible 3-button mouse with wheel. If the
 * first registration attempt fails (some stacks need Bluetooth to settle or
 * reject a particular SDP variant), several variants are retried automatically
 * before the transport reports itself as unavailable.
 */
internal object ClassicHid {
    private const val APP_NAME = "an mouse"
    private const val APP_DESCRIPTION = "Bluetooth touchpad"
    private const val APP_PROVIDER = "an mouse"
    private const val DISCONNECT_TIMEOUT_MS = 2500L
    private const val REGISTER_TIMEOUT_MS = 3000L
    private const val CLICK_HOLD_MS = 60L

    private data class RegistrationVariant(
        val label: String,
        val subclass: Byte,
        val descriptor: ByteArray,
        val useQos: Boolean
    )

    private val VARIANTS = listOf(
        RegistrationVariant("mouse/3btn", BluetoothHidDevice.SUBCLASS1_MOUSE, MouseReport.DESCRIPTOR_3_BUTTON, false),
        RegistrationVariant("mouse/3btn/qos", BluetoothHidDevice.SUBCLASS1_MOUSE, MouseReport.DESCRIPTOR_3_BUTTON, true),
        RegistrationVariant("mouse/5btn", BluetoothHidDevice.SUBCLASS1_MOUSE, MouseReport.DESCRIPTOR_5_BUTTON, false),
        RegistrationVariant("generic/3btn", BluetoothHidDevice.SUBCLASS1_NONE, MouseReport.DESCRIPTOR_3_BUTTON, false)
    )
    private val RETRY_DELAYS_MS = longArrayOf(500L, 1100L, 2000L)

    /** Base connection state consumed by the HidController facade. */
    var state by mutableStateOf(HidController.State())
        private set

    /** Technical log of registration/connection events, shown in diagnostics. */
    var diagnostics: String = ""
        private set

    /** Invoked when all registration attempts have failed. */
    var onRegistrationFailed: (() -> Unit)? = null

    private var initialized = false
    private var appContext: Context? = null
    private var mainHandler: Handler? = null
    private var mainExecutor: Executor? = null
    private var adapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var registering = false
    private var wanted = false
    private var closing = false

    private var connectedDevice: BluetoothDevice? = null
    private var connectingDevice: BluetoothDevice? = null
    private var pendingConnectDevice: BluetoothDevice? = null
    private var pendingBondDevice: BluetoothDevice? = null

    private var pressedButtons = 0
    private var clickGeneration = 0
    private var bootProtocol = false

    private var attemptIndex = 0
    private var registeredVariant: String? = null
    private var lastFailure: String = ""
    private var lastFailureKind: Int = KIND_UNKNOWN

    private var retryRunnable: Runnable? = null
    private var watchdogRunnable: Runnable? = null

    private val disconnectWatchdog = Runnable {
        if (state.connectionState != BluetoothHidDevice.STATE_DISCONNECTING) return@Runnable
        clearConnection()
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
                if (!wanted || closing) {
                    closeProxy(proxy)
                    registering = false
                    return@post
                }
                if (!safeIsEnabled()) {
                    closeProxy(proxy)
                    registering = false
                    return@post
                }
                val hid = proxy as? BluetoothHidDevice
                if (hid == null) {
                    closeProxy(proxy)
                    onAttemptFailed("proxy is not BluetoothHidDevice", KIND_UNAVAILABLE)
                    return@post
                }
                hidDevice = hid
                val variant = VARIANTS[(attemptIndex - 1).coerceIn(0, VARIANTS.size - 1)]
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    APP_NAME,
                    APP_DESCRIPTION,
                    APP_PROVIDER,
                    variant.subclass,
                    variant.descriptor
                )
                val qos = if (variant.useQos) {
                    try {
                        BluetoothHidDeviceAppQosSettings(
                            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
                            800,
                            9,
                            0,
                            11250,
                            BluetoothHidDeviceAppQosSettings.MAX
                        )
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
                var failure: String? = null
                var kind = KIND_FAILED
                val started = try {
                    hid.registerApp(
                        sdp,
                        qos,
                        qos,
                        mainExecutor ?: ContextCompat.getMainExecutor(requireContext()),
                        hidCallback
                    )
                } catch (e: SecurityException) {
                    failure = e.message ?: "SecurityException"
                    kind = KIND_PERMISSION
                    false
                } catch (e: Throwable) {
                    failure = e.javaClass.simpleName + ": " + (e.message ?: "")
                    false
                }
                if (!started) {
                    diagAdd("classic: registerApp=false (${variant.label})${failure?.let { " — $it" } ?: ""}")
                    onAttemptFailed(failure ?: "registerApp=false", kind)
                } else {
                    diagAdd("classic: registerApp=true (${variant.label}), waiting for callback")
                    scheduleWatchdog()
                }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            mainHandler?.post {
                if (profile != BluetoothProfile.HID_DEVICE) return@post
                hidDevice = null
                registering = false
                clearConnection()
                bootProtocol = false
                val attemptAlive = pendingBondDevice != null || pendingConnectDevice != null
                state = state.copy(
                    registered = false,
                    connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                    deviceName = null,
                    deviceAddress = null,
                    pendingName = if (attemptAlive) state.pendingName else null,
                    pendingAddress = if (attemptAlive) state.pendingAddress else null
                )
                diagAdd("classic: profile service disconnected")
                if (wanted && safeIsEnabled() && hasConnectPermission(requireContext())) {
                    scheduleRetry("profile service disconnected", 800L)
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
            state = HidController.State(initialized = true, bluetoothAvailable = false)
            return
        }
        adapter = btAdapter
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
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

    /** Starts (or keeps) the HID registration while this transport is selected. */
    fun start() {
        if (!initialized) return
        wanted = true
        val enabled = safeIsEnabled()
        if (!enabled) {
            state = state.copy(bluetoothEnabled = false)
            return
        }
        if (state.bluetoothEnabled != enabled) state = state.copy(bluetoothEnabled = true)
        if (attemptIndex == 0 && !state.registered) {
            lastFailure = ""
            lastFailureKind = KIND_UNKNOWN
        }
        // After all variants failed, keep the error until the user taps Retry
        // (retryRegistration) or re-selects the transport.
        if (attemptIndex >= VARIANTS.size && state.error != null) return
        registerNext()
    }

    /** Stops the HID registration and releases the profile proxy. */
    @SuppressLint("MissingPermission")
    fun stop() {
        wanted = false
        cancelTimers()
        pendingConnectDevice = null
        pendingBondDevice = null
        val connected = connectedDevice
        if (connected != null) {
            try {
                hidDevice?.disconnect(connected)
            } catch (_: Throwable) {
                // Best effort while switching transports.
            }
        }
        registering = false
        closing = true
        runCatching { hidDevice?.unregisterApp() }
        hidDevice = null
        closing = false
        clearConnection()
        bootProtocol = false
        attemptIndex = 0
        registeredVariant = null
        state = state.copy(
            registered = false,
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = null
        )
    }

    /** Called by the UI once permissions are granted and Bluetooth is enabled. */
    fun ensureRegistered() {
        if (!initialized) return
        val enabled = safeIsEnabled()
        if (enabled != state.bluetoothEnabled) {
            state = state.copy(bluetoothEnabled = enabled)
        }
        if (wanted && enabled && hasConnectPermission(requireContext())) {
            if (attemptIndex >= VARIANTS.size && state.error != null) return
            registerNext()
        }
    }

    /** Explicit user request; clears a previous error and restarts the attempts. */
    @SuppressLint("MissingPermission")
    fun retryRegistration() {
        if (!initialized || !wanted) return
        if (!safeIsEnabled() || !hasConnectPermission(requireContext())) return
        cancelTimers()
        closing = true
        runCatching { hidDevice?.unregisterApp() }
        hidDevice = null
        closing = false
        registering = false
        attemptIndex = 0
        lastFailure = ""
        lastFailureKind = KIND_UNKNOWN
        state = state.copy(error = null, pendingName = null, pendingAddress = null)
        registerNext()
    }

    private fun registerNext() {
        if (!initialized || !wanted) return
        if (state.registered || registering || hidDevice != null) return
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
        if (attemptIndex >= VARIANTS.size) {
            failAll()
            return
        }
        val variant = VARIANTS[attemptIndex]
        attemptIndex += 1
        registering = true
        diagAdd("classic: attempt ${attemptIndex}/${VARIANTS.size} (${variant.label})")
        val requested = try {
            btAdapter.getProfileProxy(ctx, serviceListener, BluetoothProfile.HID_DEVICE)
        } catch (e: Throwable) {
            diagAdd("classic: getProfileProxy threw ${e.javaClass.simpleName}")
            false
        }
        if (!requested) {
            diagAdd("classic: getProfileProxy=false")
            onAttemptFailed("getProfileProxy=false", KIND_UNAVAILABLE)
        }
    }

    private fun scheduleWatchdog() {
        watchdogRunnable?.let { mainHandler?.removeCallbacks(it) }
        val runnable = Runnable {
            if (wanted && registering && !state.registered) {
                diagAdd("classic: no onAppStatusChanged within ${REGISTER_TIMEOUT_MS} ms")
                onAttemptFailed("no callback from the Bluetooth stack", KIND_FAILED)
            }
        }
        watchdogRunnable = runnable
        mainHandler?.postDelayed(runnable, REGISTER_TIMEOUT_MS)
    }

    private fun scheduleRetry(reason: String, delayMs: Long) {
        if (!wanted) return
        registering = false
        if (attemptIndex >= VARIANTS.size) {
            failAll()
            return
        }
        diagAdd("classic: retry in ${delayMs} ms ($reason)")
        retryRunnable?.let { mainHandler?.removeCallbacks(it) }
        val runnable = Runnable {
            retryRunnable = null
            registerNext()
        }
        retryRunnable = runnable
        mainHandler?.postDelayed(runnable, delayMs)
    }

    private fun onAttemptFailed(reason: String, kind: Int) {
        lastFailure = reason
        lastFailureKind = kind
        registering = false
        watchdogRunnable?.let { mainHandler?.removeCallbacks(it) }
        watchdogRunnable = null
        closeCurrentProxy()
        if (!wanted) return
        if (attemptIndex < VARIANTS.size) {
            // Keep the error hidden while more variants are still being tried.
            state = state.copy(error = null, pendingName = null, pendingAddress = null)
            scheduleRetry(reason, RETRY_DELAYS_MS[(attemptIndex - 1).coerceIn(0, RETRY_DELAYS_MS.size - 1)])
        } else {
            failAll()
        }
    }

    private fun failAll() {
        registering = false
        val message = when (lastFailureKind) {
            KIND_UNAVAILABLE -> "Bluetooth HID недоступен на этом телефоне"
            KIND_PERMISSION -> "Нет разрешения Bluetooth. Разрешите доступ в настройках приложения."
            else -> "Не удалось включить режим HID-мыши на этом телефоне"
        }
        diagAdd("classic: failed — $message ($lastFailure)")
        state = state.copy(error = message, pendingName = null, pendingAddress = null)
        onRegistrationFailed?.invoke()
    }

    @SuppressLint("MissingPermission")
    private fun closeCurrentProxy() {
        val hid = hidDevice
        hidDevice = null
        if (hid != null) {
            closing = true
            try {
                hid.unregisterApp()
            } catch (_: Throwable) {
                // Proxy may already be gone.
            }
            closing = false
            adapter?.let { closeProxy(hid) }
        }
    }

    private fun cancelTimers() {
        retryRunnable?.let { mainHandler?.removeCallbacks(it) }
        retryRunnable = null
        watchdogRunnable?.let { mainHandler?.removeCallbacks(it) }
        watchdogRunnable = null
        mainHandler?.removeCallbacks(disconnectWatchdog)
    }

    private fun clearConnection() {
        connectedDevice = null
        connectingDevice = null
        pressedButtons = 0
        clickGeneration += 1
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        if (!initialized || !wanted) return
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
            registerNext()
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
            pressedButtons = 0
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
        watchdogRunnable?.let { mainHandler?.removeCallbacks(it) }
        watchdogRunnable = null
        if (!plugged) {
            if (closing) return
            diagAdd("classic: app unregistered by stack (plugged=false)")
            clearConnection()
            bootProtocol = false
            state = state.copy(
                registered = false,
                connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                deviceName = null,
                deviceAddress = null,
                pendingName = null,
                pendingAddress = null
            )
            if (wanted) {
                closeCurrentProxy()
                attemptIndex = 0
                scheduleRetry("app unregistered", 900L)
            }
            return
        }
        registeredVariant = VARIANTS[(attemptIndex - 1).coerceIn(0, VARIANTS.size - 1)].label
        diagAdd("classic: registered (${registeredVariant ?: "?"})")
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
        pressedButtons = 0
        clickGeneration += 1
        diagAdd("classic: connected to ${device.address.takeLast(5)}")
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
        // Ignore events that belong to some other device.
        if (!isConnectedDevice && !isConnectingDevice && !isPendingTarget) return

        mainHandler?.removeCallbacks(disconnectWatchdog)
        if (isConnectingDevice) connectingDevice = null
        if (isConnectedDevice) {
            connectedDevice = null
            pressedButtons = 0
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
        cancelTimers()
        pendingConnectDevice = null
        pendingBondDevice = null
        clearConnection()
        bootProtocol = false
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
        if (wanted && hasConnectPermission(requireContext())) {
            attemptIndex = 0
            registerNext()
        }
    }

    private fun onBluetoothTurnedOff() {
        cancelTimers()
        pendingConnectDevice = null
        pendingBondDevice = null
        clearConnection()
        bootProtocol = false
        registering = false
        hidDevice = null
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

    private fun diagAdd(line: String) {
        val lines = (diagnostics.lines() + line).filter { it.isNotBlank() }.takeLast(14)
        diagnostics = lines.joinToString("\n")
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

    private const val KIND_UNKNOWN = 0
    private const val KIND_UNAVAILABLE = 1
    private const val KIND_PERMISSION = 2
    private const val KIND_FAILED = 3
}
