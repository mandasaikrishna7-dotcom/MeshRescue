package com.meshrescue.app.communication.bluetooth

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.meshrescue.app.R
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2ACompatibilityTest {

  @Test
  fun manifest_declaresOptionalBleFeatureAndExpectedPermissions() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val packageManager = context.packageManager

    @Suppress("DEPRECATION")
    val packageInfo =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageInfo(
          context.packageName,
          PackageManager.PackageInfoFlags.of(
            (PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS).toLong(),
          ),
        )
      } else {
        packageManager.getPackageInfo(
          context.packageName,
          PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS,
        )
      }

    val bleFeature =
      packageInfo.reqFeatures?.firstOrNull {
        it.name == PackageManager.FEATURE_BLUETOOTH_LE
      }
    assertTrue("FEATURE_BLUETOOTH_LE must be declared in AndroidManifest", bleFeature != null)
    val isRequired = (bleFeature!!.flags and android.content.pm.FeatureInfo.FLAG_REQUIRED) != 0
    assertFalse("FEATURE_BLUETOOTH_LE must have required=false", isRequired)

    val requestedPermissions = packageInfo.requestedPermissions?.toSet().orEmpty()
    assertTrue(Manifest.permission.BLUETOOTH_SCAN in requestedPermissions)
    assertTrue(Manifest.permission.BLUETOOTH_ADVERTISE in requestedPermissions)
    assertTrue(Manifest.permission.BLUETOOTH_CONNECT in requestedPermissions)
    assertTrue(Manifest.permission.FOREGROUND_SERVICE in requestedPermissions)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      assertTrue(Manifest.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE in requestedPermissions)
    }
  }

  @Test
  fun backupRulesXml_excludeRoomDatabaseWalAndShmFiles() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val expectedNames =
      listOf(
        MeshRescueDatabase.DATABASE_NAME,
        "${MeshRescueDatabase.DATABASE_NAME}-wal",
        "${MeshRescueDatabase.DATABASE_NAME}-shm",
      )

    listOf(R.xml.backup_rules, R.xml.data_extraction_rules).forEach { xmlResId ->
      val foundPaths = mutableListOf<String>()
      context.resources.getXml(xmlResId).use { parser ->
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
          if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "exclude") {
            val domain = parser.getAttributeValue(null, "domain")
            val path = parser.getAttributeValue(null, "path")
            if (domain == "database" && path != null) {
              foundPaths.add(path)
            }
          }
          event = parser.next()
        }
      }
      assertTrue("Missing excluded database files in XML resource $xmlResId", foundPaths.containsAll(expectedNames))
    }
  }

  @Test
  fun checkers_executeSafelyWithoutCrashingWhenPermissionsMissing() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val permissionStatus = BlePermissionChecker(context).evaluate()
    val capabilityStatus = BleCapabilityChecker(context).evaluate(probeGattServer = false)
    assertTrue(permissionStatus.sdkInt == Build.VERSION.SDK_INT)
    assertTrue(capabilityStatus.operatingMode in BleOperatingMode.entries)
  }
}
