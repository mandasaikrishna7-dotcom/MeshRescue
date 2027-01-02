package com.meshrescue.app.presentation.map

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.core.util.formatLocalTime
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.StatusTone

@Composable
internal fun CitizenDeliveryTimelineSection(
  presentation: CitizenTrackingPresentation,
  compact: Boolean = false,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
  ) {
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(MeshRadius.md),
      color = colors.background,
      border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "Delivery Timeline",
            style = MaterialTheme.typography.labelLarge,
            color = colors.textPrimary,
            fontWeight = FontWeight.SemiBold,
          )
          MeshStatusPill(
            text = presentation.statusBadgeText,
            tone = presentation.statusBadgeTone,
          )
        }
        Text(
          text = presentation.explanation,
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )

        Spacer(modifier = Modifier.height(MeshSpacing.xs))

        presentation.timelineSteps.forEachIndexed { index, step ->
          TimelineStepRow(
            step = step,
            showConnector = index < presentation.timelineSteps.lastIndex,
            showDetail = !compact || step.state != TimelineStepState.PENDING,
          )
        }
      }
    }

    if (presentation.failedOrExpiredNotice != null) {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        color = colors.emergencyRedContainer,
        border = BorderStroke(1.dp, colors.emergencyRed.copy(alpha = 0.7f)),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        ) {
          Text(
            text = "Delivery Failed / Expired",
            style = MaterialTheme.typography.labelLarge,
            color = colors.emergencyRed,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            text = presentation.failedOrExpiredNotice,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textPrimary,
          )
        }
      }
    }

    if (presentation.verifiedTracking != null) {
      VerifiedResponderProgressSection(
        tracking = presentation.verifiedTracking,
        activeStage = presentation.activeResponderStage,
      )
    }

    if (presentation.backendSync != null) {
      OnlineGatewaySyncSection(backendSync = presentation.backendSync)
    }

    if (presentation.noResponderUpdateNotice != null) {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        color = colors.surfaceElevated,
        border = BorderStroke(1.dp, colors.borderSubtle),
      ) {
        Text(
          text = presentation.noResponderUpdateNotice,
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
          modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
        )
      }
    }

    if (presentation.localResolutionNote != null) {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        color = colors.surfaceHighest,
        border = BorderStroke(1.dp, colors.borderSubtle),
      ) {
        Text(
          text = presentation.localResolutionNote,
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
          modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
        )
      }
    }
  }
}

@Composable
private fun TimelineStepRow(
  step: DeliveryTimelineStep,
  showConnector: Boolean,
  showDetail: Boolean,
) {
  val colors = MeshTheme.colors
  val (dotColor, labelColor, tagBg, tagText) =
    when (step.state) {
      TimelineStepState.COMPLETED ->
        QuadColors(colors.safeTeal, colors.textPrimary, colors.safeTealContainer, colors.safeTeal)
      TimelineStepState.ACTIVE ->
        QuadColors(colors.volunteerBlue, colors.textPrimary, colors.volunteerBlueContainer, colors.volunteerBlue)
      TimelineStepState.EXPIRED ->
        QuadColors(colors.emergencyRed, colors.emergencyRed, colors.emergencyRedContainer, colors.emergencyRed)
      TimelineStepState.PENDING ->
        QuadColors(colors.textMuted, colors.textMuted, colors.surfaceHighest, colors.textMuted)
    }

  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.Top,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      modifier = Modifier.width(20.dp),
    ) {
      Spacer(modifier = Modifier.height(4.dp))
      Box(
        modifier =
          Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(dotColor),
      )
      if (showConnector) {
        Box(
          modifier =
            Modifier
              .width(2.dp)
              .height(if (showDetail) 26.dp else 14.dp)
              .background(
                if (step.state == TimelineStepState.COMPLETED) {
                  colors.safeTeal.copy(alpha = 0.5f)
                } else {
                  colors.borderSubtle
                },
              ),
        )
      }
    }
    Spacer(modifier = Modifier.width(MeshSpacing.sm))
    Column(
      modifier = Modifier.weight(1f).padding(bottom = if (showConnector) MeshSpacing.xs else 0.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = step.label,
          style = MaterialTheme.typography.labelMedium,
          color = labelColor,
          fontWeight =
            if (step.state == TimelineStepState.COMPLETED || step.state == TimelineStepState.ACTIVE) {
              FontWeight.SemiBold
            } else {
              FontWeight.Normal
            },
        )
        Surface(
          shape = RoundedCornerShape(MeshRadius.pill),
          color = tagBg,
        ) {
          Text(
            text = step.state.statusTag,
            style = MaterialTheme.typography.labelSmall,
            color = tagText,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
          )
        }
      }
      if (showDetail) {
        Text(
          text = step.detail,
          style = MaterialTheme.typography.bodySmall,
          color = if (step.state == TimelineStepState.EXPIRED) colors.emergencyRed else colors.textSecondary,
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VerifiedResponderProgressSection(
  tracking: CitizenEmergencyTracking,
  activeStage: ResponderProgressStage?,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Card(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.safeTealContainer.copy(alpha = 0.35f)),
    border = BorderStroke(1.dp, colors.safeTeal.copy(alpha = 0.7f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Verified Responder Progress",
          style = MaterialTheme.typography.labelLarge,
          color = colors.textPrimary,
          fontWeight = FontWeight.SemiBold,
        )
        MeshStatusPill(text = "Agency Verified", tone = StatusTone.SAFE)
      }

      if (activeStage != null) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        ) {
          ResponderProgressStage.entries.forEach { stage ->
            val reached = stage.rank <= activeStage.rank
            Surface(
              shape = RoundedCornerShape(MeshRadius.pill),
              color = if (reached) colors.safeTealContainer else colors.surface,
              border =
                BorderStroke(
                  1.dp,
                  if (reached) colors.safeTeal else colors.borderSubtle,
                ),
            ) {
              Text(
                text = stage.label,
                style = MaterialTheme.typography.labelMedium,
                color = if (reached) colors.safeTeal else colors.textMuted,
                fontWeight = if (stage == activeStage) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
              )
            }
          }
        }
      }

      Text(
        text = "Responder Device: ${tracking.responderDeviceId.take(12)}...",
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )
      val updatedTimeText =
        if (tracking.statusUpdatedAtEpochMs > 0L) {
          " • Updated: ${formatLocalTime(tracking.statusUpdatedAtEpochMs)}"
        } else {
          ""
        }
      Text(
        text = "Received on device: ${formatLocalTime(tracking.receivedAtEpochMs)}$updatedTimeText",
        style = MaterialTheme.typography.labelSmall,
        color = colors.textMuted,
      )
    }
  }
}

@Composable
internal fun OnlineGatewaySyncSection(
  backendSync: BackendSyncPresentation,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    color = colors.surfaceElevated,
    border = BorderStroke(1.dp, colors.borderSubtle),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Online Gateway Sync",
          style = MaterialTheme.typography.labelLarge,
          color = colors.textPrimary,
          fontWeight = FontWeight.SemiBold,
        )
        MeshStatusPill(text = backendSync.label, tone = backendSync.tone)
      }
      Text(
        text = backendSync.detail,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )
      if (backendSync.assignedVolunteerLabel != null || backendSync.assignmentStatusLabel != null) {
        val volunteer = backendSync.assignedVolunteerLabel ?: "Assigned responder"
        val status = backendSync.assignmentStatusLabel ?: "Assigned"
        Text(
          text = "Assigned Volunteer: $volunteer • Response Status: $status",
          style = MaterialTheme.typography.labelMedium,
          color = colors.safeTeal,
          fontWeight = FontWeight.Medium,
        )
      }
      if (backendSync.serverReceiptSummary != null || backendSync.timestampEpochMs != null) {
        val parts = mutableListOf<String>()
        if (backendSync.serverReceiptSummary != null) {
          parts.add(backendSync.serverReceiptSummary)
        }
        if (backendSync.timestampEpochMs != null) {
          val prefix = if (backendSync.isTimestampRetry) "Next retry" else "Updated"
          parts.add("$prefix: ${formatLocalTime(backendSync.timestampEpochMs)}")
        }
        Text(
          text = parts.joinToString(" • "),
          style = MaterialTheme.typography.labelSmall,
          color = colors.textMuted,
        )
      }
    }
  }
}

private data class QuadColors(
  val a: androidx.compose.ui.graphics.Color,
  val b: androidx.compose.ui.graphics.Color,
  val c: androidx.compose.ui.graphics.Color,
  val d: androidx.compose.ui.graphics.Color,
)
