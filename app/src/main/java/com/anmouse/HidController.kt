package com.anmouse

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Facade over the two Bluetooth transports:
 *
 *  - [ClassicHid]: BluetoothHidDevice profile (classic Bluetooth HID mouse).
 *  - [BleHid]: BLE HID over GATT (HOGP) peripheral, used as a fallback on
 *    phones/stacks where the classic HID Device profile is unavailable.
 *
 * The facade owns the user's transport choice (persisted in shared prefs),
 * performs the automatic classic → BLE fallback and dispatches mouse reports
 * to the active transport.
 */
object HidController {
    const val TRANSPORT_AUTO = 0
    const val TRANSPORT_CLASSIC = 1
    const val TRANSPORT_BLE = 2

    private const val UI_PREFS = "an_mouse_ui"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_AUTO_BLE = "auto_ble"

    data class State(
        val initialized: Boolean = false,
        val bluetoothAvailable: Boolean = true,
        val bluetoothEnabled: Boolean = false,
        val registered: Boolean = false,
        val connectionState: Int = BluetoothHidDevice.STATE_DISCONNECTED,
        /** Name of the host PC currently connected. */
        val deviceName: String? = null,
        val deviceAddress: String? = null,
        /** Target PC while bonding / connecting (classic transport). */
        val pendingName: String? = null,
        val pendingAddress: String? = null,
        val error: String? = null,
        /** Selected transport mode: [TRANSPORT_AUTO], [TRANSPORT_CLASSIC] or [TRANSPORT_BLE]. */
        val transport: Int = TRANSPORT_AUTO,
        /** Transport that is currently running. */
        val activeTransport: Int = TRANSPORT_CLASSIC,
        /** BLE only: advertising is active and the phone is waiting for the PC to connect. */
        val waitingForHost: Boolean = false,
        /** One-off hint, e.g. that the classic HID profile was unavailable and BLE was enabled. */
        val notice: String? = null,
        /** Technical diagnostics shown in an expandable block. */
        val diagnostics: String = ""
    ) {
        val isConnected: Boolean
            get() = registered && connectionState == BluetoothHidDevice.STATE_CONNECTED

        val isBle: Boolean
            get() = activeTransport == TRANSPORT_BLE
    }

    private var initialized = false
    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null

    private var selectedTransport by mutableStateOf(TRANSPORT_AUTO)
    private var currentTransport by mutableStateOf(TRANSPORT_CLASSIC)
    private var noticeText by mutableStateOf<String?>(null)

    /** Computed from both engines; reading it in Compose tracks their snapshot states. */
    val state: State
        get() {
            val isBle = currentTransport == TRANSPORT_BLE
            val base = if (isBle) BleHid.state else ClassicHid.state
            return State(
                initialized = base.initialized,
                bluetoothAvailable = base.bluetoothAvailable,
                bluetoothEnabled = base.bluetoothEnabled,
                registered = base.registered,
                connectionState = base.connectionState,
                deviceName = base.deviceName,
                deviceAddress = base.deviceAddress,
                pendingName = base.pendingName,
                pendingAddress = base.pendingAddress,
                error = base.error,
                transport = selectedTransport,
                activeTransport = currentTransport,
                waitingForHost = isBle && base.waitingForHost,
                notice = noticeText,
                diagnostics = buildDiagnostics()
            )
        }

    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        val uiPrefs = app.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
        prefs = uiPrefs

        ClassicHid.init(app)
        BleHid.init(app)
        ClassicHid.onRegistrationFailed = { onClassicRegistrationFailed() }
        BleHid.onRegistrationFailed = { /* Error stays in BleHid.state; UI shows it. */ }

        selectedTransport = normalizeTransport(uiPrefs.getInt(KEY_TRANSPORT, TRANSPORT_AUTO))
        currentTransport = resolveTransport(uiPrefs)
        ClassicHid.setAutoMode(selectedTransport == TRANSPORT_AUTO)
        noticeText = null
        initialized = true
    }

    /** Called by the UI once permissions are granted and Bluetooth is enabled. */
    fun ensureRegistered() {
        if (!initialized) return
        if (currentTransport == TRANSPORT_BLE) {
            BleHid.start()
            BleHid.ensureRegistered()
        } else {
            ClassicHid.start()
            ClassicHid.ensureRegistered()
        }
    }

    /** Explicit user request from the error banner; retries the active transport. */
    fun retryRegistration() {
        if (!initialized) return
        noticeText = null
        if (currentTransport == TRANSPORT_BLE) {
            BleHid.retryRegistration()
        } else {
            ClassicHid.retryRegistration()
        }
    }

    /**
     * Switches the transport mode chosen in settings. Stops the current
     * transport and starts the new one. Re-selecting AUTO re-probes the classic
     * HID profile even if BLE fallback was remembered.
     */
    fun setTransport(mode: Int) {
        if (!initialized) return
        val normalized = normalizeTransport(mode)
        if (normalized == selectedTransport && !(normalized == TRANSPORT_AUTO && currentTransport == TRANSPORT_BLE)) {
            return
        }
        stopActive()
        selectedTransport = normalized
        ClassicHid.setAutoMode(normalized == TRANSPORT_AUTO)
        noticeText = null
        val p = prefs
        p?.edit()?.putInt(KEY_TRANSPORT, normalized)?.apply()
        if (normalized == TRANSPORT_AUTO) {
            // Probe classic again; fall back to BLE automatically if it fails.
            p?.edit()?.putBoolean(KEY_AUTO_BLE, false)?.apply()
            currentTransport = TRANSPORT_CLASSIC
        } else {
            currentTransport = if (normalized == TRANSPORT_BLE) TRANSPORT_BLE else TRANSPORT_CLASSIC
        }
        startActive()
    }

    /** Classifies the active engine as connected or not (used by touchpad). */
    fun connect(device: BluetoothDevice) {
        if (!initialized) return
        if (currentTransport != TRANSPORT_BLE) {
            ClassicHid.connect(device)
        }
    }

    fun disconnect() {
        if (!initialized) return
        if (currentTransport == TRANSPORT_BLE) BleHid.disconnect() else ClassicHid.disconnect()
    }

    /** Sends a left (button = 1) or right (button = 2) click. */
    fun click(button: Int) {
        if (currentTransport == TRANSPORT_BLE) BleHid.click(button) else ClassicHid.click(button)
    }

    /**
     * Presses and holds [button] without auto-release (drag lock), or releases
     * the held button. Returns true when the requested state was applied.
     */
    fun holdButton(button: Int, hold: Boolean): Boolean =
        if (currentTransport == TRANSPORT_BLE) {
            BleHid.holdButton(button, hold)
        } else {
            ClassicHid.holdButton(button, hold)
        }

    fun moveBy(dxCounts: Int, dyCounts: Int) {
        if (currentTransport == TRANSPORT_BLE) BleHid.moveBy(dxCounts, dyCounts) else ClassicHid.moveBy(dxCounts, dyCounts)
    }

    fun scrollBy(notches: Int) {
        if (currentTransport == TRANSPORT_BLE) BleHid.scrollBy(notches) else ClassicHid.scrollBy(notches)
    }

    /**
     * Holds or releases Left Ctrl for pinch-to-zoom. Returns true when the
     * active transport can hold the modifier (composite HID descriptor and,
     * for BLE, keyboard report notifications enabled).
     */
    fun setZoomModifier(hold: Boolean): Boolean =
        if (currentTransport == TRANSPORT_BLE) {
            BleHid.setZoomModifier(hold)
        } else {
            ClassicHid.setZoomModifier(hold)
        }

    /** Pinch zoom: wheel notches sent while Left Ctrl is held (Ctrl + wheel). */
    fun zoomBy(notches: Int) {
        if (currentTransport == TRANSPORT_BLE) BleHid.zoomBy(notches) else ClassicHid.zoomBy(notches)
    }

    fun cancelPendingClick() {
        ClassicHid.cancelPendingClick()
        BleHid.cancelPendingClick()
    }

    fun safeDeviceName(device: BluetoothDevice?): String = ClassicHid.safeDeviceName(device)

    private fun startActive() {
        if (currentTransport == TRANSPORT_BLE) {
            BleHid.start()
        } else {
            ClassicHid.start()
        }
    }

    private fun stopActive() {
        if (currentTransport == TRANSPORT_BLE) {
            BleHid.stop()
        } else {
            ClassicHid.stop()
        }
    }

    private fun onClassicRegistrationFailed() {
        if (selectedTransport != TRANSPORT_AUTO || currentTransport != TRANSPORT_CLASSIC) return
        // Classic HID Device profile is not usable on this phone: remember that
        // and transparently switch to the BLE HID (HOGP) transport.
        prefs?.edit()?.putBoolean(KEY_AUTO_BLE, true)?.apply()
        ClassicHid.stop()
        ClassicHid.setAutoMode(selectedTransport == TRANSPORT_AUTO)
        currentTransport = TRANSPORT_BLE
        noticeText = "Классический HID недоступен на этом телефоне — включён BLE HID."
        BleHid.start()
        BleHid.ensureRegistered()
    }

    private fun normalizeTransport(mode: Int): Int = when (mode) {
        TRANSPORT_CLASSIC -> TRANSPORT_CLASSIC
        TRANSPORT_BLE -> TRANSPORT_BLE
        else -> TRANSPORT_AUTO
    }

    private fun resolveTransport(p: SharedPreferences): Int =
        when (selectedTransport) {
            TRANSPORT_CLASSIC -> TRANSPORT_CLASSIC
            TRANSPORT_BLE -> TRANSPORT_BLE
            else -> if (p.getBoolean(KEY_AUTO_BLE, false)) TRANSPORT_BLE else TRANSPORT_CLASSIC
        }

    private fun buildDiagnostics(): String {
        val sb = StringBuilder()
        sb.append("mode: ").append(modeLabel(selectedTransport))
            .append(" (active: ").append(modeLabel(currentTransport)).append(")\n")
        sb.append("phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(", Android ").append(Build.VERSION.RELEASE)
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        if (ClassicHid.diagnostics.isNotBlank()) {
            sb.append("— classic —\n").append(ClassicHid.diagnostics).append('\n')
        }
        if (BleHid.diagnostics.isNotBlank()) {
            sb.append("— ble —\n").append(BleHid.diagnostics)
        }
        return sb.toString().trim()
    }

    private fun modeLabel(mode: Int): String = when (mode) {
        TRANSPORT_CLASSIC -> "classic"
        TRANSPORT_BLE -> "ble"
        else -> "auto"
    }
}
