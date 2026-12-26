package com.meshrescue.app.presentation.navigation

import androidx.navigation3.runtime.NavKey

object MeshBackStackOps {
  fun selectTopLevel(
    backStack: MutableList<NavKey>,
    destination: TopLevelDestination,
  ) {
    val targetRoute = destination.defaultRoute()
    if (backStack.lastOrNull()?.toTopLevelDestination() == destination && backStack.lastOrNull() == targetRoute) {
      return
    }
    backStack.clear()
    backStack.add(HomeRoute)
    if (destination != TopLevelDestination.HOME) {
      backStack.add(targetRoute)
    }
  }

  fun openRoute(
    backStack: MutableList<NavKey>,
    route: NavKey,
  ) {
    if (backStack.isEmpty()) {
      backStack.add(HomeRoute)
    }
    if (backStack.lastOrNull() != route) {
      backStack.add(route)
    }
  }

  fun navigateBack(backStack: MutableList<NavKey>): Boolean {
    if (backStack.size <= 1) {
      return false
    }
    backStack.removeAt(backStack.lastIndex)
    return true
  }
}
