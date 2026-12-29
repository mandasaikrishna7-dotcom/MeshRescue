package com.meshrescue.app.communication.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface InternetConnectivityObserver {
  val isConnected: StateFlow<Boolean>

  fun refresh(): Boolean
}

class StaticInternetConnectivityObserver(
  connected: Boolean,
) : InternetConnectivityObserver {
  private val state = MutableStateFlow(connected)
  override val isConnected: StateFlow<Boolean> = state.asStateFlow()

  fun setConnected(connected: Boolean) {
    state.value = connected
  }

  override fun refresh(): Boolean = state.value
}

class AndroidInternetConnectivityObserver(
  context: Context,
) : InternetConnectivityObserver {
  private val appContext = context.applicationContext
  private val connectivityManager =
    appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

  private val state = MutableStateFlow(readCurrentConnectedState())
  override val isConnected: StateFlow<Boolean> = state.asStateFlow()

  @Volatile private var callbackRegistered = false

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        refresh()
      }

      override fun onCapabilitiesChanged(
        network: Network,
        networkCapabilities: NetworkCapabilities,
      ) {
        refresh()
      }

      override fun onLost(network: Network) {
        refresh()
      }

      override fun onUnavailable() {
        state.value = false
      }
    }

  fun startObserving() {
    if (callbackRegistered) return
    val manager = connectivityManager ?: return
    if (!hasNetworkStatePermission()) return
    try {
      manager.registerDefaultNetworkCallback(networkCallback)
      callbackRegistered = true
      refresh()
    } catch (_: Exception) {
      // Fail safe without impacting offline operations.
    }
  }

  override fun refresh(): Boolean {
    val connected = readCurrentConnectedState()
    state.value = connected
    return connected
  }

  private fun readCurrentConnectedState(): Boolean {
    val manager = connectivityManager ?: return false
    if (!hasNetworkStatePermission()) return false
    return try {
      val network = manager.activeNetwork ?: return false
      val capabilities = manager.getNetworkCapabilities(network) ?: return false
      capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) {
      false
    }
  }

  private fun hasNetworkStatePermission(): Boolean =
    ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_NETWORK_STATE) ==
      PackageManager.PERMISSION_GRANTED
}
