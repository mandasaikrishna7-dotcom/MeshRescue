package com.meshrescue.app.presentation.navigation

import androidx.navigation3.runtime.NavKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshBackStackOpsTest {
  @Test
  fun openRouteAndNavigateBack_returnsToPreviousDestination() {
    val stack = mutableListOf<NavKey>(HomeRoute)

    MeshBackStackOps.openRoute(stack, EmergencyRoute(isSosPreset = true))
    assertEquals(listOf(HomeRoute, EmergencyRoute(isSosPreset = true)), stack)

    val popped = MeshBackStackOps.navigateBack(stack)
    assertTrue(popped)
    assertEquals(listOf(HomeRoute), stack)
  }

  @Test
  fun selectTopLevel_keepsHomeAsRootAndAvoidsDuplicates() {
    val stack = mutableListOf<NavKey>(HomeRoute)

    MeshBackStackOps.selectTopLevel(stack, TopLevelDestination.REQUESTS)
    assertEquals(listOf(HomeRoute, RequestsRoute), stack)

    MeshBackStackOps.selectTopLevel(stack, TopLevelDestination.VOLUNTEER)
    assertEquals(listOf(HomeRoute, VolunteerRoute), stack)

    MeshBackStackOps.selectTopLevel(stack, TopLevelDestination.HOME)
    assertEquals(listOf(HomeRoute), stack)
    assertFalse(MeshBackStackOps.navigateBack(stack))
  }
}
