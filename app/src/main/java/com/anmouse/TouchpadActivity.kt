package com.anmouse

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Fullscreen touchpad. Everything is hidden behind a single solid color with
 * optional ripple and comet-trail effects. Back always asks for confirmation.
 */
class TouchpadActivity : ComponentActivity() {

    private var touchpadView: TouchpadView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HidController.init(applicationContext)

        val settings = SettingsStore(this).load()

        configureWindow()
        setContent {
            TouchpadScreen(
                settings = settings,
                onExit = { finish() },
                onViewCreated = { touchpadView = it }
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun configureWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        window.decorView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyGestureExclusionRects()
        }
        hideSystemBars()
        applyGestureExclusionRects()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        WindowCompat.setDecorFitsSystemWindows(window, false)
    }

    /**
     * Best-effort gesture lock: mark the whole root view as a gesture exclusion
     * area, on top of immersive sticky mode. Whether every OEM honors this for
     * the notification shade is up to the firmware; no app without device-owner
     * privileges can disable the shade globally.
     */
    private fun applyGestureExclusionRects() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val decor = window.decorView
        decor.post {
            val width = decor.width
            val height = decor.height
            if (width > 0 && height > 0) {
                try {
                    decor.systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
                } catch (_: Throwable) {
                    // Never let a gesture-lock hint interfere with touch input.
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        applyGestureExclusionRects()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            applyGestureExclusionRects()
        }
    }

    override fun onPause() {
        // Leaving the touchpad must never leave a mouse button pressed on the PC.
        touchpadView?.clearDragState()
        HidController.cancelPendingClick()
        super.onPause()
    }

    override fun onDestroy() {
        touchpadView?.clearDragState()
        touchpadView = null
        HidController.cancelPendingClick()
        super.onDestroy()
    }
}

@Composable
private fun TouchpadScreen(
    settings: MouseSettings,
    onExit: () -> Unit,
    onViewCreated: (TouchpadView) -> Unit = {}
) {
    val hidState = HidController.state
    val connected = hidState.isConnected
    var hadConnection by remember { mutableStateOf(connected) }
    var connectionLost by remember { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }

    LaunchedEffect(connected) {
        if (connected) {
            hadConnection = true
            connectionLost = false
        } else if (hadConnection) {
            HidController.cancelPendingClick()
            connectionLost = true
        }
    }

    BackHandler(enabled = true) {
        if (connectionLost) {
            onExit()
        } else {
            showExitDialog = true
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            factory = { context ->
                TouchpadView(context, interactive = true).also {
                    it.applySettings(settings)
                    onViewCreated(it)
                }
            },
            update = { view ->
                view.applySettings(settings)
                view.setConnected(connected)
            },
            modifier = Modifier.fillMaxSize()
        )
    }

    if (connectionLost) {
        AlertDialog(
            onDismissRequest = { /* Only the explicit button leaves this state. */ },
            containerColor = Color(0xFF141D27),
            shape = RoundedCornerShape(26.dp),
            title = {
                Text(
                    text = "Связь с ПК потеряна",
                    color = Color(0xFFF4F7FA),
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Bluetooth-соединение закрылось. Курсор больше не управляется — вернитесь в настройки и подключите компьютер заново.",
                    color = Color(0xFFAFBDCA),
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onExit,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFC8FF4D))
                ) {
                    Text("В настройки", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    } else if (showExitDialog) {
        AlertDialog(
            onDismissRequest = { showExitDialog = false },
            containerColor = Color(0xFF141D27),
            shape = RoundedCornerShape(26.dp),
            title = {
                Text(
                    text = "Выйти из тачпада?",
                    color = Color(0xFFF4F7FA),
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Телефон перестанет управлять курсором, пока вы снова не запустите режим тачпада.",
                    color = Color(0xFFAFBDCA),
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExitDialog = false
                        onExit()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFC8FF4D))
                ) {
                    Text("Выйти", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showExitDialog = false },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF9AA9B8))
                ) {
                    Text("Остаться", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
            }
        )
    }
}
