/*
 * This file is part of SuperLyric.
 *
 * SuperLyric is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2025-2026 HChenX
 */
package com.hchen.superlyric.ui.screen

import android.annotation.SuppressLint
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hchen.hooktool.data.AppData
import com.hchen.superlyric.R
import com.hchen.superlyric.data.SupportApps
import com.hchen.superlyric.data.SupportedApps
import com.hchen.superlyric.data.apps.ApiAppData
import com.hchen.superlyric.local.LocalLyricPrefs
import com.hchen.superlyric.ui.data.LocalViewModel
import com.hchen.superlyric.ui.effect.BlurredBar
import com.hchen.superlyric.ui.effect.rememberBlurBackdrop
import com.hchen.superlyric.ui.screen.settings.HomeSettingsController
import com.hchen.superlyric.ui.viewmodel.MainUiAction
import com.hchen.superlyric.utils.LauncherIconController
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTitleDefaults
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Music
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.menu.OverlayIconCascadingDropdownMenu
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.textStyles
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
@SuppressLint("LocalContextGetResourceValueCall")
fun HomeLayout(
    paddingValues: PaddingValues,
    modifier: Modifier = Modifier,
    isWideScreen: Boolean = false
) {
    val context = LocalContext.current
    val viewModel = LocalViewModel.current
    val hookApps by viewModel.hookApps.collectAsState()
    val apiApps by viewModel.apiApps.collectAsState()
    val currentApp by viewModel.currentApp.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()

    val backdrop = rememberBlurBackdrop()
    val blurActive = backdrop != null

    val scrollBehavior = MiuixScrollBehavior()
    val pullToRefreshState = rememberPullToRefreshState()
    var isDetailDialogVisible by remember { mutableStateOf(false) }

    val logLevel by viewModel.logLevel.collectAsState()
    val logLevels = remember {
        listOf(
            context.getString(R.string.log_I),
            context.getString(R.string.log_W),
            context.getString(R.string.log_E),
            context.getString(R.string.log_D)
        )
    }

    var launcherHidden by remember { mutableStateOf(LauncherIconController.isHidden(context)) }
    var hasAudioPermission by remember { mutableStateOf(LocalLyricPrefs.hasAudioPermission(context)) }
    var authorizedFolderCount by remember { mutableStateOf(LocalLyricPrefs.getTreeUris(context).size) }
    val settingsScope = rememberCoroutineScope()

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasAudioPermission = granted || LocalLyricPrefs.hasAudioPermission(context)
        Toast.makeText(
            context,
            context.getString(
                if (hasAudioPermission) R.string.local_audio_permission_granted
                else R.string.local_audio_permission_denied
            ),
            Toast.LENGTH_SHORT,
        ).show()
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = LocalLyricPrefs.addTreeUri(context, uri)
        authorizedFolderCount = LocalLyricPrefs.getTreeUris(context).size
        Toast.makeText(
            context,
            context.getString(if (ok) R.string.local_folder_added else R.string.local_folder_failed),
            Toast.LENGTH_SHORT,
        ).show()
    }

    val clearFolders = {
        LocalLyricPrefs.clearTreeUris(context)
        authorizedFolderCount = 0
        Toast.makeText(context, context.getString(R.string.local_folders_cleared), Toast.LENGTH_SHORT).show()
    }

    val settingsEntries = remember(logLevel, launcherHidden, hasAudioPermission, authorizedFolderCount) {
        listOf(
            DropdownEntry(
                items = listOfNotNull(
                    DropdownItem(
                        text = context.getString(R.string.local_audio_permission),
                        selected = hasAudioPermission,
                        onClick = {
                            if (hasAudioPermission) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.local_audio_permission_granted),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                audioPermissionLauncher.launch(LocalLyricPrefs.requiredAudioPermission())
                            }
                        },
                    ),
                    DropdownItem(
                        text = context.getString(R.string.local_select_folder),
                        selected = authorizedFolderCount > 0,
                        onClick = { folderPickerLauncher.launch(null) },
                    ),
                    if (authorizedFolderCount > 0) {
                        DropdownItem(
                            text = context.getString(R.string.local_clear_folders, authorizedFolderCount),
                            selected = false,
                            onClick = clearFolders,
                        )
                    } else {
                        null
                    },
                    DropdownItem(
                        text = context.getString(R.string.clear_dexkit_cache),
                        selected = false,
                        onClick = {
                            settingsScope.launch {
                                val ok = HomeSettingsController.clearCache()
                                Toast.makeText(
                                    context,
                                    context.getString(
                                        if (ok) R.string.cleared else R.string.clear_failed
                                    ),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    ),
                    DropdownItem(
                        text = context.getString(
                            HomeSettingsController.launcherLabelRes(launcherHidden)
                        ),
                        selected = false,
                        onClick = {
                            val next = !launcherHidden
                            if (HomeSettingsController.setLauncherHidden(context, next)) {
                                // setLauncherHidden 已在隐藏时结束全部 task，这里不再重复 finish。
                                launcherHidden = next
                            } else {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.icon_toggle_failed),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    ),
                    DropdownItem(
                        text = context.getString(R.string.log_level),
                        children = logLevels.mapIndexed { index, text ->
                            DropdownItem(
                                text = text,
                                selected = logLevel == index,
                                onClick = {
                                    viewModel.handleAction(MainUiAction.UpdateLogLevel(index))
                                    HomeSettingsController.setLogLevel(context, index)
                                }
                            )
                        }
                    ),
                )
            )
        )
    }

    val actions: @Composable RowScope.() -> Unit = {
        OverlayIconCascadingDropdownMenu(
            entries = settingsEntries,
            collapseOnSelection = true,
        ) {
            Icon(
                imageVector = MiuixIcons.Settings,
                contentDescription = "Tune",
            )
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            BlurredBar(backdrop = backdrop, blurEnabled = blurActive) {
                if (isWideScreen) {
                    SmallTopAppBar(
                        title = stringResource(R.string.home),
                        scrollBehavior = scrollBehavior,
                        defaultWindowInsetsPadding = false,
                        color = if (blurActive) Color.Transparent else colorScheme.surface,
                        actions = actions
                    )
                } else {
                    TopAppBar(
                        title = stringResource(R.string.home),
                        scrollBehavior = scrollBehavior,
                        defaultWindowInsetsPadding = false,
                        color = if (blurActive) Color.Transparent else colorScheme.surface,
                        actions = actions
                    )
                }
            }
        },
    ) { pv ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
        ) {
            PullToRefresh(
                isRefreshing = isRefreshing,
                onRefresh = { viewModel.handleAction(MainUiAction.Refresh) },
                pullToRefreshState = pullToRefreshState,
                refreshTexts = listOf(
                    stringResource(R.string.pull_down_to_refresh),
                    stringResource(R.string.release_to_refresh),
                    stringResource(R.string.refreshing),
                    stringResource(R.string.refresh_successfully)
                ),
                contentPadding = PaddingValues(top = pv.calculateTopPadding())
            ) {
                Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
                    if (apiApps.isNotEmpty() || hookApps.isNotEmpty()) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .scrollEndHaptic()
                                .overScrollVertical()
                                .nestedScroll(scrollBehavior.nestedScrollConnection),
                            contentPadding = PaddingValues(
                                top = pv.calculateTopPadding(),
                                bottom = paddingValues.calculateBottomPadding()
                            ),
                            overscrollEffect = null
                        ) {
                            item(key = "title_supported_apps") {
                                SmallTitle(text = stringResource(R.string.apps_list))
                            }

                            itemsIndexed(
                                items = apiApps,
                                key = { _, apiData -> "api_${apiData.packageName}" },
                                contentType = { _, _ -> "app_item" }
                            ) { _, apiData ->
                                AppItemComponent(
                                    appData = apiData,
                                    badgeType = AppBadgeType.API,
                                    onClick = {
                                        viewModel.handleAction(MainUiAction.CurrentApp(apiData))
                                        isDetailDialogVisible = true
                                    }
                                )
                            }

                            itemsIndexed(
                                items = hookApps,
                                key = { _, appData -> "hook_${appData.packageName}" },
                                contentType = { _, _ -> "app_item" }
                            ) { _, appData ->
                                val badge = if (SupportedApps.isExternal(appData.packageName)) {
                                    AppBadgeType.LOCAL
                                } else {
                                    AppBadgeType.HOOK
                                }
                                AppItemComponent(
                                    appData = appData,
                                    badgeType = badge,
                                    onClick = {
                                        viewModel.handleAction(MainUiAction.CurrentApp(appData))
                                        isDetailDialogVisible = true
                                    }
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                modifier = Modifier.padding(SmallTitleDefaults.InsideMargin),
                                text = stringResource(R.string.apps_list_empty),
                                style = textStyles.subtitle,
                                textAlign = TextAlign.Center,
                                color = colorScheme.onBackgroundVariant,
                            )
                        }
                    }
                }
            }
        }

        AppDetailsDialog(
            show = isDetailDialogVisible,
            appData = currentApp,
            hasAudioPermission = hasAudioPermission,
            authorizedFolderCount = authorizedFolderCount,
            onRequestAudioPermission = {
                audioPermissionLauncher.launch(LocalLyricPrefs.requiredAudioPermission())
            },
            onSelectLyricsFolder = { folderPickerLauncher.launch(null) },
            onClearLyricsFolders = clearFolders,
            onDismiss = { isDetailDialogVisible = false }
        )
    }
}

private enum class AppBadgeType {
    API,
    HOOK,
    LOCAL,
}

/**
 * 标识应用来源的标签：API、Hook 或本地零 Hook。
 *
 * 颜色随主题与深色模式变化，三种来源使用不同色相以便区分。
 */
@Composable
private fun AppTypeBadge(
    badgeType: AppBadgeType,
    modifier: Modifier = Modifier
) {
    val isDark = isSystemInDarkTheme()
    val (backgroundColor, textColor) = when (badgeType) {
        AppBadgeType.API -> if (isDark) {
            colorScheme.primary.copy(alpha = 0.22f) to colorScheme.primary
        } else {
            colorScheme.primary.copy(alpha = 0.12f) to colorScheme.primary
        }

        AppBadgeType.HOOK -> if (isDark) {
            Color(0xFF7C4DFF).copy(alpha = 0.22f) to Color(0xFFD1C4E9)
        } else {
            Color(0xFF6750A4).copy(alpha = 0.12f) to Color(0xFF6750A4)
        }

        AppBadgeType.LOCAL -> if (isDark) {
            Color(0xFF26A69A).copy(alpha = 0.22f) to Color(0xFF80CBC4)
        } else {
            Color(0xFF00796B).copy(alpha = 0.12f) to Color(0xFF00695C)
        }
    }

    val labelRes = when (badgeType) {
        AppBadgeType.API -> R.string.badge_api
        AppBadgeType.HOOK -> R.string.switch_mode_hook
        AppBadgeType.LOCAL -> R.string.badge_local
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(backgroundColor)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(labelRes),
            maxLines = 1,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            overflow = TextOverflow.Visible
        )
    }
}

@Composable
private fun AppItemComponent(
    appData: AppData,
    badgeType: AppBadgeType,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp)
    ) {
        ArrowPreference(
            title = appData.label.ifEmpty { appData.packageName.orEmpty() },
            summary = appData.packageName.orEmpty(),
            endActions = {
                Row(
                    horizontalArrangement = Arrangement.Absolute.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppTypeBadge(badgeType = badgeType)
                }
            },
            startAction = {
                Box(Modifier.padding(end = 8.dp)) {
                    val iconBitmap = appData.icon?.asImageBitmap()
                    if (iconBitmap != null) {
                        Icon(
                            painter = BitmapPainter(iconBitmap),
                            contentDescription = appData.label,
                            tint = Color.Unspecified,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colorScheme.surfaceContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Music,
                                contentDescription = appData.label,
                                tint = colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            },
            onClick = onClick,
        )
    }
}

@Composable
private fun AppDetailsDialog(
    show: Boolean,
    appData: AppData,
    hasAudioPermission: Boolean,
    authorizedFolderCount: Int,
    onRequestAudioPermission: () -> Unit,
    onSelectLyricsFolder: () -> Unit,
    onClearLyricsFolders: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val isExternalLocal = SupportedApps.isExternal(appData.packageName)

    WindowDialog(
        show = show,
        onDismissRequest = onDismiss
    ) {
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val iconBitmap = appData.icon?.asImageBitmap()
            if (iconBitmap != null) {
                Icon(
                    painter = BitmapPainter(iconBitmap),
                    contentDescription = appData.label,
                    tint = Color.Unspecified,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .padding(bottom = 6.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colorScheme.surfaceContainer)
                        .padding(bottom = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = MiuixIcons.Music,
                        contentDescription = appData.label,
                        tint = colorScheme.primary,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }

            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 3.dp),
                text = appData.label.ifEmpty { appData.packageName.orEmpty() },
                fontSize = textStyles.title4.fontSize,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                color = DialogDefaults.titleColor(),
            )

            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                text = appData.packageName.orEmpty(),
                fontSize = textStyles.body1.fontSize,
                textAlign = TextAlign.Center,
                color = DialogDefaults.summaryColor(),
            )

            Text(
                modifier = Modifier.fillMaxWidth(),
                text = stringResource(
                    R.string.current_version,
                    appData.versionName.orEmpty(),
                    appData.versionCode
                ),
                fontSize = textStyles.body1.fontSize,
                textAlign = TextAlign.Center,
                color = DialogDefaults.summaryColor(),
            )
        }

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(colorScheme.tertiaryContainer)
        ) {
            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                text = stringResource(
                    R.string.instructions_for_use,
                    if (appData is ApiAppData) {
                        stringResource(R.string.support_api)
                    } else {
                        stringResource(SupportApps.sPackageLabelRes[appData.packageName] ?: R.string.unknown)
                    }
                ),
                fontSize = textStyles.body1.fontSize,
                color = colorScheme.onTertiaryContainer,
            )
        }

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp)
        )

        if (isExternalLocal) {
            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                text = stringResource(
                    R.string.local_status_summary,
                    stringResource(if (hasAudioPermission) R.string.local_status_yes else R.string.local_status_no),
                    authorizedFolderCount,
                ),
                fontSize = textStyles.body2.fontSize,
                textAlign = TextAlign.Center,
                color = DialogDefaults.summaryColor(),
            )
            Row(horizontalArrangement = Arrangement.Absolute.SpaceBetween) {
                TextButton(
                    text = stringResource(R.string.local_audio_permission),
                    onClick = onRequestAudioPermission,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                TextButton(
                    text = stringResource(R.string.local_select_folder),
                    onClick = onSelectLyricsFolder,
                    modifier = Modifier.weight(1f),
                )
            }
            if (authorizedFolderCount > 0) {
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                )
                TextButton(
                    text = stringResource(R.string.local_clear_folders, authorizedFolderCount),
                    onClick = onClearLyricsFolders,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
            )
        }

        Row(horizontalArrangement = Arrangement.Absolute.SpaceBetween) {
            TextButton(
                text = stringResource(android.R.string.cancel),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.Reject)
                    onDismiss()
                },
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(20.dp))
            TextButton(
                text = stringResource(android.R.string.ok),
                onClick = {
                    val pkgName = appData.packageName.orEmpty()
                    try {
                        val intent = context.packageManager.getLaunchIntentForPackage(pkgName)
                        if (intent != null) {
                            context.startActivity(intent)
                        } else {
                            Toast.makeText(context, R.string.no_activity, Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Throwable) {
                        // 原因必须留痕：getLaunchIntentForPackage / startActivity 抛错的
                        // 原因（包不存在、权限、Activity 未导出）各不相同，Toast 无法区分
                        Log.w("HomeLayout", "Failed to launch app $pkgName", e)
                        Toast.makeText(context, R.string.no_activity, Toast.LENGTH_SHORT).show()
                    }

                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    onDismiss()
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary()
            )
        }
    }
}
