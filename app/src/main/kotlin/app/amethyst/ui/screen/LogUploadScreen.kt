package app.amethyst.ui.screen

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import app.amethyst.R
import app.amethyst.core.settings.AmethystSettings
import app.amethyst.data.LogUpload
import app.amethyst.ui.AmberIcons
import app.amethyst.ui.GhostButton
import app.amethyst.ui.GroupFootnote
import app.amethyst.ui.Hint
import app.amethyst.ui.MainSwitch
import app.amethyst.ui.NavRow
import app.amethyst.ui.SectionCard
import app.amethyst.ui.SettingsGroup
import app.amethyst.ui.ShowsDictatedText
import app.amethyst.ui.theme.AmberPalette
import app.amethyst.ui.theme.AmberShapes
import kotlinx.coroutines.delay

/**
 * Sending sayEmber's event log to a server of the user's ([app.amethyst.data.LogUpload]): off
 * by default. Its address and key are prefilled from the configured own server while empty -
 * the key is stored encrypted under [app.amethyst.core.settings.LogUploadSettings.KEY_ALIAS],
 * never in the settings. "Send now" sends what is waiting and shows how the last sending went.
 */
@Composable
fun LogUploadScreen(
    settings: AmethystSettings,
    storedKey: String?,
    prefillAddress: String?,
    prefillKey: String?,
    lastResult: LogUpload.SendResult?,
    onUpdateSettings: ((AmethystSettings) -> AmethystSettings) -> Unit,
    onSaveKey: (String) -> Unit,
    onSendNow: (String?, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val storedAddress = settings.logs.baseUrl?.trim()?.takeIf { it.isNotEmpty() }
    val ownAddress = prefillAddress?.trim().orEmpty()
    var address by remember { mutableStateOf(storedAddress ?: ownAddress) }
    // The own server's key only goes with its address, never with another server typed here.
    val ownKey = prefillKey.orEmpty()
    var apiKey by remember { mutableStateOf(storedKey?.takeIf { it.isNotBlank() } ?: if (storedAddress == null) ownKey else "") }
    // Still the own server's untouched key, prefilled now or saved on an earlier visit: changing
    // the address clears it, and only an address back at the own server brings it back; typing a
    // key of one's own keeps it.
    var keyPrefilled by remember { mutableStateOf(ownKey.isNotEmpty() && apiKey == ownKey) }
    var savedAddress by remember { mutableStateOf(storedAddress) }
    var savedKey by remember { mutableStateOf(storedKey.orEmpty()) }
    // Saved only after something was typed, picked or switched on: opening the page alone stores nothing.
    var edited by remember { mutableStateOf(false) }

    fun persist() {
        val url = address.trim().takeIf { it.isNotEmpty() }
        if (url != savedAddress) {
            savedAddress = url
            onUpdateSettings { it.copy(logs = it.logs.copy(baseUrl = url)) }
        }
        val key = apiKey.trim()
        if (key != savedKey) {
            savedKey = key
            onSaveKey(key)
        }
    }

    val latestPersist by rememberUpdatedState(::persist)
    LaunchedEffect(address, apiKey, edited) {
        if (!edited) return@LaunchedEffect
        delay(LOG_SAVE_MS)
        latestPersist()
    }
    DisposableEffect(Unit) {
        onDispose { if (edited) latestPersist() }
    }

    SubPage(modifier) {
        MainSwitch(
            label = stringResource(R.string.settings_logs),
            summary = stringResource(R.string.logs_switch_note),
            checked = settings.logs.enabled,
            onChange = { on ->
                if (on) persist()
                onUpdateSettings { it.copy(logs = it.logs.copy(enabled = on)) }
            },
        )
        GroupFootnote(stringResource(R.string.logs_what_sent), AmberIcons.Lock)

        SectionCard(title = stringResource(R.string.logs_server)) {
            OutlinedTextField(
                value = address,
                onValueChange = { next ->
                    edited = true
                    address = next
                    if (keyPrefilled) apiKey = if (next.trim() == ownAddress) ownKey else ""
                },
                label = { Text(stringResource(R.string.engine_address)) },
                singleLine = true,
                shape = AmberShapes.Inner,
                colors = fieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Hint(stringResource(R.string.logs_address_note))
            LogKeyField(apiKey, stringResource(R.string.engine_api_key)) {
                edited = true
                keyPrefilled = false
                apiKey = it
            }
            Hint(stringResource(R.string.engine_key_stored))
        }

        SettingsGroup(stringResource(R.string.logs_status)) {
            NavRow(
                title = stringResource(R.string.logs_last_send),
                summary = when (lastResult) {
                    null -> stringResource(R.string.logs_never_sent)
                    LogUpload.SendResult.Ok -> stringResource(R.string.logs_result_ok)
                    LogUpload.SendResult.Error -> stringResource(R.string.logs_result_error)
                },
                icon = AmberIcons.Refresh,
                summaryColor = if (lastResult == LogUpload.SendResult.Error) AmberPalette.Error else AmberPalette.Muted,
                trailing = {
                    GhostButton(
                        text = stringResource(R.string.logs_send_now),
                        onClick = {
                            persist()
                            onSendNow(address.trim().takeIf { it.isNotEmpty() }, apiKey.trim().takeIf { it.isNotEmpty() })
                        },
                        enabled = settings.logs.enabled && address.isNotBlank(),
                    )
                },
                onClick = null,
            )
        }
    }
}

private const val LOG_SAVE_MS = 500L

@Composable
private fun LogKeyField(value: String, label: String, onChange: (String) -> Unit) {
    var shown by remember { mutableStateOf(false) }
    // Shown key: off screenshots, recordings and other services' eyes while it is.
    ShowsDictatedText(active = shown)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        shape = AmberShapes.Inner,
        colors = fieldColors(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { shown = !shown }) {
                Icon(
                    if (shown) AmberIcons.VisibilityOff else AmberIcons.Visibility,
                    contentDescription = stringResource(if (shown) R.string.cleanup_key_hide else R.string.cleanup_key_show),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}
