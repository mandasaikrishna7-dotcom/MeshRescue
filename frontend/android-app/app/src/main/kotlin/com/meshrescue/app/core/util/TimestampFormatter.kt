package com.meshrescue.app.core.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatLocalTime(epochMs: Long): String {
  val formatter = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
  return formatter.format(Date(epochMs))
}
