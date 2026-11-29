package cc.ptoe.easytier.compose.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Widths given to a detail row's label and value. */
internal data class DetailRowWidths(val label: Int, val value: Int)

/** Share of the row a label may always claim, however long the value is. */
internal const val DETAIL_LABEL_MIN_SHARE = 0.4f

/**
 * Splits [available] pixels between a label and a value whose single-line
 * widths are [labelWidth] and [valueWidth], [spacing] apart.
 *
 * Both fit: each gets its natural width (the value takes the rest of the row).
 * Otherwise the label keeps its natural width up to [DETAIL_LABEL_MIN_SHARE] of
 * the row (more if the value leaves room), and the value gets the remainder and
 * wraps. Neither side can be squeezed to a sliver, so a long value such as
 * "Disconnected (retrying)" can no longer stack a short label one letter per line.
 */
internal fun splitDetailRowWidths(available: Int, labelWidth: Int, valueWidth: Int, spacing: Int): DetailRowWidths {
    val room = max(0, available - spacing)
    if (labelWidth + valueWidth <= room) return DetailRowWidths(labelWidth, room - labelWidth)
    val labelFloor = (room * DETAIL_LABEL_MIN_SHARE).roundToInt()
    val label = min(labelWidth, max(labelFloor, room - valueWidth))
    return DetailRowWidths(label, room - label)
}

/**
 * An icon, a label and a value on one row; the value is end-aligned and wraps.
 * Shared by the dashboard detail groups.
 */
@Composable
internal fun DetailRow(
    icon: ImageVector,
    title: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp),
        )
        LabelValueLayout(
            label = {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            value = {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End,
                )
            },
            modifier = Modifier.weight(1f),
        )
    }
}

/** Places a label at the start and a value at the end using [splitDetailRowWidths]. */
@Composable
private fun LabelValueLayout(
    label: @Composable () -> Unit,
    value: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Layout(contents = listOf(label, value), modifier = modifier) { (labelMeasurables, valueMeasurables), constraints ->
        val labelMeasurable = labelMeasurables.single()
        val valueMeasurable = valueMeasurables.single()
        val spacing = 12.dp.roundToPx()
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else {
            labelMeasurable.maxIntrinsicWidth(Constraints.Infinity) + spacing + valueMeasurable.maxIntrinsicWidth(Constraints.Infinity)
        }
        val widths = splitDetailRowWidths(
            available = available,
            labelWidth = labelMeasurable.maxIntrinsicWidth(Constraints.Infinity),
            valueWidth = valueMeasurable.maxIntrinsicWidth(Constraints.Infinity),
            spacing = spacing,
        )
        val labelPlaceable = labelMeasurable.measure(Constraints(maxWidth = widths.label))
        val valuePlaceable = valueMeasurable.measure(Constraints(minWidth = 0, maxWidth = widths.value))
        val height = max(labelPlaceable.height, valuePlaceable.height).coerceAtLeast(constraints.minHeight)
        layout(available, height) {
            labelPlaceable.placeRelative(0, (height - labelPlaceable.height) / 2)
            valuePlaceable.placeRelative(available - valuePlaceable.width, (height - valuePlaceable.height) / 2)
        }
    }
}
