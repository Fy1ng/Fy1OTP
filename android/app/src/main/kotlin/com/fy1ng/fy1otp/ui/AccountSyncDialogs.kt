package com.fy1ng.fy1otp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.fy1ng.fy1otp.imap.ACCOUNT_SYNC_KIND
import com.fy1ng.fy1otp.imap.AccountSyncDecision
import com.fy1ng.fy1otp.imap.AccountSyncMatchKind
import com.fy1ng.fy1otp.imap.AccountSyncPreviewEntry
import com.fy1ng.fy1otp.imap.ImapProviderPresets
import com.fy1ng.fy1otp.ui.theme.LocalFy1OtpPalette
import com.fy1ng.fy1otp.ui.theme.PillTone
import com.fy1ng.fy1otp.ui.theme.PrimaryActionButton
import com.fy1ng.fy1otp.ui.theme.SecondaryActionButton
import com.fy1ng.fy1otp.ui.theme.StatusPill

@Composable
internal fun PasteAccountSyncPayloadDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val clipboard = LocalClipboardManager.current
    var text by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val clip = clipboard.getText()?.text?.trim().orEmpty()
        if (clip.startsWith("{") && clip.contains(ACCOUNT_SYNC_KIND)) {
            text = clip
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        titleContentColor = p.ink,
        textContentColor = p.inkMuted,
        title = { Text("粘贴电脑同步文本") },
        text = {
            Column {
                Text(
                    text = "粘贴电脑端「同步邮箱到手机」弹窗中复制的一次性同步 JSON 文本（90 秒有效，领取一次即失效）：",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkMuted,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 5,
                    placeholder = { Text("{\"v\":1,\"kind\":\"account_sync\",...}") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.border,
                        focusedTextColor = p.ink,
                        unfocusedTextColor = p.ink,
                        focusedContainerColor = p.surfaceSubtle,
                        unfocusedContainerColor = p.surfaceSubtle,
                    ),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.trim().isNotEmpty(),
                onClick = { onConfirm(text.trim()) },
            ) {
                Text("拉取并解密", color = p.accentStrong, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = p.inkMuted)
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountSyncImportDialog(
    entries: List<AccountSyncPreviewEntry>,
    errorNotice: InlineNotice?,
    onSetDecision: (index: Int, decision: AccountSyncDecision, targetId: String?) -> Unit,
    onApplyBatchConflicts: (overwriteAll: Boolean) -> Unit,
    onConfirmImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val scrollState = rememberScrollState()

    val selectedCount = entries.count { it.decision != AccountSyncDecision.SKIP }
    val singleConflicts = entries.filter { it.matchKind == AccountSyncMatchKind.CONFLICT_SINGLE }
    val singleConflictCount = singleConflicts.size
    val allSingleConflictsSkip = singleConflictCount > 0 &&
        singleConflicts.all { it.decision == AccountSyncDecision.SKIP }
    val allSingleConflictsOverwrite = singleConflictCount > 0 &&
        singleConflicts.all { it.decision == AccountSyncDecision.OVERWRITE_EXISTING }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 700.dp),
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "确认同步邮箱 (${entries.size})",
                            style = MaterialTheme.typography.titleMedium,
                            color = p.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "已在本机解密，确认后写入手机硬件加密库；可逐项自定义冲突策略",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkFaint,
                        )
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "关闭",
                            tint = p.inkMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = p.border)

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (errorNotice != null) {
                        NoticeBanner(
                            tone = errorNotice.tone,
                            text = errorNotice.text,
                            onDismiss = null,
                        )
                    }

                    if (singleConflictCount > 0) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(p.surfaceSubtle)
                                .border(1.dp, p.border, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "发现 $singleConflictCount 个同地址冲突",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = p.ink,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SyncChoiceChip(
                                    label = "全部保留手机原样",
                                    selected = allSingleConflictsSkip,
                                    onClick = { onApplyBatchConflicts(false) },
                                )
                                SyncChoiceChip(
                                    label = "全部覆盖更新",
                                    selected = allSingleConflictsOverwrite,
                                    onClick = { onApplyBatchConflicts(true) },
                                )
                            }
                        }
                    }

                    for (entry in entries) {
                        SyncPreviewAccountCard(
                            entry = entry,
                            onSetDecision = { dec, targetId -> onSetDecision(entry.index, dec, targetId) },
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.surfaceSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VerifiedUser,
                            contentDescription = null,
                            tint = p.accentStrong,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(15.dp),
                        )
                        Text(
                            text = "导入后保持你当前的共存策略（默认电脑在线时自动暂停手机直连，防重复收码）；电脑本机代理不会同步，电脑端已读策略会按开启/关闭映射至手机「复制后自动标已读」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkMuted,
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = p.border)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SecondaryActionButton(
                        text = "取消",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryActionButton(
                        text = if (selectedCount > 0) "确认导入 ($selectedCount)" else "未选择导入项",
                        icon = Icons.Outlined.Check,
                        enabled = selectedCount > 0,
                        onClick = onConfirmImport,
                        modifier = Modifier.weight(1.45f),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncPreviewAccountCard(
    entry: AccountSyncPreviewEntry,
    onSetDecision: (AccountSyncDecision, String?) -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    val item = entry.incoming
    val preset = ImapProviderPresets.byId(item.canonicalProvider)
    val isActive = entry.decision != AccountSyncDecision.SKIP

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isActive) p.surface else p.surfaceSubtle)
            .border(
                width = 1.dp,
                color = if (isActive) p.accentBorder else p.border,
                shape = RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ProviderBrandIcon(providerId = item.canonicalProvider, size = 30.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name.ifBlank { item.email },
                    style = MaterialTheme.typography.titleSmall,
                    color = p.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (item.name.isNotBlank() && item.name != item.email) {
                        "${item.email} · ${preset.displayName}"
                    } else {
                        preset.displayName
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            when (entry.matchKind) {
                AccountSyncMatchKind.NEW -> StatusPill(
                    text = if (item.isMicrosoftOAuth) "新增 · 需独立授权" else "新增",
                    tone = if (item.isMicrosoftOAuth) PillTone.WARN else PillTone.SUCCESS,
                )

                AccountSyncMatchKind.CONFLICT_SINGLE -> StatusPill(
                    text = "同地址冲突",
                    tone = PillTone.WARN,
                )

                AccountSyncMatchKind.CONFLICT_AMBIGUOUS -> StatusPill(
                    text = "多候选冲突",
                    tone = PillTone.WARN,
                )

                AccountSyncMatchKind.UNSUPPORTED_GOOGLE_OAUTH -> StatusPill(
                    text = "需应用密码",
                    tone = PillTone.NEUTRAL,
                )
            }
        }

        if (entry.hint.isNotBlank()) {
            Text(
                text = entry.hint,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
                color = p.inkMuted,
            )
        }

        when (entry.matchKind) {
            AccountSyncMatchKind.NEW -> {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SyncChoiceChip(
                        label = if (item.isMicrosoftOAuth) "导入账号配置" else "导入并直连",
                        selected = entry.decision == AccountSyncDecision.IMPORT_NEW,
                        onClick = { onSetDecision(AccountSyncDecision.IMPORT_NEW, null) },
                    )
                    SyncChoiceChip(
                        label = "跳过",
                        selected = entry.decision == AccountSyncDecision.SKIP,
                        onClick = { onSetDecision(AccountSyncDecision.SKIP, null) },
                    )
                }
            }

            AccountSyncMatchKind.CONFLICT_SINGLE -> {
                val targetId = entry.candidateTargets.firstOrNull()?.id
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SyncChoiceChip(
                        label = "保留手机原配置",
                        selected = entry.decision == AccountSyncDecision.SKIP,
                        onClick = { onSetDecision(AccountSyncDecision.SKIP, targetId) },
                    )
                    SyncChoiceChip(
                        label = when {
                            entry.singleTargetPreservesPhoneOAuth -> "覆盖配置（保留手机令牌）"
                            item.isMicrosoftOAuth -> "覆盖更新（需重授权）"
                            else -> "覆盖更新"
                        },
                        selected = entry.decision == AccountSyncDecision.OVERWRITE_EXISTING,
                        onClick = {
                            if (targetId != null) {
                                onSetDecision(AccountSyncDecision.OVERWRITE_EXISTING, targetId)
                            }
                        },
                    )
                    SyncChoiceChip(
                        label = "作为新副本导入",
                        selected = entry.decision == AccountSyncDecision.IMPORT_NEW,
                        onClick = { onSetDecision(AccountSyncDecision.IMPORT_NEW, null) },
                    )
                }
            }

            AccountSyncMatchKind.CONFLICT_AMBIGUOUS -> {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SyncChoiceChip(
                        label = "跳过",
                        selected = entry.decision == AccountSyncDecision.SKIP,
                        onClick = { onSetDecision(AccountSyncDecision.SKIP, null) },
                    )
                    SyncChoiceChip(
                        label = "作为新副本导入",
                        selected = entry.decision == AccountSyncDecision.IMPORT_NEW,
                        onClick = { onSetDecision(AccountSyncDecision.IMPORT_NEW, null) },
                    )
                    for (cand in entry.candidateTargets) {
                        val picked = entry.decision == AccountSyncDecision.OVERWRITE_EXISTING &&
                            entry.selectedTargetId == cand.id
                        SyncChoiceChip(
                            label = "覆盖 ${cand.name.take(12)} (${cand.mailbox})",
                            selected = picked,
                            onClick = { onSetDecision(AccountSyncDecision.OVERWRITE_EXISTING, cand.id) },
                        )
                    }
                }
            }

            AccountSyncMatchKind.UNSUPPORTED_GOOGLE_OAUTH -> {
                // Informational only; cannot save empty-password account into store.
            }
        }
    }
}

@Composable
private fun SyncChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = 30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) p.accentSoft else p.surfaceSubtle)
            .border(
                width = 1.dp,
                color = if (selected) p.accentBorder else p.border,
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (selected) p.accentStrong else p.inkMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
