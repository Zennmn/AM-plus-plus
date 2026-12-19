package dev.amenhancer.module.hook.tabletmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioOutputRoutingTest {
    @Test fun `Bluetooth prefers normalized addresses then cleaned specific names`() {
        val route = AudioOutputRoute(AudioOutputKind.BLUETOOTH, "ApplyVolume AirPods", " aa:bb:cc:00:12:34 ")
        assertEquals("bt:address:AA:BB:CC:00:12:34", route.stableKey)
        assertEquals(route.stableKey, route.copy(kind = AudioOutputKind.BLUETOOTH_SPEAKER, name = "Renamed").stableKey)
        for (address in listOf(null, " ", "00:00:00:00:00:00", "02:00:00:00:00:00", "invalid")) {
            assertEquals("bt:name:airpods", route.copy(address = address).stableKey)
            for (name in listOf("蓝牙耳机", "蓝牙音响", "Bluetooth", "Headphones", "ApplyVolume Bluetooth speaker")) {
                assertNull(route.copy(name = name, address = address).stableKey)
            }
        }
    }

    @Test fun `unnamed peripherals fall back to their category while unknown routes have no key`() {
        assertEquals("builtin", AudioOutputRoute(AudioOutputKind.PHONE_SPEAKER, "Phone").stableKey)
        val dock = AudioOutputRoute(AudioOutputKind.USB, "Dock")
        assertNotEquals(dock.stableKey, dock.copy(kind = AudioOutputKind.HDMI).stableKey)
        assertEquals("wired", AudioOutputRoute(AudioOutputKind.HEADPHONES, "Headphones", "0").stableKey)
        assertEquals("usb", AudioOutputRoute(AudioOutputKind.USB, "USB", "card=1;device=0").stableKey)
        assertEquals("hdmi", AudioOutputRoute(AudioOutputKind.HDMI).stableKey)
        assertEquals("external", AudioOutputRoute(AudioOutputKind.EXTERNAL_SPEAKER, "Speaker").stableKey)
        assertNull(AudioOutputRoute(AudioOutputKind.UNKNOWN, "Dock").stableKey)
    }

    @Test fun `USB prefers the model across ALSA slots and uses stable addresses for generic names`() {
        val dac = AudioOutputRoute(AudioOutputKind.USB, "Studio DAC", "card=1;device=0")
        assertEquals("usb:name:studio dac", dac.stableKey)
        assertEquals(dac.stableKey, dac.copy(address = "card=2;device=0").stableKey)
        assertEquals(dac.stableKey, dac.copy(address = "dac-42").stableKey)
        assertEquals("usb:address:DAC-42", dac.copy(name = "USB", address = "dac-42").stableKey)
    }
}
