package com.kaspakinetic.wallet.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kaspakinetic.wallet.core.update.ApkInstallStage
import com.kaspakinetic.wallet.core.update.AppUpdateUiState
import com.kaspakinetic.wallet.core.update.SignedUpdateManifest
import com.kaspakinetic.wallet.ui.glass.ContinuousCornerShape
import com.kaspakinetic.wallet.ui.glass.FluidGlassButton
import com.kaspakinetic.wallet.ui.glass.FluidGlassDialog
import com.kaspakinetic.wallet.ui.glass.LocalGlassDarkTheme
import com.kaspakinetic.wallet.ui.glass.LocalReduceTransparency
import com.kaspakinetic.wallet.ui.glass.glassPrimaryContentColor
import com.kaspakinetic.wallet.ui.glass.glassSecondaryContentColor
import com.kaspakinetic.wallet.ui.locale.LocalKineticStrings
import com.kaspakinetic.wallet.ui.locale.LocalWalletStrings
import com.kaspakinetic.wallet.ui.locale.safeFormatLocalized
import com.kaspakinetic.wallet.ui.theme.readableAccentInk
import kotlin.math.roundToInt

/**
 * Kaspire-style cryptographically verified 1-click Android update dialog adapted strictly
 * into Kinetic Aero frosted glass styling.
 */
@Composable
fun SignedAppUpdateDialog(
    manifest: SignedUpdateManifest,
    updateState: AppUpdateUiState,
    onUpdateNow: () -> Unit,
    onCancelDownload: () -> Unit,
    onRemindLater: () -> Unit,
    onDismiss: () -> Unit,
) {
    val walletStrings = LocalWalletStrings.current
    val kineticStrings = LocalKineticStrings.current
    val context = LocalContext.current
    val isDark = LocalGlassDarkTheme.current
    val reduceTransparency = LocalReduceTransparency.current
    val accentInk = readableAccentInk(MaterialTheme.colorScheme.primary, isDark)

    val stage = updateState.installStage
    val busy = stage == ApkInstallStage.DOWNLOADING || stage == ApkInstallStage.VERIFYING

    val insetShape = ContinuousCornerShape(16.dp)
    val insetBg = when {
        reduceTransparency -> MaterialTheme.colorScheme.surfaceContainerHigh
        isDark -> Color.White.copy(alpha = 0.08f)
        else -> Color.White.copy(alpha = 0.58f)
    }
    val insetBorder = when {
        reduceTransparency -> MaterialTheme.colorScheme.outlineVariant
        isDark -> Color.White.copy(alpha = 0.16f)
        else -> Color.White.copy(alpha = 0.84f)
    }

    FluidGlassDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        dismissOnBackPress = !busy,
        dismissOnClickOutside = !busy,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.SystemUpdate,
                    contentDescription = null,
                    tint = accentInk,
                    modifier = Modifier.size(22.dp),
                )
                MarqueeText(
                    text = safeFormatLocalized(walletStrings.updateDialogTitleFmt, manifest.version),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = glassPrimaryContentColor(),
                    modifier = Modifier.weight(1f),
                )
            }
        },
        actions = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (busy) {
                    FluidGlassButton(
                        modifier = Modifier.fillMaxWidth(),
                        destructive = true,
                        useBackdropCapture = false,
                        lockParentGestures = true,
                        onClick = onCancelDownload,
                    ) {
                        Text(
                            text = kineticStrings.cancel,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                } else {
                    FluidGlassButton(
                        modifier = Modifier.fillMaxWidth(),
                        accent = true,
                        useBackdropCapture = false,
                        lockParentGestures = true,
                        onClick = onUpdateNow,
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        MarqueeText(
                            text = when (stage) {
                                ApkInstallStage.PERMISSION_REQUIRED -> walletStrings.updateContinueInstallButton
                                ApkInstallStage.INSTALLER_OPENED -> walletStrings.updateOpenInstallerAgainButton
                                else -> walletStrings.updateNowButton
                            },
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    FluidGlassButton(
                        modifier = Modifier.fillMaxWidth(),
                        useBackdropCapture = false,
                        lockParentGestures = false,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manifest.releaseNotesUrl)))
                            }
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        MarqueeText(walletStrings.updateOpenGithubReleaseButton, fontWeight = FontWeight.SemiBold)
                    }

                    FluidGlassButton(
                        modifier = Modifier.fillMaxWidth(),
                        useBackdropCapture = false,
                        lockParentGestures = false,
                        onClick = onRemindLater,
                    ) {
                        Text(
                            text = walletStrings.updateRemindLaterButton,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        },
    ) {
        Text(
            text = walletStrings.updateDialogBody,
            style = MaterialTheme.typography.bodyMedium,
            color = glassPrimaryContentColor(),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(insetShape)
                .background(insetBg, insetShape)
                .border(0.85.dp, insetBorder, insetShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.VerifiedUser,
                    contentDescription = null,
                    tint = accentInk,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = safeFormatLocalized(walletStrings.updateSignedBadgeFmt, manifest.version, manifest.build),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = accentInk,
                )
            }
            if (manifest.releaseNotes.isNotBlank()) {
                Text(
                    text = manifest.releaseNotes,
                    style = MaterialTheme.typography.bodySmall,
                    color = glassPrimaryContentColor(),
                )
            }
            Text(
                text = "SHA-256: ${manifest.sha256.take(16)}…${manifest.sha256.takeLast(12)}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = glassSecondaryContentColor(),
            )
        }

        if (busy) {
            val prog = updateState.downloadProgress
            val dlMb = updateState.downloadedBytes / (1024.0 * 1024.0)
            val totMb = updateState.totalBytes / (1024.0 * 1024.0)
            if (stage == ApkInstallStage.DOWNLOADING && prog != null) {
                LinearProgressIndicator(
                    progress = { prog.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(ContinuousCornerShape(6.dp)),
                )
                val progressText = if (updateState.totalBytes > 0L) {
                    safeFormatLocalized(walletStrings.updateDownloadingMbFmt, (prog * 100f).roundToInt(), dlMb, totMb)
                } else {
                    safeFormatLocalized(walletStrings.updateDownloadingFmt, (prog * 100f).roundToInt())
                }
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.labelSmall,
                    color = glassSecondaryContentColor(),
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(ContinuousCornerShape(6.dp)),
                )
                Text(
                    text = when {
                        stage == ApkInstallStage.VERIFYING -> walletStrings.updateVerifyingSha256
                        updateState.downloadedBytes > 0L -> safeFormatLocalized(walletStrings.updateDownloadingUnknownMbFmt, dlMb)
                        else -> walletStrings.updateDownloadingIndeterminate
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = glassSecondaryContentColor(),
                )
            }
        }

        if (stage == ApkInstallStage.PERMISSION_REQUIRED) {
            Text(
                text = walletStrings.updatePermissionRequiredNote,
                style = MaterialTheme.typography.bodySmall,
                color = accentInk,
            )
        }

        if (stage == ApkInstallStage.INSTALLER_OPENED) {
            Text(
                text = walletStrings.updateInstallerOpenedNote,
                style = MaterialTheme.typography.bodySmall,
                color = glassSecondaryContentColor(),
            )
        }

        updateState.installError?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
