package com.meshrescue.app.presentation.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.meshrescue.app.R
import com.meshrescue.app.core.designsystem.MeshSize
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme

data class BottomNavItem(
  val id: String,
  val label: String,
  @param:DrawableRes val iconRes: Int,
  val isSelected: Boolean,
  val onClick: () -> Unit,
)

@Composable
fun MeshBottomNavigationBar(
  items: List<BottomNavItem>,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Column(modifier = modifier.fillMaxWidth()) {
    HorizontalDivider(color = colors.borderSubtle, thickness = 1.dp)
    NavigationBar(
      containerColor = colors.surface,
      contentColor = colors.textPrimary,
      tonalElevation = 0.dp,
    ) {
      items.forEach { item ->
        val isEmergency = item.id == "emergency"
        val selectedTint = if (isEmergency) colors.emergencyRed else colors.safeTeal
        NavigationBarItem(
          selected = item.isSelected,
          onClick = item.onClick,
          icon = {
            Icon(
              painter = painterResource(item.iconRes),
              contentDescription = item.label,
              modifier = Modifier.size(22.dp),
            )
          },
          label = {
            Text(
              text = item.label,
              style = MaterialTheme.typography.labelSmall,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          },
          colors =
            NavigationBarItemDefaults.colors(
              selectedIconColor = selectedTint,
              selectedTextColor = selectedTint,
              indicatorColor = selectedTint.copy(alpha = 0.16f),
              unselectedIconColor = colors.textSecondary,
              unselectedTextColor = colors.textSecondary,
            ),
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshTopAppBar(
  title: String,
  subtitle: String? = null,
  showBackButton: Boolean = false,
  onBackClick: () -> Unit = {},
  actions: @Composable RowScope.() -> Unit = {},
) {
  val colors = MeshTheme.colors
  TopAppBar(
    title = {
      Column {
        Text(
          text = title,
          style = MaterialTheme.typography.titleLarge,
          color = colors.textPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    },
    navigationIcon = {
      if (showBackButton) {
        IconButton(onClick = onBackClick) {
          Icon(
            painter = painterResource(R.drawable.ic_arrow_back),
            contentDescription = "Navigate back",
            tint = colors.textPrimary,
          )
        }
      }
    },
    actions = actions,
    colors =
      TopAppBarDefaults.topAppBarColors(
        containerColor = colors.background,
        titleContentColor = colors.textPrimary,
      ),
  )
}

@Composable
fun MeshResponsiveScrollColumn(
  modifier: Modifier = Modifier,
  content: @Composable ColumnScope.() -> Unit,
) {
  Box(
    modifier =
      modifier
        .fillMaxSize()
        .background(MeshTheme.colors.background),
    contentAlignment = Alignment.TopCenter,
  ) {
    Column(
      modifier =
        Modifier
          .widthIn(max = MeshSize.maxContentWidth)
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = MeshSpacing.lg, vertical = MeshSpacing.md),
      content = content,
    )
  }
}
