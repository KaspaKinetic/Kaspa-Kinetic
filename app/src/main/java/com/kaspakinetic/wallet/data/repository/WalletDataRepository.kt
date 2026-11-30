package com.kaspakinetic.wallet.data.repository

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kaspakinetic.wallet.core.model.AutoLockTimeout
import com.kaspakinetic.wallet.core.model.ContactRecord
import com.kaspakinetic.wallet.core.model.FiatCurrency
import com.kaspakinetic.wallet.core.model.KasFormat
import com.kaspakinetic.wallet.core.model.KaspaNetwork
import com.kaspakinetic.wallet.core.model.NodeConfig
import com.kaspakinetic.wallet.core.model.NodeConnectionMode
import com.kaspakinetic.wallet.core.model.TxDirection
import com.kaspakinetic.wallet.core.model.WalletRecord
import com.kaspakinetic.wallet.core.model.WalletTx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Context.walletMetaDataStore by preferencesDataStore(name = "kaspa_kinetic_wallet_data")

enum class PeriodicLaunchPromptKind {
    DONATION,
    QUICK_TIPS,
    COVENANTS_BACKUP,
}

@Serializable
data class WalletPreferencesState(
    val wallets: List<WalletRecord> = emptyList(),
    val activeWalletId: String? = null,
    val contacts: List<ContactRecord> = emptyList(),
    val txNotes: Map<String, String> = emptyMap(),
    val nodeConfig: NodeConfig = NodeConfig(),
    val fiatCurrency: FiatCurrency = FiatCurrency.USD,
    val kasOnlyPrivacyMode: Boolean = false,
    val hideBalances: Boolean = false,
    val biometricsEnabled: Boolean = false,
    val authOnLaunch: Boolean = false,
    val autoLockTimeout: AutoLockTimeout = AutoLockTimeout.FIVE_MINUTES,
    val incomingNotificationsEnabled: Boolean = true,
    val appLaunchCount: Int = 0,
    val donationPopupOptOut: Boolean = false,
    val hasSeenLagTipStep: Boolean = false,
    val tipsPopupOptOut: Boolean = false,
    val walletGoalsKas: Map<String, Double> = emptyMap(),
    val walletCustomMonthlyDca: Map<String, Double> = emptyMap(),
    val covenantsActivated: Boolean = false,
    val activatedCovenantWalletIds: Set<String> = emptySet(),
    val mainnetCovenantsEnabled: Boolean = false,
    val covenantsAutoSyncUri: String? = null,
    val covenantsAutoSyncUrisByWallet: Map<String, String> = emptyMap(),
    val covenantsReminderOptOut: Boolean = false,
    val autoCheckUpdates: Boolean = true,
    val lastUpdateCheckedAtMs: Long? = null,
    val highestSignedUpdateBuild: Int = 0,
    val highestSignedUpdatePublishedAtMs: Long = 0L,
    val remindUpdateBuild: Int = 0,
    val remindUpdateAfterMs: Long = 0L,
) {
    val activeWallet: WalletRecord?
        get() = wallets.firstOrNull { it.id == activeWalletId } ?: wallets.firstOrNull()

    /** Strictly per-wallet Covenants activation check (new/other wallets start unactivated!). */
    fun isCovenantsActivatedForWallet(walletId: String?): Boolean {
        val id = walletId?.takeIf { it.isNotBlank() } ?: return false
        return id in activatedCovenantWalletIds
    }

    /** Strictly per-wallet SAF external `.kinetic` auto-sync URI keyed by immutable `walletId`. */
    fun covenantsAutoSyncUriForWallet(walletId: String?): String? {
        val id = walletId?.takeIf { it.isNotBlank() } ?: return null
        return covenantsAutoSyncUrisByWallet[id]?.takeIf { it.isNotBlank() }
    }

    val isActiveWalletCovenantsActivated: Boolean
        get() = isCovenantsActivatedForWallet(activeWallet?.id)
}

class WalletDataRepository(context: Context) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val walletsJson = stringPreferencesKey("wallets_json")
        val activeWalletId = stringPreferencesKey("active_wallet_id")
        val contactsJson = stringPreferencesKey("contacts_json")
        val txNotesJson = stringPreferencesKey("tx_notes_json")
        val nodeConfigJson = stringPreferencesKey("node_config_json")
        val nodeModeMigratedV101 = booleanPreferencesKey("node_mode_migrated_v101")
        val fiatCurrency = stringPreferencesKey("fiat_currency")
        val kasOnlyPrivacy = booleanPreferencesKey("kas_only_privacy")
        val hideBalances = booleanPreferencesKey("hide_balances")
        val biometricsEnabled = booleanPreferencesKey("biometrics_enabled")
        val authOnLaunch = booleanPreferencesKey("auth_on_launch")
        val autoLockTimeout = stringPreferencesKey("auto_lock_timeout")
        val incomingNotifications = booleanPreferencesKey("incoming_notifications")
        val appLaunchCount = intPreferencesKey("app_launch_count")
        val donationPopupOptOut = booleanPreferencesKey("donation_popup_opt_out")
        val hasSeenLagTipStep = booleanPreferencesKey("has_seen_lag_tip_step")
        val tipsPopupOptOut = booleanPreferencesKey("tips_popup_opt_out")
        val walletGoalsKasJson = stringPreferencesKey("wallet_goals_kas_json")
        val walletCustomMonthlyDcaJson = stringPreferencesKey("wallet_custom_monthly_dca_json")
        val covenantsActivated = booleanPreferencesKey("covenants_activated")
        val activatedCovenantWalletIdsJson = stringPreferencesKey("activated_covenant_wallet_ids_json")
        val mainnetCovenantsEnabled = booleanPreferencesKey("mainnet_covenants_enabled")
        val covenantsAutoSyncUri = stringPreferencesKey("covenants_auto_sync_uri")
        val covenantsAutoSyncUrisJson = stringPreferencesKey("covenants_auto_sync_uris_json")
        val covenantsReminderOptOut = booleanPreferencesKey("covenants_reminder_opt_out")
        val autoCheckUpdates = booleanPreferencesKey("auto_check_updates")
        val lastUpdateCheckedAtMs = longPreferencesKey("last_update_checked_at_ms")
        val highestSignedUpdateBuild = intPreferencesKey("highest_signed_update_build")
        val highestSignedUpdatePublishedAtMs = longPreferencesKey("highest_signed_update_published_at_ms")
        val remindUpdateBuild = intPreferencesKey("remind_update_build")
        val remindUpdateAfterMs = longPreferencesKey("remind_update_after_ms")
        fun cachedTxsKey(walletId: String, network: KaspaNetwork) =
            stringPreferencesKey("cached_txs_${walletId}_${network.id}")
    }

    val state: Flow<WalletPreferencesState> = appContext.walletMetaDataStore.data.map { prefs ->
        val wallets = prefs[Keys.walletsJson]?.let { raw ->
            runCatching { json.decodeFromString<List<WalletRecord>>(raw) }.getOrNull()
        } ?: emptyList()
        val contacts = prefs[Keys.contactsJson]?.let { raw ->
            runCatching { json.decodeFromString<List<ContactRecord>>(raw) }.getOrNull()
        } ?: emptyList()
        val notes = prefs[Keys.txNotesJson]?.let { raw ->
            runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
        } ?: emptyMap()
        val rawNodeConfig = prefs[Keys.nodeConfigJson]?.let { raw ->
            runCatching { json.decodeFromString<NodeConfig>(raw) }.getOrNull()
        } ?: NodeConfig()
        val nodeConfig = migrateNodeConfigForV101(
            current = rawNodeConfig,
            alreadyMigrated = prefs[Keys.nodeModeMigratedV101] == true,
        ).first
        val currency = prefs[Keys.fiatCurrency]?.let { code ->
            FiatCurrency.entries.firstOrNull { it.code == code }
        } ?: defaultCurrencyForSystem()
        val autoLock = prefs[Keys.autoLockTimeout]?.let { name ->
            AutoLockTimeout.entries.firstOrNull { it.name == name }
        } ?: AutoLockTimeout.FIVE_MINUTES
        val walletGoals = prefs[Keys.walletGoalsKasJson]?.let { raw ->
            runCatching { json.decodeFromString<Map<String, Double>>(raw) }.getOrNull()
        } ?: emptyMap()
        val walletCustomDca = prefs[Keys.walletCustomMonthlyDcaJson]?.let { raw ->
            runCatching { json.decodeFromString<Map<String, Double>>(raw) }.getOrNull()
        } ?: emptyMap()
        val activeId = prefs[Keys.activeWalletId] ?: wallets.firstOrNull()?.id
        val legacyGlobalCovActivated = prefs[Keys.covenantsActivated] ?: false
        val rawActivatedSet = prefs[Keys.activatedCovenantWalletIdsJson]?.let { raw ->
            runCatching { json.decodeFromString<Set<String>>(raw) }.getOrNull()
        }
        // Clean one-way migration: if a v3/v3.1 user had global `covenants_activated == true` and
        // has no per-wallet set yet, migrate ONLY the active wallet (never newly created wallets!).
        val activatedWalletIds: Set<String> = when {
            rawActivatedSet != null -> rawActivatedSet
            legacyGlobalCovActivated && !activeId.isNullOrBlank() -> setOf(activeId)
            else -> emptySet()
        }

        val rawAutoSyncMap = prefs[Keys.covenantsAutoSyncUrisJson]?.let { raw ->
            runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
        }
        val legacyAutoSyncUri = prefs[Keys.covenantsAutoSyncUri]?.takeIf { it.isNotBlank() }
        val autoSyncByWallet: Map<String, String> = when {
            rawAutoSyncMap != null -> rawAutoSyncMap
            legacyAutoSyncUri != null && !activeId.isNullOrBlank() -> mapOf(activeId to legacyAutoSyncUri)
            else -> emptyMap()
        }

        WalletPreferencesState(
            wallets = wallets,
            activeWalletId = prefs[Keys.activeWalletId],
            contacts = contacts,
            txNotes = notes,
            nodeConfig = nodeConfig,
            fiatCurrency = currency,
            kasOnlyPrivacyMode = prefs[Keys.kasOnlyPrivacy] ?: false,
            hideBalances = prefs[Keys.hideBalances] ?: false,
            biometricsEnabled = prefs[Keys.biometricsEnabled] ?: false,
            authOnLaunch = prefs[Keys.authOnLaunch] ?: false,
            autoLockTimeout = autoLock,
            incomingNotificationsEnabled = prefs[Keys.incomingNotifications] ?: true,
            appLaunchCount = prefs[Keys.appLaunchCount] ?: 0,
            donationPopupOptOut = prefs[Keys.donationPopupOptOut] ?: false,
            hasSeenLagTipStep = prefs[Keys.hasSeenLagTipStep] ?: false,
            tipsPopupOptOut = prefs[Keys.tipsPopupOptOut] ?: false,
            walletGoalsKas = walletGoals,
            walletCustomMonthlyDca = walletCustomDca,
            covenantsActivated = !activeId.isNullOrBlank() && activeId in activatedWalletIds,
            activatedCovenantWalletIds = activatedWalletIds,
            mainnetCovenantsEnabled = prefs[Keys.mainnetCovenantsEnabled] ?: false,
            covenantsAutoSyncUri = activeId?.let { autoSyncByWallet[it] },
            covenantsAutoSyncUrisByWallet = autoSyncByWallet,
            covenantsReminderOptOut = prefs[Keys.covenantsReminderOptOut] ?: false,
            autoCheckUpdates = prefs[Keys.autoCheckUpdates] ?: true,
            lastUpdateCheckedAtMs = prefs[Keys.lastUpdateCheckedAtMs],
            highestSignedUpdateBuild = prefs[Keys.highestSignedUpdateBuild] ?: 0,
            highestSignedUpdatePublishedAtMs = prefs[Keys.highestSignedUpdatePublishedAtMs] ?: 0L,
            remindUpdateBuild = prefs[Keys.remindUpdateBuild] ?: 0,
            remindUpdateAfterMs = prefs[Keys.remindUpdateAfterMs] ?: 0L,
        )
    }

    suspend fun upsertWallet(wallet: WalletRecord, selectAsActive: Boolean = true) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletsJson]?.let {
                runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()
            }.orEmpty().toMutableList()
            val idx = current.indexOfFirst { it.id == wallet.id }
            if (idx >= 0) current[idx] = wallet else current.add(wallet)
            prefs[Keys.walletsJson] = json.encodeToString(current)
            if (selectAsActive || prefs[Keys.activeWalletId].isNullOrBlank()) {
                prefs[Keys.activeWalletId] = wallet.id
            }
        }
    }

    suspend fun selectWallet(walletId: String) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.activeWalletId] = walletId
        }
    }

    suspend fun renameWallet(walletId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletsJson]?.let {
                runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()
            }.orEmpty().map { w ->
                if (w.id == walletId) w.copy(name = clean) else w
            }
            prefs[Keys.walletsJson] = json.encodeToString(current)
        }
    }

    suspend fun updateWalletBalance(walletId: String, balanceSompi: Long) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletsJson]?.let {
                runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()
            }.orEmpty()
            var changed = false
            val updated = current.map { w ->
                if (w.id == walletId && w.cachedBalanceSompi != balanceSompi) {
                    changed = true
                    w.copy(cachedBalanceSompi = balanceSompi)
                } else {
                    w
                }
            }
            if (changed) {
                prefs[Keys.walletsJson] = json.encodeToString(updated)
            }
        }
    }

    suspend fun updateWalletDiscovery(
        walletId: String,
        highestUsedReceive: Int,
        highestUsedChange: Int,
        receiveIndex: Int,
        changeIndex: Int,
        cachedBalanceSompi: Long? = null,
        markScanned: Boolean = true,
    ) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletsJson]?.let {
                runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()
            }.orEmpty()
            val updated = current.map { w ->
                if (w.id == walletId) {
                    w.copy(
                        highestUsedReceiveIndex = maxOf(w.highestUsedReceiveIndex, highestUsedReceive),
                        highestUsedChangeIndex = maxOf(w.highestUsedChangeIndex, highestUsedChange),
                        receiveIndex = maxOf(w.receiveIndex, receiveIndex),
                        changeIndex = maxOf(w.changeIndex, changeIndex),
                        cachedBalanceSompi = cachedBalanceSompi ?: w.cachedBalanceSompi,
                        hasCompletedInitialScan = w.hasCompletedInitialScan || markScanned,
                    )
                } else {
                    w
                }
            }
            prefs[Keys.walletsJson] = json.encodeToString(updated)
        }
    }

    suspend fun deleteWallet(walletId: String) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletsJson]?.let {
                runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()
            }.orEmpty().filterNot { it.id == walletId }
            prefs[Keys.walletsJson] = json.encodeToString(current)
            if (prefs[Keys.activeWalletId] == walletId) {
                val next = current.firstOrNull()?.id
                if (next != null) prefs[Keys.activeWalletId] = next else prefs.remove(Keys.activeWalletId)
            }
            prefs[Keys.walletGoalsKasJson]?.let { raw ->
                val goals = runCatching { json.decodeFromString<Map<String, Double>>(raw) }.getOrNull().orEmpty().toMutableMap()
                if (goals.remove(walletId) != null) prefs[Keys.walletGoalsKasJson] = json.encodeToString(goals)
            }
            prefs[Keys.walletCustomMonthlyDcaJson]?.let { raw ->
                val dcas = runCatching { json.decodeFromString<Map<String, Double>>(raw) }.getOrNull().orEmpty().toMutableMap()
                if (dcas.remove(walletId) != null) prefs[Keys.walletCustomMonthlyDcaJson] = json.encodeToString(dcas)
            }
            prefs[Keys.activatedCovenantWalletIdsJson]?.let { raw ->
                val ids = runCatching { json.decodeFromString<Set<String>>(raw) }.getOrNull().orEmpty().toMutableSet()
                if (ids.remove(walletId)) prefs[Keys.activatedCovenantWalletIdsJson] = json.encodeToString(ids)
            }
        }
    }

    suspend fun setWalletGoalKas(walletId: String, targetKas: Double?) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletGoalsKasJson]?.let {
                runCatching { json.decodeFromString<Map<String, Double>>(it) }.getOrNull()
            }.orEmpty().toMutableMap()
            if (targetKas == null || !targetKas.isFinite() || targetKas <= 0.0) {
                current.remove(walletId)
            } else {
                current[walletId] = targetKas
            }
            prefs[Keys.walletGoalsKasJson] = json.encodeToString(current)
        }
    }

    suspend fun setWalletCustomMonthlyDca(walletId: String, monthlyAmount: Double?) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.walletCustomMonthlyDcaJson]?.let {
                runCatching { json.decodeFromString<Map<String, Double>>(it) }.getOrNull()
            }.orEmpty().toMutableMap()
            if (monthlyAmount == null || !monthlyAmount.isFinite() || monthlyAmount <= 0.0) {
                current.remove(walletId)
            } else {
                current[walletId] = monthlyAmount
            }
            prefs[Keys.walletCustomMonthlyDcaJson] = json.encodeToString(current)
        }
    }

    suspend fun saveContact(contact: ContactRecord) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.contactsJson]?.let {
                runCatching { json.decodeFromString<List<ContactRecord>>(it) }.getOrNull()
            }.orEmpty().toMutableList()
            val idx = current.indexOfFirst { it.id == contact.id }
            if (idx >= 0) current[idx] = contact else current.add(contact)
            current.sortBy { it.name.lowercase(Locale.ROOT) }
            prefs[Keys.contactsJson] = json.encodeToString(current)
        }
    }

    suspend fun deleteContact(contactId: String) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.contactsJson]?.let {
                runCatching { json.decodeFromString<List<ContactRecord>>(it) }.getOrNull()
            }.orEmpty().filterNot { it.id == contactId }
            prefs[Keys.contactsJson] = json.encodeToString(current)
        }
    }

    suspend fun setTxNote(txId: String, note: String) {
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.txNotesJson]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }.orEmpty().toMutableMap()
            val clean = note.trim()
            if (clean.isEmpty()) current.remove(txId) else current[txId] = clean
            prefs[Keys.txNotesJson] = json.encodeToString(current)
        }
    }

    suspend fun setNodeConfig(config: NodeConfig) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.nodeConfigJson] = json.encodeToString(config)
            prefs[Keys.nodeModeMigratedV101] = true
        }
    }

    /**
     * One-time `v1.0.0 -> v1.0.1` node default migration:
     * Migrates users who had the old `v1.0.0` `AUTOMATIC_SCAN` default to the new recommended
     * `TLS_ONLY` ("TLS First (Auto Fallback)") default once, preserving `CUSTOM` node settings
     * and never overriding manual mode changes afterward.
     */
    suspend fun migrateNodeModeDefaultForV101IfNeeded(): Boolean {
        var didMigrate = false
        appContext.walletMetaDataStore.edit { prefs ->
            if (prefs[Keys.nodeModeMigratedV101] == true) return@edit
            val current = prefs[Keys.nodeConfigJson]?.let { raw ->
                runCatching { json.decodeFromString<NodeConfig>(raw) }.getOrNull()
            } ?: NodeConfig()
            val (migrated, changed) = migrateNodeConfigForV101(current, alreadyMigrated = false)
            if (changed) {
                prefs[Keys.nodeConfigJson] = json.encodeToString(migrated)
                didMigrate = true
            }
            prefs[Keys.nodeModeMigratedV101] = true
        }
        return didMigrate
    }

    suspend fun setFiatCurrency(currency: FiatCurrency) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.fiatCurrency] = currency.code
        }
    }

    suspend fun setKasOnlyPrivacyMode(enabled: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.kasOnlyPrivacy] = enabled
        }
    }

    suspend fun setHideBalances(hidden: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.hideBalances] = hidden
        }
    }

    suspend fun setBiometricsEnabled(enabled: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.biometricsEnabled] = enabled
        }
    }

    suspend fun setAuthOnLaunch(enabled: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.authOnLaunch] = enabled
        }
    }

    suspend fun setAutoLockTimeout(timeout: AutoLockTimeout) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.autoLockTimeout] = timeout.name
        }
    }

    suspend fun setIncomingNotificationsEnabled(enabled: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.incomingNotifications] = enabled
        }
    }

    /**
     * Increments the persisted app-launch counter and returns at most ONE staggered periodic prompt
     * every 5 app opens (anti-collision: Donation Support, Quick Tips & Contact, or Covenants Backup
     * NEVER pop up simultaneously on the same launch).
     */
    suspend fun recordAppLaunchAndSelectPeriodicPrompt(): PeriodicLaunchPromptKind? {
        var chosen: PeriodicLaunchPromptKind? = null
        appContext.walletMetaDataStore.edit { prefs ->
            val nextCount = (prefs[Keys.appLaunchCount] ?: 0) + 1
            prefs[Keys.appLaunchCount] = nextCount
            val donationOptedOut = prefs[Keys.donationPopupOptOut] ?: false
            val tipsOptedOut = prefs[Keys.tipsPopupOptOut] ?: false
            val activeId = prefs[Keys.activeWalletId]
            val activatedSet = prefs[Keys.activatedCovenantWalletIdsJson]?.let { raw ->
                runCatching { json.decodeFromString<Set<String>>(raw) }.getOrNull()
            }
            val covActivated = if (activatedSet != null) {
                !activeId.isNullOrBlank() && activeId in activatedSet
            } else {
                prefs[Keys.covenantsActivated] ?: false
            }
            val covReminderOptOut = prefs[Keys.covenantsReminderOptOut] ?: false
            chosen = selectPeriodicLaunchPrompt(
                launchCount = nextCount,
                donationOptedOut = donationOptedOut,
                tipsOptedOut = tipsOptedOut,
                covenantsActivated = covActivated,
                covenantsReminderOptOut = covReminderOptOut,
            )
        }
        return chosen
    }

    suspend fun recordAppLaunchAndShouldShowDonationPopup(): Boolean =
        recordAppLaunchAndSelectPeriodicPrompt() != null

    suspend fun setTipsPopupOptOut(optOut: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.tipsPopupOptOut] = optOut
        }
    }

    suspend fun setAutoCheckUpdates(enabled: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.autoCheckUpdates] = enabled
        }
    }

    suspend fun recordUpdateCheckResult(
        checkedAtMs: Long,
        signedBuild: Int? = null,
        signedPublishedAtMs: Long? = null,
    ) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.lastUpdateCheckedAtMs] = checkedAtMs
            if (signedBuild != null && signedPublishedAtMs != null) {
                val prevBuild = prefs[Keys.highestSignedUpdateBuild] ?: 0
                val prevPub = prefs[Keys.highestSignedUpdatePublishedAtMs] ?: 0L
                if (signedBuild > prevBuild) {
                    prefs[Keys.highestSignedUpdateBuild] = signedBuild
                    prefs[Keys.highestSignedUpdatePublishedAtMs] = signedPublishedAtMs
                } else if (signedBuild == prevBuild && signedPublishedAtMs > prevPub) {
                    prefs[Keys.highestSignedUpdatePublishedAtMs] = signedPublishedAtMs
                }
            }
        }
    }

    suspend fun setRemindUpdateLater(build: Int, remindAfterMs: Long) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.remindUpdateBuild] = build
            prefs[Keys.remindUpdateAfterMs] = remindAfterMs
        }
    }

    suspend fun setCovenantsReminderOptOut(optOut: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.covenantsReminderOptOut] = optOut
        }
    }

    suspend fun setCovenantsActivatedForWallet(walletId: String, activated: Boolean) {
        if (walletId.isBlank()) return
        appContext.walletMetaDataStore.edit { prefs ->
            val currentSet = prefs[Keys.activatedCovenantWalletIdsJson]?.let { raw ->
                runCatching { json.decodeFromString<Set<String>>(raw) }.getOrNull()
            }?.toMutableSet() ?: run {
                // One-time migration from legacy global boolean if present
                val legacy = prefs[Keys.covenantsActivated] ?: false
                val curActive = prefs[Keys.activeWalletId]
                if (legacy && !curActive.isNullOrBlank()) mutableSetOf(curActive) else mutableSetOf()
            }
            if (activated) {
                currentSet.add(walletId)
            } else {
                currentSet.remove(walletId)
            }
            prefs[Keys.activatedCovenantWalletIdsJson] = json.encodeToString(currentSet)
            prefs.remove(Keys.covenantsActivated)
        }
    }

    suspend fun setCovenantsActivated(activated: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            val activeId = prefs[Keys.activeWalletId]
                ?: prefs[Keys.walletsJson]?.let {
                    runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()?.firstOrNull()?.id
                }
            if (!activeId.isNullOrBlank()) {
                val currentSet = prefs[Keys.activatedCovenantWalletIdsJson]?.let { raw ->
                    runCatching { json.decodeFromString<Set<String>>(raw) }.getOrNull()
                }?.toMutableSet() ?: mutableSetOf()
                if (activated) currentSet.add(activeId) else currentSet.remove(activeId)
                prefs[Keys.activatedCovenantWalletIdsJson] = json.encodeToString(currentSet)
                prefs.remove(Keys.covenantsActivated)
            }
        }
    }

    suspend fun setMainnetCovenantsEnabled(enabled: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.mainnetCovenantsEnabled] = enabled
        }
    }

    suspend fun setCovenantsAutoSyncUriForWallet(walletId: String, uri: String?) {
        if (walletId.isBlank()) return
        appContext.walletMetaDataStore.edit { prefs ->
            val current = prefs[Keys.covenantsAutoSyncUrisJson]?.let { raw ->
                runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            if (uri.isNullOrBlank()) {
                current.remove(walletId)
            } else {
                current[walletId] = uri
            }
            prefs[Keys.covenantsAutoSyncUrisJson] = json.encodeToString(current)
            prefs.remove(Keys.covenantsAutoSyncUri)
        }
    }

    suspend fun setCovenantsAutoSyncUri(uri: String?) {
        appContext.walletMetaDataStore.edit { prefs ->
            val activeId = prefs[Keys.activeWalletId]
                ?: prefs[Keys.walletsJson]?.let {
                    runCatching { json.decodeFromString<List<WalletRecord>>(it) }.getOrNull()?.firstOrNull()?.id
                }
            if (!activeId.isNullOrBlank()) {
                val current = prefs[Keys.covenantsAutoSyncUrisJson]?.let { raw ->
                    runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
                }?.toMutableMap() ?: mutableMapOf()
                if (uri.isNullOrBlank()) {
                    current.remove(activeId)
                } else {
                    current[activeId] = uri
                }
                prefs[Keys.covenantsAutoSyncUrisJson] = json.encodeToString(current)
                prefs.remove(Keys.covenantsAutoSyncUri)
            }
        }
    }

    suspend fun setDonationPopupOptOut(optOut: Boolean) {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.donationPopupOptOut] = optOut
        }
    }

    suspend fun markLagTipStepSeen() {
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.hasSeenLagTipStep] = true
        }
    }

    suspend fun getCachedTransactions(walletId: String, network: KaspaNetwork): List<WalletTx> =
        withContext(Dispatchers.IO) {
            val prefs = appContext.walletMetaDataStore.data.first()
            val raw = prefs[Keys.cachedTxsKey(walletId, network)] ?: return@withContext emptyList()
            runCatching { json.decodeFromString<List<WalletTx>>(raw) }.getOrDefault(emptyList())
        }

    /**
     * Persists a wallet's recent transactions locally (capped at 100 latest entries).
     * Never overwrites a non-empty cache with an empty list on transient network errors unless
     * [allowEmptyOverwrite] is explicitly set (e.g., when purging foreign cross-wallet ghosts).
     */
    suspend fun saveCachedTransactions(
        walletId: String,
        network: KaspaNetwork,
        txs: List<WalletTx>,
        allowEmptyOverwrite: Boolean = false,
    ) {
        if (txs.isEmpty() && !allowEmptyOverwrite) return
        val trimmed = txs.sortedByDescending { it.blockTimeMs }.take(100)
        appContext.walletMetaDataStore.edit { prefs ->
            prefs[Keys.cachedTxsKey(walletId, network)] = json.encodeToString(trimmed)
        }
    }

    /**
     * Generates a Kaspium-compatible UTF-8 CSV transaction report and returns a FileProvider Share Intent.
     */
    suspend fun exportTransactionsCsv(
        walletName: String,
        network: KaspaNetwork,
        transactions: List<WalletTx>,
        txNotes: Map<String, String>,
    ): Result<Intent> = withContext(Dispatchers.IO) {
        runCatching {
            val csv = buildCsvContent(network, transactions, txNotes)
            val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
            val safeName = walletName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "kaspa_wallet" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(exportDir, "${safeName}_transactions_$stamp.csv")
            outFile.writeText(csv, Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                outFile,
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "$walletName — Kaspa Transaction Report")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    companion object {
        /**
         * Pure gating rule for the every-5-launches modal:
         * fires on 5th, 10th, 15th... launch ONLY when at least one un-muted step remains.
         */
        fun shouldShowLaunchPopup(
            launchCount: Int,
            donationOptedOut: Boolean,
            covenantsActivated: Boolean,
            covenantsReminderOptOut: Boolean,
            tipsOptedOut: Boolean = true,
        ): Boolean = selectPeriodicLaunchPrompt(
            launchCount = launchCount,
            donationOptedOut = donationOptedOut,
            tipsOptedOut = tipsOptedOut,
            covenantsActivated = covenantsActivated,
            covenantsReminderOptOut = covenantsReminderOptOut,
        ) != null

        /**
         * Anti-collision staggered periodic prompt selector:
         * Fires every 5 app opens (`5, 10, 15, ...`) and returns AT MOST ONE prompt per launch,
         * cycling deterministically across non-opted-out eligible prompts so Donation Support,
         * Quick Tips & Contact, and Covenants Backup Reminder NEVER appear simultaneously.
         */
        fun selectPeriodicLaunchPrompt(
            launchCount: Int,
            donationOptedOut: Boolean,
            tipsOptedOut: Boolean,
            covenantsActivated: Boolean,
            covenantsReminderOptOut: Boolean,
        ): PeriodicLaunchPromptKind? {
            if (launchCount <= 0 || launchCount % 5 != 0) return null
            val eligible = buildList {
                if (!donationOptedOut) add(PeriodicLaunchPromptKind.DONATION)
                if (!tipsOptedOut) add(PeriodicLaunchPromptKind.QUICK_TIPS)
                if (covenantsActivated && !covenantsReminderOptOut) add(PeriodicLaunchPromptKind.COVENANTS_BACKUP)
            }
            if (eligible.isEmpty()) return null
            val cycleIdx = ((launchCount / 5) - 1).coerceAtLeast(0) % eligible.size
            return eligible[cycleIdx]
        }

        fun buildCsvContent(
            network: KaspaNetwork,
            transactions: List<WalletTx>,
            txNotes: Map<String, String>,
        ): String {
            val kasSymbol = if (network.isTestnet) "TKAS" else "KAS"
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            val sb = StringBuilder()
            sb.appendLine("Date,Sent Amount,Sent Currency,Received Amount,Received Currency,Fee Amount,Fee Currency,Label,Description,TxHash,Note")
            for (tx in transactions) {
                val date = fmt.format(Date(tx.blockTimeMs))
                val sent = when (tx.direction) {
                    TxDirection.SENT, TxDirection.BURN -> KasFormat.formatKas(tx.netAmountSompi, trimTrailingZeros = false)
                    TxDirection.MINER_DONATION -> KasFormat.formatKas(tx.feeSompi, trimTrailingZeros = false)
                    else -> ""
                }
                val received = if (tx.direction == TxDirection.RECEIVED) {
                    KasFormat.formatKas(tx.netAmountSompi, trimTrailingZeros = false)
                } else {
                    ""
                }
                val fee = if (tx.feeSompi > 0L) KasFormat.formatKas(tx.feeSompi, trimTrailingZeros = false) else ""
                val label = when (tx.direction) {
                    TxDirection.BURN -> "burn"
                    TxDirection.MINER_DONATION -> "miner_donation"
                    TxDirection.COMPOUND, TxDirection.SELF_TRANSFER -> "cost"
                    else -> ""
                }
                val desc = tx.direction.name.lowercase(Locale.ROOT)
                val note = csvEscape(txNotes[tx.transactionId].orEmpty())
                sb.appendLine(
                    listOf(
                        date,
                        sent,
                        if (sent.isNotEmpty()) kasSymbol else "",
                        received,
                        if (received.isNotEmpty()) kasSymbol else "",
                        fee,
                        if (fee.isNotEmpty()) kasSymbol else "",
                        label,
                        desc,
                        tx.transactionId,
                        note,
                    ).joinToString(","),
                )
            }
            return sb.toString()
        }

        private fun csvEscape(raw: String): String {
            if (raw.isEmpty()) return ""
            val needsQuotes = raw.contains(',') || raw.contains('"') || raw.contains('\n') || raw.contains('\r')
            return if (needsQuotes) "\"${raw.replace("\"", "\"\"")}\"" else raw
        }

        /**
         * Pure one-time `v1.0.0 -> v1.0.1` node connection mode migration rule:
         * - If [alreadyMigrated] is true: never modifies [current] (preserves user's manual selection).
         * - If [alreadyMigrated] is false and effective mode is [NodeConnectionMode.AUTOMATIC_SCAN]:
         *   migrates to [NodeConnectionMode.TLS_ONLY] (TLS First with auto fallback).
         * - Preserves [NodeConnectionMode.CUSTOM] host/port/TLS and existing [NodeConnectionMode.TLS_ONLY].
         */
        fun migrateNodeConfigForV101(
            current: NodeConfig,
            alreadyMigrated: Boolean,
        ): Pair<NodeConfig, Boolean> {
            if (alreadyMigrated) return current to false
            return when (current.effectiveConnectionMode) {
                NodeConnectionMode.AUTOMATIC_SCAN -> current.copy(
                    connectionMode = NodeConnectionMode.TLS_ONLY,
                    useCustomNode = false,
                ) to true
                NodeConnectionMode.CUSTOM,
                NodeConnectionMode.TLS_ONLY -> current to false
            }
        }

        private fun defaultCurrencyForSystem(): FiatCurrency {
            val code = runCatching {
                java.util.Currency.getInstance(Locale.getDefault()).currencyCode
            }.getOrNull()
            return FiatCurrency.entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
                ?: FiatCurrency.USD
        }
    }
}
