package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2C4BAndroidCompatibilityTest {

    @Test
    fun primaryGattService_containsExactServiceUuidAllFiveCharacteristicsAndCccds() {
        val service = BleGattProfile.buildPrimaryGattService()

        assertEquals(BleProtocolConstants.MESHRESCUE_SERVICE_UUID, service.uuid)
        assertEquals(BluetoothGattService.SERVICE_TYPE_PRIMARY, service.type)
        assertEquals(5, service.characteristics.size)

        val peerAuth = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.PEER_AUTH)
        assertNotNull(peerAuth)
        assertEquals(BleProtocolConstants.CHAR_PEER_AUTH_UUID, peerAuth!!.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            peerAuth.properties,
        )
        assertEquals(BluetoothGattCharacteristic.PERMISSION_WRITE, peerAuth.permissions)
        assertValidCccd(peerAuth)

        val inventory = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.INVENTORY)
        assertNotNull(inventory)
        assertEquals(BleProtocolConstants.CHAR_INVENTORY_UUID, inventory!!.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            inventory.properties,
        )
        assertEquals(
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            inventory.permissions,
        )
        assertValidCccd(inventory)

        val dataTx = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.DATA_TX)
        assertNotNull(dataTx)
        assertEquals(BleProtocolConstants.CHAR_DATA_TX_UUID, dataTx!!.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_INDICATE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            dataTx.properties,
        )
        assertEquals(BluetoothGattCharacteristic.PERMISSION_READ, dataTx.permissions)
        assertValidCccd(dataTx)

        val dataRx = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.DATA_RX)
        assertNotNull(dataRx)
        assertEquals(BleProtocolConstants.CHAR_DATA_RX_UUID, dataRx!!.uuid)
        assertEquals(BluetoothGattCharacteristic.PROPERTY_WRITE, dataRx.properties)
        assertEquals(BluetoothGattCharacteristic.PERMISSION_WRITE, dataRx.permissions)
        assertNull(BleGattProfile.findCccd(dataRx))
        assertTrue(dataRx.descriptors.isEmpty())

        val transferAck = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.TRANSFER_ACK)
        assertNotNull(transferAck)
        assertEquals(BleProtocolConstants.CHAR_TRANSFER_ACK_UUID, transferAck!!.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            transferAck.properties,
        )
        assertEquals(
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            transferAck.permissions,
        )
        assertValidCccd(transferAck)
    }

    @Test
    fun cccdSubscriptionValues_selectIndicationNotifyDisableOrNullOnUnsupportedCharacteristics() {
        val service = BleGattProfile.buildPrimaryGattService()
        val dataTx = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.DATA_TX)!!
        val dataRx = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.DATA_RX)!!

        assertArrayEquals(
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE,
            BleGattProfile.cccdValueForSubscription(dataTx, enabled = true, preferIndication = true),
        )
        assertArrayEquals(
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
            BleGattProfile.cccdValueForSubscription(dataTx, enabled = true, preferIndication = false),
        )
        assertArrayEquals(
            BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE,
            BleGattProfile.cccdValueForSubscription(dataTx, enabled = false),
        )
        assertNull(BleGattProfile.cccdValueForSubscription(dataRx, enabled = true))
        assertNull(BleGattProfile.cccdValueForSubscription(dataRx, enabled = false))
    }

    @Test
    @Suppress("DEPRECATION")
    fun legacyValueReaders_returnEmptyWhenUnsetAndDefensiveCopiesWhenPopulated() {
        val service = BleGattProfile.buildPrimaryGattService()
        val inventory = BleGattProfile.findCharacteristic(service, BleCharacteristicRole.INVENTORY)!!
        val cccd = BleGattProfile.findCccd(inventory)!!

        assertEquals(0, BleGattProfile.readCharacteristicValueLegacy(inventory).size)
        assertEquals(0, BleGattProfile.readDescriptorValueLegacy(cccd).size)

        inventory.value = byteArrayOf(0x0A, 0x0B)
        cccd.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE.copyOf()

        val charCopy = BleGattProfile.readCharacteristicValueLegacy(inventory)
        val descCopy = BleGattProfile.readDescriptorValueLegacy(cccd)
        charCopy[0] = 0x7F
        descCopy[0] = 0x7F

        assertArrayEquals(byteArrayOf(0x0A, 0x0B), inventory.value)
        assertArrayEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE, cccd.value)
    }

    private fun assertValidCccd(characteristic: BluetoothGattCharacteristic) {
        val cccd = BleGattProfile.findCccd(characteristic)
        assertNotNull(cccd)
        assertEquals(BleGattProfile.CCCD_UUID, cccd!!.uuid)
        assertEquals(
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            cccd.permissions,
        )
    }
}
