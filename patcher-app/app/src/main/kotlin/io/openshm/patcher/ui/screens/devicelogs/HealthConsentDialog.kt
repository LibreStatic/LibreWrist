package io.openshm.patcher.ui.screens.devicelogs

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.openshm.patcher.R
import io.openshm.patcher.ui.components.ConsentDialog
import io.openshm.patcher.ui.components.ConsentSection

/** Asks before "Include health data" is switched on; the full explanation lives here, not on the card. */
@Composable
internal fun HealthConsentDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConsentDialog(
        title = stringResource(R.string.privacy_health_consent_title),
        lead = stringResource(R.string.privacy_health_consent_lead),
        sections = healthConsentSections(),
        confirmText = stringResource(R.string.privacy_health_consent_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        icon = Icons.Rounded.HealthAndSafety,
    )
}

@Composable
internal fun healthConsentSections() = listOf(
    ConsentSection(Icons.Rounded.Favorite, stringResource(R.string.privacy_health_consent_added_head), stringResource(R.string.privacy_health_consent_added_body)),
    ConsentSection(Icons.Rounded.PhoneAndroid, stringResource(R.string.privacy_health_consent_stays_head), stringResource(R.string.privacy_health_consent_stays_body)),
    ConsentSection(Icons.Rounded.Share, stringResource(R.string.privacy_health_consent_share_head), stringResource(R.string.privacy_health_consent_share_body)),
    ConsentSection(Icons.Rounded.Block, stringResource(R.string.privacy_health_consent_limit_head), stringResource(R.string.privacy_health_consent_limit_body)),
)
