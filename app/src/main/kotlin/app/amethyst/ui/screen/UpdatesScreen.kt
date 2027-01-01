package app.amethyst.ui.screen

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.amethyst.R
import app.amethyst.core.settings.AmethystSettings
import app.amethyst.core.update.GithubReleases
import app.amethyst.core.update.ReleaseApk
import app.amethyst.core.update.ReleaseChannel
import app.amethyst.core.update.UpdatePolicy
import app.amethyst.ui.AmberIcons
import app.amethyst.ui.GhostButton
import app.amethyst.ui.GroupFootnote
import app.amethyst.ui.Inset
import app.amethyst.ui.MainSwitch
import app.amethyst.ui.NavRow
import app.amethyst.ui.RowDivider
import app.amethyst.ui.SettingsGroup
import app.amethyst.ui.ToggleRow
import app.amethyst.ui.theme.AmberPalette
import app.amethyst.ui.words
import app.amethyst.update.UpdateInstallState

/** What the check sends and what GitHub learns from it - said where it is switched on or off. */

/**
 * The update check of the GitHub build: the main switch, what it asks, how the last check went
 * and "Check now". Any other build gets its updates from where it was installed and only says so.
 */
@Composable
fun UpdatesScreen(
    settings: AmethystSettings,
    channel: ReleaseChannel,
    installedVersion: String,
    checking: Boolean,
    /** For "3 hours ago"; passed in so the page does not read the clock itself. */
    now: Long,
    onUpdateSettings: ((AmethystSettings) -> AmethystSettings) -> Unit,
    onCheckNow: () -> Unit,
    onOpenUrl: (String) -> Unit,
    installState: UpdateInstallState = UpdateInstallState.Idle,
    onInstall: (ReleaseApk) -> Unit = {},
    canInstallUpdate: Boolean = true,
    onContinueInstall: () -> Unit = {},
    onRequestInstallPermission: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    SubPage(modifier) {
        if (channel.checksForUpdates) {
            CheckedUpdates(
                settings, installedVersion, checking, now, installState, canInstallUpdate,
                onUpdateSettings, onCheckNow, onInstall, onContinueInstall, onRequestInstallPermission, onOpenUrl,
            )
        } else {
            SettingsGroup(label = null) {
                NavRow(
                    stringResource(R.string.settings_updates), stringResource(R.string.updates_elsewhere),
                    icon = AmberIcons.Update, summaryMaxLines = Int.MAX_VALUE, trailing = null, onClick = null,
                )
                RowDivider()
                NavRow(stringResource(R.string.updates_this_version), installedVersion.ifBlank { stringResource(R.string.unknown) }, icon = AmberIcons.Info, trailing = null, onClick = null)
            }
        }
    }
}

@Composable
private fun CheckedUpdates(
    settings: AmethystSettings,
    installedVersion: String,
    checking: Boolean,
    now: Long,
    installState: UpdateInstallState,
    canInstallUpdate: Boolean,
    onUpdateSettings: ((AmethystSettings) -> AmethystSettings) -> Unit,
    onCheckNow: () -> Unit,
    onInstall: (ReleaseApk) -> Unit,
    onContinueInstall: () -> Unit,
    onRequestInstallPermission: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val updates = settings.updates
    val available = UpdatePolicy.available(ReleaseChannel.GITHUB, updates, installedVersion)
    MainSwitch(
        label = stringResource(R.string.updates_check),
        summary = stringResource(R.string.updates_check_summary),
        checked = updates.isOn,
        onChange = { on -> onUpdateSettings { it.copy(updates = UpdatePolicy.answer(it.updates, on)) } },
    )
    GroupFootnote(stringResource(R.string.updates_what_it_asks), AmberIcons.Lock)

    SettingsGroup(label = null) {
        ToggleRow(
            label = stringResource(R.string.updates_install_automatically),
            description = stringResource(R.string.updates_install_automatically_note),
            checked = updates.installAutomatically,
            onChange = { on ->
                onUpdateSettings { it.copy(updates = it.updates.copy(installAutomatically = on)) }
                if (on && !canInstallUpdate) onRequestInstallPermission()
            },
            enabled = updates.isOn,
            modifier = Modifier.padding(horizontal = Inset, vertical = 10.dp),
        )
        if (updates.installAutomatically && updates.isOn && !canInstallUpdate) {
            RowDivider()
            NavRow(
                title = stringResource(R.string.updates_install_permission),
                summary = stringResource(R.string.updates_install_permission_note),
                icon = AmberIcons.Warning,
                summaryMaxLines = 2,
                trailing = { GhostButton(stringResource(R.string.updates_allow), onRequestInstallPermission) },
                onClick = onRequestInstallPermission,
            )
        }
    }

    SettingsGroup(stringResource(R.string.updates_status)) {
        NavRow(stringResource(R.string.updates_this_version), installedVersion.ifBlank { stringResource(R.string.unknown) }, icon = AmberIcons.Info, trailing = null, onClick = null)
        RowDivider()
        if (available != null) {
            val apk = available.apk
            if (apk != null) {
                val failed = installState as? UpdateInstallState.Failed
                val fallback: (@Composable () -> Unit)? = if (failed != null) {
                    { GhostButton(stringResource(R.string.updates_open_release), { onOpenUrl(available.url) }) }
                } else {
                    null
                }
                val action: (@Composable () -> Unit)? = when (installState) {
                    is UpdateInstallState.Downloading, UpdateInstallState.Installing -> null
                    is UpdateInstallState.AwaitingConfirmation -> {
                        { GhostButton(stringResource(R.string.updates_continue), onContinueInstall) }
                    }
                    UpdateInstallState.NeedsPermission -> {
                        { GhostButton(stringResource(R.string.updates_allow), { onInstall(apk) }) }
                    }
                    else -> {
                        { GhostButton(stringResource(R.string.updates_update), { onInstall(apk) }) }
                    }
                }
                NavRow(
                    title = stringResource(R.string.updates_amber_version, available.version),
                    summary = when (installState) {
                        is UpdateInstallState.Downloading -> stringResource(R.string.updates_downloading, installState.percent)
                        UpdateInstallState.Installing -> stringResource(R.string.updates_installing)
                        is UpdateInstallState.AwaitingConfirmation -> stringResource(R.string.updates_awaiting_confirmation)
                        UpdateInstallState.NeedsPermission -> stringResource(R.string.updates_needs_permission)
                        is UpdateInstallState.Failed -> installState.reason
                        UpdateInstallState.Idle -> stringResource(R.string.installs_over)
                    },
                    icon = AmberIcons.Download,
                    summaryMaxLines = 3,
                    summaryColor = if (failed != null) AmberPalette.Error else AmberPalette.Muted,
                    below = fallback,
                    trailing = action,
                ) { onOpenUrl(available.url) }
            } else {
                NavRow(
                    stringResource(R.string.updates_amber_version, available.version), stringResource(R.string.installs_over),
                    icon = AmberIcons.Download, summaryMaxLines = 2,
                    trailing = { GhostButton(stringResource(R.string.download), { onOpenUrl(available.url) }) },
                    onClick = { onOpenUrl(available.url) },
                )
            }
            RowDivider()
        }
        NavRow(
            stringResource(R.string.updates_last_check), words(UpdatePolicy.lastCheck(updates, installedVersion, now)),
            icon = AmberIcons.Update, summaryMaxLines = 2,
            trailing = {
                GhostButton(stringResource(if (checking) R.string.updates_checking else R.string.updates_check_now), onCheckNow, enabled = updates.isOn && !checking)
            },
            onClick = null,
        )
    }

    SettingsGroup(label = null) {
        NavRow(
            stringResource(R.string.updates_all_releases), stringResource(R.string.updates_all_releases_summary), icon = AmberIcons.OpenInNew,
            summaryMaxLines = 2,
        ) { onOpenUrl(GithubReleases.RELEASES_URL) }
    }
}
