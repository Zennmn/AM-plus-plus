package dev.amenhancer.module.hook.tabletmedia

// Adapted from Kifranei/AM-plus-plus-media-plugin, 9e3f72b (GPL-3.0).
import dev.amenhancer.module.i18n.ModuleText
import java.util.Locale

enum class AudioOutputKind { PHONE_SPEAKER, BLUETOOTH, BLUETOOTH_SPEAKER, HEADPHONES, USB, HDMI, EXTERNAL_SPEAKER, UNKNOWN }
data class AudioOutputRoute(val kind: AudioOutputKind, val name: String? = null, val address: String? = null) {
    val isBluetooth get() = kind == AudioOutputKind.BLUETOOTH || kind == AudioOutputKind.BLUETOOTH_SPEAKER

    val stableKey: String? get() {
        val category = when (kind) {
            AudioOutputKind.PHONE_SPEAKER -> return "builtin"
            AudioOutputKind.BLUETOOTH, AudioOutputKind.BLUETOOTH_SPEAKER -> "bt"
            AudioOutputKind.HEADPHONES -> "wired"
            AudioOutputKind.USB -> "usb"
            AudioOutputKind.HDMI -> "hdmi"
            AudioOutputKind.EXTERNAL_SPEAKER -> "external"
            AudioOutputKind.UNKNOWN -> return null
        }
        val addressKey = AudioOutputRouting.address(address, isBluetooth)?.let { "$category:address:$it" }
        if (isBluetooth && addressKey != null) return addressKey
        AudioOutputRouting.specificName(name)?.let { return "$category:name:${it.lowercase(Locale.ROOT)}" }
        return if (isBluetooth) null else addressKey ?: category
    }

    fun displayName(locale: Locale): String {
        if (kind == AudioOutputKind.PHONE_SPEAKER) return ModuleText.LYRICS_OUTPUT_BUILTIN.text(locale = locale)
        AudioOutputRouting.specificName(name)?.let { return it }
        val label = when (kind) {
            AudioOutputKind.BLUETOOTH -> ModuleText.LYRICS_OUTPUT_BLUETOOTH
            AudioOutputKind.BLUETOOTH_SPEAKER -> ModuleText.LYRICS_OUTPUT_BT_SPEAKER
            AudioOutputKind.HEADPHONES -> ModuleText.LYRICS_OUTPUT_HEADPHONES
            AudioOutputKind.USB -> ModuleText.LYRICS_OUTPUT_USB
            AudioOutputKind.HDMI -> ModuleText.LYRICS_OUTPUT_HDMI
            AudioOutputKind.EXTERNAL_SPEAKER -> ModuleText.LYRICS_OUTPUT_EXTERNAL
            else -> ModuleText.LYRICS_OUTPUT_UNKNOWN
        }
        return label.text(locale = locale)
    }
}
internal data class AudioOutputState(val name: String?, val icon: OutputDeviceIcon)

/** Connected outputs are not evidence of which device carries music. */
internal object AudioOutputRouting {
    private val genericNames = setOf(
        "bluetooth", "bluetooth audio", "bluetooth device", "bluetooth headset", "bluetooth headphones",
        "bluetooth speaker", "bluetooth earphones", "bluetooth earbuds", "bluetooth a2dp", "a2dp", "ble headset",
        "headset", "headphones", "earphones", "earbuds", "wired headset", "wired headphones",
        "usb", "usb audio", "usb device", "usb headset", "hdmi", "speaker", "external speaker", "unknown",
        "蓝牙", "蓝牙设备", "蓝牙耳机", "蓝牙音响", "蓝牙音箱", "耳机", "有线耳机", "扬声器", "外接扬声器", "未知",
        "藍牙", "藍牙耳機", "藍牙音響", "藍牙音箱", "耳機", "有線耳機", "usb 耳机", "usb 音频", "hdmi 音频",
    )
    private val placeholders = setOf("", "0", "00:00:00:00:00:00", "02:00:00:00:00:00", "FF:FF:FF:FF:FF:FF")
    private val mac = Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")

    fun address(raw: String?, bluetooth: Boolean): String? {
        val value = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
        // ALSA card numbers can change when the same device is reconnected.
        if (value in placeholders || value.startsWith("CARD=")) return null
        return value.takeIf { !bluetooth || mac.matches(it) }
    }

    fun specificName(raw: String?): String? = BluetoothOutputName.clean(raw)
        ?.takeUnless { it.lowercase(Locale.ROOT) in genericNames }

    fun select(routed: List<AudioOutputRoute>, selected: List<AudioOutputRoute>, legacy: AudioOutputRoute?): AudioOutputRoute? {
        if (routed.isNotEmpty()) {
            // With duplicated playback paths, prefer the selected route only if it is actually routed.
            return selected.firstNotNullOfOrNull { route -> routed.firstOrNull { matches(it, route) } } ?: routed.first()
        }
        return selected.firstOrNull() ?: legacy
    }

    private fun matches(first: AudioOutputRoute, second: AudioOutputRoute): Boolean {
        if (first.kind != second.kind && !(first.isBluetooth && second.isBluetooth)) return false
        val a = address(first.address, first.isBluetooth)
        val b = address(second.address, second.isBluetooth)
        if (a != null && b != null) return a == b
        val name = BluetoothOutputName.clean(first.name) ?: return false
        return name.equals(BluetoothOutputName.clean(second.name), ignoreCase = true)
    }

    fun presentation(route: AudioOutputRoute?, bluetooth: BluetoothOutputState? = null): AudioOutputState = when (route?.kind) {
        AudioOutputKind.PHONE_SPEAKER -> AudioOutputState(null, OutputDeviceIcon.SYSTEM)
        AudioOutputKind.HEADPHONES, AudioOutputKind.USB -> AudioOutputState(null, OutputDeviceIcon.HEADPHONES)
        AudioOutputKind.HDMI, AudioOutputKind.EXTERNAL_SPEAKER -> AudioOutputState(BluetoothOutputName.clean(route.name), OutputDeviceIcon.SPEAKER)
        AudioOutputKind.BLUETOOTH, AudioOutputKind.BLUETOOTH_SPEAKER -> AudioOutputState(
            bluetooth?.name ?: BluetoothOutputName.clean(route.name),
            if (route.kind == AudioOutputKind.BLUETOOTH_SPEAKER) OutputDeviceIcon.SPEAKER
            else bluetooth?.icon ?: BluetoothOutputName.icon(listOf(route.name)))
        else -> AudioOutputState(null, OutputDeviceIcon.SYSTEM)
    }
}
