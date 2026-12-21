// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.headset

import it.manentlabs.app.voice.routes.VoiceInput
import it.manentlabs.app.voice.routes.VoiceSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeadsetSelectionTest {
    @Test
    fun `pickHeadset returns null when empty`() {
        assertNull(pickHeadset(emptyList()))
    }

    @Test
    fun `pickHeadset prefers BLE over USB over wired over Bluetooth SCO`() {
        val sco = HeadsetInfo(1, "Old BT", HeadsetKind.BLUETOOTH_SCO)
        val wired = HeadsetInfo(2, "Wired", HeadsetKind.WIRED_HEADSET)
        val usb = HeadsetInfo(3, "USB-C", HeadsetKind.USB_HEADSET)
        val ble = HeadsetInfo(4, "Pixel Buds", HeadsetKind.BLE_HEADSET)

        assertEquals(sco, pickHeadset(listOf(sco)))
        assertEquals(wired, pickHeadset(listOf(sco, wired)))
        assertEquals(usb, pickHeadset(listOf(sco, wired, usb)))
        assertEquals(ble, pickHeadset(listOf(sco, wired, usb, ble)))
    }

    @Test
    fun `parseInput defaults to wearable and recognises headset`() {
        assertEquals(VoiceInput.WEARABLE, VoiceSettings.parseInput(null))
        assertEquals(VoiceInput.WEARABLE, VoiceSettings.parseInput(""))
        assertEquals(VoiceInput.WEARABLE, VoiceSettings.parseInput("unknown"))
        assertEquals(VoiceInput.WEARABLE, VoiceSettings.parseInput("WEARABLE"))
        assertEquals(VoiceInput.HEADSET, VoiceSettings.parseInput("HEADSET"))
        assertEquals(VoiceInput.HEADSET, VoiceSettings.parseInput("headset"))
    }

    @Test
    fun `synthesizeWakeChime produces non-silent bounded PCM`() {
        val pcm = synthesizeWakeChime(48_000)
        val expected = (48_000 * 0.090).toInt() * 3 + (48_000 * 0.018).toInt() * 2 + (48_000 * 0.250).toInt()
        assertEquals(expected, pcm.size)
        val peak = pcm.maxOf { kotlin.math.abs(it.toInt()) }
        org.junit.Assert.assertTrue("expected audible peak, got $peak", peak in 15_000..32_767)
    }
}
