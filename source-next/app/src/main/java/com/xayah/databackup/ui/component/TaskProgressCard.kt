package com.xayah.databackup.ui.component

import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.xayah.databackup.R
import com.xayah.databackup.ui.theme.DataBackupTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class TaskProgressVisualState {
    Pending,
    Active,
    Success,
    Error,
    Muted,
}

/** Display values only; backup and restore retain ownership of their outcome and progress semantics. */
internal data class TaskProgressCardState(
    val icon: ImageVector,
    val title: String,
    val label: String,
    val subtitle: String,
    val progress: Float = 0f,
    val isProcessing: Boolean = false,
    val isProgressIndeterminate: Boolean = false,
    val visualState: TaskProgressVisualState,
)

internal data class TaskProgressAppState(
    val title: String,
    val label: String,
    val progress: Float,
    val packageName: String? = null,
)

@Composable
internal fun TaskProgressCard(
    category: TaskProgressCardState,
    isTerminal: Boolean,
    currentApp: TaskProgressAppState? = null,
) {
    val isProgressVisible = isTerminal.not() && category.isProcessing
    val isCurrentAppVisible = isTerminal.not() && currentApp != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
    ) {
        TaskProgressCategoryRow(category = category)
        AnimatedVisibility(
            visible = isCurrentAppVisible,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            currentApp?.let { app ->
                TaskProgressCurrentAppRow(app = app)
            }
        }
        AnimatedVisibility(
            visible = isProgressVisible,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            ) {
                if (category.isProgressIndeterminate) {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    val animatedProgress by animateFloatAsState(
                        targetValue = category.progress.coerceIn(0f, 1f),
                        label = "progress",
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessVeryLow,
                        ),
                    )
                    LinearWavyProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        progress = { animatedProgress },
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskProgressCategoryRow(category: TaskProgressCardState) {
    val (iconContainerColor, iconTint) = category.visualState.iconColors()
    val titleColor = when (category.visualState) {
        TaskProgressVisualState.Pending, TaskProgressVisualState.Muted -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val subtitleColor = when (category.visualState) {
        TaskProgressVisualState.Active -> MaterialTheme.colorScheme.primary
        TaskProgressVisualState.Error -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val countColor = when (category.visualState) {
        TaskProgressVisualState.Active -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = iconContainerColor,
            contentColor = iconTint,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    modifier = Modifier.size(20.dp),
                    imageVector = category.icon,
                    contentDescription = null,
                )
            }
        }
        Column(
            modifier = Modifier
                .padding(start = 14.dp, end = 12.dp)
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = category.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = titleColor,
            )
            if (category.subtitle.isNotEmpty()) {
                Text(
                    text = category.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = subtitleColor,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = category.label,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = countColor,
            )
            when (category.visualState) {
                TaskProgressVisualState.Success -> Icon(
                    modifier = Modifier.size(18.dp),
                    imageVector = ImageVector.vectorResource(R.drawable.ic_check),
                    contentDescription = null,
                    tint = DataBackupTheme.greenColorScheme.primary,
                )
                TaskProgressVisualState.Error -> Icon(
                    modifier = Modifier.size(18.dp),
                    imageVector = ImageVector.vectorResource(R.drawable.ic_circle_x),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
                else -> Unit
            }
        }
    }
}

@Composable
private fun TaskProgressCurrentAppRow(app: TaskProgressAppState) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 12.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.background,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TaskProgressIcon(packageName = app.packageName)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = app.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (app.progress > 0f) {
                Text(
                    text = "${(app.progress.coerceIn(0f, 1f) * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun TaskProgressVisualState.iconColors(): Pair<Color, Color> = when (this) {
    TaskProgressVisualState.Active -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    TaskProgressVisualState.Success -> DataBackupTheme.greenColorScheme.primary.copy(alpha = 0.16f) to DataBackupTheme.greenColorScheme.primary
    TaskProgressVisualState.Error -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    TaskProgressVisualState.Pending, TaskProgressVisualState.Muted ->
        MaterialTheme.colorScheme.background to MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun rememberTaskAppIcon(packageName: String?): Drawable? {
    if (packageName.isNullOrBlank()) {
        return null
    }
    val manager = LocalContext.current.packageManager
    return key(manager, packageName) {
        val drawable by produceState<Drawable?>(initialValue = null) {
            value = withContext(Dispatchers.IO) {
                try {
                    manager.getApplicationIcon(packageName)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
        }
        drawable
    }
}

@Composable
private fun TaskProgressIcon(packageName: String?) {
    val drawable = rememberTaskAppIcon(packageName)
    Box(
        modifier = Modifier.size(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (drawable == null) {
            Icon(
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
                imageVector = ImageVector.vectorResource(R.drawable.ic_resource_package),
                contentDescription = null,
            )
        } else {
            AsyncImage(
                modifier = Modifier.size(28.dp),
                model = drawable,
                contentDescription = null,
            )
        }
    }
}
