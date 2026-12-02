package org.multipaz.identityreader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Chips for choosing the [ReaderEnvironment]. Switching changes the device reader key used to
 * sign requests and the bundled issuers that are trusted.
 */
@Composable
fun ReaderEnvironmentSelector(
    settingsModel: SettingsModel,
    modifier: Modifier = Modifier,
) {
    val environment = settingsModel.readerEnvironment.collectAsState()
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, alignment = Alignment.CenterHorizontally),
    ) {
        ReaderEnvironment.entries.forEach { entry ->
            FilterChip(
                selected = environment.value == entry,
                onClick = { settingsModel.readerEnvironment.value = entry },
                label = { Text(text = entry.displayName) },
            )
        }
    }
}

/**
 * A label showing the selected [ReaderEnvironment], so it's obvious which wallets the verifier
 * will work with.
 */
@Composable
fun ReaderEnvironmentBadge(
    settingsModel: SettingsModel,
    modifier: Modifier = Modifier,
) {
    val environment = settingsModel.readerEnvironment.collectAsState()
    val (containerColor, contentColor) = when (environment.value) {
        ReaderEnvironment.SANDBOX ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        ReaderEnvironment.PRODUCTION ->
            MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
    }
    Text(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(containerColor)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        text = environment.value.displayName.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = contentColor,
    )
}
