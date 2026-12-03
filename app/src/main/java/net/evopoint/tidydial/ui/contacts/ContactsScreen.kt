package net.evopoint.tidydial.ui.contacts

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.FloatingToolbarExitDirection
import androidx.compose.material3.FloatingToolbarScrollBehavior
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import net.evopoint.tidydial.data.toIntent
import net.evopoint.tidydial.data.viewContactIntent
import net.evopoint.tidydial.model.ContactGroup
import net.evopoint.tidydial.model.NumberFormatStyle
import net.evopoint.tidydial.model.NumberItem
import net.evopoint.tidydial.ui.BackupDialog
import net.evopoint.tidydial.ui.CallRequest
import net.evopoint.tidydial.ui.UiAction
import net.evopoint.tidydial.ui.UiEvent
import net.evopoint.tidydial.ui.UiState
import net.evopoint.tidydial.ui.about.AboutSheet
import net.evopoint.tidydial.ui.backup.BackupFailedDialog
import net.evopoint.tidydial.ui.backup.BackupPromptSheet
import net.evopoint.tidydial.ui.backup.RestoreConfirmDialog
import net.evopoint.tidydial.ui.backup.RestorePreparingDialog
import net.evopoint.tidydial.ui.options.CountryPickerSheet
import net.evopoint.tidydial.ui.options.FormatOptionsSheet
import net.evopoint.tidydial.ui.permission.expectsRationale
import net.evopoint.tidydial.ui.permission.isPermanentRefusal
import net.evopoint.tidydial.ui.permission.rememberPermissionRefusals
import net.evopoint.tidydial.ui.preview.SampleData
import net.evopoint.tidydial.ui.theme.TidyDialTheme
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Room under the list for the floating toolbar and its margins. */
private val ToolbarClearance = FloatingToolbarDefaults.ContainerSize + 32.dp

/** Room under the list when the toolbar is hidden. */
private val ListEndPadding = 16.dp

/** Windows shorter than this let the search field and chips scroll away. */
private val CompactHeaderHeight = 600.dp

/** How long reading a backup for a restore may take before it is shown. */
private val PreparingRestoreDelay = 400.milliseconds

/**
 * Main screen: collapsing app bar with search and filters, the grouped contact list with
 * pull-to-refresh, the floating update toolbar, and the confirm / progress / Snackbar flow.
 * Hosts the format options, about and call sheets, and the backup prompt, folder and file pickers.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ContactsScreen(
    state: UiState,
    events: Flow<UiEvent>,
    onAction: (UiAction) -> Unit,
    exampleNumber: (String, NumberFormatStyle) -> String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showOptions by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    var showConfirm by rememberSaveable { mutableStateOf(false) }
    var overrideDataIds by rememberSaveable { mutableStateOf<List<Long>?>(null) }
    var overrideSelectedIso by rememberSaveable { mutableStateOf<String?>(null) }
    val searchState = rememberTextFieldState(state.query)

    SearchQueryEffect(searchState, state.query, onAction)
    EventEffect(events, snackbarHostState, onAction)
    val pickers = rememberBackupPickers(
        onAction = onAction,
        onSnapshotFolderPicked = { showOptions = false },
    )

    val topBarScroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val toolbarScroll = FloatingToolbarDefaults.exitAlwaysScrollBehavior(
        exitDirection = FloatingToolbarExitDirection.Bottom,
    )
    val imeVisible = WindowInsets.isImeVisible
    val headerCollapse = rememberHeaderCollapseState(enabled = isCompactHeight() && !imeVisible)
    // Shown while there is something to act on in this view; it would ride on the keyboard.
    val showToolbar = !state.isLoading && !imeVisible &&
        (state.visibleSelectable > 0 || state.counts.selected > 0)

    Scaffold(
        modifier = modifier
            .nestedScroll(topBarScroll.nestedScrollConnection)
            .nestedScroll(headerCollapse.nestedScrollConnection)
            .nestedScroll(toolbarScroll),
        topBar = {
            ContactsTopBar(
                counts = state.counts,
                isLoading = state.isLoading,
                loadError = state.loadError,
                filter = state.filter,
                canUndo = state.canUndo && !state.isUpdating,
                searchState = searchState,
                scrollBehavior = topBarScroll,
                onFilterChange = { onAction(UiAction.SetFilter(it)) },
                onShowOptions = { showOptions = true },
                onRefresh = { onAction(UiAction.Refresh) },
                onUndo = { onAction(UiAction.UndoLast) },
                onShowAbout = { showAbout = true },
                headerCollapse = headerCollapse,
            )
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = if (showToolbar) ToolbarClearance - 16.dp else 0.dp),
            )
        },
        // safeDrawing adds the keyboard and display cutouts to the default system bars.
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.surface,
    ) { innerPadding ->
        Box(Modifier.fillMaxSize()) {
            ContactsBody(
                state = state,
                onAction = onAction,
                innerPadding = innerPadding,
                bottomClearance = if (showToolbar) ToolbarClearance else ListEndPadding,
                onClearSearch = { searchState.clearText() },
                onShowOptions = { showOptions = true },
                onOpenContact = { group ->
                    try {
                        context.startActivity(viewContactIntent(group.contactId, group.lookupKey))
                    } catch (e: ActivityNotFoundException) {
                        onAction(UiAction.OpenContactFailed)
                    }
                },
                onPickCountry = { item ->
                    overrideDataIds = item.dataIds
                    overrideSelectedIso = item.entry.countryOverrideIso ?: state.config.countryIso
                },
            )
            ToolbarOverlay(
                visible = showToolbar,
                state = state,
                scrollBehavior = toolbarScroll,
                onAction = onAction,
                onUpdate = { showConfirm = true },
            )
        }
    }

    if (showConfirm && state.counts.selected > 0 && !state.isUpdating) {
        ConfirmUpdateDialog(
            count = state.counts.selected,
            onConfirm = {
                showConfirm = false
                onAction(UiAction.ApplySelected)
            },
            onDismiss = { showConfirm = false },
        )
    }
    if (showOptions) {
        FormatOptionsSheet(
            config = state.config,
            detectedCountryIso = state.detectedCountryIso,
            countries = state.countries,
            accounts = state.accounts,
            exampleNumber = exampleNumber,
            backup = state.backup,
            onBackupEnabledChange = { enabled ->
                if (enabled && state.backup.folderName == null) {
                    pickers.chooseFolder(takeSnapshot = false)
                } else {
                    onAction(UiAction.SetBackupEnabled(enabled))
                }
            },
            onChooseBackupFolder = { pickers.chooseFolder(takeSnapshot = false) },
            onTakeSnapshot = {
                if (state.backup.folderUri != null) {
                    showOptions = false
                    onAction(UiAction.DismissBackupError)
                    onAction(UiAction.TakeSnapshot)
                } else {
                    pickers.chooseFolder(takeSnapshot = true)
                }
            },
            onRestoreBackup = {
                showOptions = false
                onAction(UiAction.DismissBackupError)
                pickers.pickBackup(state.backup.folderUri)
            },
            onApply = { onAction(UiAction.UpdateConfig(it)) },
            onDismiss = {
                showOptions = false
                onAction(UiAction.DismissBackupError)
            },
        )
    }
    if (showAbout) {
        AboutSheet(onDismiss = { showAbout = false })
    }
    val pendingOverrideIds = overrideDataIds
    if (pendingOverrideIds != null) {
        CountryPickerSheet(
            countries = state.countries,
            selectedIso = overrideSelectedIso ?: state.config.countryIso,
            detectedIso = state.config.countryIso,
            onSelect = { country ->
                overrideDataIds = null
                overrideSelectedIso = null
                onAction(UiAction.SetCountryOverride(pendingOverrideIds, country.isoCode))
            },
            onDismiss = {
                overrideDataIds = null
                overrideSelectedIso = null
            },
        )
    }
    when (val dialog = state.backupDialog) {
        BackupDialog.FirstUpdate -> BackupPromptSheet(
            error = state.backup.error,
            onChooseFolder = { pickers.chooseFolder(takeSnapshot = false) },
            onContinueWithout = { onAction(UiAction.ContinueWithoutBackup) },
            onDismiss = { onAction(UiAction.DismissBackupDialog) },
        )

        is BackupDialog.WriteFailed -> BackupFailedDialog(
            folderName = dialog.folderName,
            tooLarge = dialog.tooLarge,
            error = state.backup.error,
            onChooseFolder = { pickers.chooseFolder(takeSnapshot = false) },
            onUpdateWithoutBackup = { onAction(UiAction.UpdateWithoutBackup) },
            onDismiss = { onAction(UiAction.DismissBackupDialog) },
        )

        null -> Unit
    }
    state.restore?.let {
        RestoreConfirmDialog(
            confirmation = it,
            onConfirm = { onAction(UiAction.ConfirmRestore) },
            onDismiss = { onAction(UiAction.DismissRestore) },
        )
    }
    if (rememberDelayedFlag(state.preparingRestore, PreparingRestoreDelay)) {
        RestorePreparingDialog(onCancel = { onAction(UiAction.DismissRestore) })
    }
    state.call?.let { CallRequestHandler(it, onAction) }
    // Last, so it stays on top of any sheet that is still closing.
    state.progress?.let { UpdateProgressSheet(it) }
}

/**
 * [flag], but only once it stayed true for [after]: a quick read of a small backup should not
 * flash a dialog.
 */
@Composable
private fun rememberDelayedFlag(flag: Boolean, after: Duration): Boolean {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(flag) {
        shown = false
        if (flag) {
            delay(after)
            shown = true
        }
    }
    return flag && shown
}

/** Opens the system pickers for the backup folder and for a backup file to restore. */
private class BackupPickers(
    private val launchFolder: (Boolean) -> Unit,
    private val launchBackup: (String?) -> Unit,
) {
    fun chooseFolder(takeSnapshot: Boolean = false) = launchFolder(takeSnapshot)
    fun pickBackup(initialFolderUri: String?) = launchBackup(initialFolderUri)
}

private class BackupDocumentRequest(val mimeTypes: Array<String>, val initialFolderUri: String?)

/**
 * Like [ActivityResultContracts.OpenDocument], but hints the system picker to open directly inside
 * the user's configured backup folder when available.
 */
private class OpenBackupDocument : ActivityResultContract<BackupDocumentRequest, Uri?>() {
    override fun createIntent(context: Context, input: BackupDocumentRequest): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, input.mimeTypes)
            input.initialFolderUri?.let { treeUri ->
                runCatching {
                    val tree = treeUri.toUri()
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(
                        tree,
                        DocumentsContract.getTreeDocumentId(tree),
                    )
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri)
                }
            }
        }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.takeIf { resultCode == Activity.RESULT_OK }?.data
}

/**
 * The folder and file pickers. Always composed at the same place, so a result still arrives
 * after the activity was recreated while a picker was open.
 */
@Composable
private fun rememberBackupPickers(
    onAction: (UiAction) -> Unit,
    onSnapshotFolderPicked: () -> Unit,
): BackupPickers {
    val currentOnAction by rememberUpdatedState(onAction)
    val currentOnSnapshotPicked by rememberUpdatedState(onSnapshotFolderPicked)
    var snapshotAfterFolder by rememberSaveable { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val takeSnapshot = snapshotAfterFolder
        snapshotAfterFolder = false
        if (uri != null && takeSnapshot) currentOnSnapshotPicked()
        currentOnAction(UiAction.BackupFolderChosen(uri?.toString(), takeSnapshot = takeSnapshot))
    }
    val filePicker = rememberLauncherForActivityResult(OpenBackupDocument()) { uri ->
        uri?.let { currentOnAction(UiAction.RestoreFileChosen(it.toString())) }
    }
    return remember(folderPicker, filePicker) {
        BackupPickers(
            launchFolder = { takeSnapshot ->
                snapshotAfterFolder = takeSnapshot
                try {
                    folderPicker.launch(null)
                } catch (e: ActivityNotFoundException) {
                    snapshotAfterFolder = false
                    // Shown in the sheet or dialog that asked for the folder.
                    currentOnAction(UiAction.FolderPickerUnavailable)
                }
            },
            launchBackup = { initialFolderUri ->
                try {
                    // Providers often label JSON as text or binary, so any file can be picked.
                    filePicker.launch(
                        BackupDocumentRequest(arrayOf("application/json", "*/*"), initialFolderUri),
                    )
                } catch (e: ActivityNotFoundException) {
                    currentOnAction(UiAction.FilePickerUnavailable)
                }
            },
        )
    }
}

/**
 * Opens the call right away, first asks which app to call with, or asks for the call permission
 * an app needs (then opens its chat if that was refused).
 */
@Composable
private fun CallRequestHandler(request: CallRequest, onAction: (UiAction) -> Unit) {
    val context = LocalContext.current
    val start = { intent: Intent ->
        onAction(if (context.startCall(intent)) UiAction.DismissCall else UiAction.CallFailed)
    }
    when (request) {
        is CallRequest.Launch -> LaunchedEffect(request) { start(request.option.toIntent()) }
        is CallRequest.OpenChat -> LaunchedEffect(request) { start(request.chat.toIntent()) }
        is CallRequest.RequestPermission -> CallPermissionRequest(request, onAction)
        is CallRequest.Choose -> CallOptionsSheet(
            request = request,
            onSelect = { onAction(UiAction.PickCall(it)) },
            onDismiss = { onAction(UiAction.DismissCall) },
        )
    }
}

/**
 * Asks for CALL_PHONE, unless it is granted already, and reports the answer. The setup screen
 * asks for it too, so this only shows when it was declined there, or for users who granted
 * contacts access before setup asked for it. Asks once per request: not again when the activity
 * is recreated while the system dialog is up. The pending call lives only in the ViewModel, so if
 * the process dies meanwhile the answer is dropped and the user taps call again (like the rest of
 * the app, nothing survives process death). A dialog closed without an answer is not taken for a
 * permanent refusal; see [isPermanentRefusal].
 */
@Composable
private fun CallPermissionRequest(request: CallRequest.RequestPermission, onAction: (UiAction) -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val currentOnAction by rememberUpdatedState(onAction)
    val refusals = rememberPermissionRefusals()
    // Saved with the request, as the answer can arrive in a recreated activity.
    var rationaleBefore by rememberSaveable(request) { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val canAskAgain = if (granted) {
            refusals.forget(Manifest.permission.CALL_PHONE)
            true
        } else {
            !refusals.onRefused(activity, Manifest.permission.CALL_PHONE, rationaleBefore)
        }
        currentOnAction(UiAction.CallPermissionResult(granted = granted, canAskAgain = canAskAgain))
    }
    var asked by rememberSaveable(request) { mutableStateOf(false) }
    LaunchedEffect(request) {
        if (asked) return@LaunchedEffect
        asked = true
        val granted = context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            currentOnAction(UiAction.CallPermissionResult(granted = true, canAskAgain = true))
        } else {
            rationaleBefore = activity.expectsRationale(Manifest.permission.CALL_PHONE)
            launcher.launch(Manifest.permission.CALL_PHONE)
        }
    }
}

/** Short windows (landscape phones) and very large fonts. */
@Composable
private fun isCompactHeight(): Boolean {
    val density = LocalDensity.current
    val height = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    return (height > 0.dp && height < CompactHeaderHeight) || density.fontScale >= 1.5f
}

/**
 * The floating toolbar over the content. Its parents fill the screen so the exit-always scroll
 * behavior measures the full distance to the bottom edge and hides the toolbar completely.
 */
@Composable
private fun ToolbarOverlay(
    visible: Boolean,
    state: UiState,
    scrollBehavior: FloatingToolbarScrollBehavior,
    onAction: (UiAction) -> Unit,
    onUpdate: () -> Unit,
) {
    val slide = with(LocalDensity.current) { ToolbarClearance.roundToPx() }
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn() + slideInVertically { slide },
        exit = fadeOut() + slideOutVertically { slide },
    ) {
        Box(Modifier.fillMaxSize()) {
            UpdateToolbar(
                selectedCount = state.counts.selected,
                canSelectMore = state.visibleUnselected > 0,
                onSelectAll = { onAction(UiAction.SelectAllVisible) },
                onClear = { onAction(UiAction.ClearSelection) },
                onUpdate = onUpdate,
                scrollBehavior = scrollBehavior,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                    )
                    // Padding, not an offset: the scroll behavior hides the toolbar by the
                    // distance from its top to the parent's bottom, which must include this gap.
                    .padding(bottom = FloatingToolbarDefaults.ScreenOffset),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ContactsBody(
    state: UiState,
    onAction: (UiAction) -> Unit,
    innerPadding: PaddingValues,
    bottomClearance: Dp,
    onClearSearch: () -> Unit,
    onShowOptions: () -> Unit,
    onOpenContact: (ContactGroup) -> Unit,
    onPickCountry: (NumberItem) -> Unit,
) {
    val bodyModifier = Modifier
        .fillMaxSize()
        .padding(top = innerPadding.calculateTopPadding())
    if (state.isLoading) {
        ContactsLoading(bodyModifier)
        return
    }
    val pullState = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = { onAction(UiAction.Refresh) },
        modifier = bodyModifier,
        state = pullState,
        enabled = !state.isUpdating,
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                state = pullState,
                isRefreshing = state.isRefreshing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        },
    ) {
        if (state.groups.isEmpty()) {
            val layoutDirection = LocalLayoutDirection.current
            ContactsMessage(
                state = state,
                onAction = onAction,
                onClearSearch = onClearSearch,
                onShowOptions = onShowOptions,
                modifier = Modifier.padding(
                    start = innerPadding.calculateStartPadding(layoutDirection),
                    end = innerPadding.calculateEndPadding(layoutDirection),
                    bottom = innerPadding.calculateBottomPadding(),
                ),
            )
        } else {
            ContactList(
                state = state,
                onAction = onAction,
                contentPadding = innerPadding,
                bottomClearance = bottomClearance,
                onOpenContact = onOpenContact,
                onPickCountry = onPickCountry,
            )
        }
    }
}

/** Sends search text changes to the ViewModel; the field owns its text. */
@Composable
private fun SearchQueryEffect(
    searchState: TextFieldState,
    query: String,
    onAction: (UiAction) -> Unit,
) {
    val currentQuery by rememberUpdatedState(query)
    val currentOnAction by rememberUpdatedState(onAction)
    LaunchedEffect(searchState) {
        snapshotFlow { searchState.text.toString() }.collect { text ->
            if (text != currentQuery) currentOnAction(UiAction.SetQuery(text))
        }
    }
}

/** Shows one Snackbar per event; a newer event replaces the one on screen. */
@Composable
private fun EventEffect(
    events: Flow<UiEvent>,
    snackbarHostState: SnackbarHostState,
    onAction: (UiAction) -> Unit,
) {
    val resources = LocalResources.current
    val currentOnAction by rememberUpdatedState(onAction)
    LaunchedEffect(events, resources) {
        events.collectLatest { event ->
            val spec = event.toSnackbarSpec(resources)
            val result = snackbarHostState.showSnackbar(
                message = spec.message,
                actionLabel = spec.actionLabel,
                duration = spec.duration,
            )
            if (result == SnackbarResult.ActionPerformed) spec.action?.let(currentOnAction)
        }
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 891)
@Composable
private fun ContactsScreenPreview() {
    TidyDialTheme(dynamicColor = false) {
        ContactsScreen(
            state = SampleData.uiState(canUndo = true),
            events = emptyFlow(),
            onAction = {},
            exampleNumber = { _, _ -> null },
        )
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 891)
@Composable
private fun ContactsScreenDarkPreview() {
    TidyDialTheme(darkTheme = true, dynamicColor = false) {
        ContactsScreen(
            state = SampleData.uiState(),
            events = emptyFlow(),
            onAction = {},
            exampleNumber = { _, _ -> null },
        )
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 891)
@Composable
private fun ContactsScreenEmptyPreview() {
    TidyDialTheme(dynamicColor = false) {
        ContactsScreen(
            state = SampleData.uiState(entries = emptyList(), selection = emptySet()),
            events = emptyFlow(),
            onAction = {},
            exampleNumber = { _, _ -> null },
        )
    }
}
