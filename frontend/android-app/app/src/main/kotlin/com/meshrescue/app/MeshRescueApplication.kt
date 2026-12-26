package com.meshrescue.app

import android.app.Application
import android.content.Context
import com.meshrescue.app.data.repository.AppContainer

class MeshRescueApplication : Application() {
  lateinit var appContainer: AppContainer
    private set

  override fun onCreate() {
    super.onCreate()
    appContainer = AppContainer(this)
  }
}

fun Context.meshRescueContainer(): AppContainer =
  (applicationContext as MeshRescueApplication).appContainer
