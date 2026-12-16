package com.prism.musicplayer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.prism.musicplayer.data.TrackMarker
import com.prism.musicplayer.export.ExportFormat
import com.prism.musicplayer.formatTime

/**
 * "Export this song": pick the part (the whole song, or only between its start and end markers)
 * and the file type. The new file goes into Music/Prism Exports; the original is not changed.
 */
@Composable
fun ExportDialog(
    title: String,
    marker: TrackMarker,
    fullDurationMs: Long,
    onExport: (format: ExportFormat, useMarkers: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var useMarkers by rememberSaveable { mutableStateOf(marker.isSet) }
    var formatName by rememberSaveable { mutableStateOf(ExportFormat.FLAC_16.name) }
    val format = ExportFormat.valueOf(formatName)
    val markedPart = if (marker.isSet) {
        "${formatTime(marker.startMs)} to ${formatTime(marker.effectiveEnd(fullDurationMs))}"
    } else {
        "no markers set on this song"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export song") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = title,
                    maxLines = 2,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(12.dp))

                Text("Part", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                ChoiceRow("Whole song", formatTime(fullDurationMs), selected = !useMarkers || !marker.isSet) { useMarkers = false }
                ChoiceRow("Between my markers", markedPart, selected = useMarkers && marker.isSet, enabled = marker.isSet) { useMarkers = true }

                Spacer(Modifier.height(12.dp))
                Text("File type", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                for (option in ExportFormat.entries) {
                    ChoiceRow(option.label, option.note, selected = option == format) { formatName = option.name }
                }

                Spacer(Modifier.height(12.dp))
                if (format == ExportFormat.WAV_24 || format == ExportFormat.WAV_32F || format == ExportFormat.FLAC_24) {
                    Text(
                        text = "24 and 32-bit files can't add detail that isn't in the original song. They are useful when you will edit the file in another app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    text = "The new file is saved in Music/Prism Exports. Your original song is not changed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onExport(format, useMarkers && marker.isSet) }) { Text("Export") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ChoiceRow(label: String, note: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(
                text = label,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.5f),
            )
        }
    }
}

/** Shown while the file is being made. Cancelling deletes what was written so far. */
@Composable
fun ExportProgressDialog(progress: Float, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {}, // a tap outside must not hide a running export
        title = { Text("Exporting…") },
        text = {
            Column {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}
