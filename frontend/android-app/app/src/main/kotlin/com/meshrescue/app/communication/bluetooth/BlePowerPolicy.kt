package com.meshrescue.app.communication.bluetooth

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

enum class BleMeshPowerIntent {
  SOS_URGENT_BURST,
  ACTIVE_RELAY,
  PASSIVE_MONITOR,
}

enum class BleEffectivePowerTier {
  SOS_URGENT_BURST,
  SOS_BATTERY_SAVER_THROTTLED,
  ACTIVE_RELAY,
  PASSIVE_MONITOR,
  BATTERY_SAVER_GUARD,
}

/**
 * Snapshot of device battery and OS power-saver state used by [BlePowerPolicy].
 */
data class BleBatteryState(
  val batteryPercent: Int?,
  val isCharging: Boolean,
  val isPowerSaveMode: Boolean,
) {
  init {
    if (batteryPercent != null) {
      require(batteryPercent in 0..100) {
        "batteryPercent must be in 0..100, was $batteryPercent"
      }
    }
  }
}

fun interface BleBatteryStateProvider {
  fun readBatteryState(): BleBatteryState
}

/**
 * Android API 24–36 implementation reading [BatteryManager], sticky `ACTION_BATTERY_CHANGED`
 * fallback, and [PowerManager.isPowerSaveMode] without registering persistent receivers.
 */
class AndroidBleBatteryStateProvider internal constructor(
  private val capacityReader: () -> Int?,
  private val chargingReader: () -> Boolean,
  private val powerSaveReader: () -> Boolean,
  private val stickyIntentReader: () -> Intent?,
  private val percentExtractor: (Intent?) -> Int? = ::extractPercentFromIntent,
  private val chargingExtractor: (Intent?) -> Boolean = ::extractChargingFromIntent,
) : BleBatteryStateProvider {
  constructor(context: Context) : this(
    capacityReader = createCapacityReader(context.applicationContext),
    chargingReader = createChargingReader(context.applicationContext),
    powerSaveReader = createPowerSaveReader(context.applicationContext),
    stickyIntentReader = createStickyIntentReader(context.applicationContext),
  )

  override fun readBatteryState(): BleBatteryState {
    val capacityFromProperty =
      try {
        capacityReader()?.takeIf { it in 0..100 }
      } catch (_: Exception) {
        null
      }

    var stickyIntentLoaded = false
    var cachedStickyIntent: Intent? = null
    fun getOrLoadStickyIntent(): Intent? {
      if (!stickyIntentLoaded) {
        stickyIntentLoaded = true
        cachedStickyIntent =
          try {
            stickyIntentReader()
          } catch (_: Exception) {
            null
          }
      }
      return cachedStickyIntent
    }

    val batteryPercent = capacityFromProperty ?: percentExtractor(getOrLoadStickyIntent())
    val isCharging =
      try {
        chargingReader()
      } catch (_: Exception) {
        chargingExtractor(getOrLoadStickyIntent())
      }

    val isPowerSaveMode =
      try {
        powerSaveReader()
      } catch (_: Exception) {
        false
      }

    return BleBatteryState(
      batteryPercent = batteryPercent,
      isCharging = isCharging,
      isPowerSaveMode = isPowerSaveMode,
    )
  }

  companion object {
    private fun createCapacityReader(appContext: Context): () -> Int? =
      {
        val manager = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
      }

    private fun createChargingReader(appContext: Context): () -> Boolean =
      {
        val manager =
          (appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
            ?: throw IllegalStateException("BatteryManager unavailable")
        manager.isCharging
      }

    private fun createPowerSaveReader(appContext: Context): () -> Boolean =
      {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        powerManager?.isPowerSaveMode == true
      }

    private fun createStickyIntentReader(appContext: Context): () -> Intent? =
      { readStickyBatteryIntent(appContext) }

    private fun readStickyBatteryIntent(appContext: Context): Intent? =
      try {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          appContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            Context.RECEIVER_NOT_EXPORTED,
          )
        } else {
          appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
      } catch (_: Exception) {
        null
      }

    internal fun extractPercentFromIntent(intent: Intent?): Int? {
      if (intent == null) return null
      val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
      val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
      if (level < 0 || scale <= 0) return null
      return ((level.toLong() * 100L) / scale.toLong()).toInt().coerceIn(0, 100)
    }

    internal fun extractChargingFromIntent(intent: Intent?): Boolean {
      if (intent == null) return false
      val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
      return status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL
    }
  }
}

/**
 * Validated BLE scan/advertise duty-cycle configuration guaranteed not to exceed Android's
 * 5-starts-per-30-second OS scan throttle during steady-state cycling.
 */
data class BleDutyCycleConfig(
  val scanMode: BleScanMode,
  val advertisePowerTier: BleAdPowerTier,
  val scanWindowMs: Long,
  val restWindowMs: Long,
) {
  val cyclePeriodMs: Long
    get() = scanWindowMs + restWindowMs

  init {
    require(scanWindowMs >= MIN_SCAN_WINDOW_MS) {
      "scanWindowMs must be >= $MIN_SCAN_WINDOW_MS ms, was $scanWindowMs"
    }
    require(restWindowMs >= 0L) {
      "restWindowMs must be >= 0 ms, was $restWindowMs"
    }
    require(scanWindowMs <= Long.MAX_VALUE - restWindowMs) {
      "scanWindowMs + restWindowMs overflows Long"
    }
    require(cyclePeriodMs >= MIN_SAFE_CYCLE_PERIOD_MS) {
      "cyclePeriodMs ($cyclePeriodMs ms) must be >= $MIN_SAFE_CYCLE_PERIOD_MS ms to leave headroom within BLE scan rate limit"
    }
  }

  /**
   * Computes the worst-case number of scan starts that can fall inside any half-open sliding
   * window `[t, t + windowMs)` under repeated `cyclePeriodMs` restarts without overflowing `Long`.
   */
  fun worstCaseStartsPerWindow(windowMs: Long = BleScanRateLimiter.DEFAULT_WINDOW_MS): Long {
    require(windowMs >= 1L) { "windowMs must be >= 1" }
    return ((windowMs - 1L) / cyclePeriodMs) + 1L
  }

  fun fitsWithinRateLimit(
    maxStartsPerWindow: Int = BleScanRateLimiter.DEFAULT_MAX_STARTS_PER_WINDOW,
    windowMs: Long = BleScanRateLimiter.DEFAULT_WINDOW_MS,
  ): Boolean {
    require(maxStartsPerWindow >= 1) { "maxStartsPerWindow must be >= 1" }
    return worstCaseStartsPerWindow(windowMs) <= maxStartsPerWindow.toLong()
  }

  companion object {
    const val MIN_SCAN_WINDOW_MS = 1_000L

    // Leaves at least 1 spare slot out of 5 in every 30s window for mode switches or retries.
    const val MIN_SAFE_CYCLE_PERIOD_MS =
      BleScanRateLimiter.DEFAULT_WINDOW_MS / (BleScanRateLimiter.DEFAULT_MAX_STARTS_PER_WINDOW - 1) // 7_500 ms
  }
}

data class BlePowerDecision(
  val requestedIntent: BleMeshPowerIntent,
  val effectiveTier: BleEffectivePowerTier,
  val isBatterySaverEngaged: Boolean,
  val emergencyPreserved: Boolean,
  val dutyCycle: BleDutyCycleConfig,
)

/**
 * Evaluates battery-aware BLE scan & advertising power profiles matching `ble-communication.md` §13.
 *
 * Battery saver is engaged when OS Power Saver is active or when the device is unplugged at
 * `batteryPercent <= lowBatteryThresholdPercent` (default `15%`). Urgent SOS discovery/advertising
 * is never disabled under battery saver; instead it throttles to [sosThrottledConfig] so
 * emergency signaling remains operational.
 */
class BlePowerPolicy(
  private val lowBatteryThresholdPercent: Int = DEFAULT_LOW_BATTERY_THRESHOLD_PERCENT,
  private val maxStartsPerWindow: Int = BleScanRateLimiter.DEFAULT_MAX_STARTS_PER_WINDOW,
  private val rateLimitWindowMs: Long = BleScanRateLimiter.DEFAULT_WINDOW_MS,
  private val sosUrgentConfig: BleDutyCycleConfig = DEFAULT_SOS_URGENT_CONFIG,
  private val sosThrottledConfig: BleDutyCycleConfig = DEFAULT_SOS_THROTTLED_CONFIG,
  private val activeRelayConfig: BleDutyCycleConfig = DEFAULT_ACTIVE_RELAY_CONFIG,
  private val passiveMonitorConfig: BleDutyCycleConfig = DEFAULT_PASSIVE_MONITOR_CONFIG,
  private val batterySaverGuardConfig: BleDutyCycleConfig = DEFAULT_BATTERY_SAVER_GUARD_CONFIG,
) {
  init {
    require(lowBatteryThresholdPercent in 1..99) {
      "lowBatteryThresholdPercent must be in 1..99, was $lowBatteryThresholdPercent"
    }
    require(maxStartsPerWindow >= 1) { "maxStartsPerWindow must be >= 1" }
    require(rateLimitWindowMs >= 1L) { "rateLimitWindowMs must be >= 1" }
    listOf(
      sosUrgentConfig,
      sosThrottledConfig,
      activeRelayConfig,
      passiveMonitorConfig,
      batterySaverGuardConfig,
    ).forEach { config ->
      require(config.fitsWithinRateLimit(maxStartsPerWindow, rateLimitWindowMs)) {
        "Duty cycle $config exceeds scan rate limit ($maxStartsPerWindow starts / $rateLimitWindowMs ms)"
      }
    }

    // Battery saver configs must never scan more frequently, scan with a heavier mode, or advertise
    // with higher TX power than their non-battery-saver counterparts.
    validateThrottledVariant(
      throttled = sosThrottledConfig,
      baseline = sosUrgentConfig,
      label = "sosThrottledConfig vs sosUrgentConfig",
    )
    validateThrottledVariant(
      throttled = batterySaverGuardConfig,
      baseline = activeRelayConfig,
      label = "batterySaverGuardConfig vs activeRelayConfig",
    )
    require(batterySaverGuardConfig.cyclePeriodMs >= passiveMonitorConfig.cyclePeriodMs) {
      "batterySaverGuardConfig cyclePeriodMs (${batterySaverGuardConfig.cyclePeriodMs}) must be >= passiveMonitorConfig cyclePeriodMs (${passiveMonitorConfig.cyclePeriodMs})"
    }
    require(scanModeRank(batterySaverGuardConfig.scanMode) <= scanModeRank(passiveMonitorConfig.scanMode)) {
      "batterySaverGuardConfig scanMode must not exceed passiveMonitorConfig scanMode"
    }
    require(advertisePowerRank(batterySaverGuardConfig.advertisePowerTier) <= advertisePowerRank(passiveMonitorConfig.advertisePowerTier)) {
      "batterySaverGuardConfig advertisePowerTier must not exceed passiveMonitorConfig advertisePowerTier"
    }
  }

  fun isBatterySaverEngaged(batteryState: BleBatteryState): Boolean {
    if (batteryState.isPowerSaveMode) return true
    if (batteryState.isCharging) return false
    val percent = batteryState.batteryPercent ?: return false
    return percent <= lowBatteryThresholdPercent
  }

  fun evaluate(
    requestedIntent: BleMeshPowerIntent,
    batteryState: BleBatteryState,
  ): BlePowerDecision {
    val batterySaver = isBatterySaverEngaged(batteryState)
    return when (requestedIntent) {
      BleMeshPowerIntent.SOS_URGENT_BURST ->
        if (batterySaver) {
          BlePowerDecision(
            requestedIntent = requestedIntent,
            effectiveTier = BleEffectivePowerTier.SOS_BATTERY_SAVER_THROTTLED,
            isBatterySaverEngaged = true,
            emergencyPreserved = true,
            dutyCycle = sosThrottledConfig,
          )
        } else {
          BlePowerDecision(
            requestedIntent = requestedIntent,
            effectiveTier = BleEffectivePowerTier.SOS_URGENT_BURST,
            isBatterySaverEngaged = false,
            emergencyPreserved = true,
            dutyCycle = sosUrgentConfig,
          )
        }

      BleMeshPowerIntent.ACTIVE_RELAY ->
        if (batterySaver) {
          BlePowerDecision(
            requestedIntent = requestedIntent,
            effectiveTier = BleEffectivePowerTier.BATTERY_SAVER_GUARD,
            isBatterySaverEngaged = true,
            emergencyPreserved = false,
            dutyCycle = batterySaverGuardConfig,
          )
        } else {
          BlePowerDecision(
            requestedIntent = requestedIntent,
            effectiveTier = BleEffectivePowerTier.ACTIVE_RELAY,
            isBatterySaverEngaged = false,
            emergencyPreserved = false,
            dutyCycle = activeRelayConfig,
          )
        }

      BleMeshPowerIntent.PASSIVE_MONITOR ->
        if (batterySaver) {
          BlePowerDecision(
            requestedIntent = requestedIntent,
            effectiveTier = BleEffectivePowerTier.BATTERY_SAVER_GUARD,
            isBatterySaverEngaged = true,
            emergencyPreserved = false,
            dutyCycle = batterySaverGuardConfig,
          )
        } else {
          BlePowerDecision(
            requestedIntent = requestedIntent,
            effectiveTier = BleEffectivePowerTier.PASSIVE_MONITOR,
            isBatterySaverEngaged = false,
            emergencyPreserved = false,
            dutyCycle = passiveMonitorConfig,
          )
        }
    }
  }

  private fun validateThrottledVariant(
    throttled: BleDutyCycleConfig,
    baseline: BleDutyCycleConfig,
    label: String,
  ) {
    require(throttled.cyclePeriodMs >= baseline.cyclePeriodMs) {
      "$label: throttled cyclePeriodMs (${throttled.cyclePeriodMs}) must be >= baseline (${baseline.cyclePeriodMs})"
    }
    require(throttled.scanWindowMs <= baseline.scanWindowMs) {
      "$label: throttled scanWindowMs (${throttled.scanWindowMs}) must be <= baseline (${baseline.scanWindowMs})"
    }
    require(scanModeRank(throttled.scanMode) <= scanModeRank(baseline.scanMode)) {
      "$label: throttled scanMode (${throttled.scanMode}) must not be more aggressive than baseline (${baseline.scanMode})"
    }
    require(advertisePowerRank(throttled.advertisePowerTier) <= advertisePowerRank(baseline.advertisePowerTier)) {
      "$label: throttled advertisePowerTier (${throttled.advertisePowerTier}) must not be more aggressive than baseline (${baseline.advertisePowerTier})"
    }
  }

  private fun scanModeRank(mode: BleScanMode): Int =
    when (mode) {
      BleScanMode.LOW_POWER -> 0
      BleScanMode.BALANCED -> 1
      BleScanMode.LOW_LATENCY -> 2
    }

  private fun advertisePowerRank(tier: BleAdPowerTier): Int =
    when (tier) {
      BleAdPowerTier.BATTERY_SAVER -> 0
      BleAdPowerTier.PASSIVE_STANDBY -> 1
      BleAdPowerTier.ACTIVE_RELAY -> 2
      BleAdPowerTier.SOS_BURST -> 3
    }

  companion object {
    const val DEFAULT_LOW_BATTERY_THRESHOLD_PERCENT = 15

    val DEFAULT_SOS_URGENT_CONFIG =
      BleDutyCycleConfig(
        scanMode = BleScanMode.BALANCED,
        advertisePowerTier = BleAdPowerTier.SOS_BURST,
        scanWindowMs = 30_000L,
        restWindowMs = 60_000L,
      )

    val DEFAULT_SOS_THROTTLED_CONFIG =
      BleDutyCycleConfig(
        scanMode = BleScanMode.LOW_POWER,
        advertisePowerTier = BleAdPowerTier.BATTERY_SAVER,
        scanWindowMs = 15_000L,
        restWindowMs = 75_000L,
      )

    val DEFAULT_ACTIVE_RELAY_CONFIG =
      BleDutyCycleConfig(
        scanMode = BleScanMode.BALANCED,
        advertisePowerTier = BleAdPowerTier.ACTIVE_RELAY,
        scanWindowMs = 5_000L,
        restWindowMs = 25_000L,
      )

    val DEFAULT_PASSIVE_MONITOR_CONFIG =
      BleDutyCycleConfig(
        scanMode = BleScanMode.LOW_POWER,
        advertisePowerTier = BleAdPowerTier.PASSIVE_STANDBY,
        scanWindowMs = 3_000L,
        restWindowMs = 27_000L,
      )

    val DEFAULT_BATTERY_SAVER_GUARD_CONFIG =
      BleDutyCycleConfig(
        scanMode = BleScanMode.LOW_POWER,
        advertisePowerTier = BleAdPowerTier.BATTERY_SAVER,
        scanWindowMs = 5_000L,
        restWindowMs = 55_000L,
      )
  }
}
