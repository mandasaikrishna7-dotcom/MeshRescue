package com.meshrescue.app.communication.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runtime permission and OS precondition status for Wi-Fi Direct across Android API 24–36.
 */
data class WifiDirectPermissionStatus(
  val sdkInt: Int,
  val isWifiEnabled: Boolean,
  val requiresLocationMode: Boolean,
  val isLocationEnabled: Boolean,
  val requiredPermissions: List<String>,
  val missingPermissions: List<String>,
  val canDiscoverPeers: Boolean,
  val canConnectAndHostGroup: Boolean,
)

data class WifiDirectHardwareSnapshot(
  val hasWifiDirectFeature: Boolean,
  val hasWifiP2pManager: Boolean,
  val isWifiEnabled: Boolean,
  val isP2pEnabledInSystem: Boolean,
)

data class WifiDirectCapabilityStatus(
  val hasWifiDirectFeature: Boolean,
  val hasWifiP2pManager: Boolean,
  val isWifiEnabled: Boolean,
  val isP2pEnabled: Boolean,
  val isAvailable: Boolean,
  val unavailableReason: String? = null,
)

data class WifiDirectSystemState(
  val permissionStatus: WifiDirectPermissionStatus,
  val capabilityStatus: WifiDirectCapabilityStatus,
) {
  val isReadyForDiscovery: Boolean
    get() = permissionStatus.canDiscoverPeers && capabilityStatus.isAvailable

  val isReadyForConnections: Boolean
    get() = permissionStatus.canConnectAndHostGroup && capabilityStatus.isAvailable
}

/**
 * Pure Kotlin API 24–36 permission compatibility matrix for Android `WifiP2pManager`.
 */
object WifiDirectPermissionPolicy {
  fun requiredPermissions(sdkInt: Int): List<String> =
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
      listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
      listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

  /**
   * API 24–32 Wi-Fi Direct peer discovery/connection requires `ACCESS_FINE_LOCATION`;
   * Android 9–12L (API 28–32) additionally requires OS Location Mode to be ON.
   * API 33+ declares `NEARBY_WIFI_DEVICES` with `neverForLocation`, removing Location Mode gating.
   */
  fun requiresLocationMode(sdkInt: Int): Boolean =
    sdkInt in Build.VERSION_CODES.P until Build.VERSION_CODES.TIRAMISU

  fun evaluate(
    sdkInt: Int,
    isWifiEnabled: Boolean,
    isLocationEnabled: Boolean,
    isPermissionGranted: (String) -> Boolean,
  ): WifiDirectPermissionStatus {
    val required = requiredPermissions(sdkInt)
    val missing = required.filterNot(isPermissionGranted)
    val needsLocationMode = requiresLocationMode(sdkInt)
    val permissionsAndLocationReady = missing.isEmpty() && (!needsLocationMode || isLocationEnabled)

    return WifiDirectPermissionStatus(
      sdkInt = sdkInt,
      isWifiEnabled = isWifiEnabled,
      requiresLocationMode = needsLocationMode,
      isLocationEnabled = isLocationEnabled,
      requiredPermissions = required,
      missingPermissions = missing,
      canDiscoverPeers = isWifiEnabled && permissionsAndLocationReady,
      canConnectAndHostGroup = isWifiEnabled && permissionsAndLocationReady,
    )
  }
}

/**
 * Evaluates Wi-Fi Direct hardware and OS availability independently from BLE capabilities.
 */
object WifiDirectCapabilityPolicy {
  fun evaluate(snapshot: WifiDirectHardwareSnapshot): WifiDirectCapabilityStatus {
    val reason =
      when {
        !snapshot.hasWifiDirectFeature -> "Device lacks FEATURE_WIFI_DIRECT hardware feature"
        !snapshot.hasWifiP2pManager -> "WifiP2pManager system service unavailable"
        !snapshot.isWifiEnabled -> "Wi-Fi radio is disabled"
        !snapshot.isP2pEnabledInSystem -> "Wi-Fi Direct P2P state is disabled"
        else -> null
      }
    return WifiDirectCapabilityStatus(
      hasWifiDirectFeature = snapshot.hasWifiDirectFeature,
      hasWifiP2pManager = snapshot.hasWifiP2pManager,
      isWifiEnabled = snapshot.isWifiEnabled,
      isP2pEnabled = snapshot.isP2pEnabledInSystem,
      isAvailable = reason == null,
      unavailableReason = reason,
    )
  }
}

class WifiDirectPermissionChecker(
  context: Context,
  private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
) {
  private val appContext = context.applicationContext

  fun evaluate(isWifiEnabled: Boolean = isSystemWifiEnabled()): WifiDirectPermissionStatus =
    WifiDirectPermissionPolicy.evaluate(
      sdkInt = sdkIntProvider(),
      isWifiEnabled = isWifiEnabled,
      isLocationEnabled = isSystemLocationEnabled(),
      isPermissionGranted = { perm ->
        ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
      },
    )

  fun isSystemWifiEnabled(): Boolean {
    val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
    return try {
      wifiManager.isWifiEnabled
    } catch (_: SecurityException) {
      false
    }
  }

  private fun isSystemLocationEnabled(): Boolean {
    val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
    return LocationManagerCompat.isLocationEnabled(lm)
  }
}

class WifiDirectCapabilityChecker(
  context: Context,
  private val permissionChecker: WifiDirectPermissionChecker = WifiDirectPermissionChecker(context),
) {
  private val appContext = context.applicationContext

  fun evaluate(isP2pEnabledOverride: Boolean? = null): WifiDirectCapabilityStatus {
    val hasFeature = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
    val p2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    val wifiEnabled = permissionChecker.isSystemWifiEnabled()
    val p2pEnabled = isP2pEnabledOverride ?: wifiEnabled
    return WifiDirectCapabilityPolicy.evaluate(
      WifiDirectHardwareSnapshot(
        hasWifiDirectFeature = hasFeature,
        hasWifiP2pManager = p2pManager != null,
        isWifiEnabled = wifiEnabled,
        isP2pEnabledInSystem = p2pEnabled,
      ),
    )
  }
}

fun interface WifiDirectSignalRegistrar {
  fun register(onSignal: (signalAction: String?, p2pEnabledHint: Boolean?) -> Unit): AutoCloseable
}

interface WifiDirectSystemStateSource {
  fun readSystemState(p2pEnabledHint: Boolean? = null): WifiDirectSystemState
}

/**
 * Observes Wi-Fi, Location Mode, and `WifiP2pManager` system broadcasts cleanly with
 * idempotent `start()` / `stop()`.
 */
open class WifiDirectSystemStateObserver(
  private val stateSource: WifiDirectSystemStateSource,
  private val signalRegistrar: WifiDirectSignalRegistrar = WifiDirectSignalRegistrar { AutoCloseable {} },
) {
  private val lock = Any()
  @Volatile
  private var lastP2pEnabledHint: Boolean? = null
  private var registration: AutoCloseable? = null

  private val _state = MutableStateFlow(stateSource.readSystemState(null))
  val state: StateFlow<WifiDirectSystemState> = _state.asStateFlow()

  fun start() {
    synchronized(lock) {
      if (registration != null) return
      registration =
        signalRegistrar.register { _, p2pHint ->
          if (p2pHint != null) {
            lastP2pEnabledHint = p2pHint
          }
          refresh(lastP2pEnabledHint)
        }
    }
    refresh()
  }

  fun refresh(p2pEnabledHint: Boolean? = lastP2pEnabledHint): WifiDirectSystemState {
    if (p2pEnabledHint != null) {
      lastP2pEnabledHint = p2pEnabledHint
    }
    val next = stateSource.readSystemState(p2pEnabledHint)
    _state.value = next
    return next
  }

  fun reportP2pState(enabled: Boolean): WifiDirectSystemState = refresh(enabled)

  fun stop() {
    val handle =
      synchronized(lock) {
        registration.also { registration = null }
      }
    try {
      handle?.close()
    } catch (_: Exception) {
      // Ignore cleanup exceptions.
    }
  }
}

class AndroidWifiDirectSystemStateObserver(
  context: Context,
  private val permissionChecker: WifiDirectPermissionChecker,
  private val capabilityChecker: WifiDirectCapabilityChecker,
) : WifiDirectSystemStateObserver(
  stateSource =
    object : WifiDirectSystemStateSource {
      override fun readSystemState(p2pEnabledHint: Boolean?): WifiDirectSystemState {
        val perm = permissionChecker.evaluate()
        val cap = capabilityChecker.evaluate(isP2pEnabledOverride = p2pEnabledHint)
        return WifiDirectSystemState(
          permissionStatus = perm,
          capabilityStatus = cap,
        )
      }
    },
  signalRegistrar =
    WifiDirectSignalRegistrar { onSignal ->
      val appCtx = context.applicationContext
      val expectedLocationAction =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          LocationManager.MODE_CHANGED_ACTION
        } else {
          @Suppress("DEPRECATION")
          LocationManager.PROVIDERS_CHANGED_ACTION
        }
      val filter =
        IntentFilter().apply {
          addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
          addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
          addAction(expectedLocationAction)
        }
      val receiver =
        object : BroadcastReceiver() {
          override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action
            val p2pHint =
              if (action == WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) {
                val p2pState = intent.getIntExtra(
                  WifiP2pManager.EXTRA_WIFI_STATE,
                  WifiP2pManager.WIFI_P2P_STATE_DISABLED,
                )
                p2pState == WifiP2pManager.WIFI_P2P_STATE_ENABLED
              } else {
                null
              }
            onSignal(action, p2pHint)
          }
        }
      ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
      AutoCloseable {
        try {
          appCtx.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
          // Already unregistered.
        }
      }
    },
)
