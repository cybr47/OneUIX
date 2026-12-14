package io.github.soclear.oneuix.ui.category

import android.content.Context
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.os.Process
import android.os.UserManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import io.github.soclear.oneuix.R
import io.github.soclear.oneuix.common.HiddenAppKey
import io.github.soclear.oneuix.common.HiddenFolder
import io.github.soclear.oneuix.common.HiddenSpaceConfig
import io.github.soclear.oneuix.ui.component.SwitchItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The "Hidden Space" section of the One UI Home settings. */
@Composable
fun HiddenSpaceSection(
    config: HiddenSpaceConfig,
    onChange: ((HiddenSpaceConfig) -> HiddenSpaceConfig) -> Unit,
    onManage: () -> Unit,
) {
    var confirmRestore by remember { mutableStateOf(false) }
    var manageFolders by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // Only entries that still resolve to an installed activity are counted.
    val count by produceState(config.hiddenApps.size, config.hiddenApps) {
        value = withContext(Dispatchers.IO) { resolveInstalled(context, config.hiddenApps).size }
    }

    Column {
        HorizontalDivider(Modifier.padding(top = 8.dp))
        Text(
            text = stringResource(R.string.hiddenSpace_section),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        )
        SwitchItem(
            icon = ImageVector.vectorResource(R.drawable.visibility_off),
            title = stringResource(R.string.hiddenSpace_enable_title),
            summary = stringResource(R.string.hiddenSpace_enable_summary),
            checked = config.enabled,
            onCheckedChange = { value -> onChange { it.copy(enabled = value) } },
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.hiddenSpace_manage_title)) },
            supportingContent = { Text(pluralStringResource(R.plurals.hiddenSpace_count, count, count)) },
            leadingContent = { Icon(ImageVector.vectorResource(R.drawable.apps), null) },
            modifier = Modifier.clickable(onClick = onManage),
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.hiddenSpace_manageFolders_title)) },
            supportingContent = {
                val n = config.hiddenFolders.size
                Text(
                    if (n == 0) stringResource(R.string.hiddenSpace_manageFolders_summary)
                    else pluralStringResource(R.plurals.hiddenSpace_folderCount, n, n),
                )
            },
            leadingContent = { Icon(ImageVector.vectorResource(R.drawable.folder_managed), null) },
            modifier = Modifier.clickable { manageFolders = true },
        )
        SwitchItem(
            icon = ImageVector.vectorResource(R.drawable.expand),
            title = stringResource(R.string.hideAppDrawerScrollbar_title),
            summary = stringResource(R.string.hideAppDrawerScrollbar_summary),
            checked = config.hideAppDrawerScrollbar,
            onCheckedChange = { value -> onChange { it.copy(hideAppDrawerScrollbar = value) } },
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.hiddenSpace_restoreAll_title)) },
            supportingContent = { Text(stringResource(R.string.hiddenSpace_restoreAll_summary)) },
            leadingContent = { Icon(ImageVector.vectorResource(R.drawable.visibility), null) },
            modifier = Modifier.clickable(enabled = config.hiddenApps.isNotEmpty() || config.hiddenFolders.isNotEmpty()) {
                confirmRestore = true
            },
        )
    }

    if (manageFolders) {
        HiddenFoldersDialog(
            folders = config.hiddenFolders,
            onUnhide = { id -> onChange { c -> c.copy(hiddenFolders = c.hiddenFolders.filter { it.id != id }) } },
            onDismiss = { manageFolders = false },
        )
    }

    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text(stringResource(R.string.hiddenSpace_restoreAll_title)) },
            text = { Text(stringResource(R.string.hiddenSpace_restoreAll_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestore = false
                    onChange { it.copy(hiddenApps = emptySet(), hiddenFolders = emptyList()) }
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestore = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

/**
 * Hidden drawer folders. Folders are hidden from One UI Home's long-press menu (the settings app
 * cannot see the launcher's folders); here they can be reviewed and returned to the app drawer.
 */
@Composable
private fun HiddenFoldersDialog(
    folders: List<HiddenFolder>,
    onUnhide: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.hiddenSpace_manageFolders_title)) },
        text = {
            if (folders.isEmpty()) {
                Text(stringResource(R.string.hiddenSpace_noFolders))
            } else {
                LazyColumn {
                    items(folders, key = { it.id }) { f ->
                        ListItem(
                            headlineContent = {
                                Text(f.title.ifBlank { stringResource(R.string.hiddenSpace_untitledFolder) })
                            },
                            supportingContent = {
                                Text(pluralStringResource(R.plurals.hiddenSpace_folderApps, f.members.size, f.members.size))
                            },
                            leadingContent = { Icon(ImageVector.vectorResource(R.drawable.folder_managed), null) },
                            trailingContent = {
                                IconButton(onClick = { onUnhide(f.id) }) {
                                    Icon(
                                        ImageVector.vectorResource(R.drawable.visibility),
                                        contentDescription = stringResource(R.string.hiddenSpace_unhideFolder),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) } },
    )
}

private class PickerActivity(val key: String, val info: LauncherActivityInfo, val label: String, val work: Boolean)

private fun allLauncherActivities(context: Context): List<PickerActivity> {
    val la = context.getSystemService(LauncherApps::class.java)
    val um = context.getSystemService(UserManager::class.java)
    val pm = context.packageManager
    val me = Process.myUserHandle()
    return la.profiles.flatMap { user ->
        val serial = um.getSerialNumberForUser(user)
        runCatching { la.getActivityList(null, user) }.getOrDefault(emptyList()).map { info ->
            val cn = info.componentName
            val base = info.label.toString()
            val label = if (user == me) base else pm.getUserBadgedLabel(base, user).toString()
            PickerActivity(HiddenAppKey(serial, cn.packageName, cn.className).encode(), info, label, user != me)
        }
    }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
}

private fun resolveInstalled(context: Context, keys: Set<String>): Set<String> {
    if (keys.isEmpty()) return emptySet()
    val all = runCatching { allLauncherActivities(context).map { it.key }.toSet() }.getOrNull() ?: return keys
    return keys.filterTo(HashSet()) { k ->
        k in all || HiddenAppKey.decode(k)?.let { d -> all.any { HiddenAppKey.decode(it) == d } } == true
    }
}

/** Multi-select picker of launcher activities across the user's profiles (incl. work profile). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HiddenAppsPicker(
    selected: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    var query by rememberSaveable { mutableStateOf("") }
    var activities by remember { mutableStateOf<List<PickerActivity>?>(null) }
    LaunchedEffect(Unit) {
        activities = withContext(Dispatchers.IO) { allLauncherActivities(context) }
    }
    val shown = remember(activities, query, selected) {
        val q = query.trim()
        val (sel, other) = activities.orEmpty().filter {
            it.label.contains(q, ignoreCase = true) || it.info.componentName.packageName.contains(q, ignoreCase = true)
        }.partition { it.key in selected }
        sel + other
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hiddenSpace_manage_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(ImageVector.vectorResource(R.drawable.arrow_back), null) }
                },
            )
        },
    ) { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.app_picker_search_hint)) },
                singleLine = true,
            )
            Text(pluralStringResource(R.plurals.hiddenSpace_count, selected.size, selected.size))
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                when {
                    activities == null -> CircularProgressIndicator()
                    shown.isEmpty() -> Text(stringResource(R.string.app_picker_empty))
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        items(shown, key = { it.key }) { a ->
                            val checked = a.key in selected
                            ListItem(
                                headlineContent = { Text(a.label) },
                                supportingContent = {
                                    Text(
                                        if (a.work) stringResource(R.string.hiddenSpace_workProfile, a.info.componentName.packageName)
                                        else a.info.componentName.packageName
                                    )
                                },
                                leadingContent = { ActivityIcon(a.info) },
                                trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                                modifier = Modifier.toggleable(value = checked, role = Role.Checkbox) { on ->
                                    onSelectionChange(if (on) selected + a.key else selected - a.key)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivityIcon(info: LauncherActivityInfo) {
    val px = with(LocalDensity.current) { 40.dp.roundToPx() }
    val icon by produceState<ImageBitmap?>(null, info, px) {
        value = withContext(Dispatchers.IO) {
            runCatching { info.getBadgedIcon(0).toBitmap(px, px).asImageBitmap() }.getOrNull()
        }
    }
    Box(Modifier.size(40.dp)) {
        icon?.let { Image(it, null, Modifier.fillMaxSize()) }
    }
}
