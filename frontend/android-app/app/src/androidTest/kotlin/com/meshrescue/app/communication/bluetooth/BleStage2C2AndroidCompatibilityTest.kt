package com.meshrescue.app.communication.bluetooth

import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2C2AndroidCompatibilityTest {

  @Test
  fun androidSystemStateObserver_startRefreshStopLifecycleIsIdempotentAndSafe() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val observer = AndroidBleSystemStateObserver(context)

    val initialState = observer.state.value
    assertEquals(Build.VERSION.SDK_INT, initialState.permissionStatus.sdkInt)

    observer.start()
    assertTrue(observer.isObserving)
    observer.start()
    assertTrue(observer.isObserving)

    val refreshed = observer.refresh()
    assertEquals(Build.VERSION.SDK_INT, refreshed.permissionStatus.sdkInt)

    observer.stop()
    assertFalse(observer.isObserving)
    observer.stop()
    assertFalse(observer.isObserving)
  }

  @Test
  fun androidBleBuilders_produceExactLegacyAdvertiseDataAndVersionFilteredScanSettings() {
    val payloadBytes =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(
          hasCritical = true,
          ephemeralNodeTag = 0x01020304,
          inventoryDigest32 = 0x0A0B0C0D,
          wifiDirectReady = true,
          powerTier = BleAdPowerTier.ACTIVE_RELAY,
          queueCountBucket = 4,
        ),
      )

    val advertiseData = AndroidBleAdvertiserBackend.buildLegacyAdvertiseData(payloadBytes)
    assertFalse(advertiseData.includeDeviceName)
    assertFalse(advertiseData.includeTxPowerLevel)
    assertArrayEquals(
      payloadBytes,
      advertiseData.serviceData[ParcelUuid(BleProtocolConstants.MESHRESCUE_SERVICE_UUID)],
    )

    val sosSettings = AndroidBleAdvertiserBackend.buildAdvertiseSettings(BleAdPowerTier.SOS_BURST)
    assertTrue(sosSettings.isConnectable)
    assertEquals(AdvertiseSettings.ADVERTISE_MODE_BALANCED, sosSettings.mode)

    val scanFilter = AndroidBleScannerBackend.buildMeshRescueScanFilter()
    assertEquals(ParcelUuid(BleProtocolConstants.MESHRESCUE_SERVICE_UUID), scanFilter.serviceDataUuid)
    assertArrayEquals(byteArrayOf(BleProtocolConstants.ADV_VERSION_1_PREFIX.toByte()), scanFilter.serviceData)
    assertArrayEquals(byteArrayOf(BleProtocolConstants.ADV_VERSION_NIBBLE_MASK.toByte()), scanFilter.serviceDataMask)

    val scanSettings = AndroidBleScannerBackend.buildScanSettings(BleScanMode.LOW_POWER)
    assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, scanSettings.scanMode)
  }

  @Test
  fun advertiserAndScannerManagers_handleMissingPermissionsOrDisabledRadioSafelyOnDevice() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val observer = AndroidBleSystemStateObserver(context)
    val advertiserManager =
      BleAdvertiserManager(
        systemStateProvider = { observer.state.value },
        backend = AndroidBleAdvertiserBackend(context),
        onAdvertiseStartFailureChanged = { observer.reportAdvertiseStartFailure(it) },
      )
    val scannerManager =
      BleScannerManager(
        systemStateProvider = { observer.state.value },
        backend = AndroidBleScannerBackend(context),
        rateLimiter = BleScanRateLimiter(),
        peerDiscoveryManager = PeerDiscoveryManager(),
      )

    observer.start()
    try {
      advertiserManager.startAdvertising(BleAdvertiseRequest())
      scannerManager.startScanning(BleScanMode.LOW_POWER)
    } finally {
      advertiserManager.shutdown()
      scannerManager.stopScanning()
      observer.stop()
    }

    assertEquals(BleAdvertiserState.Stopped, advertiserManager.state.value)
    assertEquals(BleScannerState.Stopped, scannerManager.state.value)
  }
}
