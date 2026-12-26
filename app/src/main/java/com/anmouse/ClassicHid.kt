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
 * Registers the phone as a boot-compatible 3-button mouse with wheel. Every
 * registration attempt gets its own generation token and its own profile
 * callback, so late/stale callbacks from an abandoned attempt can never reset
 * or disturb the current one. Each attempt also has a timeout for the profile
 * proxy connection and for the registerApp() callback.
 */
internal object ClassicHid {
    private const val APP_NAME = "an mouse"
    private const val APP_DESCRIPTION = "Bluetooth touchpad"
    private const val APP_PROVIDER = "an mouse"
    private const val DISCONNECT_TIMEOUT_MS = 2500L
    private const val PROXY_TIMEOUT_MS = 2500L
    private const val REGISTER_TIMEOUT_MS = 4000L
    private const val CONNECT_TIMEOUT_MS = 12000L
    private const val CLICK_HOLD_MS = 60L
    private const val AUTO_ATTEMPTS = 2
    private const val MAX_ABNORMAL_UNREGISTERS = 3

    private data class RegistrationVariant(
        val label: String,
        val subclass: Byte,
        val descriptor: ByteArray,
        val useQos: Boolean
    )

    // Composite (mouse + keyboard for Ctrl+wheel zoom) variants go first so the
    // first two AUTO attempts prefer a descriptor that supports zoom; mouse-only
    // variants remain as a last-resort fallback for explicit "Classic" mode.
    private val VARIANTS = listOf(
        RegistrationVariant("combo/3btn", BluetoothHidDevice.SUBCLASS1_COMBO, MouseReport.DESCRIPTOR_COMBO_3_BUTTON, false),
        RegistrationVariant("combo/3btn/qos", BluetoothHidDevice.SUBCLASS1_COMBO, MouseReport.DESCRIPTOR_COMBO_3_BUTTON, true),
        RegistrationVariant("mouse/3btn", BluetoothHidDevice.SUBCLASS1_MOUSE, MouseReport.DESCRIPTOR_3_BUTTON, false),
        RegistrationVariant("mouse/3btn/qos", BluetoothHidDevice.SUBCLASS1_MOUSE, MouseReport.DESCRIPTOR_3_BUTTON, true),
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
    private var autoMode = false

    /** Incremented on every new attempt, failure, stop or retry; stale callbacks are ignored. */
    private var generation = 0

    private var connectedDevice: BluetoothDevice? = null
    private var connectingDevice: BluetoothDevice? = null
    private var pendingConnectDevice: BluetoothDevice? = null
    private var pendingBondDevice: BluetoothDevice? = null

    private var pressedButtons = 0
    private var clickGeneration = 0
    private var bootProtocol = false
    private var ctrlHeld = false
    private var zoomSkipLogged = false

    /** True when the registered variant carries the keyboard Report ID 2 collection. */
    private val hasKeyboardDescriptor: Boolean
        get() = registeredVariant?.startsWith("combo/") == true

    private var attemptIndex = 0
    private var registeredVariant: String? = null
    private var lastFailure: String = ""
    private var lastFailureKind: Int = KIND_UNKNOWN
    private var abnormalUnregisters = 0

    private var retryRunnable: Runnable? = null
    private var attemptWatchdogRunnable: Runnable? = null
    private var connectWatchdogRunnable: Runnable? = null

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

    /**
     * Each getProfileProxy() call gets a listener bound to the attempt's
     * generation. A late onServiceConnected() from an older attempt closes its
     * proxy instead of being mistaken for the current attempt's proxy.
     */
    private fun createServiceListener(gen: Int) = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            mainHandler?.post { handleServiceConnected(gen, profile, proxy) }
        }

        override fun onServiceDisconnected(profile: Int) {
            mainHandler?.post { handleServiceDisconnected(gen, profile) }
        }
    }

    /**
     * Each registerApp() call gets its own callback bound to the attempt's
     * generation. onAppStatusChanged(false) emitted by unregisterApp() during
     * cleanup lands on an old callback and is ignored.
     */
    private fun createHidCallback(gen: Int) = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, plugged: Boolean) {
            mainHandler?.post { handleAppStatusChanged(gen, plugged, pluggedDevice) }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, newState: Int) {
            mainHandler?.post { handleConnectionStateChanged(gen, device, newState) }
        }

        @SuppressLint("MissingPermission")
        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            mainHandler?.post {
                if (gen != generation) return@post
                val disconnected = try {
                    hidDevice?.disconnect(device) == true
                } catch (_: Throwable) {
                    false
                }
                if (!disconnected) {
                    handleConnectionStateChanged(gen, device, BluetoothHidDevice.STATE_DISCONNECTED)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            mainHandler?.post {
                if (gen != generation) return@post
                try {
                    if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                        val reportSize = when (id.toInt()) {
                            MouseReport.REPORT_ID_KEYBOARD -> 8
                            MouseReport.REPORT_ID_MOUSE -> 4
                            else -> if (bufferSize in 1..8) bufferSize else 4
                        }
                        val report = ByteArray(reportSize)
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
                if (gen != generation) return@post
                try {
                    hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                } catch (_: Throwable) {
                    // No output/feature reports are implemented.
                }
            }
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            mainHandler?.post {
                if (gen == generation && isCurrentTarget(device)) {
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

    /**
     * In AUTO mode only the first few variants are tried so the facade can
     * fall back to BLE quickly; explicit classic mode tries all variants.
     */
    fun setAutoMode(enabled: Boolean) {
        autoMode = enabled
        if (attemptIndex > effectiveLimit()) attemptIndex = effectiveLimit()
    }

    private fun effectiveLimit(): Int =
        if (autoMode) AUTO_ATTEMPTS.coerceAtMost(VARIANTS.size) else VARIANTS.size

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
            abnormalUnregisters = 0
        }
        // After all variants failed, keep the error until the user taps Retry
        // (retryRegistration) or re-selects the transport.
        if (attemptIndex >= effectiveLimit() && state.error != null) return
        registerNext()
    }

    /** Stops the HID registration and releases the profile proxy. */
    @SuppressLint("MissingPermission")
    fun stop() {
        wanted = false
        generation += 1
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
        closeCurrentProxy()
        clearConnection()
        bootProtocol = false
        attemptIndex = 0
        registeredVariant = null
        zoomSkipLogged = false
        abnormalUnregisters = 0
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
            if (attemptIndex >= effectiveLimit() && state.error != null) return
            registerNext()
        }
    }

    /** Explicit user request; clears a previous error and restarts the attempts. */
    @SuppressLint("MissingPermission")
    fun retryRegistration() {
        if (!initialized || !wanted) return
        if (!safeIsEnabled() || !hasConnectPermission(requireContext())) return
        generation += 1
        cancelTimers()
        closeCurrentProxy()
        registering = false
        attemptIndex = 0
        registeredVariant = null
        ctrlHeld = false
        zoomSkipLogged = false
        lastFailure = ""
        lastFailureKind = KIND_UNKNOWN
        abnormalUnregisters = 0
        state = state.copy(
            registered = false,
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            error = null,
            pendingName = null,
            pendingAddress = null
        )
        registerNext()
    }

    private fun registerNext() {
        if (!initialized || !wanted) return
        if (state.registered || registering) return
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
        if (hidDevice != null) closeCurrentProxy()
        val limit = effectiveLimit()
        if (attemptIndex >= limit) {
            failAll()
            return
        }
        val variant = VARIANTS[attemptIndex]
        attemptIndex += 1
        registering = true
        generation += 1
        val gen = generation
        retryRunnable?.let { mainHandler?.removeCallbacks(it) }
        retryRunnable = null
        diagAdd("classic: attempt $attemptIndex/$limit (${variant.label})")
        scheduleProxyWatchdog(gen)
        val requested = try {
            btAdapter.getProfileProxy(ctx, createServiceListener(gen), BluetoothProfile.HID_DEVICE)
        } catch (e: Throwable) {
            diagAdd("classic: getProfileProxy threw ${e.javaClass.simpleName}")
            false
        }
        if (!requested) {
            diagAdd("classic: getProfileProxy=false")
            handleAttemptFailure(gen, "getProfileProxy=false", KIND_UNAVAILABLE)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleServiceConnected(gen: Int, profile: Int, proxy: BluetoothProfile) {
        if (profile != BluetoothProfile.HID_DEVICE) {
            closeProxy(proxy)
            return
        }
        if (gen != generation || !wanted || !registering) {
            closeProxy(proxy)
            diagAdd("classic: stale proxy closed")
            return
        }
        if (!safeIsEnabled()) {
            closeProxy(proxy)
            handleAttemptFailure(gen, "Bluetooth disabled", KIND_FAILED)
            return
        }
        val hid = proxy as? BluetoothHidDevice
        if (hid == null) {
            closeProxy(proxy)
            handleAttemptFailure(gen, "proxy is not BluetoothHidDevice", KIND_UNAVAILABLE)
            return
        }
        hidDevice = hid
        diagAdd("classic: profile connected")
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
                createHidCallback(gen)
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
            handleAttemptFailure(gen, failure ?: "registerApp=false", kind)
        } else {
            diagAdd("classic: registerApp=true (${variant.label}), waiting for callback")
            scheduleRegisterWatchdog(gen)
        }
    }

    private fun handleServiceDisconnected(gen: Int, profile: Int) {
        if (profile != BluetoothProfile.HID_DEVICE) return
        if (gen != generation) return
        hidDevice = null
        registering = false
        generation += 1
        cancelTimers()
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
        diagAdd("classic: profile service disconnected")
        if (wanted && safeIsEnabled() && hasConnectPermission(requireContext())) {
            attemptIndex = 0
            scheduleRetry("profile service disconnected", 800L)
        }
    }

    private fun scheduleProxyWatchdog(gen: Int) {
        cancelAttemptWatchdog()
        val runnable = Runnable {
            if (gen == generation && wanted && registering && hidDevice == null && !state.registered) {
                diagAdd("classic: no profile proxy within ${PROXY_TIMEOUT_MS} ms")
                handleAttemptFailure(gen, "HID profile is not available", KIND_UNAVAILABLE)
            }
        }
        attemptWatchdogRunnable = runnable
        mainHandler?.postDelayed(runnable, PROXY_TIMEOUT_MS)
    }

    private fun scheduleRegisterWatchdog(gen: Int) {
        cancelAttemptWatchdog()
        val runnable = Runnable {
            if (gen == generation && wanted && registering && !state.registered) {
                diagAdd("classic: no onAppStatusChanged within ${REGISTER_TIMEOUT_MS} ms")
                handleAttemptFailure(gen, "no callback from the Bluetooth stack", KIND_FAILED)
            }
        }
        attemptWatchdogRunnable = runnable
        mainHandler?.postDelayed(runnable, REGISTER_TIMEOUT_MS)
    }

    private fun cancelAttemptWatchdog() {
        attemptWatchdogRunnable?.let { mainHandler?.removeCallbacks(it) }
        attemptWatchdogRunnable = null
    }

    private fun cancelConnectWatchdog() {
        connectWatchdogRunnable?.let { mainHandler?.removeCallbacks(it) }
        connectWatchdogRunnable = null
    }

    private fun scheduleConnectWatchdog(device: BluetoothDevice) {
        cancelConnectWatchdog()
        val gen = generation
        val address = device.address
        val name = safeDeviceName(device)
        val runnable = Runnable {
            if (gen == generation &&
                state.connectionState == BluetoothHidDevice.STATE_CONNECTING &&
                connectingDevice?.address == address
            ) {
                diagAdd("classic: connect timed out")
                connectingDevice = null
                state = state.copy(
                    connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
                    pendingName = null,
                    pendingAddress = null,
                    error = "Не удалось подключиться к «$name». Убедитесь, что Bluetooth на ПК включён, и повторите попытку."
                )
            }
        }
        connectWatchdogRunnable = runnable
        mainHandler?.postDelayed(runnable, CONNECT_TIMEOUT_MS)
    }

    private fun scheduleRetry(reason: String, delayMs: Long) {
        if (!wanted) return
        registering = false
        if (attemptIndex >= effectiveLimit()) {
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

    private fun handleAttemptFailure(gen: Int, reason: String, kind: Int) {
        if (gen != generation) return
        lastFailure = reason
        lastFailureKind = kind
        registering = false
        cancelAttemptWatchdog()
        // Invalidate every callback belonging to this attempt before cleanup:
        // unregisterApp() will emit onAppStatusChanged(false) on the old callback.
        generation += 1
        closeCurrentProxy()
        if (!wanted) return
        if (attemptIndex < effectiveLimit()) {
            // Keep the error hidden while more variants are still being tried.
            state = state.copy(error = null, pendingName = null, pendingAddress = null)
            val delay = RETRY_DELAYS_MS[(attemptIndex - 1).coerceIn(0, RETRY_DELAYS_MS.size - 1)]
            scheduleRetry(reason, delay)
        } else {
            failAll()
        }
    }

    private fun failAll() {
        registering = false
        cancelAttemptWatchdog()
        cancelConnectWatchdog()
        val message = when (lastFailureKind) {
            KIND_UNAVAILABLE -> "Bluetooth HID недоступен на этом телефоне"
            KIND_PERMISSION -> "Нет разрешения Bluetooth. Разрешите доступ в настройках приложения."
            else -> "Не удалось включить режим HID-мыши на этом телефоне"
        }
        diagAdd("classic: failed — $message ($lastFailure)")
        state = state.copy(
            registered = false,
            connectionState = BluetoothHidDevice.STATE_DISCONNECTED,
            deviceName = null,
            deviceAddress = null,
            pendingName = null,
            pendingAddress = null,
            error = message
        )
        onRegistrationFailed?.invoke()
    }

    @SuppressLint("MissingPermission")
    private fun closeCurrentProxy() {
        val hid = hidDevice
        hidDevice = null
        if (hid != null) {
            try {
                hid.unregisterApp()
            } catch (_: Throwable) {
                // Proxy may already be gone.
            }
            closeProxy(hid)
        }
    }

    private fun cancelTimers() {
        retryRunnable?.let { mainHandler?.removeCallbacks(it) }
        retryRunnable = null
        cancelAttemptWatchdog()
        cancelConnectWatchdog()
        mainHandler?.removeCallbacks(disconnectWatchdog)
    }

    private fun clearConnection() {
        connectedDevice = null
        connectingDevice = null
        pressedButtons = 0
        ctrlHeld = false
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
            // HID registration may still be finishing, or a previous attempt
            // series has finished with an error: restart it for this request.
            if (attemptIndex >= effectiveLimit() && state.error != null) {
                generation += 1
                cancelTimers()
                closeCurrentProxy()
                registering = false
                attemptIndex = 0
                lastFailure = ""
                lastFailureKind = KIND_UNKNOWN
                abnormalUnregisters = 0
                state = state.copy(registered = false, error = null)
            }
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
                scheduleConnectWatchdog(device)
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
        cancelConnectWatchdog()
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
            ctrlHeld = false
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
     * active. Returns false when the registered mouse-only fallback variant has
     * no keyboard collection.
     */
    fun setZoomModifier(hold: Boolean): Boolean {
        if (!state.isConnected) return false
        if (hold) {
            if (ctrlHeld) return true
            if (!hasKeyboardDescriptor) {
                if (!zoomSkipLogged) {
                    zoomSkipLogged = true
                    diagAdd("classic: zoom unavailable (mouse-only fallback descriptor)")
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
        // The composite descriptor prefixes mouse reports with Report ID 1;
        // the mouse-only fallback descriptor has no Report ID (id 0).
        val reportId = if (!bootProtocol && hasKeyboardDescriptor) MouseReport.REPORT_ID_MOUSE else 0
        return try {
            hid.sendReport(device, reportId, report)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sends an 8-byte keyboard report (Report ID 2) carrying only modifier
     * bits, no key codes. Used to hold Left Ctrl around pinch zoom wheel reports.
     */
    @SuppressLint("MissingPermission")
    private fun sendKeyboard(modifierMask: Int): Boolean {
        if (!state.isConnected || !hasKeyboardDescriptor || bootProtocol) return false
        val hid = hidDevice ?: return false
        val device = connectedDevice ?: return false
        val report = ByteArray(8)
        report[0] = (modifierMask and 0xFF).toByte()
        return try {
            hid.sendReport(device, MouseReport.REPORT_ID_KEYBOARD, report)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleAppStatusChanged(gen: Int, plugged: Boolean, pluggedDevice: BluetoothDevice?) {
        if (gen != generation) return
        if (!plugged) {
            registering = false
            cancelAttemptWatchdog()
            if (!wanted) return
            if (state.registered) {
                // The stack dropped our registration while the transport was active.
                diagAdd("classic: app unregistered by stack")
                generation += 1
                clearConnection()
                bootProtocol = false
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
                closeCurrentProxy()
                abnormalUnregisters += 1
                if (abnormalUnregisters > MAX_ABNORMAL_UNREGISTERS) {
                    lastFailure = "app unregistered by stack"
                    lastFailureKind = KIND_FAILED
                    failAll()
                } else {
                    attemptIndex = 0
                    scheduleRetry("app unregistered by stack", 900L)
                }
            } else {
                // registerApp() was accepted but the stack rejected the app:
                // count it as a failed attempt and move on to the next variant.
                handleAttemptFailure(gen, "app registration rejected by stack", KIND_FAILED)
            }
            return
        }
        registering = false
        cancelAttemptWatchdog()
        abnormalUnregisters = 0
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

    private fun handleConnectionStateChanged(gen: Int, device: BluetoothDevice, newState: Int) {
        if (gen != generation) return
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
                scheduleConnectWatchdog(device)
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
        cancelConnectWatchdog()
        mainHandler?.removeCallbacks(disconnectWatchdog)
        connectedDevice = device
        connectingDevice = null
        pendingConnectDevice = null
        pendingBondDevice = null
        pressedButtons = 0
        ctrlHeld = false
        zoomSkipLogged = false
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

        cancelConnectWatchdog()
        mainHandler?.removeCallbacks(disconnectWatchdog)
        if (isConnectingDevice) connectingDevice = null
        if (isConnectedDevice) {
            connectedDevice = null
            pressedButtons = 0
            ctrlHeld = false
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
        generation += 1
        cancelTimers()
        pendingConnectDevice = null
        pendingBondDevice = null
        clearConnection()
        bootProtocol = false
        registering = false
        closeCurrentProxy()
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
            lastFailure = ""
            lastFailureKind = KIND_UNKNOWN
            abnormalUnregisters = 0
            registerNext()
        }
    }

    private fun onBluetoothTurnedOff() {
        generation += 1
        cancelTimers()
        pendingConnectDevice = null
        pendingBondDevice = null
        clearConnection()
        bootProtocol = false
        registering = false
        val hid = hidDevice
        hidDevice = null
        if (hid != null) closeProxy(hid)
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
        cancelConnectWatchdog()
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
        val lines = (diagnostics.lines() + line).filter { it.isNotBlank() }.takeLast(20)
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
