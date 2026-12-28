package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import java.util.UUID

/**
 * Specification metadata for a MeshRescue GATT characteristic in the primary service profile.
 */
data class BleGattCharacteristicSpec(
    val role: BleCharacteristicRole,
    val uuid: UUID,
    val properties: Int,
    val permissions: Int,
    val requiresCccd: Boolean,
    val cccdPermissions: Int = if (requiresCccd) {
        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
    } else {
        0
    },
    val preferIndication: Boolean = false,
)

internal interface GattWriteAndNotifyBridge {
    fun writeCharacteristicModern(value: ByteArray, writeType: Int): Int
    fun writeCharacteristicLegacy(value: ByteArray, writeType: Int): Boolean
    fun writeDescriptorModern(value: ByteArray): Int
    fun writeDescriptorLegacy(value: ByteArray): Boolean
    fun notifyCharacteristicChangedModern(confirm: Boolean, value: ByteArray): Int
    fun notifyCharacteristicChangedLegacy(confirm: Boolean, value: ByteArray): Boolean
}

/**
 * Defines the canonical MeshRescue primary BLE GATT service profile and API 24-36 compatibility
 * helpers for characteristic/descriptor access and notifications.
 *
 * All UUIDs, characteristic properties, permissions, and Client Characteristic Configuration
 * Descriptor (CCCD) attachments match `docs/architecture/ble-communication.md` section 5.
 */
object BleGattProfile {

    /**
     * Standard Bluetooth SIG Client Characteristic Configuration Descriptor (0x2902).
     */
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val cccdPermissions: Int =
        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE

    /**
     * Ordered specifications for all five MeshRescue GATT characteristics.
     */
    val characteristicSpecs: List<BleGattCharacteristicSpec> = listOf(
        BleGattCharacteristicSpec(
            role = BleCharacteristicRole.PEER_AUTH,
            uuid = BleProtocolConstants.CHAR_PEER_AUTH_UUID,
            properties = BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_INDICATE,
            permissions = BluetoothGattCharacteristic.PERMISSION_WRITE,
            requiresCccd = true,
            cccdPermissions = cccdPermissions,
            preferIndication = true,
        ),
        BleGattCharacteristicSpec(
            role = BleCharacteristicRole.INVENTORY,
            uuid = BleProtocolConstants.CHAR_INVENTORY_UUID,
            properties = BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_INDICATE,
            permissions = BluetoothGattCharacteristic.PERMISSION_READ or
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            requiresCccd = true,
            cccdPermissions = cccdPermissions,
            preferIndication = true,
        ),
        BleGattCharacteristicSpec(
            role = BleCharacteristicRole.DATA_TX,
            uuid = BleProtocolConstants.CHAR_DATA_TX_UUID,
            properties = BluetoothGattCharacteristic.PROPERTY_INDICATE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            permissions = BluetoothGattCharacteristic.PERMISSION_READ,
            requiresCccd = true,
            cccdPermissions = cccdPermissions,
            preferIndication = true,
        ),
        BleGattCharacteristicSpec(
            role = BleCharacteristicRole.DATA_RX,
            uuid = BleProtocolConstants.CHAR_DATA_RX_UUID,
            properties = BluetoothGattCharacteristic.PROPERTY_WRITE,
            permissions = BluetoothGattCharacteristic.PERMISSION_WRITE,
            requiresCccd = false,
            cccdPermissions = 0,
            preferIndication = false,
        ),
        BleGattCharacteristicSpec(
            role = BleCharacteristicRole.TRANSFER_ACK,
            uuid = BleProtocolConstants.CHAR_TRANSFER_ACK_UUID,
            properties = BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_INDICATE,
            permissions = BluetoothGattCharacteristic.PERMISSION_READ or
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            requiresCccd = true,
            cccdPermissions = cccdPermissions,
            preferIndication = true,
        ),
    )

    private val specsByRole: Map<BleCharacteristicRole, BleGattCharacteristicSpec> =
        characteristicSpecs.associateBy { it.role }

    private val specsByUuid: Map<UUID, BleGattCharacteristicSpec> =
        characteristicSpecs.associateBy { it.uuid }

    /**
     * Constructs a fresh primary [BluetoothGattService] populated with all five MeshRescue
     * characteristics and their required CCCD (`0x2902`) descriptors.
     */
    fun buildPrimaryGattService(): BluetoothGattService {
        val service = BluetoothGattService(
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        for (spec in characteristicSpecs) {
            val characteristic = BluetoothGattCharacteristic(
                spec.uuid,
                spec.properties,
                spec.permissions,
            )
            if (spec.requiresCccd) {
                characteristic.addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        spec.cccdPermissions,
                    ),
                )
            }
            service.addCharacteristic(characteristic)
        }
        return service
    }

    /**
     * Returns `true` when [sdkInt] uses the Android 13 (API 33+) typed byte-array GATT APIs
     * returning `BluetoothStatusCodes` instead of mutating `.value` properties.
     */
    fun usesApi33TypedGattOverloads(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.TIRAMISU

    /**
     * Returns the specification metadata for [role].
     */
    fun specForRole(role: BleCharacteristicRole): BleGattCharacteristicSpec =
        specsByRole.getValue(role)

    /**
     * Returns the specification metadata for [uuid], or `null` if [uuid] is not part of the
     * MeshRescue GATT service profile.
     */
    fun specForUuid(uuid: UUID): BleGattCharacteristicSpec? = specsByUuid[uuid]

    /**
     * Maps a MeshRescue characteristic [uuid] to its [BleCharacteristicRole], or `null` if
     * unrecognized.
     */
    fun characteristicRoleForUuid(uuid: UUID): BleCharacteristicRole? = specsByUuid[uuid]?.role

    /**
     * Maps [role] to its locked 128-bit characteristic UUID.
     */
    fun uuidForCharacteristicRole(role: BleCharacteristicRole): UUID = specForRole(role).uuid

    /**
     * Returns `true` if [role] requires a `0x2902` CCCD descriptor in the service profile.
     */
    fun requiresCccd(role: BleCharacteristicRole): Boolean = specForRole(role).requiresCccd

    /**
     * Locates the MeshRescue primary [BluetoothGattService] from a connected [gatt] client.
     */
    fun findMeshRescueService(gatt: BluetoothGatt): BluetoothGattService? =
        gatt.getService(BleProtocolConstants.MESHRESCUE_SERVICE_UUID)

    /**
     * Locates the characteristic corresponding to [role] within [service].
     */
    fun findCharacteristic(
        service: BluetoothGattService,
        role: BleCharacteristicRole,
    ): BluetoothGattCharacteristic? = service.getCharacteristic(uuidForCharacteristicRole(role))

    /**
     * Locates the characteristic corresponding to [role] on a discovered [gatt] service.
     */
    fun findCharacteristic(
        gatt: BluetoothGatt,
        role: BleCharacteristicRole,
    ): BluetoothGattCharacteristic? =
        findMeshRescueService(gatt)?.let { findCharacteristic(it, role) }

    /**
     * Locates the `0x2902` CCCD descriptor on [characteristic], if present.
     */
    fun findCccd(characteristic: BluetoothGattCharacteristic): BluetoothGattDescriptor? =
        characteristic.getDescriptor(CCCD_UUID)

    /**
     * Computes the CCCD write value to enable or disable notifications/indications for
     * [characteristic], returning `null` if [characteristic] supports neither
     * `PROPERTY_NOTIFY` nor `PROPERTY_INDICATE`.
     */
    fun cccdValueForSubscription(
        characteristic: BluetoothGattCharacteristic,
        enabled: Boolean,
        preferIndication: Boolean = true,
    ): ByteArray? {
        val props = characteristic.properties
        val supportsIndicate = (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
        val supportsNotify = (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
        if (!supportsIndicate && !supportsNotify) {
            return null
        }
        if (!enabled) {
            return BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE.copyOf()
        }
        return when {
            preferIndication && supportsIndicate ->
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE.copyOf()
            supportsNotify -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE.copyOf()
            supportsIndicate -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE.copyOf()
            else -> null
        }
    }

    /**
     * Initiates a characteristic read on [gatt]. Callers must hold required runtime BLE
     * connect permissions verified through [BlePermissionChecker].
     */
    @SuppressLint("MissingPermission")
    fun readCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ): Boolean = gatt.readCharacteristic(characteristic)

    /**
     * Initiates a characteristic write on [gatt] using the API 33+ byte-array overload when
     * available and safely falling back on API 24-32.
     *
     * Callers must hold required runtime BLE connect permissions verified through
     * [BlePermissionChecker] and serialize calls through [GattOperationQueue].
     */
    @SuppressLint("MissingPermission")
    fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
    ): Boolean = dispatchWriteCharacteristic(
        sdkInt = Build.VERSION.SDK_INT,
        value = value,
        writeType = writeType,
        bridge = object : GattWriteAndNotifyBridge {
            override fun writeCharacteristicModern(value: ByteArray, writeType: Int): Int =
                gatt.writeCharacteristic(characteristic, value, writeType)

            @Suppress("DEPRECATION")
            override fun writeCharacteristicLegacy(value: ByteArray, writeType: Int): Boolean =
                synchronized(characteristic) {
                    characteristic.writeType = writeType
                    characteristic.value = value
                    gatt.writeCharacteristic(characteristic)
                }

            override fun writeDescriptorModern(value: ByteArray): Int = 0
            override fun writeDescriptorLegacy(value: ByteArray): Boolean = false
            override fun notifyCharacteristicChangedModern(confirm: Boolean, value: ByteArray): Int = 0
            override fun notifyCharacteristicChangedLegacy(confirm: Boolean, value: ByteArray): Boolean = false
        },
    )

    internal fun dispatchWriteCharacteristic(
        sdkInt: Int,
        value: ByteArray,
        writeType: Int,
        bridge: GattWriteAndNotifyBridge,
    ): Boolean {
        val payload = value.copyOf()
        return if (usesApi33TypedGattOverloads(sdkInt)) {
            bridge.writeCharacteristicModern(payload, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            bridge.writeCharacteristicLegacy(payload, writeType)
        }
    }

    /**
     * Initiates a descriptor read on [gatt]. Callers must hold required runtime BLE connect
     * permissions verified through [BlePermissionChecker].
     */
    @SuppressLint("MissingPermission")
    fun readDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
    ): Boolean = gatt.readDescriptor(descriptor)

    /**
     * Initiates a descriptor write on [gatt] using the API 33+ byte-array overload when available
     * and safely falling back on API 24-32.
     *
     * Callers must hold required runtime BLE connect permissions verified through
     * [BlePermissionChecker] and serialize calls through [GattOperationQueue].
     */
    @SuppressLint("MissingPermission")
    fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean = dispatchWriteDescriptor(
        sdkInt = Build.VERSION.SDK_INT,
        value = value,
        bridge = object : GattWriteAndNotifyBridge {
            override fun writeCharacteristicModern(value: ByteArray, writeType: Int): Int = 0
            override fun writeCharacteristicLegacy(value: ByteArray, writeType: Int): Boolean = false

            override fun writeDescriptorModern(value: ByteArray): Int =
                gatt.writeDescriptor(descriptor, value)

            @Suppress("DEPRECATION")
            override fun writeDescriptorLegacy(value: ByteArray): Boolean =
                synchronized(descriptor) {
                    descriptor.value = value
                    gatt.writeDescriptor(descriptor)
                }

            override fun notifyCharacteristicChangedModern(confirm: Boolean, value: ByteArray): Int = 0
            override fun notifyCharacteristicChangedLegacy(confirm: Boolean, value: ByteArray): Boolean = false
        },
    )

    internal fun dispatchWriteDescriptor(
        sdkInt: Int,
        value: ByteArray,
        bridge: GattWriteAndNotifyBridge,
    ): Boolean {
        val payload = value.copyOf()
        return if (usesApi33TypedGattOverloads(sdkInt)) {
            bridge.writeDescriptorModern(payload) == BluetoothStatusCodes.SUCCESS
        } else {
            bridge.writeDescriptorLegacy(payload)
        }
    }

    /**
     * Enables or disables local characteristic notification callbacks on [gatt].
     *
     * Callers must hold required runtime BLE connect permissions verified through
     * [BlePermissionChecker].
     */
    @SuppressLint("MissingPermission")
    fun setCharacteristicNotificationCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        enabled: Boolean,
    ): Boolean = gatt.setCharacteristicNotification(characteristic, enabled)

    /**
     * Sends a notification or indication from [server] to [device] using the API 33+ overload
     * when available and falling back safely on API 24-32.
     *
     * Because Android API 24-32 reads [characteristic]`'s cached value during
     * `notifyCharacteristicChanged`, future server code MUST serialize all calls through
     * [GattServerNotificationQueue] so connected devices never share or overwrite mutable
     * characteristic values concurrently.
     *
     * Callers must hold required runtime BLE connect permissions verified through
     * [BlePermissionChecker].
     */
    @SuppressLint("MissingPermission")
    fun notifyCharacteristicChangedCompat(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        confirm: Boolean,
        value: ByteArray,
    ): Boolean = dispatchNotifyCharacteristicChanged(
        sdkInt = Build.VERSION.SDK_INT,
        confirm = confirm,
        value = value,
        bridge = object : GattWriteAndNotifyBridge {
            override fun writeCharacteristicModern(value: ByteArray, writeType: Int): Int = 0
            override fun writeCharacteristicLegacy(value: ByteArray, writeType: Int): Boolean = false
            override fun writeDescriptorModern(value: ByteArray): Int = 0
            override fun writeDescriptorLegacy(value: ByteArray): Boolean = false

            override fun notifyCharacteristicChangedModern(confirm: Boolean, value: ByteArray): Int =
                server.notifyCharacteristicChanged(device, characteristic, confirm, value)

            @Suppress("DEPRECATION")
            override fun notifyCharacteristicChangedLegacy(confirm: Boolean, value: ByteArray): Boolean =
                synchronized(characteristic) {
                    characteristic.value = value
                    server.notifyCharacteristicChanged(device, characteristic, confirm)
                }
        },
    )

    internal fun dispatchNotifyCharacteristicChanged(
        sdkInt: Int,
        confirm: Boolean,
        value: ByteArray,
        bridge: GattWriteAndNotifyBridge,
    ): Boolean {
        val payload = value.copyOf()
        return if (usesApi33TypedGattOverloads(sdkInt)) {
            bridge.notifyCharacteristicChangedModern(confirm, payload) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            bridge.notifyCharacteristicChangedLegacy(confirm, payload)
        }
    }

    /**
     * Returns a defensive copy of [characteristic]'s cached byte value for API < 33 callback paths.
     */
    @Suppress("DEPRECATION")
    fun readCharacteristicValueLegacy(characteristic: BluetoothGattCharacteristic): ByteArray =
        synchronized(characteristic) {
            characteristic.value?.copyOf() ?: ByteArray(0)
        }

    /**
     * Returns a defensive copy of [descriptor]'s cached byte value for API < 33 callback paths.
     */
    @Suppress("DEPRECATION")
    fun readDescriptorValueLegacy(descriptor: BluetoothGattDescriptor): ByteArray =
        synchronized(descriptor) {
            descriptor.value?.copyOf() ?: ByteArray(0)
        }
}
