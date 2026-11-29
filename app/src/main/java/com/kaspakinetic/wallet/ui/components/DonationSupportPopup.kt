package com.kaspakinetic.wallet.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kaspakinetic.wallet.data.repository.PeriodicLaunchPromptKind
import com.kaspakinetic.wallet.ui.glass.ContinuousCornerShape
import com.kaspakinetic.wallet.ui.glass.FluidGlassButton
import com.kaspakinetic.wallet.ui.glass.FluidGlassDialog
import com.kaspakinetic.wallet.ui.glass.FluidGlassIconButton
import com.kaspakinetic.wallet.ui.glass.FluidGlassSwitch
import com.kaspakinetic.wallet.ui.glass.LocalGlassDarkTheme
import com.kaspakinetic.wallet.ui.glass.LocalReduceTransparency
import com.kaspakinetic.wallet.ui.glass.glassPrimaryContentColor
import com.kaspakinetic.wallet.ui.glass.glassSecondaryContentColor
import com.kaspakinetic.wallet.ui.locale.LocalWalletStrings
import com.kaspakinetic.wallet.ui.theme.readableAccentInk

const val DEVELOPER_DONATION_KASPA_ADDRESS =
    "kaspa:qp2kf6gf8py4gy7xe77gkey54vxacc7xslxm5qcwfw268wwurfqacyznv5cuk"
const val DEVELOPER_DONATION_DOT_K_ADDRESS = "funding.k"

/**
 * Staggered every-5-launches Kinetic Aero frosted modal popup (strictly ONE prompt per launch):
 * - [PeriodicLaunchPromptKind.DONATION]: Developer donation prompt with copyable Kaspa L1 + dot.k
 *   addresses and "Don't show again".
 * - [PeriodicLaunchPromptKind.QUICK_TIPS]: Live "Disable transparency" performance tip + all 4
 *   contact channels (X/Twitter, Email, GitHub, KaChat) with tap-to-open/copy and "Don't show again".
 * - [PeriodicLaunchPromptKind.COVENANTS_BACKUP]: Covenants `.kinetic` backup reminder with
 *   "Download Latest .kinetic" and "Don't show again".
 */
@Composable
fun DonationSupportPopup(
    promptKind: PeriodicLaunchPromptKind = PeriodicLaunchPromptKind.DONATION,
    reduceTransparency: Boolean,
    onReduceTransparencyChanged: (Boolean) -> Unit,
    onOptOutSelected: () -> Unit,
    onTipsOptOutSelected: () -> Unit = {},
    onCovenantsReminderOptOutSelected: () -> Unit = {},
    onDownloadKineticBackup: () -> Unit = {},
    onCopiedMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val walletStrings = LocalWalletStrings.current
    val context = LocalContext.current
    val isDark = LocalGlassDarkTheme.current
    val localReduceTransparency = LocalReduceTransparency.current
    val accentInk = readableAccentInk(MaterialTheme.colorScheme.primary, isDark)

    var dontShowAgain by remember(promptKind) { mutableStateOf(false) }

    fun persistOptOutIfChecked() {
        if (!dontShowAgain) return
        when (promptKind) {
            PeriodicLaunchPromptKind.DONATION -> onOptOutSelected()
            PeriodicLaunchPromptKind.QUICK_TIPS -> onTipsOptOutSelected()
            PeriodicLaunchPromptKind.COVENANTS_BACKUP -> onCovenantsReminderOptOutSelected()
        }
    }

    val cardShape = ContinuousCornerShape(18.dp)
    val cardBg = when {
        localReduceTransparency -> MaterialTheme.colorScheme.surfaceContainerHighest
        isDark -> Color.White.copy(alpha = 0.08f)
        else -> Color.White.copy(alpha = 0.56f)
    }
    val cardBorder = when {
        localReduceTransparency -> MaterialTheme.colorScheme.outlineVariant
        isDark -> Color.White.copy(alpha = 0.16f)
        else -> Color.White.copy(alpha = 0.85f)
    }

    FluidGlassDialog(
        onDismissRequest = {
            persistOptOutIfChecked()
            onDismiss()
        },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = when (promptKind) {
                        PeriodicLaunchPromptKind.DONATION -> Icons.Default.Favorite
                        PeriodicLaunchPromptKind.QUICK_TIPS -> Icons.Default.Tune
                        PeriodicLaunchPromptKind.COVENANTS_BACKUP -> Icons.Default.Backup
                    },
                    contentDescription = null,
                    tint = accentInk,
                    modifier = Modifier.size(22.dp),
                )
                MarqueeText(
                    text = when (promptKind) {
                        PeriodicLaunchPromptKind.DONATION -> walletStrings.supportPopupTitle
                        PeriodicLaunchPromptKind.QUICK_TIPS -> walletStrings.supportTipsTitle
                        PeriodicLaunchPromptKind.COVENANTS_BACKUP -> walletStrings.covReminderPopupTitle
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = glassPrimaryContentColor(),
                    modifier = Modifier.weight(1f),
                )
            }
        },
        actions = {
            if (promptKind == PeriodicLaunchPromptKind.COVENANTS_BACKUP) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FluidGlassButton(
                        modifier = Modifier.fillMaxWidth(),
                        accent = true,
                        useBackdropCapture = false,
                        lockParentGestures = true,
                        onClick = {
                            persistOptOutIfChecked()
                            onDownloadKineticBackup()
                            onDismiss()
                        },
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        MarqueeText(
                            text = walletStrings.covReminderDownloadButton,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    FluidGlassButton(
                        modifier = Modifier.fillMaxWidth(),
                        useBackdropCapture = false,
                        lockParentGestures = false,
                        onClick = {
                            persistOptOutIfChecked()
                            onDismiss()
                        },
                    ) {
                        Text(walletStrings.done, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                FluidGlassButton(
                    modifier = Modifier.fillMaxWidth(),
                    accent = true,
                    useBackdropCapture = false,
                    lockParentGestures = true,
                    onClick = {
                        persistOptOutIfChecked()
                        onDismiss()
                    },
                ) {
                    Text(
                        text = walletStrings.done,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        },
    ) {
        when (promptKind) {
            PeriodicLaunchPromptKind.DONATION -> {
                Text(
                    text = walletStrings.supportPopupMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = glassPrimaryContentColor(),
                )

                DonationAddressRow(
                    label = walletStrings.supportKaspaAddressLabel,
                    address = DEVELOPER_DONATION_KASPA_ADDRESS,
                    monospace = true,
                    shape = cardShape,
                    bg = cardBg,
                    border = cardBorder,
                    onCopy = {
                        copyTextToClipboard(context, walletStrings.supportKaspaAddressLabel, DEVELOPER_DONATION_KASPA_ADDRESS)
                        onCopiedMessage(walletStrings.copiedToClipboard)
                    },
                )

                DonationAddressRow(
                    label = walletStrings.supportDotKLabel,
                    address = DEVELOPER_DONATION_DOT_K_ADDRESS,
                    monospace = false,
                    shape = cardShape,
                    bg = cardBg,
                    border = cardBorder,
                    onCopy = {
                        copyTextToClipboard(context, walletStrings.supportDotKLabel, DEVELOPER_DONATION_DOT_K_ADDRESS)
                        onCopiedMessage(walletStrings.copiedToClipboard)
                    },
                )
            }

            PeriodicLaunchPromptKind.QUICK_TIPS -> {
                // Live Disable Transparency performance tip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(cardBg, cardShape)
                        .border(0.85.dp, cardBorder, cardShape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = walletStrings.supportLagTipPrompt,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = glassPrimaryContentColor(),
                        modifier = Modifier.weight(1f),
                    )
                    FluidGlassSwitch(
                        checked = reduceTransparency,
                        onCheckedChange = onReduceTransparencyChanged,
                    )
                }

                // All 4 Contact Channels Card (X/Twitter, Email, GitHub, KaChat)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(cardBg, cardShape)
                        .border(0.85.dp, cardBorder, cardShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = walletStrings.supportContactSectionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = glassSecondaryContentColor(),
                    )
                    QuickContactChannelRow(
                        icon = Icons.Default.Public,
                        label = "X (Twitter)",
                        value = "@KaspaKinetic",
                        accentInk = accentInk,
                        showOpenIcon = true,
                        onOpen = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://x.com/KaspaKinetic")))
                            }
                        },
                        onCopy = {
                            copyTextToClipboard(context, "X (Twitter)", "https://x.com/KaspaKinetic")
                            onCopiedMessage(walletStrings.copiedToClipboard)
                        },
                    )
                    QuickContactChannelRow(
                        icon = Icons.Default.Email,
                        label = walletStrings.settingsAboutEmailLabel,
                        value = "kaspakinetic@gmail.com",
                        accentInk = accentInk,
                        showOpenIcon = true,
                        onOpen = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:kaspakinetic@gmail.com")))
                            }
                        },
                        onCopy = {
                            copyTextToClipboard(context, walletStrings.settingsAboutEmailLabel, "kaspakinetic@gmail.com")
                            onCopiedMessage(walletStrings.copiedToClipboard)
                        },
                    )
                    QuickContactChannelRow(
                        icon = Icons.Default.Code,
                        label = "GitHub",
                        value = "github.com/KaspaKinetic/Kaspa-Kinetic",
                        accentInk = accentInk,
                        showOpenIcon = true,
                        onOpen = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/KaspaKinetic/Kaspa-Kinetic")))
                            }
                        },
                        onCopy = {
                            copyTextToClipboard(context, "GitHub", "https://github.com/KaspaKinetic/Kaspa-Kinetic")
                            onCopiedMessage(walletStrings.copiedToClipboard)
                        },
                    )
                    QuickContactChannelRow(
                        icon = Icons.Default.ChatBubbleOutline,
                        label = walletStrings.settingsAboutKaChatLabel,
                        value = "kaspakinetic.kachat",
                        accentInk = accentInk,
                        showOpenIcon = false,
                        onOpen = {
                            copyTextToClipboard(context, walletStrings.settingsAboutKaChatLabel, "kaspakinetic.kachat")
                            onCopiedMessage(walletStrings.copiedToClipboard)
                        },
                        onCopy = {
                            copyTextToClipboard(context, walletStrings.settingsAboutKaChatLabel, "kaspakinetic.kachat")
                            onCopiedMessage(walletStrings.copiedToClipboard)
                        },
                    )
                }
            }

            PeriodicLaunchPromptKind.COVENANTS_BACKUP -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(cardBg, cardShape)
                        .border(0.85.dp, cardBorder, cardShape)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = walletStrings.covReminderPopupBody,
                        style = MaterialTheme.typography.bodyMedium,
                        color = glassPrimaryContentColor(),
                    )
                }
            }
        }

        // Consistent "Don't show again" toggle across all 3 periodic prompts
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { dontShowAgain = !dontShowAgain }
                .padding(vertical = 2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = dontShowAgain,
                    onCheckedChange = { dontShowAgain = it },
                    colors = CheckboxDefaults.colors(
                        checkedColor = MaterialTheme.colorScheme.primary,
                        uncheckedColor = glassPrimaryContentColor().copy(alpha = 0.72f),
                    ),
                )
                Text(
                    text = walletStrings.supportDontShowAgain,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = glassPrimaryContentColor(),
                )
            }
            AnimatedVisibility(
                visible = dontShowAgain,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Text(
                    text = walletStrings.supportWontBotherAgain,
                    style = MaterialTheme.typography.labelMedium,
                    color = accentInk,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 14.dp, bottom = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun QuickContactChannelRow(
    icon: ImageVector,
    label: String,
    value: String,
    accentInk: Color,
    showOpenIcon: Boolean,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ContinuousCornerShape(12.dp))
            .clickable(onClick = onOpen)
            .padding(vertical = 3.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accentInk,
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = glassPrimaryContentColor(),
                )
                if (showOpenIcon) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = glassSecondaryContentColor(),
                        modifier = Modifier.size(11.dp),
                    )
                }
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = accentInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FluidGlassIconButton(
            onClick = onCopy,
            size = 32.dp,
            useBackdropCapture = false,
            lockParentGestures = false,
        ) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = label,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

@Composable
private fun DonationAddressRow(
    label: String,
    address: String,
    monospace: Boolean,
    shape: ContinuousCornerShape,
    bg: Color,
    border: Color,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg, shape)
            .border(0.85.dp, border, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = glassSecondaryContentColor(),
            )
            Text(
                text = address,
                style = if (monospace) {
                    MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                } else {
                    MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                },
                color = glassPrimaryContentColor(),
            )
        }
        Spacer(Modifier.width(2.dp))
        FluidGlassIconButton(
            onClick = onCopy,
            size = 36.dp,
            useBackdropCapture = false,
            lockParentGestures = false,
        ) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = label,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
