package com.kaspakinetic.wallet.ui.main

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.automirrored.filled.MergeType
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.kaspakinetic.wallet.core.model.KasFormat
import com.kaspakinetic.wallet.ui.components.HighlightedKaspaAddressText
import com.kaspakinetic.wallet.ui.components.copyTextToClipboard
import com.kaspakinetic.wallet.ui.explore.ExplorePlaceholderKind
import com.kaspakinetic.wallet.ui.explore.StageBadgePill
import com.kaspakinetic.wallet.ui.glass.ContinuousCornerShape
import com.kaspakinetic.wallet.ui.glass.FluidGlassButton
import com.kaspakinetic.wallet.ui.glass.FluidGlassDialog
import com.kaspakinetic.wallet.ui.glass.FluidGlassIconButton
import com.kaspakinetic.wallet.ui.glass.FluidGlassTextField
import com.kaspakinetic.wallet.ui.glass.FluidSprings
import com.kaspakinetic.wallet.ui.glass.GlassPreset
import com.kaspakinetic.wallet.ui.glass.LocalGlassBackdrop
import com.kaspakinetic.wallet.ui.glass.LocalGlassDarkTheme
import com.kaspakinetic.wallet.ui.glass.LocalOverlayBackdrop
import com.kaspakinetic.wallet.ui.glass.LocalReduceTransparency
import com.kaspakinetic.wallet.ui.glass.glassPrimaryContentColor
import com.kaspakinetic.wallet.ui.glass.glassSecondaryContentColor
import com.kaspakinetic.wallet.ui.glass.liquidGlassSurface
import com.kaspakinetic.wallet.ui.locale.LocalKineticStrings
import com.kaspakinetic.wallet.ui.locale.LocalWalletStrings
import com.kaspakinetic.wallet.ui.theme.readableAccentInk

enum class DrawerToolAction {
    WALLET_ADDRESSES,
    CONTACTS,
    COMPOUND,
    ADDRESS_DISCOVERY,
    EXTENDED_PUB_KEY,
    TX_REPORT_CSV,
    SIGN_VERIFY_MESSAGE,
}

@Immutable
data class DrawerWalletItem(
    val id: String,
    val name: String,
    val isWatchOnly: Boolean,
    val balanceSompi: Long,
)

@Immutable
data class WalletDrawerState(
    val activeWalletId: String?,
    val activeWalletName: String,
    val activeWalletIsWatchOnly: Boolean,
    val currentReceiveAddress: String,
    val isTestnet: Boolean,
    val hideBalances: Boolean,
    val wallets: List<DrawerWalletItem>,
)

// Outer visual panel preserves exact Kinetic Aero continuous squircle geometry (ONLY on Sibling 1).
private val DrawerPanelShape = ContinuousCornerShape(
    topStart = 0.dp,
    topEnd = 30.dp,
    bottomStart = 0.dp,
    bottomEnd = 30.dp,
)

// Fast hardware Outline.Rounded shape for internal scrolling rows — avoids Outline.Generic Bezier
// path clipping overhead on mid-range & low-end Android GPUs during scrolling!
private val DrawerItemShape = RoundedCornerShape(14.dp)

@Composable
fun WalletDrawerOverlay(
    visible: Boolean,
    drawerState: WalletDrawerState,
    onDismiss: () -> Unit,
    onSelectWallet: (String) -> Unit,
    onRenameWallet: (String, String) -> Unit,
    onDeleteWallet: (String) -> Unit,
    onAddWallet: () -> Unit,
    onCopyAddress: (String) -> Unit,
    onOpenTool: (DrawerToolAction) -> Unit,
    onOpenExplore: (ExplorePlaceholderKind) -> Unit,
    onOpenBurnKaspa: () -> Unit,
    onOpenDonateMiners: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var shouldRender by remember { mutableStateOf(visible) }
    var isSettledOpen by remember { mutableStateOf(visible) }
    val progress = remember { Animatable(if (visible) 1f else 0f) }

    LaunchedEffect(visible) {
        if (visible) {
            isSettledOpen = false
            val wasUnmounted = !shouldRender
            shouldRender = true
            // Let Frame 1 finish composition + layout cleanly before starting the spring so mid/low-end
            // CPUs never drop the first 2-3 frames of the drawer slide-in!
            if (wasUnmounted) {
                withFrameNanos {}
            }
            progress.animateTo(1f, FluidSprings.sheetExpand())
            isSettledOpen = true
        } else if (shouldRender) {
            isSettledOpen = false
            progress.animateTo(0f, FluidSprings.menuClose())
            shouldRender = false
        }
    }

    if (!shouldRender && !visible) return

    BackHandler(enabled = visible) { onDismiss() }

    val walletStrings = LocalWalletStrings.current
    val kineticStrings = LocalKineticStrings.current
    val context = LocalContext.current
    val isDark = LocalGlassDarkTheme.current
    val reduceTransparency = LocalReduceTransparency.current
    val backdrop = if (reduceTransparency) null else (LocalOverlayBackdrop.current ?: LocalGlassBackdrop.current)
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    val latestDismiss by rememberUpdatedState(onDismiss)
    val latestSelectWallet by rememberUpdatedState(onSelectWallet)
    val latestDeleteWallet by rememberUpdatedState(onDeleteWallet)
    val latestAddWallet by rememberUpdatedState(onAddWallet)
    val latestCopyAddress by rememberUpdatedState(onCopyAddress)
    val latestOpenTool by rememberUpdatedState(onOpenTool)
    val latestOpenExplore by rememberUpdatedState(onOpenExplore)
    val latestOpenBurnKaspa by rememberUpdatedState(onOpenBurnKaspa)
    val latestOpenDonateMiners by rememberUpdatedState(onOpenDonateMiners)
    val latestOpenSettings by rememberUpdatedState(onOpenSettings)

    val listState = rememberLazyListState()
    val allowIdleMarquee by remember(listState) {
        derivedStateOf { isSettledOpen && !listState.isScrollInProgress }
    }

    val drawerWidthDp = 316.dp
    // Tight 18.dp off-screen overscan bleed keeps the start bezel seamlessly anchored even at peak spring overshoot
    val overscanDp = 18.dp
    val drawerWidthPx = with(density) { drawerWidthDp.toPx() }
    val overscanPx = with(density) { overscanDp.toPx() }
    val scrimMaxAlpha = if (isDark) 0.56f else 0.34f

    // Strictly deferred to GPU graphicsLayer phase: ZERO Compose recompositions per animation frame!
    val drawerLayerBlock: GraphicsLayerScope.() -> Unit = remember(progress, drawerWidthPx, overscanPx, isRtl) {
        {
            val p = progress.value.coerceIn(0f, 1.045f)
            val rawTx = -drawerWidthPx * (1f - p) - overscanPx
            translationX = if (isRtl) -rawTx else rawTx
        }
    }

    val unit = if (drawerState.isTestnet) walletStrings.tkasUnit else walletStrings.kasUnit
    val hideBalances = drawerState.hideBalances
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember(drawerState.activeWalletId, drawerState.activeWalletName) {
        mutableStateOf(drawerState.activeWalletName)
    }

    val dividerColor = remember(isDark) {
        if (isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    }
    val accentInk = readableAccentInk(MaterialTheme.colorScheme.primary, isDark)
    val primaryInk = glassPrimaryContentColor()
    val secondaryInk = glassSecondaryContentColor()
    val primaryColor = MaterialTheme.colorScheme.primary
    val rippleIndication = remember(accentInk) { ripple(bounded = true, color = accentInk) }

    // Memoized handlers so every LazyColumn item stays 100% skippable
    val handleSelectWallet = remember {
        { id: String ->
            latestSelectWallet(id)
            latestDismiss()
        }
    }
    val handleDeleteWallet = remember { { id: String -> latestDeleteWallet(id) } }
    val handleAddWallet = remember { { latestDismiss(); latestAddWallet() } }
    val handleOpenWalletAddresses = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.WALLET_ADDRESSES) } }
    val handleOpenContacts = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.CONTACTS) } }
    val handleOpenCompound = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.COMPOUND) } }
    val handleOpenDiscovery = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.ADDRESS_DISCOVERY) } }
    val handleOpenExtendedPubKey = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.EXTENDED_PUB_KEY) } }
    val handleOpenTxCsv = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.TX_REPORT_CSV) } }
    val handleOpenSignVerify = remember { { latestDismiss(); latestOpenTool(DrawerToolAction.SIGN_VERIFY_MESSAGE) } }
    val handleOpenPerformance = remember { { latestDismiss(); latestOpenExplore(ExplorePlaceholderKind.YOUR_PERFORMANCE) } }
    val handleOpenBlockExplorer = remember { { latestDismiss(); latestOpenExplore(ExplorePlaceholderKind.BLOCK_EXPLORER) } }
    val handleOpenNetworkStats = remember { { latestDismiss(); latestOpenExplore(ExplorePlaceholderKind.NETWORK_STATS) } }
    val handleOpenDagViz = remember { { latestDismiss(); latestOpenExplore(ExplorePlaceholderKind.BLOCKDAG_VISUALIZER) } }
    val handleOpenCovenants = remember { { latestDismiss(); latestOpenExplore(ExplorePlaceholderKind.COVENANTS) } }
    val handleOpenBurn = remember { { latestDismiss(); latestOpenBurnKaspa() } }
    val handleOpenDonate = remember { { latestDismiss(); latestOpenDonateMiners() } }
    val handleOpenSettings = remember { { latestDismiss(); latestOpenSettings() } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(52f),
    ) {
        // Draw-phase Scrim — ZERO recompositions during open/close spring animation!
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val a = progress.value.coerceIn(0f, 1f)
                    if (a > 0.001f) {
                        drawRect(Color.Black.copy(alpha = scrimMaxAlpha * a))
                    }
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { latestDismiss() },
                ),
        )

        // Drawer container anchoring TWO decoupled GPU siblings:
        // 1. Pure Kinetic Aero Glass Panel (`GlassPreset.Drawer` with exact DrawerPanelShape squircle
        //    when Transparency ON; pure solid panel with 0 backdrop/blur/offscreen cost when OFF).
        // 2. Foreground Header + Keyed LazyColumn using fast hardware rectangular `clipToBounds()`
        //    (NO full-height Outline.Generic path clipping over scrolling content!).
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .width(drawerWidthDp + overscanDp)
                .fillMaxHeight(),
        ) {
            // Sibling 1: Optical Glass / Opaque Surface (ZERO scrolling children -> 0 backdrop re-captures on scroll!)
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .liquidGlassSurface(
                        shape = DrawerPanelShape,
                        preset = GlassPreset.Drawer,
                        backdrop = backdrop,
                        shadowEnabled = !reduceTransparency,
                        layerBlock = drawerLayerBlock,
                    ),
            )

            // Sibling 2: Isolated Foreground Content (fast rectangular hardware clip, zero Outline.Generic stencil!)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(drawerLayerBlock)
                    .clipToBounds()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(start = 16.dp + overscanDp, end = 16.dp, top = 14.dp, bottom = 14.dp),
            ) {
                // Active Wallet Header (wallet name + edit/rename button + close button)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        DrawerSmartLabel(
                            text = drawerState.activeWalletName.ifBlank { walletStrings.walletNameDefault },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = primaryInk,
                            allowMarquee = allowIdleMarquee,
                        )
                        if (drawerState.activeWalletIsWatchOnly) {
                            Text(
                                text = walletStrings.watchOnlyBadge,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = accentInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (drawerState.activeWalletId != null) {
                        FluidGlassIconButton(
                            onClick = {
                                renameInput = drawerState.activeWalletName
                                showRenameDialog = true
                            },
                            size = 34.dp,
                            useBackdropCapture = false,
                            lockParentGestures = false,
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = walletStrings.renameWalletTitle, modifier = Modifier.size(16.dp))
                        }
                    }
                    FluidGlassIconButton(
                        onClick = { latestDismiss() },
                        size = 34.dp,
                        useBackdropCapture = false,
                        lockParentGestures = false,
                    ) {
                        Icon(Icons.Default.Close, contentDescription = kineticStrings.close, modifier = Modifier.size(16.dp))
                    }
                }

                // Copyable Active Receive Address
                if (drawerState.currentReceiveAddress.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    val activeReceiveAddr = drawerState.currentReceiveAddress
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(DrawerItemShape)
                            .background(primaryColor.copy(alpha = if (isDark) 0.16f else 0.09f))
                            .clickable {
                                copyTextToClipboard(context, "Kaspa Address", activeReceiveAddr)
                                latestCopyAddress(activeReceiveAddr)
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HighlightedKaspaAddressText(
                            address = activeReceiveAddr,
                            maxLines = 1,
                            fontSizeSp = 11.5f,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = walletStrings.copyAddressButton,
                            tint = accentInk,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider(thickness = 0.6.dp, color = dividerColor)
                Spacer(Modifier.height(8.dp))

                // Ultra-lightweight keyed LazyColumn: zero per-row fluidTouchPhysics/Animatables/Outline.Generic
                // so mid-range & low-end CPUs scroll at locked frame pacing!
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    // Wallets Switcher
                    item(key = "sec_wallets", contentType = "section") {
                        DrawerSectionLabel(walletStrings.drawerWalletsSection, accentInk)
                    }
                    items(
                        items = drawerState.wallets,
                        key = { "wallet_${it.id}" },
                        contentType = { "wallet" },
                    ) { w ->
                        DrawerWalletRow(
                            wallet = w,
                            selected = w.id == drawerState.activeWalletId,
                            canDelete = drawerState.wallets.size > 1,
                            hideBalances = hideBalances,
                            unit = unit,
                            maskedAmount = walletStrings.maskedAmount,
                            watchOnlyBadge = walletStrings.watchOnlyBadge,
                            allowMarquee = allowIdleMarquee,
                            isDark = isDark,
                            primaryColor = primaryColor,
                            accentInk = accentInk,
                            primaryInk = primaryInk,
                            secondaryInk = secondaryInk,
                            rippleIndication = rippleIndication,
                            onSelectWalletId = handleSelectWallet,
                            onDeleteWalletId = handleDeleteWallet,
                        )
                    }

                    item(key = "btn_add_wallet", contentType = "add_wallet") {
                        FluidGlassButton(
                            modifier = Modifier.fillMaxWidth(),
                            useBackdropCapture = false,
                            lockParentGestures = false,
                            onClick = handleAddWallet,
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(walletStrings.addWalletButton, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    item(key = "div_tools", contentType = "divider") {
                        DrawerDividerRow(topSpaceDp = 6, color = dividerColor)
                    }

                    // Core Wallet Tools (All 7)
                    item(key = "sec_tools", contentType = "section") {
                        DrawerSectionLabel(walletStrings.drawerToolsSection, accentInk)
                    }
                    item(key = "nav_wallet_addresses", contentType = "nav") {
                        DrawerNavItem(Icons.AutoMirrored.Filled.ListAlt, walletStrings.menuWalletAddresses, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenWalletAddresses)
                    }
                    item(key = "nav_contacts", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Contacts, walletStrings.menuContacts, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenContacts)
                    }
                    item(key = "nav_compound", contentType = "nav") {
                        DrawerNavItem(Icons.AutoMirrored.Filled.MergeType, walletStrings.menuCompoundUtxos, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenCompound)
                    }
                    item(key = "nav_discovery", contentType = "nav") {
                        DrawerNavItem(Icons.Default.TravelExplore, walletStrings.menuAddressDiscovery, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenDiscovery)
                    }
                    item(key = "nav_kpub", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Key, walletStrings.menuExtendedPubKey, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenExtendedPubKey)
                    }
                    item(key = "nav_csv", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Description, walletStrings.menuTxReportCsv, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenTxCsv)
                    }
                    item(key = "nav_sign_verify", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Draw, walletStrings.menuSignVerifyMsg, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenSignVerify)
                    }

                    item(key = "div_explore", contentType = "divider") {
                        DrawerDividerRow(topSpaceDp = 4, color = dividerColor)
                    }

                    // Explore (Live Native Suite)
                    item(key = "sec_explore", contentType = "section") {
                        DrawerSectionLabel(walletStrings.drawerExploreSection, accentInk)
                    }
                    item(key = "nav_performance", contentType = "nav") {
                        DrawerNavItem(Icons.AutoMirrored.Filled.TrendingUp, walletStrings.yourPerformanceTitle, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenPerformance)
                    }
                    item(key = "nav_explorer", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Search, walletStrings.menuBlockExplorer, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenBlockExplorer)
                    }
                    item(key = "nav_stats", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Analytics, walletStrings.menuNetworkStats, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenNetworkStats)
                    }
                    item(key = "nav_dag", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Hub, walletStrings.menuBlockDagVisualizer, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenDagViz)
                    }
                    item(key = "nav_covenants", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Security, walletStrings.menuCovenants, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenCovenants)
                    }

                    item(key = "div_fun", contentType = "divider") {
                        DrawerDividerRow(topSpaceDp = 4, color = dividerColor)
                    }

                    // Fun stuff
                    item(key = "sec_fun", contentType = "section") {
                        DrawerSectionLabel(walletStrings.drawerFunStuffSection, accentInk)
                    }
                    item(key = "nav_burn", contentType = "nav") {
                        DrawerNavItem(Icons.Default.LocalFireDepartment, walletStrings.menuBurnKaspa, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenBurn)
                    }
                    item(key = "nav_donate", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Memory, walletStrings.menuDonateMiners, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenDonate)
                    }

                    item(key = "div_settings", contentType = "divider") {
                        DrawerDividerRow(topSpaceDp = 4, color = dividerColor)
                    }

                    // Preferences -> Settings
                    item(key = "sec_settings", contentType = "section") {
                        DrawerSectionLabel(walletStrings.drawerSettingsSection, accentInk)
                    }
                    item(key = "nav_settings", contentType = "nav") {
                        DrawerNavItem(Icons.Default.Settings, walletStrings.menuSettings, iconTint = accentInk, textColor = primaryInk, rippleIndication = rippleIndication, allowMarquee = allowIdleMarquee, onClick = handleOpenSettings)
                    }
                }
            }
        }

        // Rename Active Wallet Dialog
        val activeId = drawerState.activeWalletId
        if (showRenameDialog && activeId != null) {
            FluidGlassDialog(
                onDismissRequest = { showRenameDialog = false },
                title = {
                    Text(
                        text = walletStrings.renameWalletTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = primaryInk,
                    )
                },
                actions = {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FluidGlassButton(
                            modifier = Modifier.weight(1f),
                            useBackdropCapture = false,
                            onClick = { showRenameDialog = false },
                        ) {
                            Text(kineticStrings.cancel)
                        }
                        FluidGlassButton(
                            modifier = Modifier.weight(1f),
                            accent = true,
                            enabled = renameInput.isNotBlank(),
                            useBackdropCapture = false,
                            onClick = {
                                onRenameWallet(activeId, renameInput.trim())
                                showRenameDialog = false
                            },
                        ) {
                            Text(kineticStrings.save, fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
            ) {
                FluidGlassTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    placeholder = walletStrings.renameWalletPlaceholder,
                    singleLine = true,
                )
            }
        }
    }
}

@Composable
private fun DrawerDividerRow(topSpaceDp: Int, color: Color) {
    Column {
        Spacer(Modifier.height(topSpaceDp.dp))
        HorizontalDivider(thickness = 0.6.dp, color = color)
    }
}

@Composable
private fun DrawerWalletRow(
    wallet: DrawerWalletItem,
    selected: Boolean,
    canDelete: Boolean,
    hideBalances: Boolean,
    unit: String,
    maskedAmount: String,
    watchOnlyBadge: String,
    allowMarquee: Boolean,
    isDark: Boolean,
    primaryColor: Color,
    accentInk: Color,
    primaryInk: Color,
    secondaryInk: Color,
    rippleIndication: androidx.compose.foundation.Indication,
    onSelectWalletId: (String) -> Unit,
    onDeleteWalletId: (String) -> Unit,
) {
    val balStr = remember(hideBalances, wallet.balanceSompi, unit, maskedAmount) {
        if (hideBalances) "$maskedAmount $unit" else "${KasFormat.formatKasSummary(wallet.balanceSompi)} $unit"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DrawerItemShape)
            .background(
                if (selected) primaryColor.copy(alpha = if (isDark) 0.22f else 0.12f)
                else Color.Transparent,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = rippleIndication,
                role = Role.Button,
                onClick = { onSelectWalletId(wallet.id) },
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (selected) Icons.Default.CheckCircle else Icons.Default.AccountBalanceWallet,
            contentDescription = null,
            tint = if (selected) accentInk else secondaryInk,
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = wallet.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = primaryInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (wallet.isWatchOnly) "$balStr • " else balStr,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = secondaryInk,
                    maxLines = 1,
                    softWrap = false,
                )
                if (wallet.isWatchOnly) {
                    DrawerSmartLabel(
                        text = watchOnlyBadge,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = secondaryInk,
                        allowMarquee = allowMarquee,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        if (canDelete) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(DrawerItemShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = rippleIndication,
                        role = Role.Button,
                        onClick = { onDeleteWalletId(wallet.id) },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = null,
                    tint = secondaryInk,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun DrawerSectionLabel(text: String, color: Color) {
    Text(
        text = remember(text) { text.uppercase() },
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = color,
        modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 2.dp),
    )
}

/**
 * Lightweight single-line drawer label that stays plain zero-cost [Text] during drawer animation,
 * during active scrolling, and whenever the label fits on one line. Only attaches `basicMarquee`
 * once the drawer is settled open, idle, AND the label actually visually overflows!
 */
@Composable
private fun DrawerSmartLabel(
    text: String,
    style: TextStyle,
    color: Color,
    allowMarquee: Boolean,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
) {
    var hasOverflow by remember(text) { mutableStateOf(false) }
    val runMarquee = allowMarquee && hasOverflow
    Text(
        text = text,
        style = style,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = if (runMarquee) TextOverflow.Clip else TextOverflow.Ellipsis,
        onTextLayout = { result ->
            if (!runMarquee && result.hasVisualOverflow != hasOverflow) {
                hasOverflow = result.hasVisualOverflow
            }
        },
        modifier = modifier
            .clipToBounds()
            .then(
                if (runMarquee) {
                    Modifier.basicMarquee(
                        iterations = Int.MAX_VALUE,
                        initialDelayMillis = 1_200,
                        repeatDelayMillis = 1_500,
                        velocity = 36.dp,
                    )
                } else {
                    Modifier
                },
            ),
    )
}

@Composable
private fun DrawerNavItem(
    icon: ImageVector,
    label: String,
    badge: String? = null,
    iconTint: Color,
    textColor: Color,
    rippleIndication: androidx.compose.foundation.Indication,
    allowMarquee: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DrawerItemShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = rippleIndication,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(19.dp),
        )
        DrawerSmartLabel(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = textColor,
            allowMarquee = allowMarquee,
            modifier = Modifier.weight(1f),
        )
        if (!badge.isNullOrBlank()) {
            StageBadgePill(text = badge)
        }
    }
}
