package com.meshrescue.app.presentation.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.meshrescue.app.R
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshSize
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.MeshDeliveryState

enum class StatusTone {
  SAFE,
  WARNING,
  EMERGENCY,
  INFO,
  MUTED,
}

data class MeshDeliveryDisplay(
  val heading: String,
  val label: String,
  val tone: StatusTone,
  val citizenExplanation: String,
)

fun MeshDeliveryState.toMeshDeliveryDisplay(): MeshDeliveryDisplay =
  when (this) {
    MeshDeliveryState.NOT_QUEUED ->
      MeshDeliveryDisplay(
        heading = "Saved Locally",
        label = "Saved locally",
        tone = StatusTone.MUTED,
        citizenExplanation = "Saved locally on this device only. Waiting to enter the offline mesh queue.",
      )
    MeshDeliveryState.QUEUED_FOR_RELAY ->
      MeshDeliveryDisplay(
        heading = "SOS Queued Offline",
        label = "Waiting for nearby device",
        tone = StatusTone.WARNING,
        citizenExplanation =
          "Saved locally and queued in the offline mesh outbox. Saving locally does not mean responders have received your SOS yet.",
      )
    MeshDeliveryState.RELAYED_TO_PEER ->
      MeshDeliveryDisplay(
        heading = "Relayed to Peer",
        label = "Relayed to peer",
        tone = StatusTone.INFO,
        citizenExplanation =
          "Forwarded to a nearby peer device. Waiting for verified responder receipt confirmation.",
      )
    MeshDeliveryState.CONFIRMED_BY_RESPONDER ->
      MeshDeliveryDisplay(
        heading = "Confirmed by Responder",
        label = "Received by responder",
        tone = StatusTone.SAFE,
        citizenExplanation = "Cryptographically verified responder receipt recorded.",
      )
    MeshDeliveryState.SYNCED_TO_GATEWAY ->
      MeshDeliveryDisplay(
        heading = "Synced to Gateway",
        label = "Synced to gateway",
        tone = StatusTone.SAFE,
        citizenExplanation = "Verified gateway delivery confirmation recorded.",
      )
    MeshDeliveryState.EXPIRED_UNDELIVERED ->
      MeshDeliveryDisplay(
        heading = "SOS Delivery Expired",
        label = "Failed / Expired",
        tone = StatusTone.EMERGENCY,
        citizenExplanation = "Message lifetime expired before delivery confirmation.",
      )
  }

fun EmergencyRequest.toMeshDeliveryDisplay(): MeshDeliveryDisplay =
  meshDeliveryState.toMeshDeliveryDisplay()

@Composable
fun MeshStatusPill(
  text: String,
  tone: StatusTone,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  val (containerColor, contentColor) =
    when (tone) {
      StatusTone.SAFE -> colors.safeTealContainer to colors.safeTeal
      StatusTone.WARNING -> colors.warningAmberContainer to colors.warningAmber
      StatusTone.EMERGENCY -> colors.emergencyRedContainer to colors.emergencyRed
      StatusTone.INFO -> colors.volunteerBlueContainer to colors.volunteerBlue
      StatusTone.MUTED -> colors.surfaceHighest to colors.textSecondary
    }

  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(MeshRadius.pill),
    color = containerColor,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = MeshSpacing.md, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Box(
        modifier =
          Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(contentColor),
      )
      Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = contentColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun MeshSectionHeader(
  title: String,
  modifier: Modifier = Modifier,
  trailingLabel: String? = null,
) {
  Row(
    modifier = modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium,
      color = MeshTheme.colors.textPrimary,
    )
    if (trailingLabel != null) {
      Text(
        text = trailingLabel,
        style = MaterialTheme.typography.labelMedium,
        color = MeshTheme.colors.textSecondary,
      )
    }
  }
}

@Composable
fun SosHeroButton(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Card(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.lg),
    colors = CardDefaults.cardColors(containerColor = colors.surfaceElevated),
    border = BorderStroke(1.dp, colors.emergencyRed.copy(alpha = 0.45f)),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.xl),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Box(
        modifier =
          Modifier
            .size(MeshSize.sosButtonSize + 24.dp)
            .clip(CircleShape)
            .background(colors.emergencyRed.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
      ) {
        Surface(
          modifier =
            Modifier
              .size(MeshSize.sosButtonSize)
              .clip(CircleShape)
              .clickable(
                role = Role.Button,
                onClickLabel = "Open Emergency SOS form",
                onClick = onClick,
              )
              .semantics { contentDescription = "SOS Emergency Button" },
          shape = CircleShape,
          color = colors.emergencyRed,
          shadowElevation = 8.dp,
        ) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
          ) {
            Icon(
              painter = painterResource(R.drawable.ic_shield_alert),
              contentDescription = null,
              tint = Color.White,
              modifier = Modifier.size(34.dp),
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
              text = "SOS",
              color = Color.White,
              fontSize = 30.sp,
              fontWeight = FontWeight.ExtraBold,
              letterSpacing = 2.sp,
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(MeshSpacing.lg))

      Text(
        text = "Need Immediate Help?",
        style = MaterialTheme.typography.titleMedium,
        color = colors.textPrimary,
        textAlign = TextAlign.Center,
      )
      Spacer(modifier = Modifier.height(MeshSpacing.xs))
      Text(
        text = "Tap SOS to open the emergency report form and prepare a distress request.",
        style = MaterialTheme.typography.bodyMedium,
        color = colors.textSecondary,
        textAlign = TextAlign.Center,
      )
    }
  }
}

@Composable
fun QuickActionCard(
  title: String,
  subtitle: String,
  @DrawableRes iconRes: Int,
  accentColor: Color,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Card(
    modifier =
      modifier
        .defaultMinSize(minHeight = 112.dp)
        .clip(RoundedCornerShape(MeshRadius.md))
        .clickable(role = Role.Button, onClick = onClick),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.borderSubtle),
    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier =
            Modifier
              .size(40.dp)
              .clip(RoundedCornerShape(MeshRadius.sm))
              .background(accentColor.copy(alpha = 0.16f)),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier.size(22.dp),
          )
        }
        Icon(
          painter = painterResource(R.drawable.ic_chevron_right),
          contentDescription = null,
          tint = colors.textMuted,
          modifier = Modifier.size(20.dp),
        )
      }

      Spacer(modifier = Modifier.height(MeshSpacing.md))

      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = colors.textPrimary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun PlannedFeatureNoticeCard(
  title: String,
  milestoneLabel: String,
  description: String,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Card(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.borderSubtle),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
          modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(MeshSpacing.sm))
        MeshStatusPill(text = milestoneLabel, tone = StatusTone.MUTED)
      }
      Text(
        text = description,
        style = MaterialTheme.typography.bodyMedium,
        color = colors.textSecondary,
      )
    }
  }
}
