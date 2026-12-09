/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import com.android.settingslib.spa.framework.compose.LocalNavController
import com.android.settingslib.spa.framework.compose.NavControllerWrapper
import com.android.settingslib.spa.framework.theme.SettingsTheme
import net.pixelos.ota.controller.UpdaterController
import net.pixelos.ota.data.ChangelogState
import net.pixelos.ota.data.Update
import net.pixelos.ota.data.UpdateStatus
import net.pixelos.ota.preferences.PreferencesActivity
import net.pixelos.ota.ui.common.ProgressDialog
import net.pixelos.ota.ui.SystemUpdateScreen
import net.pixelos.ota.updates.action.AlertDialogState
import net.pixelos.ota.updates.action.UpdateActionDialog
import net.pixelos.ota.updates.action.UpdateActionHandler
import net.pixelos.ota.updates.action.UpdateActionType
import net.pixelos.ota.updates.state.ProgressState
import net.pixelos.ota.updates.state.UpdateItemStateMapper
import net.pixelos.ota.updatescheck.UpdatesCheckState
import net.pixelos.ota.updatescheck.rememberUpdatesCheckUiState

abstract class UpdatesScaffoldActivity : ComponentActivity() {
    private val viewModel by viewModels<UpdatesViewModel>()
    private var activeUpdaterController: UpdaterController? by mutableStateOf(null)
    private var controllerStateVersion: Int by mutableIntStateOf(0)

    protected var importDialogVisible: Boolean by mutableStateOf(false)
    protected var importFailureDialogVisible: Boolean by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
    }

    protected fun setupCompose() {
        setContent {
            val navController = remember {
                object : NavControllerWrapper {
                    override fun navigate(route: String, popUpCurrent: Boolean) {}
                    override fun navigateBack() = finish()
                }
            }

            CompositionLocalProvider(LocalNavController provides navController) {
                SettingsTheme {
                    val uiState by viewModel.uiState.collectAsState()
                    UpdatesScaffoldContent(
                        uiState = uiState,
                        updaterController = activeUpdaterController,
                        controllerStateVersion = controllerStateVersion,
                        onBackClick = { finish() },
                        onRefreshClick = { onRefreshClick() },
                        onLocalUpdateClick = { onLocalUpdateClick() },
                        onPreferencesClick = {
                            startActivity(
                                Intent(
                                    this@UpdatesScaffoldActivity,
                                    PreferencesActivity::class.java,
                                )
                            )
                        },
                        onControllerStateChanged = { notifyControllerStateChanged() },
                    )
                    if (importDialogVisible) {
                        ProgressDialog(
                            title = stringResource(R.string.local_update_import),
                            text = stringResource(R.string.local_update_import_progress),
                            onCancel = { onCancelImportClick() },
                        )
                    }
                    if (importFailureDialogVisible) {
                        UpdateActionDialog(
                            dialog = AlertDialogState(
                                title = stringResource(R.string.local_update_import),
                                text = AnnotatedString(
                                    stringResource(R.string.local_update_import_failure)
                                ),
                            ),
                            onDismiss = { importFailureDialogVisible = false },
                        )
                    }
                }
            }
        }
    }

    protected fun setUpdaterController(controller: UpdaterController?) {
        activeUpdaterController = controller
        notifyControllerStateChanged()
    }

    protected fun notifyControllerStateChanged() {
        controllerStateVersion++
    }

    open fun onRefreshClick() {}
    open fun onLocalUpdateClick() {}
    open fun onCancelImportClick() {}
    open fun exportUpdate(update: Update) {}
}

@Composable
private fun UpdatesScaffoldContent(
    uiState: UpdatesViewModel.UiState,
    updaterController: UpdaterController?,
    controllerStateVersion: Int,
    onBackClick: () -> Unit,
    onRefreshClick: () -> Unit,
    onLocalUpdateClick: () -> Unit,
    onPreferencesClick: () -> Unit,
    onControllerStateChanged: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as UpdatesScaffoldActivity
    val networkMonitor =
        remember { (context.applicationContext as UpdaterApplication).networkMonitor }
    val networkState by networkMonitor.networkState.collectAsState(
        initial = networkMonitor.currentNetworkState,
    )
    val userPreferencesRepository =
        remember { (context.applicationContext as UpdaterApplication).userPreferencesRepository }
    val streamUpdatesEnabled by userPreferencesRepository.streamUpdatesFlow.collectAsState(
        initial = true,
    )
    val meteredNetworkWarning by userPreferencesRepository.meteredNetworkWarningFlow.collectAsState(
        initial = true,
    )
    val latestStreamUpdatesEnabled by rememberUpdatedState(streamUpdatesEnabled)
    val latestMeteredNetworkWarning by rememberUpdatedState(meteredNetworkWarning)

    // Room only keeps persistent statuses; use the controller's live ones.
    val liveUpdates = remember(uiState.updates, updaterController, controllerStateVersion) {
        val controller = updaterController ?: return@remember uiState.updates
        uiState.updates.mapNotNull { controller.getUpdate(it.downloadId) }
    }

    val updateItems = remember(
        uiState.updates,
        updaterController,
        networkState,
        streamUpdatesEnabled,
        controllerStateVersion,
    ) {
        val controller = updaterController ?: return@remember emptyList()
        val mapper = UpdateItemStateMapper(context, controller, streamUpdatesEnabled)
        uiState.updates.mapNotNull { update ->
            controller.getUpdate(update.downloadId)?.let {
                mapper.map(it, networkState)
            }
        }
    }

    val actionDialogState = remember { mutableStateOf<AlertDialogState?>(null) }
    actionDialogState.value?.let { dialog ->
        UpdateActionDialog(
            dialog = dialog,
            onDismiss = { actionDialogState.value = null },
        )
    }

    val actionHandler = remember(updaterController) {
        updaterController?.let { controller ->
            UpdateActionHandler(
                activity = activity,
                updaterController = controller,
                isStreamUpdatesEnabled = { latestStreamUpdatesEnabled },
                shouldWarnMeteredNetwork = { latestMeteredNetworkWarning },
                exportUpdate = { update -> activity.exportUpdate(update) },
                showDialog = { actionDialogState.value = it },
            )
        }
    }

    val model = uiState.updatesCheckModel
    val checkUiState = rememberUpdatesCheckUiState(model.state)
    val isChecking = checkUiState.displayedState is UpdatesCheckState.Checking
    val isPreparing = liveUpdates.any {
        it.status == UpdateStatus.STARTING &&
                updaterController?.isInstallingUpdate(it.downloadId) == true
    }
    val isIdleAndEmpty = updateItems.isEmpty() && !isChecking

    val activeItem = updateItems.firstOrNull {
        val progress = it.progress
        (progress != null && !(progress is ProgressState.Determinate && progress.isPaused)) ||
                it.actions.primary?.type == UpdateActionType.REBOOT
    } ?: updateItems.firstOrNull { it.downloadId == Update.LOCAL_ID }
        ?: updaterController?.getDisplayUpdateId()?.let { id ->
            updateItems.firstOrNull { it.downloadId == id }
        } ?: updateItems.firstOrNull()

    // Incrementals that failed; their full package is shown instead.
    val failedIncrementals = liveUpdates.filter {
        (it.status == UpdateStatus.INSTALLATION_FAILED ||
                it.status == UpdateStatus.VERIFICATION_FAILED) &&
                updaterController?.getFullFallback(it.downloadId) != null
    }
    val visibleUpdates = liveUpdates - failedIncrementals.toSet()
    val activeUpdate = activeItem?.let { item ->
        visibleUpdates.firstOrNull { it.downloadId == item.downloadId }
    }
    val isLocalUpdate = activeItem?.downloadId == Update.LOCAL_ID
    val allowNewUpdates = updaterController?.isBusy != true

    val (supportingText, supportingTextIsError) = when {
        activeUpdate?.status == UpdateStatus.UPDATED_NEED_REBOOT ->
            stringResource(R.string.installing_update_finished_summary) to false

        activeUpdate?.status == UpdateStatus.INSTALLATION_FAILED ->
            stringResource(R.string.installing_update_error_summary) to true

        activeUpdate?.status == UpdateStatus.NOT_ENOUGH_SPACE ->
            stringResource(R.string.not_enough_space_summary) to true

        activeUpdate?.status == UpdateStatus.VERIFICATION_FAILED ->
            stringResource(R.string.snack_download_verification_failed) to true

        activeUpdate?.status == UpdateStatus.PAUSED_ERROR ->
            stringResource(R.string.snack_download_failed) to true

        checkUiState.displayedState is UpdatesCheckState.Error ->
            stringResource(R.string.updates_check_failed) to true

        checkUiState.displayedState is UpdatesCheckState.NoInternet && updateItems.isEmpty() ->
            stringResource(R.string.check_your_internet_connection) to true

        else -> null to false
    }

    SystemUpdateScreen(
        headline = getHeadline(
            updates = activeUpdate?.let { listOf(it) } ?: visibleUpdates,
            activeUpdate = activeUpdate,
            displayedCheckState = checkUiState.displayedState,
            isPreparing = isPreparing,
            hasUpdateItems = updateItems.isNotEmpty(),
        ),
        supportingText = supportingText,
        supportingTextIsError = supportingTextIsError,
        isBusy = isChecking,
        canCheckForUpdates = model.canCheckForUpdates && allowNewUpdates,
        allowNewUpdates = allowNewUpdates,
        showDeviceInfo = isIdleAndEmpty,
        lastCheckedTimestamp = if (isIdleAndEmpty) model.lastCheckedTimestamp else 0L,
        onBackClick = onBackClick,
        onCheckClick = onRefreshClick,
        onLocalUpdateClick = onLocalUpdateClick,
        onPreferencesClick = onPreferencesClick,
        updateItem = if (isChecking) null else activeItem,
        changelogState = if (isLocalUpdate) ChangelogState.Idle else uiState.changelogState,
        onUpdateAction = { action ->
            val item = activeItem
            val controller = updaterController
            if (item != null && controller != null) {
                controller.getUpdate(item.downloadId)?.let { update ->
                    actionHandler?.perform(action, update)
                    onControllerStateChanged()
                }
            }
        },
    )
}

@Composable
private fun getHeadline(
    updates: List<Update>,
    activeUpdate: Update?,
    displayedCheckState: UpdatesCheckState,
    isPreparing: Boolean,
    hasUpdateItems: Boolean,
): String = when {
    updates.any { it.status == UpdateStatus.UPDATED_NEED_REBOOT } ->
        stringResource(R.string.installing_update_finished)

    updates.any { it.status == UpdateStatus.INSTALLATION_FAILED } ->
        stringResource(R.string.installing_update_error)

    updates.any { it.status == UpdateStatus.NOT_ENOUGH_SPACE } ->
        stringResource(R.string.not_enough_space)

    updates.any { it.status == UpdateStatus.VERIFICATION_FAILED } ->
        stringResource(R.string.verification_failed_title)

    updates.any { it.status == UpdateStatus.INSTALLING } ->
        stringResource(R.string.installing_update_title)

    isPreparing -> stringResource(R.string.preparing_update_title)

    displayedCheckState is UpdatesCheckState.Checking ->
        stringResource(R.string.checking_for_update_title)

    updates.any { it.status == UpdateStatus.DOWNLOADING } ->
        stringResource(R.string.downloading_update_title)

    updates.any { it.status == UpdateStatus.VERIFYING } ->
        stringResource(R.string.verifying_update_title)

    updates.any {
        it.status == UpdateStatus.PAUSED ||
                it.status == UpdateStatus.PAUSED_ERROR ||
                it.status == UpdateStatus.INSTALLATION_SUSPENDED
    } -> stringResource(R.string.update_paused_title)

    activeUpdate?.status == UpdateStatus.VERIFIED ->
        stringResource(R.string.update_ready_to_install_title)

    hasUpdateItems -> stringResource(R.string.update_available_title)

    displayedCheckState is UpdatesCheckState.NoInternet ||
            displayedCheckState is UpdatesCheckState.Error ->
        stringResource(R.string.updates_check_failed_title)

    else -> stringResource(R.string.system_up_to_date_title)
}
