package com.meshrescue.app.communication.bluetooth

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePowerPolicyTest {

  @Test
  fun batterySaverThreshold_detectsUnplugged15PercentChargingOverrideAndOsPowerSave() {
    val policy = BlePowerPolicy()

    // Boundaries 0% and 100% are valid
    assertTrue(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = 0, isCharging = false, isPowerSaveMode = false)),
    )
    assertFalse(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = 100, isCharging = false, isPowerSaveMode = false)),
    )

    // Unplugged > 15% and OS saver OFF -> not engaged
    assertFalse(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = 16, isCharging = false, isPowerSaveMode = false)),
    )
    // Unplugged <= 15% -> engaged at exact 15% boundary
    assertTrue(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = 15, isCharging = false, isPowerSaveMode = false)),
    )
    // Charging <= 15% -> NOT engaged unless OS saver is ON
    assertFalse(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = 10, isCharging = true, isPowerSaveMode = false)),
    )
    // OS Power Saver overrides even 90% and charging
    assertTrue(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = 90, isCharging = true, isPowerSaveMode = true)),
    )
    // Unknown battery (null) without OS Power Saver does not falsely engage battery saver
    assertFalse(
      policy.isBatterySaverEngaged(BleBatteryState(batteryPercent = null, isCharging = false, isPowerSaveMode = false)),
    )

    assertThrows(IllegalArgumentException::class.java) {
      BleBatteryState(batteryPercent = -1, isCharging = false, isPowerSaveMode = false)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleBatteryState(batteryPercent = 101, isCharging = false, isPowerSaveMode = false)
    }
  }

  @Test
  fun sosUrgentDiscovery_isThrottledUnderLowBatteryOrOsPowerSaveWhileChargingButNeverDisabled() {
    val policy = BlePowerPolicy()

    val normalSos =
      policy.evaluate(
        BleMeshPowerIntent.SOS_URGENT_BURST,
        BleBatteryState(batteryPercent = 65, isCharging = false, isPowerSaveMode = false),
      )
    assertFalse(normalSos.isBatterySaverEngaged)
    assertTrue(normalSos.emergencyPreserved)
    assertEquals(BleEffectivePowerTier.SOS_URGENT_BURST, normalSos.effectiveTier)
    assertEquals(BleScanMode.BALANCED, normalSos.dutyCycle.scanMode)
    assertEquals(BleAdPowerTier.SOS_BURST, normalSos.dutyCycle.advertisePowerTier)

    // Low battery engages SOS throttling while explicitly preserving emergency scan + advertise
    val lowBatterySos =
      policy.evaluate(
        BleMeshPowerIntent.SOS_URGENT_BURST,
        BleBatteryState(batteryPercent = 12, isCharging = false, isPowerSaveMode = false),
      )
    assertTrue(lowBatterySos.isBatterySaverEngaged)
    assertTrue(lowBatterySos.emergencyPreserved)
    assertEquals(BleEffectivePowerTier.SOS_BATTERY_SAVER_THROTTLED, lowBatterySos.effectiveTier)
    assertEquals(BleScanMode.LOW_POWER, lowBatterySos.dutyCycle.scanMode)
    assertEquals(BleAdPowerTier.BATTERY_SAVER, lowBatterySos.dutyCycle.advertisePowerTier)
    assertTrue(lowBatterySos.dutyCycle.scanWindowMs >= BleDutyCycleConfig.MIN_SCAN_WINDOW_MS)

    // OS Power Saver while charging at 85% throttles SOS without disabling emergency operation
    val powerSaveWhileChargingSos =
      policy.evaluate(
        BleMeshPowerIntent.SOS_URGENT_BURST,
        BleBatteryState(batteryPercent = 85, isCharging = true, isPowerSaveMode = true),
      )
    assertTrue(powerSaveWhileChargingSos.isBatterySaverEngaged)
    assertTrue(powerSaveWhileChargingSos.emergencyPreserved)
    assertEquals(BleEffectivePowerTier.SOS_BATTERY_SAVER_THROTTLED, powerSaveWhileChargingSos.effectiveTier)
  }

  @Test
  fun activeRelayAndPassiveMonitor_mapToBatteryGuardWhenBatterySaverActive() {
    val policy = BlePowerPolicy()
    val normalBattery = BleBatteryState(batteryPercent = 50, isCharging = false, isPowerSaveMode = false)
    val lowBattery = BleBatteryState(batteryPercent = 14, isCharging = false, isPowerSaveMode = false)

    val normalRelay = policy.evaluate(BleMeshPowerIntent.ACTIVE_RELAY, normalBattery)
    assertEquals(BleEffectivePowerTier.ACTIVE_RELAY, normalRelay.effectiveTier)
    assertEquals(5_000L, normalRelay.dutyCycle.scanWindowMs)
    assertEquals(25_000L, normalRelay.dutyCycle.restWindowMs)
    assertEquals(BleAdPowerTier.ACTIVE_RELAY, normalRelay.dutyCycle.advertisePowerTier)

    val guardedRelay = policy.evaluate(BleMeshPowerIntent.ACTIVE_RELAY, lowBattery)
    assertTrue(guardedRelay.isBatterySaverEngaged)
    assertEquals(BleEffectivePowerTier.BATTERY_SAVER_GUARD, guardedRelay.effectiveTier)
    assertEquals(BleScanMode.LOW_POWER, guardedRelay.dutyCycle.scanMode)
    assertEquals(BleAdPowerTier.BATTERY_SAVER, guardedRelay.dutyCycle.advertisePowerTier)

    val normalPassive = policy.evaluate(BleMeshPowerIntent.PASSIVE_MONITOR, normalBattery)
    assertEquals(BleEffectivePowerTier.PASSIVE_MONITOR, normalPassive.effectiveTier)
    assertEquals(BleAdPowerTier.PASSIVE_STANDBY, normalPassive.dutyCycle.advertisePowerTier)

    val guardedPassive = policy.evaluate(BleMeshPowerIntent.PASSIVE_MONITOR, lowBattery)
    assertEquals(BleEffectivePowerTier.BATTERY_SAVER_GUARD, guardedPassive.effectiveTier)
  }

  @Test
  fun dutyCycleValidation_preventsLongOverflowEnforcesBoundariesAndMatchesRateLimiter() {
    // Rejects scanWindowMs < 1_000 and negative restWindowMs and cycle < 7_500
    assertThrows(IllegalArgumentException::class.java) {
      BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, 999L, 10_000L)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, 10_000L, -1L)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, 2_000L, 5_499L)
    }
    // Rejects Long overflow in cyclePeriodMs
    assertThrows(IllegalArgumentException::class.java) {
      BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, Long.MAX_VALUE - 500L, 501L)
    }

    // Long.MAX_VALUE rateLimitWindowMs / large cyclePeriodMs must NEVER overflow worstCaseStartsPerWindow()
    val tenSecondConfig = BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, 2_000L, 8_000L)
    val maxWindowStarts = tenSecondConfig.worstCaseStartsPerWindow(Long.MAX_VALUE)
    assertTrue("Expected positive start count, was $maxWindowStarts", maxWindowStarts > 1L)
    assertThrows(IllegalArgumentException::class.java) {
      BlePowerPolicy(maxStartsPerWindow = 1, rateLimitWindowMs = Long.MAX_VALUE, activeRelayConfig = tenSecondConfig)
    }

    val extremeCycleConfig =
      BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, Long.MAX_VALUE - 1_000L, 500L)
    assertEquals(1L, extremeCycleConfig.worstCaseStartsPerWindow(30_000L))
    assertThrows(IllegalArgumentException::class.java) {
      extremeCycleConfig.worstCaseStartsPerWindow(0L)
    }

    // Exact sliding-window integration with BleScanRateLimiter at 7_500ms boundary
    val minSafeConfig =
      BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, 2_500L, 5_000L)
    assertEquals(4L, minSafeConfig.worstCaseStartsPerWindow(30_000L))
    assertTrue(minSafeConfig.fitsWithinRateLimit(maxStartsPerWindow = 5, windowMs = 30_000L))

    var clockMs = 0L
    val limiter = BleScanRateLimiter(clockMs = { clockMs })
    repeat(10) {
      assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed)
      clockMs += minSafeConfig.cyclePeriodMs
    }
  }

  @Test
  fun customThresholdAndCustomBatterySaverConfigs_areValidatedForOrdering() {
    val customPolicy =
      BlePowerPolicy(
        lowBatteryThresholdPercent = 25,
        sosThrottledConfig =
          BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.BATTERY_SAVER, 10_000L, 110_000L),
        batterySaverGuardConfig =
          BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.BATTERY_SAVER, 3_000L, 87_000L),
      )
    val at25 = BleBatteryState(batteryPercent = 25, isCharging = false, isPowerSaveMode = false)
    val at26 = BleBatteryState(batteryPercent = 26, isCharging = false, isPowerSaveMode = false)
    assertTrue(customPolicy.isBatterySaverEngaged(at25))
    assertFalse(customPolicy.isBatterySaverEngaged(at26))
    assertEquals(10_000L, customPolicy.evaluate(BleMeshPowerIntent.SOS_URGENT_BURST, at25).dutyCycle.scanWindowMs)
    assertEquals(3_000L, customPolicy.evaluate(BleMeshPowerIntent.ACTIVE_RELAY, at25).dutyCycle.scanWindowMs)

    // Battery saver config cycling faster than active relay is rejected
    assertThrows(IllegalArgumentException::class.java) {
      BlePowerPolicy(
        activeRelayConfig = BleDutyCycleConfig(BleScanMode.BALANCED, BleAdPowerTier.ACTIVE_RELAY, 5_000L, 25_000L),
        batterySaverGuardConfig = BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.BATTERY_SAVER, 5_000L, 15_000L),
      )
    }

    // Battery saver config using more aggressive TX power than baseline SOS is rejected
    assertThrows(IllegalArgumentException::class.java) {
      BlePowerPolicy(
        sosUrgentConfig = BleDutyCycleConfig(BleScanMode.BALANCED, BleAdPowerTier.ACTIVE_RELAY, 30_000L, 60_000L),
        sosThrottledConfig = BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.SOS_BURST, 15_000L, 75_000L),
      )
    }

    // Battery saver config using heavier scan mode than passive baseline is rejected
    assertThrows(IllegalArgumentException::class.java) {
      BlePowerPolicy(
        passiveMonitorConfig = BleDutyCycleConfig(BleScanMode.LOW_POWER, BleAdPowerTier.PASSIVE_STANDBY, 3_000L, 27_000L),
        batterySaverGuardConfig = BleDutyCycleConfig(BleScanMode.BALANCED, BleAdPowerTier.BATTERY_SAVER, 3_000L, 57_000L),
      )
    }
  }

  @Test
  fun batteryChargingFallback_usesStickyIntentWhenIsChargingThrowsAndHandlesTotalFailureSafely() {
    val stickyCalled = AtomicBoolean(false)
    val providerWithChargingFallback =
      AndroidBleBatteryStateProvider(
        capacityReader = { 80 }, // Capacity succeeded cleanly!
        chargingReader = { throw SecurityException("Simulated isCharging failure") },
        powerSaveReader = { false },
        stickyIntentReader = {
          stickyCalled.set(true)
          null
        },
        chargingExtractor = { intent ->
          // Prove stickyIntentReader was invoked because capacityReader had already returned 80.
          stickyCalled.get() && intent == null
        },
      )

    val recovered = providerWithChargingFallback.readBatteryState()
    assertTrue("stickyIntentReader must be consulted when isCharging throws even if capacity succeeded", stickyCalled.get())
    assertEquals(80, recovered.batteryPercent)
    assertTrue(recovered.isCharging)
    assertFalse(recovered.isPowerSaveMode)

    // Safe fallback when all hardware/sticky readers throw or return null
    val failingProvider =
      AndroidBleBatteryStateProvider(
        capacityReader = { throw IllegalStateException("No capacity") },
        chargingReader = { throw IllegalStateException("No charging") },
        powerSaveReader = { throw IllegalStateException("No power save") },
        stickyIntentReader = { throw SecurityException("No sticky") },
      )
    val safeFallback = failingProvider.readBatteryState()
    assertNull(safeFallback.batteryPercent)
    assertFalse(safeFallback.isCharging)
    assertFalse(safeFallback.isPowerSaveMode)
  }
}
