package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2C4CAndroidCompatibilityTest {

    @Test
    fun validateDiscoveredService_acceptsCanonicalMeshRescuePrimaryService() {
        val service = BleGattProfile.buildPrimaryGattService()
        val result = BleGattServiceValidator.validateDiscoveredService(service)
        assertTrue(result.failureReason ?: "valid", result.isValid)
    }

    @Test
    fun validateDiscoveredService_rejectsNullWrongUuidOrMissingCharacteristic() {
        assertFalse(BleGattServiceValidator.validateDiscoveredService(null).isValid)

        val wrongUuidService = BluetoothGattService(
            UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        assertFalse(BleGattServiceValidator.validateDiscoveredService(wrongUuidService).isValid)

        val incompleteService = BluetoothGattService(
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        for (spec in BleGattProfile.characteristicSpecs) {
            if (spec.role == BleCharacteristicRole.DATA_TX) continue
            val ch = BluetoothGattCharacteristic(spec.uuid, spec.properties, spec.permissions)
            if (spec.requiresCccd) {
                ch.addDescriptor(BluetoothGattDescriptor(BleGattProfile.CCCD_UUID, spec.cccdPermissions))
            }
            incompleteService.addCharacteristic(ch)
        }
        assertFalse(BleGattServiceValidator.validateDiscoveredService(incompleteService).isValid)
    }

    @Test
    fun validateDiscoveredService_rejectsMissingCccdOrWrongCharacteristicProperties() {
        val missingCccdService = BluetoothGattService(
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        for (spec in BleGattProfile.characteristicSpecs) {
            val ch = BluetoothGattCharacteristic(spec.uuid, spec.properties, spec.permissions)
            // Omit CCCD on PEER_AUTH.
            if (spec.requiresCccd && spec.role != BleCharacteristicRole.PEER_AUTH) {
                ch.addDescriptor(BluetoothGattDescriptor(BleGattProfile.CCCD_UUID, spec.cccdPermissions))
            }
            missingCccdService.addCharacteristic(ch)
        }
        assertFalse(BleGattServiceValidator.validateDiscoveredService(missingCccdService).isValid)

        val badPropsService = BluetoothGattService(
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        for (spec in BleGattProfile.characteristicSpecs) {
            val props = if (spec.role == BleCharacteristicRole.DATA_RX) {
                BluetoothGattCharacteristic.PROPERTY_READ
            } else {
                spec.properties
            }
            val ch = BluetoothGattCharacteristic(spec.uuid, props, spec.permissions)
            if (spec.requiresCccd) {
                ch.addDescriptor(BluetoothGattDescriptor(BleGattProfile.CCCD_UUID, spec.cccdPermissions))
            }
            badPropsService.addCharacteristic(ch)
        }
        assertFalse(BleGattServiceValidator.validateDiscoveredService(badPropsService).isValid)
    }

    @Test
    fun androidBleGattClientBackend_rejectsInvalidAddressSafely() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = AndroidBleGattClientBackend(context)
        val noopCallbacks = object : BleGattClientBackendCallbacks {
            override fun onConnectionStateChange(handle: BleGattClientHandle, status: Int, newState: Int) = Unit
            override fun onServicesDiscovered(handle: BleGattClientHandle, status: Int) = Unit
            override fun onMtuChanged(handle: BleGattClientHandle, mtu: Int, status: Int) = Unit
            override fun onCharacteristicRead(handle: BleGattClientHandle, characteristicUuid: UUID, value: ByteArray, status: Int) = Unit
            override fun onCharacteristicWrite(handle: BleGattClientHandle, characteristicUuid: UUID, status: Int) = Unit
            override fun onDescriptorRead(handle: BleGattClientHandle, characteristicUuid: UUID, descriptorUuid: UUID, value: ByteArray, status: Int) = Unit
            override fun onDescriptorWrite(handle: BleGattClientHandle, characteristicUuid: UUID, descriptorUuid: UUID, status: Int) = Unit
            override fun onCharacteristicChanged(handle: BleGattClientHandle, characteristicUuid: UUID, value: ByteArray) = Unit
        }
        assertNull(backend.connect("NOT_A_MAC", noopCallbacks))
    }
}
