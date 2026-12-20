package com.xayah.databackup.ui.component

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xayah.databackup.R
import com.xayah.databackup.ui.theme.DataBackupTheme
import com.xayah.databackup.util.SymbolHelper

@Composable
internal fun TaskProgressHeader(
    progress: String,
    statusLabel: String,
    speedLabel: String?,
    isLoading: Boolean,
    visualState: TaskProgressVisualState,
    modifier: Modifier = Modifier,
) {
    val statusColor = when (visualState) {
        TaskProgressVisualState.Error -> MaterialTheme.colorScheme.error
        TaskProgressVisualState.Success -> DataBackupTheme.greenColorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val statusWeight = if (visualState == TaskProgressVisualState.Error || visualState == TaskProgressVisualState.Success) {
        FontWeight.Medium
    } else {
        FontWeight.Normal
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 20.dp, top = 8.dp, bottom = 16.dp, end = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        modifier = Modifier.alignByBaseline(),
                        text = progress,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        modifier = Modifier
                            .alignByBaseline()
                            .padding(start = 2.dp),
                        text = SymbolHelper.PERCENT.toString(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AnimatedContent(
                        modifier = Modifier.weight(1f, fill = false),
                        targetState = statusLabel,
                        transitionSpec = { fadeIn() togetherWith fadeOut() },
                        label = "statusLabelAnimation",
                    ) { label ->
                        Text(
                            text = label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = statusWeight,
                            color = statusColor,
                        )
                    }
                    AnimatedVisibility(visible = speedLabel != null) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ) {
                            Text(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                text = speedLabel.orEmpty(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.width(16.dp))
            HeaderStatusIndicator(isLoading = isLoading, visualState = visualState)
        }
        AnimatedVisibility(visible = isLoading) {
            val targetProgress = (progress.toFloatOrNull() ?: 0f).div(100f).coerceIn(0f, 1f)
            val animatedProgress by animateFloatAsState(
                targetValue = targetProgress,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessLow,
                ),
                label = "overallProgress",
            )
            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
    }
}

@Composable
private fun HeaderStatusIndicator(isLoading: Boolean, visualState: TaskProgressVisualState) {
    AnimatedContent(
        targetState = isLoading to visualState,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "headerStatusIndicator",
    ) { (loading, currentVisualState) ->
        if (loading) {
            ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
        } else {
            when (currentVisualState) {
                TaskProgressVisualState.Success -> HeaderStatusBadge(
                    icon = ImageVector.vectorResource(R.drawable.ic_check),
                    containerColor = DataBackupTheme.greenColorScheme.primary.copy(alpha = 0.16f),
                    contentColor = DataBackupTheme.greenColorScheme.primary,
                )
                TaskProgressVisualState.Error -> HeaderStatusBadge(
                    icon = ImageVector.vectorResource(R.drawable.ic_circle_x),
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
                TaskProgressVisualState.Muted -> HeaderStatusBadge(
                    icon = ImageVector.vectorResource(R.drawable.ic_x),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Box(modifier = Modifier.size(48.dp))
            }
        }
    }
}

@Composable
private fun HeaderStatusBadge(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        modifier = Modifier.size(48.dp),
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                modifier = Modifier.size(24.dp),
                imageVector = icon,
                contentDescription = null,
            )
        }
    }
}
