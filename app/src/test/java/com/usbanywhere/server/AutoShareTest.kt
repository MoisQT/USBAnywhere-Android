package com.usbanywhere.server

import android.content.Context
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class AutoShareTest {
    private val bus = "1-2"
    private val devices = hashMapOf<String, UsbDevice>()
    private val usb = mock(UsbManager::class.java)
    private val host: UsbHostManager

    init {
        val device = mock(UsbDevice::class.java)
        doReturn("/dev/bus/usb/001/002").`when`(device).deviceName
        devices[device.deviceName] = device
        doReturn(devices).`when`(usb).deviceList
        doReturn(true).`when`(usb).hasPermission(device)

        // Back the real SharedDeviceHistory with in-memory Android preferences.
        val values = mutableMapOf<String, String>()
        val prefs = mock(SharedPreferences::class.java)
        val editor = mock(SharedPreferences.Editor::class.java, RETURNS_SELF)
        doReturn(editor).`when`(prefs).edit()
        doAnswer { values.toMap() }.`when`(prefs).all
        doAnswer {
            values[it.getArgument(0)] = it.getArgument(1)
            editor
        }.`when`(editor).putString(anyString(), anyString())
        val context = mock(Context::class.java)
        doReturn(context).`when`(context).applicationContext
        doReturn(prefs).`when`(context).getSharedPreferences(anyString(), anyInt())
        doReturn(usb).`when`(context).getSystemService(Context.USB_SERVICE)
        host = UsbHostManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
    }

    private fun shared() = host.connectedDevices.value.single().isShared
    private fun remembered() = host.getDeviceHistory().listAll().singleOrNull()?.autoShare

    @Test fun unbindPreservesAutoShareAcrossReconnect() {
        host.setDeviceShared(bus, true)
        assertTrue(host.setTemporaryShare(bus, false))
        assertFalse(shared())
        assertEquals(true, remembered())
        val device = devices.remove(devices.keys.single())!!
        host.refreshDevices()
        devices[device.deviceName] = device
        host.refreshDevices()
        assertTrue(shared())
    }

    @Test fun bindCannotUndoLocalBlock() {
        host.setDeviceShared(bus, false)
        assertFalse(host.setTemporaryShare(bus, true))
        assertFalse(shared())
        assertEquals(false, remembered())
    }

    @Test fun defaultSharingSurvivesUnbindAndRebindWithoutCreatingHistory() {
        assertTrue(shared())
        assertTrue(host.setTemporaryShare(bus, false))
        assertFalse(shared())
        assertNull(remembered())
        assertTrue(host.setTemporaryShare(bus, true))
        assertTrue(shared())
        assertNull(remembered())
    }

    @Test fun temporarilyUnboundDeviceStillShowsLocalChoice() {
        host.setDeviceShared(bus, true)
        host.setTemporaryShare(bus, false)
        assertTrue(host.connectedDevices.value.single().autoShare)
        host.setDeviceShared(bus, false)
        assertFalse(host.setTemporaryShare(bus, true))
        assertFalse(shared())
    }

    @Test fun missingDeviceCannotBeBound() {
        devices.clear()
        assertFalse(host.setTemporaryShare(bus, true))
    }

    @Test fun delayedUnbindCannotCloseAnActiveImport() {
        val connection = mock(UsbDeviceConnection::class.java)
        doReturn(connection).`when`(usb).openDevice(devices.values.single())
        assertSame(connection, host.openDevice(bus))
        assertFalse(host.setTemporaryShare(bus, false))
        assertTrue(shared())
        assertTrue(host.closeDevice(bus, connection))
    }
}
