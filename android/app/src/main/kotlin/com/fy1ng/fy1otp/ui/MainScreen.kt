package com.fy1ng.fy1otp.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.DynamicFeed
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Done
import androidx.compose.material.icons.outlined.DynamicFeed
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fy1ng.fy1otp.alerts.FloatingIslandOverlayController
import com.fy1ng.fy1otp.alerts.LiveUpdateSupportStatus
import com.fy1ng.fy1otp.core.ConnectionHealthState
import com.fy1ng.fy1otp.core.EndpointPolicy
import com.fy1ng.fy1otp.core.EndpointValidationResult
import com.fy1ng.fy1otp.core.ImapWorkerState
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAccountStatus
import com.fy1ng.fy1otp.core.LocalImapAuthType
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.NotificationRedactionKind
import com.fy1ng.fy1otp.core.RelayActivityItem
import com.fy1ng.fy1otp.core.RelayEventStatus
import com.fy1ng.fy1otp.core.RomGuide
import com.fy1ng.fy1otp.core.ServerSyncConnectionState
import com.fy1ng.fy1otp.imap.CoexistenceDecision
import com.fy1ng.fy1otp.imap.CoexistenceStatus
import com.fy1ng.fy1otp.imap.ImapProviderPreset
import com.fy1ng.fy1otp.imap.ImapProviderPresets
import com.fy1ng.fy1otp.ui.scanner.QrScannerSheet
import com.fy1ng.fy1otp.ui.theme.Fy1OtpBrandLogo
import com.fy1ng.fy1otp.ui.theme.LinearCard
import com.fy1ng.fy1otp.ui.theme.LocalFy1OtpPalette
import com.fy1ng.fy1otp.ui.theme.PillTone
import com.fy1ng.fy1otp.ui.theme.PrimaryActionButton
import com.fy1ng.fy1otp.ui.theme.SecondaryActionButton
import com.fy1ng.fy1otp.ui.theme.StatusPill
import com.fy1ng.fy1otp.ui.theme.TabularMonoStyle
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val TimeDisplayFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

@Composable
fun MainScreen(
    viewModel: MainViewModel,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val p = LocalFy1OtpPalette.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val smsPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onSmsPermissionResult(granted)
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissions()
    }

    // Re-check permissions, Live Updates capability, overlay grant, and FGS channel status on resume.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val statusScroll = rememberScrollState()
    val emailScroll = rememberScrollState()
    val activityScroll = rememberScrollState()
    val settingsScroll = rememberScrollState()

    val onOpenExternalUrl: (String) -> Unit = { url ->
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            viewModel.showInfoNotice("未能自动打开系统浏览器，请点击「复制链接」后手动访问")
        }
    }

    val onRequestSmsPermission = { smsPermLauncher.launch(Manifest.permission.RECEIVE_SMS) }
    val onRequestNotificationPermission = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val onRequestIgnoreBattery: () -> Unit = {
        RomGuide.openBatteryOptimizationSettings(context)
    }
    val onOpenOemAutostart = {
        val direct = RomGuide.openOemSettingsOrAppDetails(
            context,
            state.romGuide.autostartTargets,
        )
        if (!direct) {
            viewModel.showInfoNotice("已直达 Fy1OTP 应用信息页, 请在「权限 / 耗电管理」中开启自启动")
        }
    }
    val onOpenOemBackgroundPower = {
        val direct = RomGuide.openOemSettingsOrAppDetails(
            context,
            state.romGuide.backgroundPowerTargets,
        )
        if (!direct) {
            viewModel.showInfoNotice("已直达 Fy1OTP 应用信息页, 请在「电量 / 耗电管理」中选择允许后台高耗电或无限制")
        }
    }
    val onOpenAppDetails = {
        RomGuide.openAppDetailsSettings(context)
        Unit
    }
    val onOpenPromotedNotificationSettings = {
        RomGuide.openPromotedNotificationSettings(context)
        Unit
    }
    val onOpenOverlayPermissionSettings = {
        RomGuide.openOverlayPermissionSettings(context)
        Unit
    }

    Scaffold(
        containerColor = p.bg,
        contentColor = p.ink,
        topBar = {
            TopHeaderBar()
        },
        bottomBar = {
            BottomTabNavigation(
                activeTab = state.activeTab,
                onSelectTab = viewModel::selectTab,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            val hasBanners = state.keystoreError != null ||
                state.runtimeState.fgsRestrictedNotice != null ||
                state.notice != null
            if (hasBanners) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.keystoreError?.let { ksErr ->
                        NoticeBanner(
                            tone = BannerTone.ERROR,
                            text = ksErr,
                            onDismiss = null,
                        )
                    }

                    state.runtimeState.fgsRestrictedNotice?.let { fgsMsg ->
                        NoticeBanner(
                            tone = BannerTone.WARN,
                            text = fgsMsg,
                            onDismiss = null,
                        )
                    }

                    state.notice?.let { banner ->
                        NoticeBanner(
                            tone = banner.tone,
                            text = banner.text,
                            onDismiss = viewModel::dismissNotice,
                        )
                    }
                }
            }

            AnimatedContent(
                targetState = state.activeTab,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                transitionSpec = {
                    val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                    val enter = slideInHorizontally(
                        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                    ) { fullWidth ->
                        dir * (fullWidth / 14).coerceIn(24, 64)
                    } + fadeIn(animationSpec = tween(durationMillis = 200))
                    val exit = slideOutHorizontally(
                        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                    ) { fullWidth ->
                        -dir * (fullWidth / 16).coerceIn(18, 52)
                    } + fadeOut(animationSpec = tween(durationMillis = 150))
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                },
                label = "main_tab_transition",
            ) { targetTab ->
                val scrollState = when (targetTab) {
                    NavTab.STATUS -> statusScroll
                    NavTab.EMAIL -> emailScroll
                    NavTab.ACTIVITY -> activityScroll
                    NavTab.SETTINGS -> settingsScroll
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (targetTab) {
                        NavTab.STATUS -> StatusTabContent(
                            state = state,
                            onCopyOtp = viewModel::copyActiveOtp,
                            onMarkOtpRead = viewModel::markActiveOtpRead,
                            onToggleMonitoring = { want ->
                                viewModel.setMonitoringEnabled(
                                    enabled = want,
                                    onNeedSmsPermission = onRequestSmsPermission,
                                )
                            },
                            onRequestSmsPermission = onRequestSmsPermission,
                            onRequestNotificationPermission = onRequestNotificationPermission,
                            onRequestIgnoreBattery = onRequestIgnoreBattery,
                            onOpenOemAutostart = onOpenOemAutostart,
                            onOpenOemBackgroundPower = onOpenOemBackgroundPower,
                            onToggleAutostartConfirmed = viewModel::setOemAutostartConfirmed,
                            onTogglePowerConfirmed = viewModel::setOemPowerUnrestrictedConfirmed,
                            onToggleRecentsLockConfirmed = viewModel::setRecentsLockConfirmed,
                            onToggleNotificationFallback = viewModel::setNotificationFallbackEnabled,
                            onOpenNotificationListenerSettings = {
                                if (!RomGuide.openNotificationListenerSettings(context)) {
                                    viewModel.showInfoNotice("请在系统设置中搜索「通知使用权」并为 Fy1OTP 开启授权")
                                }
                            },
                            onOpenEnhancedNotificationsSettings = {
                                val openedDirect = RomGuide.openEnhancedNotificationsOrSettings(context)
                                if (!openedDirect) {
                                    viewModel.showInfoNotice("当前系统隐藏了增强型通知入口, 已为你打开系统通知设置; 建议使用上方 Shizuku 或电脑 ADB 单应用授权")
                                }
                            },
                            onRefreshNotificationBinding = viewModel::refreshNotificationListenerBinding,
                            onDismissRedactionAlert = viewModel::dismissNotificationRedactionAlert,
                            onCopiedNotice = { msg -> viewModel.showInfoNotice(msg) },
                            onOpenAppDetails = onOpenAppDetails,
                            onOpenQrScanner = { viewModel.openQrScanner(true) },
                            onGoEmailTab = { viewModel.selectTab(NavTab.EMAIL) },
                            onGoSettingsTab = { viewModel.selectTab(NavTab.SETTINGS) },
                            onTestConnection = viewModel::testCurrentConnection,
                            onRefreshAll = viewModel::refreshAllNow,
                        )

                        NavTab.EMAIL -> EmailTabContent(
                            state = state,
                            onCoexistenceModeSelect = viewModel::setLocalImapCoexistenceMode,
                            onRefreshAll = viewModel::refreshAllNow,
                            onAddLocalImap = viewModel::openAddLocalImapDialog,
                            onOpenAccountSyncScanner = { viewModel.openAccountSyncScanner(true) },
                            onOpenAccountSyncPaste = { viewModel.openAccountSyncPasteDialog(true) },
                            onEditLocalImap = { acc -> viewModel.openEditLocalImapDialog(acc, startOAuthImmediately = false) },
                            onReauthorizeLocalImap = { acc -> viewModel.openEditLocalImapDialog(acc, startOAuthImmediately = true) },
                            onToggleLocalImapEnabled = viewModel::toggleLocalImapAccountEnabled,
                            onTestLocalImap = viewModel::testExistingLocalImapAccount,
                            onRetryLocalImap = viewModel::retryLocalImapAccount,
                            onRequestDeleteLocalImap = viewModel::requestDeleteLocalImapAccount,
                        )

                        NavTab.ACTIVITY -> ActivityTabContent(
                            recentActivity = state.recentActivity,
                            onClearActivity = viewModel::clearRecentActivity,
                        )

                        NavTab.SETTINGS -> SettingsTabContent(
                            state = state,
                            onOpenQrScanner = { viewModel.openQrScanner(true) },
                            onOpenPasteDialog = { viewModel.openPastePairDialog(true) },
                            onTestConnection = viewModel::testCurrentConnection,
                            onRequestUnpair = { viewModel.openUnpairConfirm(true) },
                            onScanLan = { viewModel.scanLanServers(silent = false) },
                            onSelectDiscovered = viewModel::selectDiscoveredServer,
                            onDraftUrlChange = viewModel::updateDraftServerUrl,
                            onDraftTokenChange = viewModel::updateDraftBearerToken,
                            onSaveManual = viewModel::saveManualConnection,
                            onReversePushToggle = viewModel::setReversePushEnabled,
                            onAutoCopyEmailOtpToggle = viewModel::setAutoCopyEmailOtpToClipboard,
                            onLockScreenMaskToggle = viewModel::setLockScreenMaskCode,
                            onNativeLiveUpdatesToggle = viewModel::setNativeLiveUpdatesEnabled,
                            onOpenPromotedSettings = onOpenPromotedNotificationSettings,
                            onFloatingIslandToggle = viewModel::setFloatingIslandEnabled,
                            onOpenOverlaySettings = onOpenOverlayPermissionSettings,
                            onFloatingIslandOffsetChange = viewModel::setFloatingIslandOffsetDp,
                            onPreviewOtpAlert = viewModel::previewOtpAlert,
                            onRequestSmsPermission = onRequestSmsPermission,
                            onRequestNotificationPermission = onRequestNotificationPermission,
                            onRequestIgnoreBattery = onRequestIgnoreBattery,
                            onOpenOemAutostart = onOpenOemAutostart,
                            onOpenOemBackgroundPower = onOpenOemBackgroundPower,
                            onToggleAutostartConfirmed = viewModel::setOemAutostartConfirmed,
                            onTogglePowerConfirmed = viewModel::setOemPowerUnrestrictedConfirmed,
                            onToggleRecentsLockConfirmed = viewModel::setRecentsLockConfirmed,
                            onOpenAppDetails = onOpenAppDetails,
                            onRedactedToggle = viewModel::setRedactedMode,
                            onScreenOffKeepaliveToggle = viewModel::setScreenOffKeepaliveEnabled,
                            onExcludeFromRecentsToggle = viewModel::setExcludeFromRecents,
                            onOpenFgsChannelSettings = viewModel::openFgsChannelSettings,
                            onSaveDeviceName = viewModel::setDeviceName,
                            onSendTestPush = viewModel::sendConnectivityTestOtp,
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }

    if (state.qrScannerOpen) {
        QrScannerSheet(
            onDismiss = { viewModel.openQrScanner(false) },
            onQrDetected = viewModel::pairWithQrPayload,
            onSwitchToPaste = {
                viewModel.openQrScanner(false)
                viewModel.openPastePairDialog(true)
            },
        )
    }

    if (state.pastePairDialogOpen) {
        PastePairingPayloadDialog(
            onDismiss = { viewModel.openPastePairDialog(false) },
            onConfirm = viewModel::pairWithQrPayload,
        )
    }

    if (state.accountSyncScannerOpen) {
        QrScannerSheet(
            onDismiss = { viewModel.openAccountSyncScanner(false) },
            onQrDetected = viewModel::claimAccountSyncFromQr,
            onSwitchToPaste = {
                viewModel.openAccountSyncScanner(false)
                viewModel.openAccountSyncPasteDialog(true)
            },
            title = "扫描电脑邮箱同步码",
            subtitle = "在电脑端「邮箱监听 -> 同步到手机」生成 90 秒一次性加密码",
            pasteButtonText = "无法扫码？改为粘贴电脑同步文本",
            permissionRationale = "相机仅在当前扫码窗口开启期间离线识别同步二维码，不拍照、不上传任何画面；您也可以直接粘贴电脑同步文本完成导入。",
            cameraUnavailableHint = "当前设备未检测到可用后置摄像头，请点击下方改为粘贴电脑同步文本",
        )
    }

    if (state.accountSyncPasteDialogOpen) {
        PasteAccountSyncPayloadDialog(
            onDismiss = { viewModel.openAccountSyncPasteDialog(false) },
            onConfirm = viewModel::claimAccountSyncFromQr,
        )
    }

    state.accountSyncPreview?.let { entries ->
        AccountSyncImportDialog(
            entries = entries,
            errorNotice = state.accountSyncErrorNotice,
            onSetDecision = viewModel::setAccountSyncEntryDecision,
            onApplyBatchConflicts = viewModel::applyAccountSyncBatchConflicts,
            onConfirmImport = viewModel::confirmAccountSyncImport,
            onDismiss = viewModel::dismissAccountSyncImport,
        )
    }

    if (state.unpairConfirmOpen) {
        AlertDialog(
            onDismissRequest = { viewModel.openUnpairConfirm(false) },
            containerColor = p.surface,
            titleContentColor = p.ink,
            textContentColor = p.inkMuted,
            title = { Text("解除服务端绑定?") },
            text = {
                Text("解除后将立即停止短信转发与双向同步、取消在途请求并清空本地硬件加密存储中的服务端凭据（已配置的本机直连邮箱会保留）.")
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmUnpairServer) {
                    Text("确认解除", color = p.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.openUnpairConfirm(false) }) {
                    Text("取消", color = p.inkMuted)
                }
            },
        )
    }

    state.localImapEditor?.let { editor ->
        EmailAccountWizardDialog(
            editor = editor,
            onDismiss = viewModel::dismissLocalImapDialog,
            onBackToProviders = viewModel::backToEmailProviderSelection,
            onSelectPreset = viewModel::selectImapProviderPreset,
            onUpdate = viewModel::updateLocalImapEditor,
            onStartMicrosoftOAuth = viewModel::startMicrosoftOAuthDeviceCode,
            onOpenExternalUrl = onOpenExternalUrl,
            onCopiedNotice = viewModel::showInfoNotice,
            onTestConnection = viewModel::testLocalImapDraftConnection,
            onSave = viewModel::saveLocalImapDraft,
        )
    }

    state.deleteLocalImapConfirm?.let { target ->
        AlertDialog(
            onDismissRequest = { viewModel.requestDeleteLocalImapAccount(null) },
            containerColor = p.surface,
            titleContentColor = p.ink,
            textContentColor = p.inkMuted,
            title = { Text("删除本机邮箱?") },
            text = {
                Text("将停止监听 ${target.email} 并从硬件加密存储中移除该账号的授权码配置.")
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmDeleteLocalImapAccount) {
                    Text("确认删除", color = p.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.requestDeleteLocalImapAccount(null) }) {
                    Text("取消", color = p.inkMuted)
                }
            },
        )
    }
}

@Composable
private fun TopHeaderBar() {
    val p = LocalFy1OtpPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(p.surface)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Fy1OtpBrandLogo(size = 32.dp)
            Column {
                Text(
                    text = "Fy1OTP",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                Text(
                    text = "验证码实时接力与提醒",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                )
            }
        }
        HorizontalDivider(thickness = 1.dp, color = p.border)
    }
}

private data class BottomNavSpec(
    val tab: NavTab,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val label: String,
)

@Composable
private fun BottomTabNavigation(
    activeTab: NavTab,
    onSelectTab: (NavTab) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val items = remember {
        listOf(
            BottomNavSpec(NavTab.STATUS, Icons.Filled.Shield, Icons.Outlined.Shield, NavTab.STATUS.label),
            BottomNavSpec(NavTab.EMAIL, Icons.Filled.Email, Icons.Outlined.Email, NavTab.EMAIL.label),
            BottomNavSpec(NavTab.ACTIVITY, Icons.Filled.DynamicFeed, Icons.Outlined.DynamicFeed, NavTab.ACTIVITY.label),
            BottomNavSpec(NavTab.SETTINGS, Icons.Filled.Settings, Icons.Outlined.Settings, NavTab.SETTINGS.label),
        )
    }
    Column(modifier = Modifier.background(p.surface)) {
        HorizontalDivider(thickness = 1.dp, color = p.border)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            val gap = 4.dp
            val slotWidth = ((maxWidth - gap * (items.size - 1)) / items.size.toFloat()).coerceAtLeast(0.dp)
            val tabHeight = 54.dp
            val activeIndex = items.indexOfFirst { it.tab == activeTab }.coerceAtLeast(0)
            val sliderOffsetX by animateDpAsState(
                targetValue = (slotWidth + gap) * activeIndex,
                animationSpec = spring(
                    dampingRatio = 0.86f,
                    stiffness = Spring.StiffnessMedium,
                ),
                label = "bottom_nav_slider_offset",
            )

            Box(
                modifier = Modifier
                    .offset(x = sliderOffsetX)
                    .width(slotWidth)
                    .height(tabHeight)
                    .clip(RoundedCornerShape(12.dp))
                    .background(p.accentSoft)
                    .border(1.dp, Color(0xFFBAE6FD), RoundedCornerShape(12.dp)),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                for (item in items) {
                    val selected = activeTab == item.tab
                    val iconColor by animateColorAsState(
                        targetValue = if (selected) p.accentStrong else p.inkFaint,
                        animationSpec = tween(durationMillis = 180),
                        label = "nav_icon_color",
                    )
                    val labelColor by animateColorAsState(
                        targetValue = if (selected) p.accent else p.inkFaint,
                        animationSpec = tween(durationMillis = 180),
                        label = "nav_label_color",
                    )
                    val iconScale by animateFloatAsState(
                        targetValue = if (selected) 1.06f else 1.0f,
                        animationSpec = spring(
                            dampingRatio = 0.72f,
                            stiffness = Spring.StiffnessMedium,
                        ),
                        label = "nav_icon_scale",
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(tabHeight)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Tab) { onSelectTab(item.tab) }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                            contentDescription = item.label,
                            tint = iconColor,
                            modifier = Modifier
                                .size(22.dp)
                                .scale(iconScale),
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 11.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = labelColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun NoticeBanner(
    tone: BannerTone,
    text: String,
    onDismiss: (() -> Unit)?,
) {
    val p = LocalFy1OtpPalette.current
    val (bg, fg, border) = when (tone) {
        BannerTone.INFO -> Triple(p.accentSoft, p.accent, p.accentBorder)
        BannerTone.SUCCESS -> Triple(p.successBg, p.success, p.successBorder)
        BannerTone.WARN -> Triple(p.warnBg, p.warn, p.warnBorder)
        BannerTone.ERROR -> Triple(p.dangerBg, p.danger, p.dangerBorder)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(9.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        if (onDismiss != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = "关闭",
                color = fg,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun LiveIncomingOtpsCard(
    otps: List<IncomingOtp>,
    copiedOtpFeedbackId: String?,
    refreshingAll: Boolean,
    onRefreshAll: () -> Unit,
    onCopyOtp: (IncomingOtp) -> Unit,
    onMarkRead: (String) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    var nowElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    // Tick every 1s ONLY while at least one live OTP is present (zero idle recompositions).
    LaunchedEffect(otps.isNotEmpty()) {
        if (!otps.isNotEmpty()) return@LaunchedEffect
        while (true) {
            nowElapsedMs = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }

    LinearCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "实时验证码",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                StatusPill(text = "${otps.size} 条有效", tone = PillTone.ACCENT)
            }
            OutlinedButton(
                onClick = onRefreshAll,
                enabled = !refreshingAll,
                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, p.borderStrong),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = p.surface,
                    contentColor = p.ink,
                ),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (refreshingAll) "刷新中…" else "一键刷新",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (otp in otps) {
                val remainingMs = (otp.expiresAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
                val (sourceLabel, sourceTone) = when {
                    otp.simulated -> "模拟" to PillTone.WARN
                    otp.source == IncomingOtpSource.LOCAL_IMAP -> "本机邮箱" to PillTone.ACCENT
                    otp.channel.equals("email", ignoreCase = true) -> "邮件" to PillTone.ACCENT
                    else -> "短信" to PillTone.NEUTRAL
                }
                val issuerText = otp.issuer.trim()
                    .ifEmpty { otp.sourceLabel.trim() }
                    .ifEmpty { "验证码" }
                val isJustCopied = copiedOtpFeedbackId == otp.id

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(p.surfaceSubtle)
                        .border(1.dp, p.border, RoundedCornerShape(9.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            StatusPill(text = sourceLabel, tone = sourceTone)
                            Text(
                                text = issuerText,
                                style = MaterialTheme.typography.titleSmall,
                                color = p.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (otp.fromSpam) {
                                StatusPill(text = "垃圾箱", tone = PillTone.WARN)
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = FloatingIslandOverlayController.formatCountdownMmSs(remainingMs),
                            style = TabularMonoStyle.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.5.sp,
                            ),
                            color = if (remainingMs <= 30_000L) p.warn else p.accent,
                            maxLines = 1,
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = otp.code,
                            style = TabularMonoStyle.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 24.sp,
                                lineHeight = 30.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.5.sp,
                                fontFeatureSettings = "tnum",
                            ),
                            color = p.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Button(
                                onClick = { onCopyOtp(otp) },
                                modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (isJustCopied) p.success else p.primaryBg,
                                    contentColor = p.primaryFg,
                                ),
                            ) {
                                Icon(
                                    imageVector = if (isJustCopied) Icons.Outlined.Done else Icons.Outlined.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (isJustCopied) "已复制" else "复制",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            OutlinedButton(
                                onClick = { onMarkRead(otp.id) },
                                modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, p.borderStrong),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = p.surface,
                                    contentColor = p.inkMuted,
                                ),
                            ) {
                                Text(
                                    text = "已读",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resolveReverseSyncPill(
    paired: Boolean,
    reversePushEnabled: Boolean,
    syncState: ServerSyncConnectionState,
): Pair<String, PillTone> {
    if (!paired) return "未配对" to PillTone.NEUTRAL
    if (!reversePushEnabled) return "已关闭" to PillTone.NEUTRAL
    return when (syncState) {
        ServerSyncConnectionState.CONNECTED -> "已连接" to PillTone.SUCCESS
        ServerSyncConnectionState.CONNECTING -> "连接中" to PillTone.ACCENT
        ServerSyncConnectionState.AUTH_ERROR -> "鉴权失败" to PillTone.DANGER
        ServerSyncConnectionState.DISCONNECTED -> "重连中" to PillTone.WARN
    }
}

private fun resolveLocalImapSummaryPill(
    accounts: List<LocalImapAccountConfig>,
    statuses: Map<String, LocalImapAccountStatus>,
    coexistenceStatus: CoexistenceStatus,
): Pair<String, PillTone> {
    val enabled = accounts.filter { it.enabled }
    if (enabled.isEmpty()) return "已停用" to PillTone.NEUTRAL
    val anyAuthErr = enabled.any { statuses[it.id]?.state == ImapWorkerState.AUTH_ERROR }
    if (anyAuthErr) return "鉴权失败" to PillTone.DANGER
    return when (coexistenceStatus.decision) {
        CoexistenceDecision.RUNNING_STANDALONE -> "独立接管中" to PillTone.SUCCESS
        CoexistenceDecision.RUNNING_FAILOVER -> "已自动接管" to PillTone.WARN
        CoexistenceDecision.PAUSED_BY_SERVER -> "已自动避让电脑端" to PillTone.ACCENT
        CoexistenceDecision.DISABLED_SERVER_ONLY -> "仅服务端同步" to PillTone.NEUTRAL
        CoexistenceDecision.RUNNING_ALWAYS_LOCAL -> {
            val anyLive = enabled.any {
                val st = statuses[it.id]?.state
                st == ImapWorkerState.IDLE || st == ImapWorkerState.POLLING
            }
            if (anyLive) "运行中" to PillTone.SUCCESS else "连接中" to PillTone.ACCENT
        }
    }
}

private fun resolveSingleImapStatusPill(
    account: LocalImapAccountConfig,
    status: LocalImapAccountStatus?,
): Pair<String, PillTone> {
    if (!account.enabled) return "已停用" to PillTone.NEUTRAL
    return when (status?.state) {
        ImapWorkerState.IDLE -> "实时推送 (IDLE)" to PillTone.SUCCESS
        ImapWorkerState.POLLING -> "轮询中" to PillTone.SUCCESS
        ImapWorkerState.PAUSED_BY_SERVER -> "已自动避让电脑端" to PillTone.ACCENT
        ImapWorkerState.AUTH_ERROR -> "鉴权失败" to PillTone.DANGER
        ImapWorkerState.RECONNECTING -> "重连中" to PillTone.WARN
        ImapWorkerState.CONNECTING -> "连接中" to PillTone.ACCENT
        ImapWorkerState.DISABLED, null -> "待连接" to PillTone.NEUTRAL
    }
}

@Composable
private fun StatusTabContent(
    state: MainUiState,
    onCopyOtp: (IncomingOtp) -> Unit,
    onMarkOtpRead: (String) -> Unit,
    onToggleMonitoring: (Boolean) -> Unit,
    onRequestSmsPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    onOpenOemAutostart: () -> Unit,
    onOpenOemBackgroundPower: () -> Unit,
    onToggleAutostartConfirmed: (Boolean) -> Unit,
    onTogglePowerConfirmed: (Boolean) -> Unit,
    onToggleRecentsLockConfirmed: (Boolean) -> Unit,
    onToggleNotificationFallback: (Boolean) -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onOpenEnhancedNotificationsSettings: () -> Unit,
    onRefreshNotificationBinding: () -> Unit,
    onDismissRedactionAlert: () -> Unit,
    onCopiedNotice: (String) -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onGoEmailTab: () -> Unit,
    onGoSettingsTab: () -> Unit,
    onTestConnection: () -> Unit,
    onRefreshAll: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val cred = state.pairedCredentials
    val smsGranted = state.permissions.receiveSmsGranted
    val fallbackReady = state.preferences.notificationFallbackEnabled && state.permissions.notificationListenerGranted
    val captureReady = smsGranted || fallbackReady
    val effectiveListening = cred != null && captureReady && state.preferences.monitoringEnabled && state.keystoreError == null

    val (pillText, pillTone) = when {
        state.keystoreError != null -> "密钥库待恢复" to PillTone.DANGER
        cred == null -> "未配对" to PillTone.NEUTRAL
        !captureReady -> "待授予短信权限" to PillTone.WARN
        !state.preferences.monitoringEnabled -> "已暂停" to PillTone.NEUTRAL
        state.runtimeState.health == ConnectionHealthState.AUTH_ERROR -> "鉴权失败" to PillTone.DANGER
        state.runtimeState.health == ConnectionHealthState.DEGRADED_RETRYING -> "重试排队中" to PillTone.WARN
        else -> "实时监听中" to PillTone.SUCCESS
    }

    // 0. Live Incoming OTPs Card (strictly RAM-only, shown whenever activeOtps is non-empty)
    if (state.activeOtps.isNotEmpty()) {
        LiveIncomingOtpsCard(
            otps = state.activeOtps,
            copiedOtpFeedbackId = state.copiedOtpFeedbackId,
            refreshingAll = state.refreshingAll,
            onRefreshAll = onRefreshAll,
            onCopyOtp = onCopyOtp,
            onMarkRead = onMarkOtpRead,
        )
    }

    // 1. Primary Task & Master Control Card
    LinearCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "短信实时转发",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.ink,
                    )
                    StatusPill(text = pillText, tone = pillTone)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.runtimeState.statusSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = effectiveListening,
                onCheckedChange = onToggleMonitoring,
                colors = fy1SwitchColors(),
            )
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricTile(
                label = "本次已送达",
                value = "${state.runtimeState.deliveredCountSession} 条",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "内存待重试",
                value = "${state.runtimeState.pendingQueueCount} 条",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "传输模式",
                value = if (state.preferences.redactedMode) "本地脱敏" else "含摘要原文",
                modifier = Modifier.weight(1f),
            )
        }

        // Compact live status strip for Reverse Sync & Local Direct IMAP (shown only when configured)
        val hasLocalImap = state.localImapAccounts.isNotEmpty()
        if (cred != null || hasLocalImap) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.surfaceSubtle)
                    .border(1.dp, p.border, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (cred != null) {
                    val (syncLabel, syncTone) = resolveReverseSyncPill(
                        paired = true,
                        reversePushEnabled = state.preferences.reversePushEnabled,
                        syncState = state.serverSyncState,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "双向同步（接收电脑端推送）",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkMuted,
                        )
                        StatusPill(text = syncLabel, tone = syncTone)
                    }
                }
                if (hasLocalImap) {
                    val (imapLabel, imapTone) = resolveLocalImapSummaryPill(
                        accounts = state.localImapAccounts,
                        statuses = state.localImapStatuses,
                        coexistenceStatus = state.coexistenceStatus,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(role = Role.Button, onClick = onGoEmailTab)
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "本机直连邮箱 (${state.localImapAccounts.count { it.enabled }}/${state.localImapAccounts.size})",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkMuted,
                        )
                        StatusPill(text = imapLabel, tone = imapTone)
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        when {
            cred == null || state.keystoreError != null -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PrimaryActionButton(
                            text = if (state.pairingBusy) "配对中…" else "扫码配对",
                            icon = Icons.Outlined.QrCodeScanner,
                            enabled = !state.pairingBusy,
                            onClick = onOpenQrScanner,
                            modifier = Modifier.weight(1.1f),
                        )
                        SecondaryActionButton(
                            text = "局域网 / 手动",
                            onClick = onGoSettingsTab,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (hasLocalImap) {
                        SecondaryActionButton(
                            text = if (state.refreshingAll) "刷新中…" else "一键刷新",
                            icon = Icons.Outlined.Refresh,
                            enabled = !state.refreshingAll,
                            onClick = onRefreshAll,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            !captureReady -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryActionButton(
                        text = "授予短信广播接收权限",
                        icon = Icons.Outlined.Shield,
                        onClick = onRequestSmsPermission,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SecondaryActionButton(
                        text = if (state.refreshingAll) "刷新中…" else "一键刷新",
                        icon = Icons.Outlined.Refresh,
                        enabled = !state.refreshingAll,
                        onClick = onRefreshAll,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            else -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SecondaryActionButton(
                        text = if (state.refreshingAll) "刷新中…" else "一键刷新",
                        icon = Icons.Outlined.Refresh,
                        enabled = !state.refreshingAll,
                        onClick = onRefreshAll,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryActionButton(
                        text = if (state.testConnectionBusy) "检测中…" else "测试连接",
                        icon = Icons.Outlined.NetworkCheck,
                        enabled = !state.testConnectionBusy,
                        onClick = onTestConnection,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    // 2. Permissions & Interactive OEM Keep-Alive Checklist Card
    // Shown on Home ONLY while incomplete; once 6/6 ready, moves cleanly into Settings tab.
    if (!state.isKeepAliveReady) {
        PermissionsAndRomCard(
            permissions = state.permissions,
            preferences = state.preferences,
            romGuide = state.romGuide,
            onRequestSmsPermission = onRequestSmsPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
            onRequestIgnoreBattery = onRequestIgnoreBattery,
            onOpenOemAutostart = onOpenOemAutostart,
            onOpenOemBackgroundPower = onOpenOemBackgroundPower,
            onToggleAutostartConfirmed = onToggleAutostartConfirmed,
            onTogglePowerConfirmed = onTogglePowerConfirmed,
            onToggleRecentsLockConfirmed = onToggleRecentsLockConfirmed,
            onOpenAppDetails = onOpenAppDetails,
        )
    }

    // 3. Optional System SMS Notification Fallback Card (for OriginOS Smart Messaging / 5G Messaging / RCS)
    NotificationFallbackCard(
        enabled = state.preferences.notificationFallbackEnabled,
        listenerGranted = state.permissions.notificationListenerGranted,
        redactionAlert = state.runtimeState.notificationRedactionAlert,
        onToggleEnabled = onToggleNotificationFallback,
        onOpenListenerSettings = onOpenNotificationListenerSettings,
        onOpenAppDetails = onOpenAppDetails,
        onOpenEnhancedSettings = onOpenEnhancedNotificationsSettings,
        onRefreshBinding = onRefreshNotificationBinding,
        onDismissAlert = onDismissRedactionAlert,
        onCopiedNotice = onCopiedNotice,
    )
}

@Composable
private fun ActivityTabContent(
    recentActivity: List<RelayActivityItem>,
    onClearActivity: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    LinearCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "内存转发动态",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                StatusPill(text = "零落盘", tone = PillTone.ACCENT)
            }
            if (recentActivity.isNotEmpty()) {
                TextButton(
                    onClick = onClearActivity,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteSweep,
                        contentDescription = null,
                        tint = p.inkMuted,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("清空", color = p.inkMuted, style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        if (recentActivity.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(p.surfaceSubtle)
                    .border(1.dp, p.border, RoundedCornerShape(9.dp))
                    .padding(horizontal = 16.dp, vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "暂无短信触发记录",
                        style = MaterialTheme.typography.titleSmall,
                        color = p.ink,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "收到验证码短信后将自动提取并推送到电脑端; 普通聊天、快递取件码与优惠短信会在本地自动忽略, 不会上传.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (item in recentActivity) {
                    ActivityEventRow(item = item)
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val p = LocalFy1OtpPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(p.surfaceSubtle)
            .border(1.dp, p.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = p.inkFaint,
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
            color = p.ink,
            maxLines = 1,
        )
    }
}

@Composable
private fun PermissionsAndRomCard(
    permissions: SystemPermissionSnapshot,
    preferences: com.fy1ng.fy1otp.core.AppPreferences,
    romGuide: com.fy1ng.fy1otp.core.RomTroubleshootingGuide,
    onRequestSmsPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    onOpenOemAutostart: () -> Unit,
    onOpenOemBackgroundPower: () -> Unit,
    onToggleAutostartConfirmed: (Boolean) -> Unit,
    onTogglePowerConfirmed: (Boolean) -> Unit,
    onToggleRecentsLockConfirmed: (Boolean) -> Unit,
    onOpenAppDetails: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val autoChecks = listOf(
        permissions.receiveSmsGranted,
        permissions.notificationsGranted,
        permissions.ignoringBatteryOptimizations,
    )
    val manualChecks = listOf(
        preferences.oemAutostartConfirmed,
        preferences.oemPowerUnrestrictedConfirmed,
        preferences.recentsLockConfirmed,
    )
    val completedCount = autoChecks.count { it } + manualChecks.count { it }
    val totalCount = autoChecks.size + manualChecks.size
    val allKeepAliveDone = completedCount == totalCount

    var expanded by remember(allKeepAliveDone) { mutableStateOf(!allKeepAliveDone) }
    var romTipsOpen by remember { mutableStateOf(false) }

    val (statusLabel, statusTone) = when {
        !permissions.receiveSmsGranted -> "需授予短信权限" to PillTone.WARN
        !allKeepAliveDone -> "保活进度 $completedCount/$totalCount" to PillTone.WARN
        else -> "保活已就绪 ($totalCount/$totalCount)" to PillTone.SUCCESS
    }

    LinearCard(contentPadding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = "权限与后台保活清单",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                StatusPill(
                    text = statusLabel,
                    tone = statusTone,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = if (expanded) "收起保活清单" else "展开保活清单",
                tint = p.inkMuted,
            )
        }

        if (expanded) {
            HorizontalDivider(thickness = 1.dp, color = p.border)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(
                    text = "系统自动检测项",
                    style = MaterialTheme.typography.labelMedium,
                    color = p.inkFaint,
                )
                Spacer(Modifier.height(6.dp))
                PermissionCheckRow(
                    title = "实时短信广播 (RECEIVE_SMS)",
                    subtitle = "仅接收新到达短信广播, 不申请历史短信库读取权限",
                    granted = permissions.receiveSmsGranted,
                    actionLabel = "授权",
                    onAction = onRequestSmsPermission,
                )
                Spacer(Modifier.height(8.dp))
                PermissionCheckRow(
                    title = "常驻状态栏通知",
                    subtitle = "维持静音前台保活服务, 防止锁屏后进程被回收",
                    granted = permissions.notificationsGranted,
                    actionLabel = "开启",
                    onAction = onRequestNotificationPermission,
                )
                Spacer(Modifier.height(8.dp))
                PermissionCheckRow(
                    title = "省电白名单 (忽略电池优化)",
                    subtitle = "允许息屏状态下立即建立局域网连接推送验证码",
                    granted = permissions.ignoringBatteryOptimizations,
                    actionLabel = "去设置",
                    onAction = onRequestIgnoreBattery,
                )

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Lock,
                            contentDescription = null,
                            tint = p.accent,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "${romGuide.brandTitle} 厂商保活与加锁 (完成后手动勾选)",
                            style = MaterialTheme.typography.labelMedium,
                            color = p.accent,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))

                ManualKeepAliveCheckRow(
                    title = "允许应用自启动",
                    subtitle = romGuide.autostartHint,
                    confirmed = preferences.oemAutostartConfirmed,
                    onToggleConfirmed = onToggleAutostartConfirmed,
                    actionLabel = "前往自启动",
                    onAction = onOpenOemAutostart,
                )
                Spacer(Modifier.height(8.dp))
                ManualKeepAliveCheckRow(
                    title = "后台高耗电 / 省电无限制",
                    subtitle = romGuide.backgroundPowerHint,
                    confirmed = preferences.oemPowerUnrestrictedConfirmed,
                    onToggleConfirmed = onTogglePowerConfirmed,
                    actionLabel = "前往电量",
                    onAction = onOpenOemBackgroundPower,
                )
                Spacer(Modifier.height(8.dp))
                ManualKeepAliveCheckRow(
                    title = "多任务后台加锁 (防一键清理)",
                    subtitle = romGuide.recentsLockHint,
                    confirmed = preferences.recentsLockConfirmed,
                    onToggleConfirmed = onToggleRecentsLockConfirmed,
                    actionLabel = null,
                    onAction = null,
                )

                Spacer(Modifier.height(10.dp))
                SecondaryActionButton(
                    text = "直达本应用管理 / 应用信息",
                    onClick = onOpenAppDetails,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = p.border)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { romTipsOpen = !romTipsOpen }
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "部分验证码收不到且不在动态中? 查看 ${romGuide.brandTitle} 排查",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = p.inkMuted,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = if (romTipsOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = if (romTipsOpen) "收起机型指引" else "展开机型指引",
                tint = p.inkFaint,
            )
        }

        if (romTipsOpen) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.surfaceSubtle)
                    .border(1.dp, p.border, RoundedCornerShape(8.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (tip in romGuide.smsTips) {
                    Text(
                        text = "• $tip",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualKeepAliveCheckRow(
    title: String,
    subtitle: String,
    confirmed: Boolean,
    onToggleConfirmed: (Boolean) -> Unit,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val p = LocalFy1OtpPalette.current
    val bg = if (confirmed) p.surfaceSubtle else p.warnBg
    val border = if (confirmed) p.border else p.warnBorder
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (actionLabel != null && onAction != null) {
                SecondaryActionButton(
                    text = actionLabel,
                    onClick = onAction,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (confirmed) p.successBg else p.surface)
                    .border(
                        1.dp,
                        if (confirmed) p.successBorder else p.borderStrong,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable(role = Role.Checkbox) { onToggleConfirmed(!confirmed) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = if (confirmed) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                    contentDescription = null,
                    tint = if (confirmed) p.success else p.inkMuted,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (confirmed) "已完成" else "标记已完成",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (confirmed) p.success else p.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun NotificationFallbackCard(
    enabled: Boolean,
    listenerGranted: Boolean,
    redactionAlert: NotificationRedactionKind?,
    onToggleEnabled: (Boolean) -> Unit,
    onOpenListenerSettings: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenEnhancedSettings: () -> Unit,
    onRefreshBinding: () -> Unit,
    onDismissAlert: () -> Unit,
    onCopiedNotice: (String) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val (shizukuCmd, adbCmd) = remember(context.packageName) {
        RomGuide.buildSensitiveNotificationUnlockCommands(context.packageName)
    }
    var unlockGuideOpen by remember(redactionAlert) {
        mutableStateOf(redactionAlert == NotificationRedactionKind.ANDROID_SENSITIVE)
    }

    val (pillLabel, pillTone) = when {
        !enabled -> "默认关闭" to PillTone.NEUTRAL
        !listenerGranted -> "待开启通知使用权" to PillTone.WARN
        redactionAlert != null -> "系统打码待处理" to PillTone.WARN
        else -> "兜底已就绪" to PillTone.SUCCESS
    }

    LinearCard(contentPadding = PaddingValues(0.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.NotificationsActive,
                            contentDescription = null,
                            tint = if (enabled) p.accentStrong else p.inkMuted,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "系统信息通知兜底",
                            style = MaterialTheme.typography.titleMedium,
                            color = p.ink,
                        )
                        StatusPill(text = pillLabel, tone = pillTone)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "保留 vivo「智慧信息服务」或 5G 消息/RCS 时的可选通道; 严格仅读取系统信息应用通知, 绝不读取微信/支付宝等其他应用.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled,
                    colors = fy1SwitchColors(),
                )
            }

            if (enabled) {
                if (!listenerGranted) {
                    Spacer(Modifier.height(12.dp))
                    PrimaryActionButton(
                        text = "前往开启「通知使用权」",
                        onClick = onOpenListenerSettings,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    SecondaryActionButton(
                        text = "直达本应用管理 (解除安装限制)",
                        onClick = onOpenAppDetails,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "若「通知使用权」开关呈灰色或提示受限: 请先点一次灰色开关触发系统提示, 再点「直达本应用管理」在页面底部或右上角菜单解除应用限制后返回开启.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkFaint,
                    )
                } else {
                    if (redactionAlert == NotificationRedactionKind.ANDROID_SENSITIVE) {
                        Spacer(Modifier.height(10.dp))
                        NoticeBanner(
                            tone = BannerTone.WARN,
                            text = "检测到 Android 15+ 隐藏了验证码通知正文, 请按下方 Shizuku / 电脑 ADB 放行或关闭系统「增强型通知」后点击「刷新监听」.",
                            onDismiss = onDismissAlert,
                        )
                    } else if (redactionAlert == NotificationRedactionKind.ROM_STAR_MASKED) {
                        Spacer(Modifier.height(10.dp))
                        NoticeBanner(
                            tone = BannerTone.WARN,
                            text = "检测到系统信息将通知内的验证码替换成了星号 (****), 请在系统「信息 -> 设置 -> 隐私保护」中关闭「验证码安全保护」与「锁屏时隐藏验证码」.",
                            onDismiss = onDismissAlert,
                        )
                    }
                }
            }
        }

        if (enabled && listenerGranted) {
            HorizontalDivider(thickness = 1.dp, color = p.border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { unlockGuideOpen = !unlockGuideOpen }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Android 15+ 敏感通知放行指引 (Shizuku / ADB / 增强型通知)",
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = p.accent,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = if (unlockGuideOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (unlockGuideOpen) "收起放行指引" else "展开放行指引",
                    tint = p.inkFaint,
                )
            }

            if (unlockGuideOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(p.surfaceSubtle)
                        .border(1.dp, p.border, RoundedCornerShape(8.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "1. 纯手机端 (无需电脑): 开启无线调试并通过 Shizuku 终端运行:",
                        style = MaterialTheme.typography.labelMedium,
                        color = p.ink,
                    )
                    Text(
                        text = shizukuCmd,
                        style = TabularMonoStyle,
                        color = p.inkMuted,
                    )
                    SecondaryActionButton(
                        text = "复制 Shizuku 本机命令",
                        icon = Icons.Outlined.ContentCopy,
                        onClick = {
                            clipboard.setText(AnnotatedString(shizukuCmd))
                            onCopiedNotice("已复制 Shizuku 本机放行命令")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    HorizontalDivider(thickness = 1.dp, color = p.border)

                    Text(
                        text = "2. 连接电脑 (精准单应用放行): 在电脑终端执行:",
                        style = MaterialTheme.typography.labelMedium,
                        color = p.ink,
                    )
                    Text(
                        text = adbCmd,
                        style = TabularMonoStyle,
                        color = p.inkMuted,
                    )
                    SecondaryActionButton(
                        text = "复制电脑 ADB 命令",
                        icon = Icons.Outlined.ContentCopy,
                        onClick = {
                            clipboard.setText(AnnotatedString(adbCmd))
                            onCopiedNotice("已复制电脑 ADB 放行命令")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text(
                        text = "提示: 也可点下方「增强型通知」在系统通知页最底部关闭「增强型通知」直接生效 (全局放开, 安全起见仍推荐优先使用上方单应用放行). 小米需开「USB 调试(安全设置)」, OPPO/一加需开「禁止权限监控」. 执行命令后点击「刷新监听」立即生效.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkFaint,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SecondaryActionButton(
                            text = "刷新监听",
                            icon = Icons.Outlined.Refresh,
                            onClick = onRefreshBinding,
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryActionButton(
                            text = "增强型通知",
                            onClick = onOpenEnhancedSettings,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionCheckRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(p.surfaceSubtle)
            .border(1.dp, p.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = p.ink,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = p.inkMuted,
            )
        }
        Spacer(Modifier.width(10.dp))
        if (granted) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = p.success,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "已开启",
                    color = p.success,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        } else {
            SecondaryActionButton(
                text = actionLabel,
                onClick = onAction,
            )
        }
    }
}

@Composable
private fun ActivityEventRow(item: RelayActivityItem) {
    val p = LocalFy1OtpPalette.current
    val (pillLabel, pillTone) = when (item.status) {
        RelayEventStatus.DELIVERED -> "已送达" to PillTone.SUCCESS
        RelayEventStatus.DEDUPLICATED -> "已去重" to PillTone.ACCENT
        RelayEventStatus.RETRYING -> "重试中" to PillTone.WARN
        RelayEventStatus.REJECTED -> "未通过" to PillTone.DANGER
        RelayEventStatus.EXPIRED -> "已过期" to PillTone.NEUTRAL
        RelayEventStatus.IGNORED_NON_OTP -> "已忽略" to PillTone.NEUTRAL
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(p.surfaceSubtle)
            .border(1.dp, p.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = item.maskedSource,
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                    maxLines = 1,
                )
                if (item.simSlot > 0) {
                    StatusPill(text = "SIM${item.simSlot}", tone = PillTone.NEUTRAL)
                }
                if (item.redacted && item.status != RelayEventStatus.IGNORED_NON_OTP) {
                    StatusPill(text = "脱敏", tone = PillTone.ACCENT)
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = TimeDisplayFormatter.format(Instant.ofEpochMilli(item.timestampEpochMs)),
                    style = MaterialTheme.typography.labelMedium,
                    color = p.inkFaint,
                )
                StatusPill(text = pillLabel, tone = pillTone)
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = item.detail,
            style = MaterialTheme.typography.bodySmall,
            color = p.inkMuted,
        )
    }
}

@Composable
private fun ServerConnectionSection(
    state: MainUiState,
    onOpenQrScanner: () -> Unit,
    onOpenPasteDialog: () -> Unit,
    onTestConnection: () -> Unit,
    onRequestUnpair: () -> Unit,
    onScanLan: () -> Unit,
    onSelectDiscovered: (com.fy1ng.fy1otp.core.DiscoveredLanServer) -> Unit,
    onDraftUrlChange: (String) -> Unit,
    onDraftTokenChange: (String) -> Unit,
    onSaveManual: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val cred = state.pairedCredentials
    var showToken by remember { mutableStateOf(false) }
    var repairOpen by remember(cred == null) { mutableStateOf(cred == null) }

    // 1. Active Bound Server Card (shown at top when already paired)
    if (cred != null) {
        val validated = (EndpointPolicy.validate(cred.origin) as? EndpointValidationResult.Valid)?.endpoint
        val (syncLabel, syncTone) = resolveReverseSyncPill(
            paired = true,
            reversePushEnabled = state.preferences.reversePushEnabled,
            syncState = state.serverSyncState,
        )
        LinearCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "当前绑定服务端",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                StatusPill(
                    text = if (cred.authRequired || cred.bearerToken.isNotBlank()) "密钥单源绑定" else "局域网免鉴权",
                    tone = PillTone.SUCCESS,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = cred.origin,
                style = TabularMonoStyle,
                color = p.ink,
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "验证码有效期 ${cred.serverOtpTtlSeconds} 秒 · 双向同步",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                StatusPill(text = syncLabel, tone = syncTone)
            }

            if (validated?.isCleartextLan == true && (cred.authRequired || cred.bearerToken.isNotBlank())) {
                Spacer(Modifier.height(8.dp))
                NoticeBanner(
                    tone = BannerTone.INFO,
                    text = "当前为局域网 HTTP 传输, 请仅在受信任的家庭或个人 Wi-Fi 下使用; 跨外部网络请配置 HTTPS 或 Tailscale.",
                    onDismiss = null,
                )
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SecondaryActionButton(
                    text = if (state.testConnectionBusy) "测试中…" else "测试连接",
                    icon = Icons.Outlined.NetworkCheck,
                    enabled = !state.testConnectionBusy,
                    onClick = onTestConnection,
                    modifier = Modifier.weight(1f),
                )
                SecondaryActionButton(
                    text = "解除绑定",
                    icon = Icons.Outlined.LinkOff,
                    danger = true,
                    onClick = onRequestUnpair,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    // 2. Pairing & Manual Configuration (directly expanded when unpaired; collapsible when already paired)
    LinearCard(contentPadding = PaddingValues(0.dp)) {
        if (cred != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { repairOpen = !repairOpen }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "切换服务端 / 重新配对",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.ink,
                    )
                    Text(
                        text = "扫码配对、局域网自动发现或手动填写地址",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkFaint,
                    )
                }
                Icon(
                    imageVector = if (repairOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (repairOpen) "收起配对配置" else "展开配对配置",
                    tint = p.inkMuted,
                )
            }
        }

        if (cred == null || repairOpen) {
            if (cred != null) {
                HorizontalDivider(thickness = 1.dp, color = p.border)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Text(
                    text = "扫码一键配对 (推荐)",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "在电脑端 Fy1OTP 打开「手机配对 -> 生成配对二维码」, 扫码后自动校验可达地址并安全交换单源访问凭据.",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PrimaryActionButton(
                        text = if (state.pairingBusy) "验证中…" else "扫码配对",
                        icon = Icons.Outlined.QrCodeScanner,
                        enabled = !state.pairingBusy,
                        onClick = onOpenQrScanner,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryActionButton(
                        text = "粘贴文本",
                        icon = Icons.Outlined.ContentPaste,
                        enabled = !state.pairingBusy,
                        onClick = onOpenPasteDialog,
                        modifier = Modifier.weight(1f),
                    )
                }

                Spacer(Modifier.height(16.dp))
                HorizontalDivider(thickness = 1.dp, color = p.border)
                Spacer(Modifier.height(14.dp))

                Text(
                    text = "局域网发现与手动配置",
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "支持自动识别同一 Wi-Fi 下的服务地址, 或手动连接远程 HTTPS / Tailscale 节点",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )

                Spacer(Modifier.height(10.dp))

                SecondaryActionButton(
                    text = if (state.lanScanBusy) "正在扫描局域网…" else "扫描局域网服务",
                    icon = Icons.Outlined.Radar,
                    enabled = !state.lanScanBusy,
                    onClick = onScanLan,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (state.lanScanHint.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = state.lanScanHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                }

                if (state.lanDiscovered.size > 1) {
                    Spacer(Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (srv in state.lanDiscovered) {
                            val isSelected = state.draftServerUrl.trim().trimEnd('/') == srv.endpoint.origin
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) p.accentSoft else p.surfaceSubtle)
                                    .border(
                                        1.dp,
                                        if (isSelected) p.accentBorder else p.border,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable(role = Role.Button) { onSelectDiscovered(srv) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = srv.endpoint.origin,
                                    style = TabularMonoStyle,
                                    color = p.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                StatusPill(
                                    text = if (srv.authRequired) "需密钥 · ${srv.latencyMs}ms" else "免鉴权 · ${srv.latencyMs}ms",
                                    tone = if (srv.authRequired) PillTone.WARN else PillTone.SUCCESS,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = state.draftServerUrl,
                    onValueChange = onDraftUrlChange,
                    label = { Text("服务端根地址") },
                    placeholder = { Text("http://192.168.1.10:18492 或 https://otp.example.com") },
                    singleLine = true,
                    textStyle = TabularMonoStyle.copy(color = p.ink),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                    colors = fy1TextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = state.draftBearerToken,
                    onValueChange = onDraftTokenChange,
                    label = {
                        Text(
                            if (cred != null && state.draftServerUrl.trim().trimEnd('/') == cred.origin && cred.bearerToken.isNotBlank()) {
                                "访问密钥 (留空则保留当前地址已有密钥)"
                            } else {
                                "访问密钥 (未开启鉴权可留空)"
                            }
                        )
                    },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(
                            onClick = { showToken = !showToken },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = if (showToken) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (showToken) "隐藏访问密钥" else "显示访问密钥",
                                tint = p.inkMuted,
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    colors = fy1TextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(14.dp))

                PrimaryActionButton(
                    text = if (state.manualSaveBusy) "正在校验连接…" else "校验并保存连接",
                    enabled = !state.manualSaveBusy,
                    onClick = onSaveManual,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun OtpAlertsAndIslandCard(
    state: MainUiState,
    onReversePushToggle: (Boolean) -> Unit,
    onAutoCopyEmailOtpToggle: (Boolean) -> Unit,
    onLockScreenMaskToggle: (Boolean) -> Unit,
    onNativeLiveUpdatesToggle: (Boolean) -> Unit,
    onOpenPromotedSettings: () -> Unit,
    onFloatingIslandToggle: (Boolean) -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onFloatingIslandOffsetChange: (Int) -> Unit,
    onPreviewOtpAlert: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val prefs = state.preferences
    val cap = state.liveUpdateCapability
    val showNativeLiveUpdates = cap.status == LiveUpdateSupportStatus.ENABLED ||
        cap.status == LiveUpdateSupportStatus.DISABLED_BY_USER

    val (liveCapLabel, liveCapTone) = when (cap.status) {
        LiveUpdateSupportStatus.ENABLED -> "已启用" to PillTone.SUCCESS
        LiveUpdateSupportStatus.DISABLED_BY_USER -> "待开启" to PillTone.WARN
        LiveUpdateSupportStatus.ROM_NOT_EXPOSED -> "固件未开放" to PillTone.NEUTRAL
        LiveUpdateSupportStatus.UNSUPPORTED_OS -> "低于 Android 16" to PillTone.NEUTRAL
    }

    LinearCard {
        Text(
            text = "验证码提醒与灵动岛",
            style = MaterialTheme.typography.titleMedium,
            color = p.ink,
        )
        Spacer(Modifier.height(12.dp))

        SettingToggleRow(
            title = "接收电脑端验证码推送",
            subtitle = "通过实时通道同步电脑端提取的邮箱与其他设备验证码到手机",
            checked = prefs.reversePushEnabled,
            onCheckedChange = onReversePushToggle,
        )

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        SettingToggleRow(
            title = "收到邮箱验证码自动写入剪贴板",
            subtitle = "配合输入法剪贴板建议条实现键盘上方一键粘贴，可能会覆盖上一条剪贴板内容",
            checked = prefs.autoCopyEmailOtpToClipboard,
            onCheckedChange = onAutoCopyEmailOtpToggle,
        )

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        SettingToggleRow(
            title = "锁屏隐藏验证码原文",
            subtitle = "锁屏界面仅提示收到新验证码，解锁后再展示验证码与快捷操作",
            checked = prefs.lockScreenMaskCode,
            onCheckedChange = onLockScreenMaskToggle,
        )

        if (showNativeLiveUpdates) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(thickness = 1.dp, color = p.border)
            Spacer(Modifier.height(12.dp))

            // Android 16 Native Live Updates (only shown when OS/ROM exposes promoted ongoing notifications)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Android 16 原生实况通知",
                            style = MaterialTheme.typography.titleSmall,
                            color = p.ink,
                        )
                        StatusPill(text = liveCapLabel, tone = liveCapTone)
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = cap.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = prefs.nativeLiveUpdatesEnabled,
                    onCheckedChange = onNativeLiveUpdatesToggle,
                    colors = fy1SwitchColors(),
                )
            }
            if (cap.canOpenPromotionSettings) {
                Spacer(Modifier.height(8.dp))
                SecondaryActionButton(
                    text = if (cap.status == LiveUpdateSupportStatus.ENABLED) "系统实况通知设置" else "去系统开启",
                    onClick = onOpenPromotedSettings,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        // Optional Tier 3 Top Floating Island Overlay
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "顶部悬浮胶囊 (可选)",
                        style = MaterialTheme.typography.titleSmall,
                        color = p.ink,
                    )
                    StatusPill(
                        text = if (state.canDrawOverlay) "已授权" else "待授权",
                        tone = if (state.canDrawOverlay) PillTone.SUCCESS else PillTone.WARN,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "适配无原生实况胶囊机型，屏幕顶部弹出验证码胶囊点击即复制，并保留通知栏备份",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = prefs.floatingIslandEnabled,
                onCheckedChange = onFloatingIslandToggle,
                colors = fy1SwitchColors(),
            )
        }

        if (!state.canDrawOverlay && prefs.floatingIslandEnabled) {
            Spacer(Modifier.height(8.dp))
            SecondaryActionButton(
                text = "授权悬浮窗",
                onClick = onOpenOverlaySettings,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (prefs.floatingIslandEnabled) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.surfaceSubtle)
                    .border(1.dp, p.border, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "纵向间距微调 (避开挖孔/状态栏)",
                        style = MaterialTheme.typography.labelMedium,
                        color = p.inkMuted,
                    )
                    Text(
                        text = "${prefs.floatingIslandOffsetDp} dp",
                        style = TabularMonoStyle.copy(fontWeight = FontWeight.SemiBold),
                        color = p.ink,
                    )
                }
                Slider(
                    value = prefs.floatingIslandOffsetDp.toFloat(),
                    onValueChange = { onFloatingIslandOffsetChange(it.roundToInt()) },
                    valueRange = 0f..48f,
                    colors = SliderDefaults.colors(
                        thumbColor = p.accentStrong,
                        activeTrackColor = p.accentStrong,
                        inactiveTrackColor = p.borderStrong,
                    ),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!state.canDrawOverlay && !prefs.floatingIslandEnabled) {
                SecondaryActionButton(
                    text = "授权悬浮窗",
                    onClick = onOpenOverlaySettings,
                    modifier = Modifier.weight(1f),
                )
            }
            SecondaryActionButton(
                text = "预览提醒效果",
                icon = Icons.Outlined.NotificationsActive,
                onClick = onPreviewOtpAlert,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun EmailTabContent(
    state: MainUiState,
    onCoexistenceModeSelect: (LocalImapCoexistenceMode) -> Unit,
    onRefreshAll: () -> Unit,
    onAddLocalImap: () -> Unit,
    onOpenAccountSyncScanner: () -> Unit,
    onOpenAccountSyncPaste: () -> Unit,
    onEditLocalImap: (LocalImapAccountConfig) -> Unit,
    onReauthorizeLocalImap: (LocalImapAccountConfig) -> Unit,
    onToggleLocalImapEnabled: (String, Boolean) -> Unit,
    onTestLocalImap: (LocalImapAccountConfig) -> Unit,
    onRetryLocalImap: (String) -> Unit,
    onRequestDeleteLocalImap: (LocalImapAccountConfig) -> Unit,
) {
    LocalImapCard(
        state = state,
        onCoexistenceModeSelect = onCoexistenceModeSelect,
        onRefreshAll = onRefreshAll,
        onAddAccount = onAddLocalImap,
        onOpenAccountSyncScanner = onOpenAccountSyncScanner,
        onOpenAccountSyncPaste = onOpenAccountSyncPaste,
        onEditAccount = onEditLocalImap,
        onReauthorizeAccount = onReauthorizeLocalImap,
        onToggleEnabled = onToggleLocalImapEnabled,
        onTestAccount = onTestLocalImap,
        onRetryAccount = onRetryLocalImap,
        onRequestDelete = onRequestDeleteLocalImap,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalImapCard(
    state: MainUiState,
    onCoexistenceModeSelect: (LocalImapCoexistenceMode) -> Unit,
    onRefreshAll: () -> Unit,
    onAddAccount: () -> Unit,
    onOpenAccountSyncScanner: () -> Unit,
    onOpenAccountSyncPaste: () -> Unit,
    onEditAccount: (LocalImapAccountConfig) -> Unit,
    onReauthorizeAccount: (LocalImapAccountConfig) -> Unit,
    onToggleEnabled: (String, Boolean) -> Unit,
    onTestAccount: (LocalImapAccountConfig) -> Unit,
    onRetryAccount: (String) -> Unit,
    onRequestDelete: (LocalImapAccountConfig) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val mode = state.preferences.localImapCoexistenceMode
    val hasAccounts = state.localImapAccounts.isNotEmpty()

    val modeOptions = remember {
        listOf(
            Triple(LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED, "自动避让电脑端", 1.18f),
            Triple(LocalImapCoexistenceMode.ALWAYS_LOCAL, "始终本机直连", 1.0f),
            Triple(LocalImapCoexistenceMode.SERVER_ONLY, "仅服务端同步", 1.0f),
        )
    }

    val modeHint = when (mode) {
        LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED ->
            if (hasAccounts && state.coexistenceStatus.summary.isNotBlank()) {
                state.coexistenceStatus.summary
            } else {
                "电脑端在线时自动暂停本机邮箱防多端连接冲突，未配对或断联超过 35 秒自动接管。"
            }
        LocalImapCoexistenceMode.ALWAYS_LOCAL ->
            "无论电脑端是否在线，手机始终独立直连下方已启用的邮箱并自动去重。"
        LocalImapCoexistenceMode.SERVER_ONLY ->
            "暂停所有本机邮箱直连，仅接收电脑端同步过来的邮件与短信验证码。"
    }

    LinearCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Email,
                    contentDescription = null,
                    tint = p.accentStrong,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = if (hasAccounts) "本机直连邮箱 (${state.localImapAccounts.size})" else "本机直连邮箱",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
            }
            if (hasAccounts) {
                val (summaryLabel, summaryTone) = resolveLocalImapSummaryPill(
                    accounts = state.localImapAccounts,
                    statuses = state.localImapStatuses,
                    coexistenceStatus = state.coexistenceStatus,
                )
                StatusPill(text = summaryLabel, tone = summaryTone)
            } else {
                StatusPill(text = "免电脑独立模式", tone = PillTone.ACCENT)
            }
        }

        state.localImapKeystoreError?.let { err ->
            Spacer(Modifier.height(10.dp))
            NoticeBanner(tone = BannerTone.ERROR, text = err, onDismiss = null)
        }

        if (!hasAccounts) {
            Spacer(Modifier.height(12.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.surfaceSubtle)
                    .border(1.dp, p.border, RoundedCornerShape(10.dp))
                    .padding(horizontal = 16.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "暂未添加本机邮箱",
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                )
                Text(
                    text = "支持 QQ、网易、Gmail、Outlook / M365 教育版、iCloud、阿里云、腾讯企业邮、飞书、新浪、139/189、Yahoo 及任意高校自建邮箱；未配对电脑也可实时直连收取邮件验证码。",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                PrimaryActionButton(
                    text = "添加本机邮箱",
                    icon = Icons.Outlined.Add,
                    onClick = onAddAccount,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecondaryActionButton(
                    text = if (state.accountSyncBusy) "正在拉取电脑同步包…" else "从电脑扫码同步邮箱",
                    icon = Icons.Outlined.QrCodeScanner,
                    enabled = !state.accountSyncBusy,
                    onClick = onOpenAccountSyncScanner,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    enabled = !state.accountSyncBusy,
                    onClick = onOpenAccountSyncPaste,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "无法扫码？粘贴电脑同步文本",
                        style = MaterialTheme.typography.labelMedium,
                        color = p.inkMuted,
                    )
                }
            }
        } else {
            Spacer(Modifier.height(12.dp))

            // Segmented coexistence mode selector (shown only when >=1 local IMAP account exists)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(p.surfaceSubtle)
                    .border(1.dp, p.border, RoundedCornerShape(9.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for ((itemMode, label, weight) in modeOptions) {
                    val selected = mode == itemMode
                    Box(
                        modifier = Modifier
                            .weight(weight)
                            .defaultMinSize(minHeight = 38.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (selected) p.surface else Color.Transparent)
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) p.accentBorder else Color.Transparent,
                                shape = RoundedCornerShape(7.dp),
                            )
                            .clickable(role = Role.RadioButton) { onCoexistenceModeSelect(itemMode) }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 11.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (selected) p.accent else p.inkMuted,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = modeHint,
                style = MaterialTheme.typography.bodySmall,
                color = p.inkMuted,
            )

            Spacer(Modifier.height(10.dp))
            SecondaryActionButton(
                text = if (state.refreshingAll) "刷新中…" else "一键刷新全部邮箱",
                icon = Icons.Outlined.Refresh,
                enabled = !state.refreshingAll,
                onClick = onRefreshAll,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (acc in state.localImapAccounts) {
                    val status = state.localImapStatuses[acc.id]
                    val (stLabel, stTone) = resolveSingleImapStatusPill(acc, status)
                    val preset = ImapProviderPresets.byId(acc.provider)
                    val isTesting = state.testingImapAccountId == acc.id

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.surfaceSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ProviderBrandIcon(providerId = acc.provider, size = 34.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = acc.email,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = p.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = preset.displayName,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = p.inkFaint,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.align(Alignment.CenterVertically),
                                    )
                                    StatusPill(
                                        text = stLabel,
                                        tone = stTone,
                                        modifier = Modifier.align(Alignment.CenterVertically),
                                    )
                                    if (acc.isOAuthMicrosoft) {
                                        StatusPill(
                                            text = if (acc.hasOAuthCredentials) "OAuth" else "待授权",
                                            tone = if (acc.hasOAuthCredentials) PillTone.ACCENT else PillTone.WARN,
                                            modifier = Modifier.align(Alignment.CenterVertically),
                                        )
                                    }
                                }
                            }
                            Switch(
                                checked = acc.enabled,
                                onCheckedChange = { onToggleEnabled(acc.id, it) },
                                colors = fy1SwitchColors(),
                            )
                        }

                        if (!status?.lastError.isNullOrBlank() &&
                            (status?.state == ImapWorkerState.AUTH_ERROR || status?.state == ImapWorkerState.RECONNECTING)
                        ) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = status.lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (status.state == ImapWorkerState.AUTH_ERROR) p.danger else p.warn,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End,
                        ) {
                            if (acc.isOAuthMicrosoft) {
                                TextButton(
                                    onClick = { onReauthorizeAccount(acc) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = if (acc.hasOAuthCredentials) "重新授权" else "去设备码授权",
                                        color = p.accentStrong,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    )
                                }
                            } else if (status?.state == ImapWorkerState.AUTH_ERROR && acc.enabled) {
                                TextButton(
                                    onClick = { onRetryAccount(acc.id) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text("重试", color = p.accentStrong, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            TextButton(
                                enabled = !isTesting,
                                onClick = { onTestAccount(acc) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = if (isTesting) "测试中…" else "测试",
                                    color = p.inkMuted,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            TextButton(
                                onClick = { onEditAccount(acc) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Edit,
                                    contentDescription = null,
                                    tint = p.inkMuted,
                                    modifier = Modifier.size(14.dp),
                                )
                                Spacer(Modifier.width(3.dp))
                                Text("编辑", color = p.inkMuted, style = MaterialTheme.typography.labelMedium)
                            }
                            TextButton(
                                onClick = { onRequestDelete(acc) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = null,
                                    tint = p.danger,
                                    modifier = Modifier.size(14.dp),
                                )
                                Spacer(Modifier.width(3.dp))
                                Text("删除", color = p.danger, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryActionButton(
                    text = "添加本机邮箱",
                    icon = Icons.Outlined.Add,
                    onClick = onAddAccount,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecondaryActionButton(
                    text = if (state.accountSyncBusy) "正在拉取电脑同步包…" else "从电脑扫码同步邮箱",
                    icon = Icons.Outlined.QrCodeScanner,
                    enabled = !state.accountSyncBusy,
                    onClick = onOpenAccountSyncScanner,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ProviderPresetGrid(
    presets: List<ImapProviderPreset>,
    onSelectPreset: (String) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val rows = remember(presets) { presets.chunked(2) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (pair in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (item in pair) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 60.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.surfaceSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(10.dp))
                            .clickable(role = Role.Button) { onSelectPreset(item.id) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        ProviderBrandIcon(providerId = item.id, size = 30.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
                                color = p.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(1.dp))
                            Text(
                                text = item.subtitle,
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                                color = p.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (pair.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun EmailAccountWizardDialog(
    editor: LocalImapEditorState,
    onDismiss: () -> Unit,
    onBackToProviders: () -> Unit,
    onSelectPreset: (String) -> Unit,
    onUpdate: ((LocalImapEditorState) -> LocalImapEditorState) -> Unit,
    onStartMicrosoftOAuth: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onCopiedNotice: (String) -> Unit,
    onTestConnection: () -> Unit,
    onSave: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val clipboard = LocalClipboardManager.current
    val isEdit = editor.editingAccountId != null
    val preset = editor.preset
    var showPassword by remember { mutableStateOf(false) }
    var domainMenuExpanded by remember { mutableStateOf(false) }
    var credLinkCopied by remember(editor.providerId, editor.domainIdx) { mutableStateOf(false) }
    var deviceCodeCopied by remember(editor.oauthFlow.userCode) { mutableStateOf(false) }
    var moreProvidersView by remember { mutableStateOf(false) }
    var advancedServerOpen by remember(editor.providerId) {
        mutableStateOf(editor.providerId == ImapProviderPresets.CUSTOM.id)
    }
    val bodyScrollState = rememberScrollState()
    LaunchedEffect(editor.step, moreProvidersView) {
        bodyScrollState.scrollTo(0)
    }

    val activeDomain = preset.domains.getOrNull(editor.domainIdx)
    val isFreeDomainEntry = activeDomain?.freeEmail == true
    val showSuffixMode = preset.domains.isNotEmpty() && !editor.freeEmailOverride
    val showAliasDropdown = showSuffixMode && preset.domains.size > 1
    val showStaticSuffix = showSuffixMode && preset.domains.size == 1 && !isFreeDomainEntry
    val activeCredUrl = preset.effectiveCredentialUrl(editor.domainIdx)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 680.dp),
            shape = RoundedCornerShape(16.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = 8.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        if (!isEdit && (editor.step == 2 || moreProvidersView)) {
                            IconButton(
                                onClick = {
                                    if (editor.step == 2) {
                                        onBackToProviders()
                                    } else {
                                        moreProvidersView = false
                                    }
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                    contentDescription = if (editor.step == 2) "返回选择服务商" else "返回常用邮箱",
                                    tint = p.ink,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        if (editor.step == 2) {
                            ProviderBrandIcon(providerId = preset.id, size = 32.dp)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    isEdit -> "编辑 ${preset.displayName}"
                                    editor.step == 1 && moreProvidersView -> "更多邮箱与高校 / 自建"
                                    editor.step == 1 -> "添加本机邮箱"
                                    else -> "连接 ${preset.displayName}"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = p.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    isEdit -> editor.assembledEmail
                                    editor.step == 1 && moreProvidersView -> "选择企业、教育、运营商或任意高校 / 自建 IMAP 邮箱"
                                    editor.step == 1 -> "选择你的邮箱服务商，自动匹配服务器与认证方式"
                                    else -> preset.subtitle
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = p.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!isEdit) {
                        Spacer(Modifier.width(8.dp))
                        StatusPill(text = "${editor.step} / 2", tone = PillTone.NEUTRAL)
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = p.border)

                // Scrollable body
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(bodyScrollState)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (editor.step == 1 && !isEdit) {
                        // Step 1: 6 primary providers on front page -> dedicated second-level view for "More & Custom"
                        val primaryProviders = remember { ImapProviderPresets.primary }
                        val moreProviders = remember { ImapProviderPresets.more }
                        if (!moreProvidersView) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                ProviderPresetGrid(
                                    presets = primaryProviders,
                                    onSelectPreset = onSelectPreset,
                                )

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 54.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(p.surfaceSubtle)
                                        .border(1.dp, p.border, RoundedCornerShape(10.dp))
                                        .clickable(role = Role.Button) { moreProvidersView = true }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "更多邮箱与高校 / 自建",
                                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
                                            color = p.ink,
                                            maxLines = 1,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = "Microsoft 365 教育版 · 阿里云 · 腾讯企业邮 · 网易企业邮 · 飞书 · 新浪 · 139/189 · 高校自建",
                                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                                            color = p.inkFaint,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Outlined.ChevronRight,
                                        contentDescription = "进入更多邮箱",
                                        tint = p.inkFaint,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        } else {
                            ProviderPresetGrid(
                                presets = moreProviders,
                                onSelectPreset = onSelectPreset,
                            )
                        }

                        Text(
                            text = "默认只读监测新邮件，不改动原邮箱未读状态；账号凭据仅存于本机硬件加密库。",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkFaint,
                        )
                    } else {
                        // Step 2: Provider-specific credential form
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(p.accentSoft)
                                .border(1.dp, p.accentBorder, RoundedCornerShape(9.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                        ) {
                            Text(
                                text = preset.passwordHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = p.accent,
                            )
                        }

                        // Email address input with suffix selector / auto-split on paste
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = editor.localInput,
                                    onValueChange = { next -> onUpdate { it.withEmailUpdated(next) } },
                                    label = {
                                        Text(
                                            if (showSuffixMode && !isFreeDomainEntry) "邮箱前缀" else "邮箱地址"
                                        )
                                    },
                                    placeholder = {
                                        Text(
                                            when {
                                                isFreeDomainEntry -> preset.effectiveEmailPlaceholder(editor.domainIdx)
                                                !showSuffixMode -> preset.emailPlaceholder
                                                preset.id == "qq" -> "QQ 号或别名前缀"
                                                else -> "输入邮箱前缀"
                                            }
                                        )
                                    },
                                    trailingIcon = if (showStaticSuffix) {
                                        {
                                            Text(
                                                text = preset.domains[0].suffix,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = FontWeight.Medium,
                                                ),
                                                color = p.inkMuted,
                                                modifier = Modifier.padding(end = 12.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Email,
                                        imeAction = ImeAction.Next,
                                    ),
                                    colors = fy1TextFieldColors(),
                                    modifier = Modifier.weight(1f),
                                )

                                if (showAliasDropdown) {
                                    Box {
                                        Row(
                                            modifier = Modifier
                                                .defaultMinSize(minHeight = 52.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(p.surfaceSubtle)
                                                .border(1.dp, p.borderStrong, RoundedCornerShape(8.dp))
                                                .clickable(role = Role.DropdownList) { domainMenuExpanded = true }
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = activeDomain?.suffix ?: preset.domains.first().suffix,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = p.ink,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                            Icon(
                                                imageVector = Icons.Outlined.ExpandMore,
                                                contentDescription = "切换邮箱后缀",
                                                tint = p.inkMuted,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = domainMenuExpanded,
                                            onDismissRequest = { domainMenuExpanded = false },
                                            containerColor = p.surface,
                                        ) {
                                            preset.domains.forEachIndexed { idx, dom ->
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            text = dom.suffix,
                                                            color = if (idx == editor.domainIdx) p.accentStrong else p.ink,
                                                            fontWeight = if (idx == editor.domainIdx) FontWeight.SemiBold else FontWeight.Normal,
                                                        )
                                                    },
                                                    onClick = {
                                                        domainMenuExpanded = false
                                                        onUpdate { it.withDomainSelected(idx) }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (showSuffixMode && !isFreeDomainEntry) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (editor.assembledEmail.isNotBlank()) {
                                            "完整地址: ${editor.assembledEmail}"
                                        } else {
                                            "将自动补全 ${activeDomain?.suffix.orEmpty()}"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = p.inkFaint,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "支持直接粘贴完整邮箱",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = p.inkFaint,
                                    )
                                }
                            }
                        }

                        // Selectable regional IMAP nodes (e.g. NetEase Enterprise Mail HZ vs North China)
                        if (preset.imapNodes.size > 1 && editor.authType != LocalImapAuthType.OAUTH_MICROSOFT) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "IMAP 服务器节点",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = p.inkFaint,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(p.surfaceSubtle)
                                        .border(1.dp, p.border, RoundedCornerShape(9.dp))
                                        .padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    for (node in preset.imapNodes) {
                                        val selected = editor.imapHost.trim().equals(node.host, ignoreCase = true)
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .defaultMinSize(minHeight = 36.dp)
                                                .clip(RoundedCornerShape(7.dp))
                                                .background(if (selected) p.surface else Color.Transparent)
                                                .border(
                                                    width = if (selected) 1.dp else 0.dp,
                                                    color = if (selected) p.accentBorder else Color.Transparent,
                                                    shape = RoundedCornerShape(7.dp),
                                                )
                                                .clickable(role = Role.RadioButton) {
                                                    onUpdate { it.withImapNodeSelected(node.host) }
                                                }
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = node.label,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                ),
                                                color = if (selected) p.accent else p.inkMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = "当前服务器: ${editor.imapHost.trim().ifEmpty { preset.imapNodes.first().host }}:${editor.imapPort.ifBlank { "993" }} (${if (editor.useTls) "SSL" else "明文"})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = p.inkFaint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        // Auth mode toggle (shown only when provider offers >1 auth type, e.g. Custom)
                        if (preset.supportedAuthTypes.size > 1) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "认证方式",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = p.inkFaint,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(p.surfaceSubtle)
                                        .border(1.dp, p.border, RoundedCornerShape(9.dp))
                                        .padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    for (modeItem in preset.supportedAuthTypes) {
                                        val selected = editor.authType == modeItem
                                        val label = if (modeItem == LocalImapAuthType.OAUTH_MICROSOFT) {
                                            "微软 OAuth2"
                                        } else {
                                            "密码 / 授权码"
                                        }
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .defaultMinSize(minHeight = 36.dp)
                                                .clip(RoundedCornerShape(7.dp))
                                                .background(if (selected) p.surface else Color.Transparent)
                                                .border(
                                                    width = if (selected) 1.dp else 0.dp,
                                                    color = if (selected) p.accentBorder else Color.Transparent,
                                                    shape = RoundedCornerShape(7.dp),
                                                )
                                                .clickable(role = Role.RadioButton) {
                                                    onUpdate { it.withAuthType(modeItem) }
                                                }
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                ),
                                                color = if (selected) p.accent else p.inkMuted,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Credential block: Password OR inline Microsoft OAuth2 Device Code
                        if (editor.authType == LocalImapAuthType.PASSWORD) {
                            OutlinedTextField(
                                value = editor.password,
                                onValueChange = { next -> onUpdate { it.copy(password = next, inlineStatus = null) } },
                                label = {
                                    Text(
                                        if (editor.hasExistingPassword) {
                                            "${preset.passwordLabel} (留空保持原密钥)"
                                        } else {
                                            preset.passwordLabel
                                        }
                                    )
                                },
                                placeholder = {
                                    Text(
                                        if (editor.hasExistingPassword) {
                                            "已加密保存，留空则保持不变"
                                        } else {
                                            preset.passwordPlaceholder
                                        }
                                    )
                                },
                                singleLine = true,
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(
                                        onClick = { showPassword = !showPassword },
                                        modifier = Modifier.size(44.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                            contentDescription = if (showPassword) "隐藏授权码" else "显示授权码",
                                            tint = p.inkMuted,
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done,
                                ),
                                colors = fy1TextFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            if (activeCredUrl.isNotBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    SecondaryActionButton(
                                        text = preset.credentialLinkLabel.ifBlank { "打开获取页" },
                                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                                        onClick = { onOpenExternalUrl(activeCredUrl) },
                                        modifier = Modifier.weight(1.25f),
                                    )
                                    SecondaryActionButton(
                                        text = if (credLinkCopied) "已复制链接" else "复制链接",
                                        icon = if (credLinkCopied) Icons.Outlined.Done else Icons.Outlined.ContentCopy,
                                        onClick = {
                                            clipboard.setText(AnnotatedString(activeCredUrl))
                                            credLinkCopied = true
                                            onCopiedNotice("已复制网页链接，可在已登录邮箱的浏览器打开")
                                        },
                                        modifier = Modifier.weight(0.95f),
                                    )
                                }
                            }
                        } else {
                            // Inline Microsoft OAuth2 Device Code Card (zero nested dialogs)
                            val flow = editor.oauthFlow
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(p.surfaceSubtle)
                                    .border(
                                        1.dp,
                                        if (editor.isOAuthAuthorized) p.successBorder else p.borderStrong,
                                        RoundedCornerShape(10.dp),
                                    )
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = if (editor.isOAuthAuthorized) Icons.Outlined.CheckCircle else Icons.Outlined.VerifiedUser,
                                        contentDescription = null,
                                        tint = if (editor.isOAuthAuthorized) p.success else p.accentStrong,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = if (editor.isOAuthAuthorized) {
                                            "微软 OAuth2 已授权"
                                        } else {
                                            "微软 OAuth2 设备码授权（内置默认应用 ID）"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (editor.isOAuthAuthorized) p.success else p.ink,
                                    )
                                }

                                if (flow.userCode.isNotBlank() && flow.polling) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(p.surface)
                                            .border(1.dp, p.accentBorder, RoundedCornerShape(8.dp))
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = "一次性设备授权码",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = p.inkFaint,
                                        )
                                        Text(
                                            text = flow.userCode,
                                            style = TabularMonoStyle.copy(
                                                fontSize = 22.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 2.sp,
                                            ),
                                            color = p.ink,
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SecondaryActionButton(
                                                text = if (deviceCodeCopied) "已复制代码" else "复制代码",
                                                icon = if (deviceCodeCopied) Icons.Outlined.Done else Icons.Outlined.ContentCopy,
                                                onClick = {
                                                    clipboard.setText(AnnotatedString(flow.userCode))
                                                    deviceCodeCopied = true
                                                    onCopiedNotice("已复制设备授权码 ${flow.userCode}")
                                                },
                                                modifier = Modifier.weight(1f),
                                            )
                                            PrimaryActionButton(
                                                text = "打开微软授权页",
                                                icon = Icons.AutoMirrored.Outlined.OpenInNew,
                                                onClick = {
                                                    clipboard.setText(AnnotatedString(flow.userCode))
                                                    deviceCodeCopied = true
                                                    onOpenExternalUrl(flow.verificationUri)
                                                },
                                                modifier = Modifier.weight(1.25f),
                                            )
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = p.accentStrong,
                                            )
                                            Text(
                                                text = "已自动复制代码，请在浏览器粘贴并确认授权…",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = p.inkMuted,
                                            )
                                        }
                                    }
                                } else if (flow.requestingCode) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = p.accentStrong,
                                        )
                                        Text(
                                            text = flow.statusMessage.ifBlank { "正在申请微软设备码…" },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = p.inkMuted,
                                        )
                                    }
                                } else {
                                    Text(
                                        text = when {
                                            flow.authorized -> flow.statusMessage
                                            editor.hasExistingOAuthToken -> "当前账号已保存有效的 OAuth 令牌，如需重新登录可点击下方按钮。"
                                            else -> "填好上方邮箱后点击下方按钮获取一次性设备码，在浏览器登录微软账号即可自动完成本机直连授权。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = p.inkMuted,
                                    )

                                    if (flow.errorMessage.isNotBlank()) {
                                        NoticeBanner(
                                            tone = BannerTone.ERROR,
                                            text = flow.errorMessage,
                                            onDismiss = null,
                                        )
                                    }

                                    if (editor.isOAuthAuthorized) {
                                        SecondaryActionButton(
                                            text = "重新获取设备码授权",
                                            icon = Icons.Outlined.Refresh,
                                            onClick = onStartMicrosoftOAuth,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    } else {
                                        PrimaryActionButton(
                                            text = "获取微软设备码授权",
                                            icon = Icons.Outlined.VerifiedUser,
                                            onClick = onStartMicrosoftOAuth,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }

                        // Collapsible server parameters (always expanded for Custom)
                        if (editor.providerId != ImapProviderPresets.CUSTOM.id) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(7.dp))
                                    .clickable(role = Role.Button) { advancedServerOpen = !advancedServerOpen }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "服务器与高级参数 (${editor.imapHost}:${editor.imapPort})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = p.inkFaint,
                                )
                                Icon(
                                    imageVector = if (advancedServerOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    contentDescription = null,
                                    tint = p.inkFaint,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        if (advancedServerOpen || editor.providerId == ImapProviderPresets.CUSTOM.id) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = editor.imapHost,
                                    onValueChange = { next -> onUpdate { it.copy(imapHost = next, inlineStatus = null) } },
                                    label = { Text("IMAP 服务器") },
                                    placeholder = { Text("imap.example.com") },
                                    singleLine = true,
                                    textStyle = TabularMonoStyle.copy(color = p.ink),
                                    colors = fy1TextFieldColors(),
                                    modifier = Modifier.weight(1.7f),
                                )
                                OutlinedTextField(
                                    value = editor.imapPort,
                                    onValueChange = { next ->
                                        val digits = next.filter { it.isDigit() }.take(5)
                                        onUpdate { it.copy(imapPort = digits, inlineStatus = null) }
                                    },
                                    label = { Text("端口") },
                                    singleLine = true,
                                    textStyle = TabularMonoStyle.copy(color = p.ink),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    colors = fy1TextFieldColors(),
                                    modifier = Modifier.weight(0.9f),
                                )
                            }

                            if (preset.showImapIdOption) {
                                SettingToggleRow(
                                    title = "发送 IMAP ID 兼容标识",
                                    subtitle = "网易邮箱等部分服务商需要发送客户端标识以避免登录拦截",
                                    checked = editor.sendImapId,
                                    onCheckedChange = { checked -> onUpdate { it.copy(sendImapId = checked) } },
                                )
                            }

                            if (editor.authType == LocalImapAuthType.OAUTH_MICROSOFT) {
                                OutlinedTextField(
                                    value = editor.oauthClientId,
                                    onValueChange = { next -> onUpdate { it.copy(oauthClientId = next, inlineStatus = null) } },
                                    label = { Text("自定义 OAuth Client ID (可选，留空用内置)") },
                                    singleLine = true,
                                    textStyle = TabularMonoStyle.copy(color = p.ink),
                                    colors = fy1TextFieldColors(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        HorizontalDivider(thickness = 1.dp, color = p.border)

                        SettingToggleRow(
                            title = "监听垃圾箱 (Spam/Junk)",
                            subtitle = "单连接定期检查垃圾箱中误判的验证码邮件",
                            checked = editor.monitorSpam,
                            onCheckedChange = { checked -> onUpdate { it.copy(monitorSpam = checked) } },
                        )

                        SettingToggleRow(
                            title = "复制后将邮件标为已读",
                            subtitle = "默认只读不修改未读状态，开启后仅对复制的验证码邮件标已读",
                            checked = editor.markReadOnCopy,
                            onCheckedChange = { checked -> onUpdate { it.copy(markReadOnCopy = checked) } },
                        )

                        editor.inlineStatus?.let { notice ->
                            NoticeBanner(tone = notice.tone, text = notice.text, onDismiss = null)
                        }

                        SecondaryActionButton(
                            text = if (editor.testing) "正在测试连接…" else "测试连接",
                            icon = Icons.Outlined.NetworkCheck,
                            enabled = !editor.testing && !editor.saving &&
                                (editor.authType == LocalImapAuthType.PASSWORD || editor.isOAuthAuthorized),
                            onClick = onTestConnection,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = p.border)

                // Footer buttons
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("取消", color = p.inkMuted)
                    }
                    if (editor.step == 2 || isEdit) {
                        Spacer(Modifier.width(8.dp))
                        val canSave = !editor.testing && !editor.saving &&
                            (editor.authType == LocalImapAuthType.PASSWORD || editor.isOAuthAuthorized)
                        Button(
                            enabled = canSave,
                            onClick = onSave,
                            shape = RoundedCornerShape(9.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = p.primaryBg,
                                contentColor = p.primaryFg,
                            ),
                        ) {
                            Text(
                                text = if (isEdit) "保存修改" else "保存并启用",
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTabContent(
    state: MainUiState,
    onOpenQrScanner: () -> Unit,
    onOpenPasteDialog: () -> Unit,
    onTestConnection: () -> Unit,
    onRequestUnpair: () -> Unit,
    onScanLan: () -> Unit,
    onSelectDiscovered: (com.fy1ng.fy1otp.core.DiscoveredLanServer) -> Unit,
    onDraftUrlChange: (String) -> Unit,
    onDraftTokenChange: (String) -> Unit,
    onSaveManual: () -> Unit,
    onReversePushToggle: (Boolean) -> Unit,
    onAutoCopyEmailOtpToggle: (Boolean) -> Unit,
    onLockScreenMaskToggle: (Boolean) -> Unit,
    onNativeLiveUpdatesToggle: (Boolean) -> Unit,
    onOpenPromotedSettings: () -> Unit,
    onFloatingIslandToggle: (Boolean) -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onFloatingIslandOffsetChange: (Int) -> Unit,
    onPreviewOtpAlert: () -> Unit,
    onRequestSmsPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    onOpenOemAutostart: () -> Unit,
    onOpenOemBackgroundPower: () -> Unit,
    onToggleAutostartConfirmed: (Boolean) -> Unit,
    onTogglePowerConfirmed: (Boolean) -> Unit,
    onToggleRecentsLockConfirmed: (Boolean) -> Unit,
    onOpenAppDetails: () -> Unit,
    onRedactedToggle: (Boolean) -> Unit,
    onScreenOffKeepaliveToggle: (Boolean) -> Unit,
    onExcludeFromRecentsToggle: (Boolean) -> Unit,
    onOpenFgsChannelSettings: () -> Unit,
    onSaveDeviceName: (String) -> Unit,
    onSendTestPush: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val focusManager = LocalFocusManager.current
    var nameDraft by remember(state.preferences.deviceName) {
        mutableStateOf(state.preferences.deviceName)
    }
    var advancedOpen by remember { mutableStateOf(false) }

    // Card 1: Server Pairing & Connection
    ServerConnectionSection(
        state = state,
        onOpenQrScanner = onOpenQrScanner,
        onOpenPasteDialog = onOpenPasteDialog,
        onTestConnection = onTestConnection,
        onRequestUnpair = onRequestUnpair,
        onScanLan = onScanLan,
        onSelectDiscovered = onSelectDiscovered,
        onDraftUrlChange = onDraftUrlChange,
        onDraftTokenChange = onDraftTokenChange,
        onSaveManual = onSaveManual,
    )

    // Card 2: OTP Alerts & Floating Island / Android 16 Live Updates
    OtpAlertsAndIslandCard(
        state = state,
        onReversePushToggle = onReversePushToggle,
        onAutoCopyEmailOtpToggle = onAutoCopyEmailOtpToggle,
        onLockScreenMaskToggle = onLockScreenMaskToggle,
        onNativeLiveUpdatesToggle = onNativeLiveUpdatesToggle,
        onOpenPromotedSettings = onOpenPromotedSettings,
        onFloatingIslandToggle = onFloatingIslandToggle,
        onOpenOverlaySettings = onOpenOverlaySettings,
        onFloatingIslandOffsetChange = onFloatingIslandOffsetChange,
        onPreviewOtpAlert = onPreviewOtpAlert,
    )

    // Card 3: Privacy & Background Keepalive Preferences
    LinearCard {
        Text(
            text = "隐私与后台策略",
            style = MaterialTheme.typography.titleMedium,
            color = p.ink,
        )
        Spacer(Modifier.height(12.dp))

        SettingToggleRow(
            title = "本地脱敏模式 (仅传验证码)",
            subtitle = "在手机本地提取验证码与品牌来源后仅上传结果, 不向服务端发送原始短信正文",
            checked = state.preferences.redactedMode,
            onCheckedChange = onRedactedToggle,
        )

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        SettingToggleRow(
            title = "息屏保持实时连接",
            subtitle = "默认关闭。开启后在息屏待机期间定期轻唤醒校准长连接（需忽略电池优化，每小时约增加 0.3%–0.8% 待机耗电）；关闭时来短信或亮屏仍会瞬间自动恢复。",
            checked = state.preferences.screenOffKeepaliveEnabled,
            onCheckedChange = onScreenOffKeepaliveToggle,
        )

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        SettingToggleRow(
            title = "从最近任务隐藏",
            subtitle = "应用卡片不出现在多任务列表中，减少一键清理误杀；需配合自启动与省电无限制使用",
            checked = state.preferences.excludeFromRecents,
            onCheckedChange = onExcludeFromRecentsToggle,
        )

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "隐藏常驻保活通知",
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                )
                StatusPill(
                    text = if (state.fgsChannelHidden) "已隐藏" else "显示中",
                    tone = if (state.fgsChannelHidden) PillTone.SUCCESS else PillTone.NEUTRAL,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = "仅关闭常驻状态通道，不掉保活且不影响新验证码弹窗与灵动岛",
                style = MaterialTheme.typography.bodySmall,
                color = p.inkMuted,
            )
            Spacer(Modifier.height(8.dp))
            SecondaryActionButton(
                text = "前往关闭常驻通道",
                onClick = onOpenFgsChannelSettings,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(14.dp))
        HorizontalDivider(thickness = 1.dp, color = p.border)
        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = nameDraft,
            onValueChange = {
                nameDraft = it
                onSaveDeviceName(it)
            },
            label = { Text("设备显示名称 (自动保存)") },
            supportingText = {
                Text(
                    text = "桌面端与浏览器扩展将显示为「短信 · ${nameDraft.ifBlank { "Android 手机" }} (SIM1)」",
                    color = p.inkFaint,
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            colors = fy1TextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
    }

    // Keep-Alive Checklist (moved here automatically once all 6/6 steps are complete)
    if (state.isKeepAliveReady) {
        PermissionsAndRomCard(
            permissions = state.permissions,
            preferences = state.preferences,
            romGuide = state.romGuide,
            onRequestSmsPermission = onRequestSmsPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
            onRequestIgnoreBattery = onRequestIgnoreBattery,
            onOpenOemAutostart = onOpenOemAutostart,
            onOpenOemBackgroundPower = onOpenOemBackgroundPower,
            onToggleAutostartConfirmed = onToggleAutostartConfirmed,
            onTogglePowerConfirmed = onTogglePowerConfirmed,
            onToggleRecentsLockConfirmed = onToggleRecentsLockConfirmed,
            onOpenAppDetails = onOpenAppDetails,
        )
    }

    // Collapsible Advanced Settings
    LinearCard(contentPadding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { advancedOpen = !advancedOpen }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "高级设置",
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                Text(
                    text = "联调模拟测试工具",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                )
            }
            Icon(
                imageVector = if (advancedOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = if (advancedOpen) "收起高级设置" else "展开高级设置",
                tint = p.inkMuted,
            )
        }

        if (advancedOpen) {
            HorizontalDivider(thickness = 1.dp, color = p.border)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Text(
                    text = "手机联调测试码模拟",
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "向当前已绑定的服务端发送一条模拟短信验证码, 用于验证局域网推码与自动填充链路.",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
                Spacer(Modifier.height(10.dp))
                SecondaryActionButton(
                    text = if (state.simulatePushBusy) "投递中…" else "发送手机联调测试码",
                    icon = Icons.AutoMirrored.Outlined.Send,
                    enabled = state.pairedCredentials != null && !state.simulatePushBusy,
                    onClick = onSendTestPush,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.pairedCredentials == null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "请先在上方完成服务端配对后再发送测试码.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkFaint,
                    )
                }
            }
        }
    }

    // Subtle 1-line security footnote (replaces old wall-of-text boundary card)
    Text(
        text = "凭据存于本机硬件密钥库 · 验证码严格驻留内存，零落盘、零云端中转",
        style = MaterialTheme.typography.labelMedium,
        color = p.inkFaint,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = p.ink,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = p.inkMuted,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = fy1SwitchColors(),
        )
    }
}

@Composable
private fun PastePairingPayloadDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val clipboard = LocalClipboardManager.current
    var text by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val clip = clipboard.getText()?.text?.trim().orEmpty()
        if (clip.startsWith("{") && clip.contains("pairingToken")) {
            text = clip
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        titleContentColor = p.ink,
        textContentColor = p.inkMuted,
        title = { Text("粘贴配对二维码内容") },
        text = {
            Column {
                Text(
                    text = "粘贴从 Fy1OTP 桌面端二维码解码出的 JSON 配对文本:",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("""{"v":1,"endpoints":[...],"pairingToken":"..."}""") },
                    minLines = 3,
                    maxLines = 6,
                    textStyle = TabularMonoStyle.copy(color = p.ink),
                    colors = fy1TextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = { onConfirm(text) },
            ) {
                Text("验证并配对", color = p.accentStrong, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = p.inkMuted)
            }
        },
    )
}

@Composable
private fun fy1SwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = LocalFy1OtpPalette.current.primaryFg,
    checkedTrackColor = LocalFy1OtpPalette.current.primaryBg,
    uncheckedThumbColor = LocalFy1OtpPalette.current.inkMuted,
    uncheckedTrackColor = LocalFy1OtpPalette.current.surfaceSubtle,
    uncheckedBorderColor = LocalFy1OtpPalette.current.borderStrong,
)

@Composable
private fun fy1TextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = LocalFy1OtpPalette.current.ink,
    unfocusedTextColor = LocalFy1OtpPalette.current.ink,
    focusedContainerColor = LocalFy1OtpPalette.current.surfaceSubtle,
    unfocusedContainerColor = LocalFy1OtpPalette.current.surfaceSubtle,
    focusedBorderColor = LocalFy1OtpPalette.current.accentStrong,
    unfocusedBorderColor = LocalFy1OtpPalette.current.border,
    focusedLabelColor = LocalFy1OtpPalette.current.accentStrong,
    unfocusedLabelColor = LocalFy1OtpPalette.current.inkMuted,
    cursorColor = LocalFy1OtpPalette.current.accentStrong,
)
