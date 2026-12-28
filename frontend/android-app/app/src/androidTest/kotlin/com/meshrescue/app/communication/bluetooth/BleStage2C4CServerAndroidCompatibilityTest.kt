package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2C4CServerAndroidCompatibilityTest {

    @Test
    fun primaryServiceConstructionForGattServer_preservesExactUuidsPropertiesAndPermissions() {
        val service = BleGattProfile.buildPrimaryGattService()

        assertEquals(BleProtocolConstants.MESHRESCUE_SERVICE_UUID, service.uuid)
        assertEquals(5, service.characteristics.size)

        val peerAuth = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.PEER_AUTH)!!
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            peerAuth.properties,
        )
        assertEquals(BluetoothGattCharacteristic.PERMISSION_WRITE, peerAuth.permissions)
        assertNotNull(BleGattProfile.findCccd(peerAuth))

        val inventory = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.INVENTORY)!!
        assertEquals(
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            inventory.permissions,
        )
        assertNotNull(BleGattProfile.findCccd(inventory))

        val dataTx = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.DATA_TX)!!
        assertEquals(BluetoothGattCharacteristic.PERMISSION_READ, dataTx.permissions)
        assertNotNull(BleGattProfile.findCccd(dataTx))

        val dataRx = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.DATA_RX)!!
        assertEquals(BluetoothGattCharacteristic.PROPERTY_WRITE, dataRx.properties)
        assertEquals(BluetoothGattCharacteristic.PERMISSION_WRITE, dataRx.permissions)
        assertNull(BleGattProfile.findCccd(dataRx))

        val transferAck = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.TRANSFER_ACK)!!
        assertNotNull(BleGattProfile.findCccd(transferAck))
        assertTrue(BleGattServiceValidator.validateDiscoveredService(service).isValid)
    }

    @Test
    fun androidBleGattServerBackend_handlesMissingAdapterOrPermissionsSafelyOnTestEnvironment() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = AndroidBleGattServerBackend(context)
        val noopCallbacks = object : BleGattServerBackendCallbacks {
            override fun onServiceAdded(handle: BleGattServerHandle, status: Int, serviceUuid: UUID) = Unit
            override fun onConnectionStateChange(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, status: Int, newState: Int) = Unit
            override fun onMtuChanged(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, mtu: Int) = Unit
            override fun onCharacteristicReadRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, offset: Int, serviceUuid: UUID?, characteristicUuid: UUID) = Unit
            override fun onCharacteristicWriteRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, serviceUuid: UUID?, characteristicUuid: UUID, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) = Unit
            override fun onDescriptorReadRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, offset: Int, serviceUuid: UUID?, characteristicUuid: UUID?, descriptorUuid: UUID) = Unit
            override fun onDescriptorWriteRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, serviceUuid: UUID?, characteristicUuid: UUID?, descriptorUuid: UUID, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) = Unit
            override fun onExecuteWrite(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, execute: Boolean) = Unit
            override fun onNotificationSent(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, status: Int) = Unit
        }

        // In robo-less Android instrumentation environments without Bluetooth radio/permission,
        // openServer must return null or throw SecurityException cleanly without crashing.
        val handle = try {
            backend.openServer(noopCallbacks)
        } catch (_: SecurityException) {
            null
        }
        handle?.clearServicesAndClose()
    }
}
