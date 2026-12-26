package com.anmouse.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.anmouse.BACKGROUND_OPTIONS
import com.anmouse.DeviceItem
import com.anmouse.HidController
import com.anmouse.MouseSettings
import com.anmouse.TouchpadView
import com.anmouse.colorLuminance
import com.anmouse.formatHexColor
import com.anmouse.parseHexColor
import java.util.Locale
import kotlin.math.roundToInt

private val CARD_SHAPE = RoundedCornerShape(24.dp)
private val DIALOG_SHAPE = RoundedCornerShape(26.dp)
private val DIALOG_BG = Color(0xFF141D27)

@Composable
fun SettingsScreen(
    settings: MouseSettings,
    onSettingsChange: (MouseSettings) -> Unit,
    hidState: HidController.State,
    hasPermissions: Boolean,
    permissionDenied: Boolean,
    bondedDevices: List<DeviceItem>,
    discoveredDevices: List<DeviceItem>,
    isDiscovering: Boolean,
    scanMessage: String?,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onToggleScan: () -> Unit,
    onMakeDiscoverable: () -> Unit,
    onConnect: (DeviceItem) -> Unit,
    onDisconnect: () -> Unit,
    onRetryHid: () -> Unit,
    onTransportChange: (Int) -> Unit,
    onStart: () -> Unit,
    initiallyShowDiagnostics: Boolean = false
) {
    var showCustomColorDialog by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        AnColors.BackgroundTop,
                        AnColors.Background,
                        AnColors.Background
                    )
                )
            )
    ) {
        BackgroundGlow()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 142.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item { Header() }

                item {
                    ConnectionCard(
                        state = hidState,
                        hasPermissions = hasPermissions,
                        permissionDenied = permissionDenied,
                        bondedDevices = bondedDevices,
                        discoveredDevices = discoveredDevices,
                        isDiscovering = isDiscovering,
                        scanMessage = scanMessage,
                        onRequestPermissions = onRequestPermissions,
                        onOpenAppSettings = onOpenAppSettings,
                        onEnableBluetooth = onEnableBluetooth,
                        onToggleScan = onToggleScan,
                        onMakeDiscoverable = onMakeDiscoverable,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onRetryHid = onRetryHid,
                        onTransportChange = onTransportChange,
                        initiallyShowDiagnostics = initiallyShowDiagnostics
                    )
                }

                item {
                    ControlsSection(
                        settings = settings,
                        onSettingsChange = onSettingsChange
                    )
                }

                item {
                    AppearanceSection(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        onCustomColorClick = { showCustomColorDialog = true }
                    )
                }

                item { FooterNote() }
            }

            StartBar(
                connected = hidState.isConnected,
                onStart = onStart,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }

    if (showCustomColorDialog) {
        CustomColorDialog(
            currentColor = settings.backgroundColor,
            onDismiss = { showCustomColorDialog = false },
            onApply = { color ->
                onSettingsChange(settings.copy(backgroundColor = color))
                showCustomColorDialog = false
            }
        )
    }
}

@Composable
private fun BackgroundGlow() {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(380.dp)
    ) {
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(AnColors.Accent.copy(alpha = 0.11f), Color.Transparent),
                center = Offset(size.width * 0.86f, size.height * 0.04f),
                radius = size.width * 0.72f
            )
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(AnColors.Blue.copy(alpha = 0.07f), Color.Transparent),
                center = Offset(size.width * 0.05f, size.height * 0.48f),
                radius = size.width * 0.62f
            )
        )
    }
}

@Composable
private fun Header() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp, start = 2.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Brush.linearGradient(listOf(AnColors.Accent, Color(0xFF96DB1B)))),
            contentAlignment = Alignment.Center
        ) {
            MouseGlyph(
                color = AnColors.OnAccent,
                modifier = Modifier.size(35.dp),
                strokeWidth = 1.9f
            )
        }
        Spacer(Modifier.width(13.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = AnColors.TextPrimary)) { append("an") }
                    withStyle(SpanStyle(color = AnColors.Accent)) { append(" mouse") }
                },
                fontSize = 31.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-1.1).sp,
                lineHeight = 34.sp
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Bluetooth-тачпад для ПК",
                color = AnColors.TextSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(AnColors.Surface)
                .border(1.dp, AnColors.Border, RoundedCornerShape(50))
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Text(
                text = "v1.1.3",
                color = AnColors.TextMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun PanelCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(CARD_SHAPE)
            .background(AnColors.Surface)
            .border(1.dp, AnColors.Border, CARD_SHAPE)
            .padding(18.dp),
        content = content
    )
}

@Composable
private fun SectionTitle(title: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, start = 2.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(20.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(AnColors.Accent)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = title,
            color = AnColors.TextPrimary,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.2).sp
        )
    }
}

@Composable
private fun CardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 12.dp),
        thickness = 1.dp,
        color = AnColors.BorderSoft
    )
}

@Composable
private fun ConnectionCard(
    state: HidController.State,
    hasPermissions: Boolean,
    permissionDenied: Boolean,
    bondedDevices: List<DeviceItem>,
    discoveredDevices: List<DeviceItem>,
    isDiscovering: Boolean,
    scanMessage: String?,
    initiallyShowDiagnostics: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onToggleScan: () -> Unit,
    onMakeDiscoverable: () -> Unit,
    onConnect: (DeviceItem) -> Unit,
    onDisconnect: () -> Unit,
    onRetryHid: () -> Unit,
    onTransportChange: (Int) -> Unit
) {
    val connected = state.isConnected
    val connecting = state.connectionState == android.bluetooth.BluetoothHidDevice.STATE_CONNECTING
    val disconnecting = state.connectionState == android.bluetooth.BluetoothHidDevice.STATE_DISCONNECTING
    val busy = connecting || disconnecting || state.pendingName != null
    val isBle = state.isBle
    val waiting = isBle && state.waitingForHost
    var showDiagnostics by remember { mutableStateOf(initiallyShowDiagnostics) }

    val statusColor = when {
        !state.bluetoothAvailable -> AnColors.Danger
        !hasPermissions -> AnColors.Warning
        !state.bluetoothEnabled -> AnColors.Warning
        connected -> AnColors.Connected
        state.error != null -> AnColors.Danger
        busy || waiting -> AnColors.Accent
        else -> AnColors.Blue
    }

    val title = when {
        !state.bluetoothAvailable -> "Bluetooth недоступен"
        !hasPermissions -> "Нужен доступ к Bluetooth"
        !state.bluetoothEnabled -> "Bluetooth выключен"
        connected -> state.deviceName ?: "Компьютер"
        state.error != null && !state.registered && !busy -> if (isBle) "BLE HID-режим недоступен" else "HID-режим недоступен"
        disconnecting -> "Отключение…"
        state.pendingName != null || connecting -> "Подключение…"
        waiting -> "Ожидание подключения ПК…"
        state.registered -> "Компьютер не выбран"
        else -> if (isBle) "Подготовка BLE HID-режима…" else "Подготовка HID-режима…"
    }

    val subtitle = when {
        !state.bluetoothAvailable -> "На этом телефоне нет Bluetooth"
        !hasPermissions -> if (isBle) {
            "Разрешите доступ, чтобы телефон работал как BLE HID-мышь"
        } else {
            "Разрешите доступ, чтобы находить ПК и работать как HID-мышь"
        }
        !state.bluetoothEnabled -> "Включите Bluetooth, чтобы продолжить"
        connected -> if (isBle) {
            "ПК подключён к телефону по BLE · можно запускать"
        } else {
            "Телефон виден ПК как HID-мышь · можно запускать"
        }
        disconnecting -> "Отключаем телефон от компьютера…"
        state.error != null && !state.registered && !busy -> if (isBle) {
            "Не удалось запустить BLE HID на этом телефоне"
        } else {
            "Телефон не смог зарегистрироваться как HID-устройство"
        }
        state.pendingName != null && (connecting || state.registered) -> "Подтвердите сопряжение на телефоне и ПК, если появится запрос"
        busy -> "Подтвердите сопряжение на телефоне и ПК, если появится запрос"
        waiting -> "Телефон виден как «an mouse». На ПК: Bluetooth → Добавить устройство → an mouse"
        state.registered -> "Выберите компьютер ниже или найдите новый"
        else -> if (isBle) "Запускаем BLE-рекламу и GATT-сервер…" else "Регистрируем телефон в системе как HID-устройство…"
    }

    PanelCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color = statusColor, pulsing = busy || waiting)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "КОМПЬЮТЕР",
                    color = AnColors.TextMuted,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = title,
                    color = AnColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    color = AnColors.TextSecondary,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp
                )
            }
            if (connected) {
                Spacer(Modifier.width(8.dp))
                ConnectedBadge(isBle)
            }
        }

        if (!state.bluetoothAvailable) return@PanelCard

        Spacer(Modifier.height(16.dp))

        TransportSelector(
            selected = state.transport,
            enabled = !connected && !busy,
            onSelect = onTransportChange
        )
        if (state.notice != null) {
            Spacer(Modifier.height(10.dp))
            NoticeBanner(state.notice)
        }

        Spacer(Modifier.height(14.dp))

        when {
            !hasPermissions -> {
                PrimaryActionButton(
                    text = "Разрешить Bluetooth",
                    icon = { BluetoothGlyph(AnColors.OnAccent, Modifier.size(18.dp)) },
                    onClick = onRequestPermissions
                )
                if (permissionDenied) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Если системное окно не появилось, откройте настройки приложения и разрешите «Устройства рядом».",
                        color = AnColors.TextSecondary,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    TextButton(
                        onClick = onOpenAppSettings,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "Открыть настройки приложения",
                            color = AnColors.Accent,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            !state.bluetoothEnabled -> {
                PrimaryActionButton(
                    text = "Включить Bluetooth",
                    icon = { BluetoothGlyph(AnColors.OnAccent, Modifier.size(18.dp)) },
                    onClick = onEnableBluetooth
                )
            }

            connected -> {
                OutlinedButton(
                    onClick = onDisconnect,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, AnColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = AnColors.SurfaceRaised,
                        contentColor = AnColors.TextPrimary
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp)
                ) {
                    Text(
                        text = "Отключить",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            else -> {
                if (state.error != null) {
                    ErrorBanner(
                        message = state.error,
                        showRetry = !state.registered && !busy,
                        onRetry = onRetryHid
                    )
                    Spacer(Modifier.height(12.dp))
                }

                if (isBle) {
                    BleInstructions()
                } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PrimaryActionButton(
                        text = if (isDiscovering) "Остановить" else "Найти ПК",
                        icon = {
                            if (isDiscovering) {
                                StopGlyph(AnColors.OnAccent, Modifier.size(17.dp))
                            } else {
                                SearchGlyph(AnColors.OnAccent, Modifier.size(18.dp))
                            }
                        },
                        onClick = onToggleScan,
                        modifier = Modifier.weight(1.12f)
                    )
                    SecondaryActionButton(
                        text = "Я виден ПК",
                        icon = { EyeGlyph(AnColors.TextPrimary, Modifier.size(18.dp)) },
                        onClick = onMakeDiscoverable,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (isDiscovering) {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.Top) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(14.dp),
                            color = AnColors.Accent,
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(9.dp))
                        Text(
                            text = "Идёт поиск. На ПК откройте «Добавить устройство» и включите видимость Bluetooth.",
                            color = AnColors.TextSecondary,
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp
                        )
                    }
                }

                if (scanMessage != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = scanMessage,
                        color = AnColors.Blue,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                }

                val bondedItems = bondedDevices
                val foundItems = discoveredDevices.filter { found ->
                    bondedDevices.none { it.address == found.address }
                }

                if (bondedItems.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    DeviceListLabel("СОПРЯЖЁННЫЕ")
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        bondedItems.forEach { item ->
                            DeviceRow(
                                item = item,
                                pendingAddress = state.pendingAddress,
                                enabled = state.pendingName == null && !disconnecting,
                                onClick = { onConnect(item) }
                            )
                        }
                    }
                }

                if (foundItems.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    DeviceListLabel("НАЙДЕНЫ РЯДОМ")
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        foundItems.forEach { item ->
                            DeviceRow(
                                item = item,
                                pendingAddress = state.pendingAddress,
                                enabled = state.pendingName == null && !disconnecting,
                                onClick = { onConnect(item) }
                            )
                        }
                    }
                }

                if (bondedItems.isEmpty() && foundItems.isEmpty() && !isDiscovering) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Пока нет устройств. Нажмите «Найти ПК» или сделайте телефон видимым и добавьте его в Bluetooth на компьютере.",
                        color = AnColors.TextMuted,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                }
                }
            }
        }

        DiagnosticsBlock(
            diagnostics = state.diagnostics,
            expanded = showDiagnostics,
            onToggle = { showDiagnostics = !showDiagnostics }
        )
    }
}

@Composable
private fun StatusDot(color: Color, pulsing: Boolean) {
    val transition = rememberInfiniteTransition(label = "statusDot")
    val pulse by transition.animateFloat(
        initialValue = 0.18f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "statusDotAlpha"
    )
    Box(
        modifier = Modifier.size(28.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = if (pulsing) pulse else 0.16f))
        )
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(color)
        )
    }
}

@Composable
private fun ConnectedBadge(isBle: Boolean) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(AnColors.Connected.copy(alpha = 0.12f))
            .border(1.dp, AnColors.Connected.copy(alpha = 0.35f), RoundedCornerShape(50))
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(AnColors.Connected)
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = if (isBle) "BLE" else "HID",
            color = AnColors.Connected,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
private fun TransportSelector(
    selected: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit
) {
    val options = listOf(
        HidController.TRANSPORT_AUTO to "Авто",
        HidController.TRANSPORT_CLASSIC to "Классика",
        HidController.TRANSPORT_BLE to "BLE"
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "РЕЖИМ ПОДКЛЮЧЕНИЯ",
            color = AnColors.TextMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEach { (mode, label) ->
                val isSelected = mode == selected
                val shape = RoundedCornerShape(12.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .alpha(if (enabled) 1f else 0.55f)
                        .clip(shape)
                        .background(if (isSelected) AnColors.Accent else AnColors.SurfaceRaised)
                        .border(1.dp, if (isSelected) AnColors.Accent else AnColors.BorderSoft, shape)
                        .clickable(enabled = enabled) { onSelect(mode) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (isSelected) AnColors.OnAccent else AnColors.TextSecondary,
                        fontSize = 12.5.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = when (selected) {
                HidController.TRANSPORT_CLASSIC ->
                    "Классический Bluetooth HID: ПК видит телефон как обычную мышь."
                HidController.TRANSPORT_BLE ->
                    "BLE HID (HOGP): ПК подключается к телефону как к BLE-устройству."
                else ->
                    "Авто: сначала классический HID, а если он недоступен — BLE HID."
            },
            color = AnColors.TextSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp
        )
    }
}

@Composable
private fun NoticeBanner(text: String) {
    Text(
        text = text,
        color = Color(0xFFBFE3FF),
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(AnColors.Blue.copy(alpha = 0.10f))
            .border(1.dp, AnColors.Blue.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    )
}

@Composable
private fun BleInstructions() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(AnColors.SurfaceRaised)
            .border(1.dp, AnColors.BorderSoft, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        BleStepLine("1", "На ПК откройте Bluetooth → «Добавить устройство».")
        BleStepLine("2", "Выберите «an mouse» и подтвердите сопряжение.")
        BleStepLine("3", "Когда ПК подключится, нажмите «Запустить тачпад».")
    }
}

@Composable
private fun BleStepLine(number: String, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(AnColors.Accent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number,
                color = AnColors.Accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            color = AnColors.TextSecondary,
            fontSize = 12.5.sp,
            lineHeight = 17.sp
        )
    }
}

@Composable
private fun DiagnosticsBlock(
    diagnostics: String,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    if (diagnostics.isBlank()) return
    val context = LocalContext.current
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(
            onClick = onToggle,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
        ) {
            Text(
                text = if (expanded) "Скрыть диагностику" else "Диагностика",
                color = AnColors.TextMuted,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        if (expanded) {
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("an mouse diagnostics", diagnostics))
                    Toast.makeText(context, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "Скопировать",
                    color = AnColors.Accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
    if (expanded) {
        Text(
            text = diagnostics,
            color = AnColors.TextSecondary,
            fontSize = 10.5.sp,
            lineHeight = 14.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(AnColors.SurfaceRaised)
                .border(1.dp, AnColors.BorderSoft, RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 9.dp)
        )
    }
}

@Composable
private fun ErrorBanner(
    message: String,
    showRetry: Boolean,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(AnColors.Danger.copy(alpha = 0.10f))
            .border(1.dp, AnColors.Danger.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            text = message,
            color = Color(0xFFFFB3B3),
            fontSize = 12.5.sp,
            lineHeight = 17.sp
        )
        if (showRetry) {
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = onRetry,
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "Повторить",
                    color = AnColors.Accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun DeviceListLabel(text: String) {
    Text(
        text = text,
        color = AnColors.TextMuted,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.1.sp,
        modifier = Modifier.padding(start = 2.dp)
    )
}

@Composable
private fun DeviceRow(
    item: DeviceItem,
    pendingAddress: String?,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val pending = pendingAddress != null && pendingAddress == item.address
    val rowShape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(AnColors.SurfaceRaised)
            .border(1.dp, if (pending) AnColors.Accent.copy(alpha = 0.45f) else AnColors.BorderSoft, rowShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(AnColors.SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            if (pending) {
                CircularProgressIndicator(
                    modifier = Modifier.size(17.dp),
                    color = AnColors.Accent,
                    strokeWidth = 2.dp
                )
            } else {
                LaptopGlyph(
                    color = if (item.bonded) AnColors.Blue else AnColors.TextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                color = AnColors.TextPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = when {
                    pending -> "Сопряжение или подключение…"
                    item.bonded -> "Сопряжён · нажмите, чтобы подключить"
                    else -> "Новое устройство · сопрячь и подключить"
                },
                color = if (pending) AnColors.Accent else AnColors.TextMuted,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(6.dp))
        ChevronRightGlyph(
            color = if (pending) AnColors.Accent else AnColors.TextMuted,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun PrimaryActionButton(
    text: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 50.dp
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(height),
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = AnColors.Accent,
            contentColor = AnColors.OnAccent
        )
    ) {
        icon()
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SecondaryActionButton(
    text: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 50.dp
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(height),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, AnColors.Border),
        contentPadding = PaddingValues(horizontal = 6.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = AnColors.SurfaceRaised,
            contentColor = AnColors.TextPrimary
        )
    ) {
        icon()
        Spacer(Modifier.width(5.dp))
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ControlsSection(
    settings: MouseSettings,
    onSettingsChange: (MouseSettings) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Управление")
        PanelCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(AnColors.SurfaceRaised)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                GestureHintLine("1 палец", "курсор · тап — ЛКМ")
                GestureHintLine("2 тапа", "зажать и вести — перетаскивание")
                GestureHintLine("2 пальца", "прокрутка · тап двумя — ПКМ")
                GestureHintLine("Щипок", "свести-развести — масштаб")
            }

            CardDivider()

            SliderBlock(
                title = "Чувствительность",
                valueText = "${formatNumber(settings.sensitivity, 2)}×",
                description = "Сколько курсор проедет за каждое движение пальца. Начните с 1,20× и подстройте под экран ПК.",
                value = settings.sensitivity,
                range = MouseSettings.SENSITIVITY_MIN..MouseSettings.SENSITIVITY_MAX,
                onValueChange = { raw ->
                    onSettingsChange(
                        settings.copy(
                            sensitivity = snap(raw, 0.05f, MouseSettings.SENSITIVITY_MIN, MouseSettings.SENSITIVITY_MAX)
                        )
                    )
                }
            )

            Spacer(Modifier.height(8.dp))

            SliderBlock(
                title = "Динамика",
                valueText = "${(settings.dynamics / MouseSettings.DYNAMICS_MAX * 100f).roundToInt()}%",
                description = "Ускорение от скорости жеста: медленно — точно и плавно, быстро и резко — курсор летит далеко.",
                value = settings.dynamics,
                range = MouseSettings.DYNAMICS_MIN..MouseSettings.DYNAMICS_MAX,
                onValueChange = { raw ->
                    onSettingsChange(
                        settings.copy(
                            dynamics = snap(raw, 0.05f, MouseSettings.DYNAMICS_MIN, MouseSettings.DYNAMICS_MAX)
                        )
                    )
                },
                rangeStartLabel = "Плавно",
                rangeEndLabel = "Резко"
            )

            CardDivider()

            ToggleRow(
                title = "Инвертировать прокрутку",
                description = "Поменять направление прокрутки двумя пальцами местами.",
                checked = settings.invertScroll,
                onCheckedChange = { onSettingsChange(settings.copy(invertScroll = it)) }
            )
            Spacer(Modifier.height(6.dp))
            ToggleRow(
                title = "Виброотклик",
                description = "Короткая вибрация при касании, клике и каждом шаге прокрутки.",
                checked = settings.haptic,
                onCheckedChange = { onSettingsChange(settings.copy(haptic = it)) }
            )
        }
    }
}

@Composable
private fun GestureHintLine(gesture: String, action: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(AnColors.Accent.copy(alpha = 0.11f))
                .border(1.dp, AnColors.Accent.copy(alpha = 0.22f), RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Text(
                text = gesture,
                color = AnColors.Accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
        Spacer(Modifier.width(9.dp))
        Text(
            text = action,
            color = AnColors.TextSecondary,
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SliderBlock(
    title: String,
    valueText: String,
    description: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    rangeStartLabel: String? = null,
    rangeEndLabel: String? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                color = AnColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            ValuePill(valueText)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = description,
            color = AnColors.TextSecondary,
            fontSize = 12.5.sp,
            lineHeight = 17.sp
        )
        Spacer(Modifier.height(4.dp))
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = AnColors.Accent,
                activeTrackColor = AnColors.Accent,
                activeTickColor = Color.Transparent,
                inactiveTrackColor = AnColors.SurfaceHigh,
                inactiveTickColor = Color.Transparent
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (rangeStartLabel != null && rangeEndLabel != null) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = rangeStartLabel,
                    color = AnColors.TextMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = rangeEndLabel,
                    color = AnColors.TextMuted,
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
private fun ValuePill(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(AnColors.SurfaceRaised)
            .border(1.dp, AnColors.BorderSoft, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = text,
            color = AnColors.Accent,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                color = AnColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = description,
                color = AnColors.TextSecondary,
                fontSize = 12.5.sp,
                lineHeight = 17.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = AnColors.OnAccent,
                checkedTrackColor = AnColors.Accent,
                checkedBorderColor = AnColors.Accent,
                uncheckedThumbColor = AnColors.TextMuted,
                uncheckedTrackColor = AnColors.SurfaceHigh,
                uncheckedBorderColor = AnColors.Border
            )
        )
    }
}

@Composable
private fun AppearanceSection(
    settings: MouseSettings,
    onSettingsChange: (MouseSettings) -> Unit,
    onCustomColorClick: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Внешний вид")
        PanelCard {
            // Live preview: the same TouchpadView as in fullscreen mode, but it
            // never sends HID reports.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .border(1.dp, AnColors.Border, RoundedCornerShape(18.dp))
            ) {
                AndroidView(
                    factory = { context ->
                        TouchpadView(context, interactive = false).also { it.applySettings(settings) }
                    },
                    update = { view -> view.applySettings(settings) },
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.48f))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "Превью · потрогайте",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Цвет фона",
                    color = AnColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                ValuePill(formatHexColor(settings.backgroundColor))
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val isCustom = BACKGROUND_OPTIONS.none { it.color == settings.backgroundColor }
                CustomColorSwatch(
                    currentColor = settings.backgroundColor,
                    selected = isCustom,
                    onClick = onCustomColorClick
                )
                BACKGROUND_OPTIONS.forEach { option ->
                    ColorSwatch(
                        color = option.color,
                        selected = settings.backgroundColor == option.color,
                        onClick = { onSettingsChange(settings.copy(backgroundColor = option.color)) }
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Цвет эффектов",
                    color = AnColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "капли и след",
                    color = AnColors.TextMuted,
                    fontSize = 11.5.sp
                )
            }
            Spacer(Modifier.height(9.dp))
            EffectColorSelector(
                selectedMode = settings.effectColorMode,
                onSelect = { mode ->
                    onSettingsChange(settings.copy(effectColorMode = mode))
                }
            )

            CardDivider()

            ToggleRow(
                title = "Анимация нажатия",
                description = "Капля падает в точку касания и расходится небольшими кругами.",
                checked = settings.rippleEnabled,
                onCheckedChange = { onSettingsChange(settings.copy(rippleEnabled = it)) }
            )
            if (settings.rippleEnabled) {
                Spacer(Modifier.height(8.dp))
                SliderBlock(
                    title = "Размер капли",
                    valueText = "${formatNumber(settings.rippleScale, 2)}×",
                    description = "Насколько крупными будут круги и точка касания.",
                    value = settings.rippleScale,
                    range = MouseSettings.RIPPLE_SCALE_MIN..MouseSettings.RIPPLE_SCALE_MAX,
                    onValueChange = { raw ->
                        onSettingsChange(
                            settings.copy(
                                rippleScale = snap(
                                    raw,
                                    0.05f,
                                    MouseSettings.RIPPLE_SCALE_MIN,
                                    MouseSettings.RIPPLE_SCALE_MAX
                                )
                            )
                        )
                    }
                )
            }

            CardDivider()

            ToggleRow(
                title = "След за пальцем",
                description = "Светящаяся комета тянется за пальцем и плавно растворяется.",
                checked = settings.trailEnabled,
                onCheckedChange = { onSettingsChange(settings.copy(trailEnabled = it)) }
            )
            if (settings.trailEnabled) {
                Spacer(Modifier.height(8.dp))
                SliderBlock(
                    title = "Длина следа",
                    valueText = "${formatNumber(settings.trailLength, 2)} с",
                    description = "Сколько живёт хвост кометы после движения пальца.",
                    value = settings.trailLength,
                    range = MouseSettings.TRAIL_LENGTH_MIN..MouseSettings.TRAIL_LENGTH_MAX,
                    onValueChange = { raw ->
                        onSettingsChange(
                            settings.copy(
                                trailLength = snap(
                                    raw,
                                    0.01f,
                                    MouseSettings.TRAIL_LENGTH_MIN,
                                    MouseSettings.TRAIL_LENGTH_MAX
                                )
                            )
                        )
                    },
                    rangeStartLabel = "Короткий",
                    rangeEndLabel = "Длинный"
                )
            }
        }
    }
}

@Composable
private fun ColorSwatch(
    color: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = CircleShape
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(shape)
            .background(if (selected) AnColors.Accent else AnColors.Border.copy(alpha = 0.7f))
            .clickable(onClick = onClick)
            .padding(if (selected) 3.dp else 1.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(shape)
                .background(Color(color)),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                val checkColor = if (colorLuminance(color) > 0.5) Color(0xFF0B0F14) else Color.White
                CheckGlyph(
                    color = checkColor,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun CustomColorSwatch(
    currentColor: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = CircleShape
    val innerColor = if (selected) Color(currentColor) else AnColors.SurfaceHigh
    val iconColor = if (selected) {
        if (colorLuminance(currentColor) > 0.5) Color(0xFF0B0F14) else Color.White
    } else {
        AnColors.TextSecondary
    }
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(shape)
            .background(if (selected) AnColors.Accent else AnColors.Border.copy(alpha = 0.7f))
            .clickable(onClick = onClick)
            .padding(if (selected) 3.dp else 1.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(shape)
                .background(innerColor),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                CheckGlyph(color = iconColor, modifier = Modifier.size(20.dp))
            } else {
                PlusGlyph(color = iconColor, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun EffectColorSelector(
    selectedMode: Int,
    onSelect: (Int) -> Unit
) {
    val options = listOf(
        MouseSettings.EFFECT_AUTO to "Авто",
        MouseSettings.EFFECT_WHITE to "Белый",
        MouseSettings.EFFECT_DARK to "Тёмный",
        MouseSettings.EFFECT_ACCENT to "Лайм"
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        options.forEach { (mode, label) ->
            val selected = mode == selectedMode
            val shape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp)
                    .clip(shape)
                    .background(if (selected) AnColors.Accent else AnColors.SurfaceRaised)
                    .border(1.dp, if (selected) AnColors.Accent else AnColors.BorderSoft, shape)
                    .clickable { onSelect(mode) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = if (selected) AnColors.OnAccent else AnColors.TextSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun CustomColorDialog(
    currentColor: Int,
    onDismiss: () -> Unit,
    onApply: (Int) -> Unit
) {
    var text by remember { mutableStateOf(formatHexColor(currentColor)) }
    val parsed = parseHexColor(text)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DIALOG_BG,
        shape = DIALOG_SHAPE,
        title = {
            Text(
                text = "Свой цвет фона",
                color = AnColors.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column {
                Text(
                    text = "Введите HEX-код из шести символов, например #101820.",
                    color = AnColors.TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(parsed ?: currentColor))
                            .border(1.dp, AnColors.Border, RoundedCornerShape(14.dp))
                    )
                    Spacer(Modifier.width(10.dp))
                    val fieldShape = RoundedCornerShape(14.dp)
                    BasicTextField(
                        value = text,
                        onValueChange = { value ->
                            if (value.length <= 7) text = value
                        },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = AnColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        ),
                        cursorBrush = SolidColor(AnColors.Accent),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Ascii,
                            capitalization = KeyboardCapitalization.Characters,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { parsed?.let(onApply) }
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clip(fieldShape)
                            .background(AnColors.SurfaceRaised)
                            .border(
                                width = 1.dp,
                                color = if (parsed == null) AnColors.Danger.copy(alpha = 0.65f) else AnColors.Border,
                                shape = fieldShape
                            )
                            .padding(horizontal = 14.dp, vertical = 13.dp)
                    )
                }
                if (parsed == null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Нужен формат #RRGGBB",
                        color = AnColors.Danger,
                        fontSize = 12.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { parsed?.let(onApply) },
                enabled = parsed != null,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = AnColors.Accent,
                    disabledContentColor = AnColors.TextMuted
                )
            ) {
                Text("Применить", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = AnColors.TextSecondary)
            ) {
                Text("Отмена", fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    )
}

@Composable
private fun FooterNote() {
    Text(
        text = "an mouse не запрашивает интернет и не собирает данные. Нужны Android 9+, Bluetooth и поддержка HID: классической или BLE (HOGP).",
        color = AnColors.TextMuted,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp)
    )
}

@Composable
private fun StartBar(
    connected: Boolean,
    onStart: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.Transparent,
                        AnColors.Background.copy(alpha = 0.96f),
                        AnColors.Background
                    )
                )
            )
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        Button(
            onClick = onStart,
            enabled = connected,
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp),
            shape = RoundedCornerShape(20.dp),
            contentPadding = PaddingValues(horizontal = 20.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = AnColors.Accent,
                contentColor = AnColors.OnAccent,
                disabledContainerColor = AnColors.SurfaceHigh,
                disabledContentColor = AnColors.TextMuted
            )
        ) {
            PlayGlyph(
                color = localStartContentColor(connected),
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = "Запустить тачпад",
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.1.sp
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (connected) {
                "Выход — «Назад» с подтверждением · экран не выключится"
            } else {
                "Сначала подключите компьютер по Bluetooth"
            },
            color = if (connected) AnColors.TextMuted else AnColors.Warning.copy(alpha = 0.92f),
            fontSize = 11.5.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun localStartContentColor(connected: Boolean): Color =
    if (connected) AnColors.OnAccent else AnColors.TextMuted

private fun formatNumber(value: Float, digits: Int): String =
    String.format(Locale.getDefault(), "%.${digits}f", value)

private fun snap(value: Float, step: Float, min: Float, max: Float): Float =
    ((value / step).roundToInt() * step).coerceIn(min, max)
