package com.ahmedsec8.sessiondemo.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ahmedsec8.sessiondemo.SessionState

object Tags {
    const val SIGNED_IN_USER = "signed-in-user"
    const val PROFILE_OWNER = "profile-owner"
    const val PROFILE_NOTE = "profile-note"
    const val STATUS = "status"
}

@Composable
fun DemoScreen(model: DemoViewModel = viewModel { DemoViewModel() }) {
    val variant by model.variant.collectAsStateWithLifecycle()
    val session by model.session.collectAsStateWithLifecycle(SessionState())
    val hasHeldResponse by model.hasHeldResponse.collectAsStateWithLifecycle(false)

    MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()).safeDrawingPadding().padding(16.dp),
            ) {
                Text(stringResource(R.string.intro))
                VariantPicker(variant, model::choose)
                SessionCard(session)
                Actions(session, hasHeldResponse, model)
            }
        }
    }
}

@Composable
private fun VariantPicker(selected: Variant, choose: (Variant) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        Variant.entries.forEachIndexed { index, variant ->
            SegmentedButton(
                selected = variant == selected,
                onClick = { choose(variant) },
                shape = SegmentedButtonDefaults.itemShape(index, Variant.entries.size),
            ) {
                Text(
                    stringResource(
                        when (variant) {
                            Variant.VULNERABLE -> R.string.variant_vulnerable
                            Variant.FIXED -> R.string.variant_fixed
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun SessionCard(session: SessionState) {
    val profile = session.profile
    val foreign = profile != null && profile.owner != session.user
    val colors = if (foreign) {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    } else {
        CardDefaults.cardColors()
    }
    Card(colors = colors, modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(16.dp)) {
            Text(stringResource(R.string.signed_in_as), style = MaterialTheme.typography.labelMedium)
            Value(session.user ?: stringResource(R.string.nobody), Tags.SIGNED_IN_USER)
            Text(stringResource(R.string.profile_shown), style = MaterialTheme.typography.labelMedium)
            Value(profile?.owner ?: stringResource(R.string.no_profile), Tags.PROFILE_OWNER)
            if (profile != null) Text(profile.note, Modifier.testTag(Tags.PROFILE_NOTE))
            Text(status(session), Modifier.testTag(Tags.STATUS), style = MaterialTheme.typography.labelMedium)
            if (foreign) Text(stringResource(R.string.wrong_owner), fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun status(session: SessionState): String = session.error ?: stringResource(
    when {
        session.user == null -> R.string.status_signed_out
        session.loading -> R.string.status_loading
        else -> R.string.status_ready
    },
)

@Composable
private fun Value(text: String, tag: String) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag(tag))
}

@Composable
private fun Actions(session: SessionState, hasHeldResponse: Boolean, model: DemoViewModel) {
    val full = Modifier.fillMaxWidth()
    if (session.user == null) {
        Button({ model.signIn(DemoViewModel.USER_A) }, full) { Text(stringResource(R.string.sign_in_a)) }
        Button({ model.signIn(DemoViewModel.USER_B) }, full) { Text(stringResource(R.string.sign_in_b)) }
    } else {
        Button(model::refreshSlowly, full, enabled = !hasHeldResponse) { Text(stringResource(R.string.slow_refresh)) }
        OutlinedButton(model::signOut, full) { Text(stringResource(R.string.sign_out)) }
    }
    OutlinedButton(model::deliverHeldResponse, full, enabled = hasHeldResponse) { Text(stringResource(R.string.deliver)) }
}
