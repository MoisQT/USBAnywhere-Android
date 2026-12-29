package com.usbanywhere.server

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.Context
import com.usbanywhere.data.AppPreferences
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.any
import org.mockito.Mockito.anyBoolean
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.eq
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.mock
import java.util.concurrent.ConcurrentHashMap

class AutoShareTest {
    private val bus = "1-2"
    private val devices = hashMapOf<String, UsbDevice>()
    private val usb = mock(UsbManager::class.java)
    private val host: UsbHostManager
    private val context = mock(Context::class.java)
    private val prefs = mock(SharedPreferences::class.java)
    private var prompts = 0
    private var ticket = 0L

    init {
        val device = mock(UsbDevice::class.java)
        doReturn("/dev/bus/usb/001/002").`when`(device).deviceName
        devices[device.deviceName] = device
        doReturn(devices).`when`(usb).deviceList
        doReturn(true).`when`(usb).hasPermission(device)

        val values = mutableMapOf<String, String>()
        val denied = mutableSetOf<String>()
        doAnswer { denied.contains(it.getArgument<String>(0)) }.`when`(prefs).getBoolean(anyString(), anyBoolean())
        val editor = mock(SharedPreferences.Editor::class.java, RETURNS_SELF)
        doReturn(editor).`when`(prefs).edit()
        doAnswer { values.toMap() }.`when`(prefs).all
        doAnswer {
            values[it.getArgument(0)] = it.getArgument(1)
            editor
        }.`when`(editor).putString(anyString(), anyString())
        doAnswer { denied.add(it.getArgument<String>(0)); editor }.`when`(editor).putBoolean(anyString(), eq(true))
        doAnswer { denied.remove(it.getArgument<String>(0)); editor }.`when`(editor).remove(anyString())
        doAnswer { prompts++; null }.`when`(usb).requestPermission(any(UsbDevice::class.java), any(PendingIntent::class.java))
        doReturn("com.usbanywhere").`when`(context).packageName
        doReturn(context).`when`(context).applicationContext
        doReturn(prefs).`when`(context).getSharedPreferences(anyString(), anyInt())
        doReturn(usb).`when`(context).getSystemService(Context.USB_SERVICE)
        host = UsbHostManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
    }

    // JVM Android stubs do not construct a PendingIntent or deliver USB broadcasts.
    private fun permissionScenario(block: () -> Unit) {
        mockConstruction(Intent::class.java) { intent, _ ->
            doReturn(intent).`when`(intent).setPackage(anyString())
            doAnswer { ticket = it.getArgument(1); intent }.`when`(intent).putExtra(anyString(), anyLong())
        }.use {
            mockStatic(PendingIntent::class.java) { mock(PendingIntent::class.java) }.use {
                host.setDeviceShared(bus, true)
                doReturn(false).`when`(usb).hasPermission(any(UsbDevice::class.java))
                doReturn(true).`when`(prefs).getBoolean(eq(AppPreferences.KEY_AUTOSTART_ON_USB), anyBoolean())
                block()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun event(action: String = UsbManager.ACTION_USB_DEVICE_ATTACHED, granted: Boolean = false, id: Long = ticket) {
        val intent = mock(Intent::class.java)
        doReturn(action).`when`(intent).action
        doReturn(devices.values.single()).`when`(intent).getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        doReturn(granted).`when`(intent).getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        doReturn(id).`when`(intent).getLongExtra(anyString(), anyLong())
        val field = host.javaClass.getDeclaredField("usbReceiver").apply { isAccessible = true }
        (field.get(host) as BroadcastReceiver).onReceive(context, intent)
    }

    private fun reconnect() {
        devices.clear()
        host.refreshDevices()
        val next = mock(UsbDevice::class.java)
        doReturn("/dev/bus/usb/001/003").`when`(next).deviceName
        devices[next.deviceName] = next
    }

    @Test fun startupRefreshRequestsOnceForRememberedDevice() = permissionScenario {
        doReturn(false).`when`(prefs).getBoolean(eq(AppPreferences.KEY_AUTOSTART_ON_USB), anyBoolean())
        host.refreshDevices()
        assertEquals(0, prompts)
        val field = UsbIpServerService::class.java.getDeclaredField("_serverStats").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stats = field.get(null) as kotlinx.coroutines.flow.MutableStateFlow<com.usbanywhere.data.ServerRuntimeStats>
        val original = stats.value
        try {
            stats.value = original.copy(isRunning = true)
            host.refreshDevices()
            host.refreshDevices()
            assertEquals(1, prompts)
        } finally {
            stats.value = original
        }
    }

    @Test fun noAutomaticRequestWithoutRememberedOptIn() = permissionScenario {
        doReturn(emptyMap<String, String>()).`when`(prefs).all
        reconnect()
        host.refreshDevices()
        host.refreshDevices()
        assertEquals(0, prompts)
    }

    @Test fun newAddressRecoveredWithoutAttachBroadcast() = permissionScenario {
        host.setTemporaryShare(bus, false)
        reconnect()
        host.refreshDevices()
        assertEquals(1, prompts)
    }

    @Test fun duplicateBroadcastsAndManualTapShareOnePendingRequest() = permissionScenario {
        event()
        event()
        host.requestPermission(bus)
        assertEquals(1, prompts)
    }

    @Test fun denialSurvivesReconnectUntilExplicitRetry() = permissionScenario {
        event()
        event(UsbHostManager.ACTION_USB_PERMISSION)
        reconnect()
        event()
        assertEquals(1, prompts)
        host.requestPermission("1-3")
        assertEquals(2, prompts)
        doReturn(true).`when`(usb).hasPermission(any(UsbDevice::class.java))
        event(UsbHostManager.ACTION_USB_PERMISSION, granted = true)
        doReturn(false).`when`(usb).hasPermission(any(UsbDevice::class.java))
        reconnect()
        event()
        assertEquals(3, prompts)
    }

    @Test fun staleDenialCannotCancelNewRequest() = permissionScenario {
        event()
        val old = ticket
        reconnect()
        event()
        event(UsbHostManager.ACTION_USB_PERMISSION, id = old)
        host.requestPermission("1-3")
        assertEquals(2, prompts)
    }

    @Test fun noPromptForTemporaryUnbindOrLocalBlock() = permissionScenario {
        host.setTemporaryShare(bus, false)
        event()
        host.setDeviceShared(bus, false)
        event()
        assertEquals(0, prompts)
    }

    private fun shared() = host.connectedDevices.value.single().isShared
    private fun remembered() = host.getDeviceHistory().listAll().singleOrNull()?.autoShare

    @Test
    fun unbindPreservesAutoShareAcrossReconnect() {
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

    @Test
    fun bindCannotUndoLocalBlock() {
        host.setDeviceShared(bus, false)
        assertFalse(host.setTemporaryShare(bus, true))
        assertFalse(shared())
        assertEquals(false, remembered())
    }

    @Test
    fun defaultSharingSurvivesUnbindAndRebindWithoutCreatingHistory() {
        assertTrue(shared())
        assertTrue(host.setTemporaryShare(bus, false))
        assertFalse(shared())
        assertNull(remembered())
        assertTrue(host.setTemporaryShare(bus, true))
        assertTrue(shared())
        assertNull(remembered())
    }

    @Test
    fun temporarilyUnboundDeviceStillShowsLocalChoice() {
        host.setDeviceShared(bus, true)
        host.setTemporaryShare(bus, false)
        assertTrue(host.connectedDevices.value.single().autoShare)
        host.setDeviceShared(bus, false)
        assertFalse(host.setTemporaryShare(bus, true))
        assertFalse(shared())
    }

    @Test
    fun missingDeviceCannotBeBound() {
        devices.clear()
        assertFalse(host.setTemporaryShare(bus, true))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun delayedUnbindCannotDropActiveImport() {
        val field = UsbHostManager::class.java.getDeclaredField("activeConnections")
            .apply { isAccessible = true }
        val active = field.get(host) as ConcurrentHashMap<String, UsbDeviceConnection>
        active[bus] = mock(UsbDeviceConnection::class.java)
        try {
            assertFalse(host.setTemporaryShare(bus, false))
            assertTrue(shared())
        } finally {
            active.remove(bus)
        }
    }
}
