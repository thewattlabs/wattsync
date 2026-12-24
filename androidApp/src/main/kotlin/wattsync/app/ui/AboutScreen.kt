package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.BuildConfig
import wattsync.app.R

/**
 * About, as its own screen (§5).
 *
 * It used to be one third of a screen full of chips, and the band — the only piece of brand the app allows itself —
 * appears here and nowhere else. A build whose notices are missing says so in a banner on `surface` rather than in
 * three lines of red prose in the middle of a legal page.
 */
@Composable
fun AboutScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val notices = remember {
        runCatching {
            context.assets.open("NOTICE").bufferedReader().use { it.readText() }
        }.getOrNull()
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineLarge,
        )
        BandRule(thickness = 4.dp)
        Text(
            text = stringResource(R.string.about_version, BuildConfig.VERSION_NAME),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
        )
        SectionHeader(stringResource(R.string.about_licence_title))
        Text(
            text = stringResource(R.string.about_licence_body),
            style = MaterialTheme.typography.bodyMedium,
        )
        SectionHeader(stringResource(R.string.about_notices_title))
        if (notices == null) {
            WarningBanner(stringResource(R.string.about_notices_missing))
        } else {
            Text(
                text = notices,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Text(
            text = stringResource(R.string.about_trademarks),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.wattsync.muted,
        )
    }
}
