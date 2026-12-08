package com.norsehorse.scrubpony.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.norsehorse.scrubpony.MetaField
import com.norsehorse.scrubpony.MetaGroup
import com.norsehorse.scrubpony.ScrubPonyTheme
import com.norsehorse.scrubpony.group
import com.norsehorse.scrubpony.metaFlagRes
import com.norsehorse.scrubpony.metaGroupLabelRes
import com.norsehorse.scrubpony.metaLabelRes

/** True when [fields] holds at least one real row, not only "no such data" lines. */
fun hasMetaRows(fields: List<MetaField>): Boolean = fields.any { it.key.group() != MetaGroup.ABSENT }

/**
 * The "what was removed" details for one file: rows under a heading per group,
 * then plain lines for the common things the photo did not carry. Shared by the
 * results screen and the bulk review.
 */
@Composable
fun MetaList(fields: List<MetaField>) {
    val groups = remember(fields) { fields.groupBy { it.key.group() } }
    Column(modifier = Modifier.fillMaxWidth()) {
        var first = true
        for (group in MetaGroup.entries) {
            val rows = groups[group].orEmpty()
            if (rows.isEmpty()) {
                // nothing in this group for this file
            } else if (group == MetaGroup.ABSENT) {
                if (!first) Spacer(Modifier.height(12.dp))
                first = false
                for (field in rows) {
                    Text(
                        stringResource(metaLabelRes(field.key)),
                        style = MaterialTheme.typography.bodySmall,
                        color = ScrubPonyTheme.dim,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            } else {
                if (!first) Spacer(Modifier.height(12.dp))
                first = false
                Text(
                    stringResource(metaGroupLabelRes(group)),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = ScrubPonyTheme.ink,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                for (field in rows) MetaRow(field)
            }
        }
    }
}

@Composable
private fun MetaRow(field: MetaField) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            field.rawLabel ?: stringResource(metaLabelRes(field.key)),
            style = MaterialTheme.typography.bodySmall,
            color = ScrubPonyTheme.dim,
            modifier = Modifier.width(112.dp).padding(end = 8.dp),
        )
        Text(
            field.flag?.let { stringResource(metaFlagRes(it)) } ?: field.value,
            style = MaterialTheme.typography.bodySmall,
            color = ScrubPonyTheme.ink,
            modifier = Modifier.weight(1f),
        )
    }
}
