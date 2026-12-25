package com.anmouse

/**
 * Shared HID mouse report definitions used by both transports (classic Bluetooth
 * HID Device and BLE HID over GATT).
 *
 * Report layout (both descriptors): [buttons, dx, dy, wheel], relative 8-bit axes.
 * The first three bytes match the HID boot-protocol mouse report.
 */
internal object MouseReport {
    const val BUTTON_LEFT = 1
    const val BUTTON_RIGHT = 2

    /** 3 buttons + wheel, boot-compatible. */
    val DESCRIPTOR_3_BUTTON: ByteArray = intArrayOf(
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

    /** 5 buttons + wheel; same 4-byte report layout, used as a fallback variant. */
    val DESCRIPTOR_5_BUTTON: ByteArray = intArrayOf(
        0x05, 0x01,
        0x09, 0x02,
        0xA1, 0x01,
        0x09, 0x01,
        0xA1, 0x00,
        0x05, 0x09,
        0x19, 0x01,
        0x29, 0x05,             // Usage Maximum (Button 5)
        0x15, 0x00,
        0x25, 0x01,
        0x95, 0x05,             // Report Count (5)
        0x75, 0x01,
        0x81, 0x02,
        0x95, 0x01,
        0x75, 0x03,             // Report Size (3) padding
        0x81, 0x01,
        0x05, 0x01,
        0x09, 0x30,
        0x09, 0x31,
        0x09, 0x38,
        0x15, 0x81,
        0x25, 0x7F,
        0x75, 0x08,
        0x95, 0x03,
        0x81, 0x06,
        0xC0,
        0xC0
    ).map { it.toByte() }.toByteArray()
}
