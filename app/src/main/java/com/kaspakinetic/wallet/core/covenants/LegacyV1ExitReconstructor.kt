package com.kaspakinetic.wallet.core.covenants

import com.kaspakinetic.wallet.core.crypto.KaspaAddress
import com.kaspakinetic.wallet.core.crypto.KaspaCrypto
import com.kaspakinetic.wallet.core.model.DUST_LIMIT_SOMPI
import com.kaspakinetic.wallet.core.model.KaspaNetwork

/**
 * Isolated, read-only reconstructor for legacy `v1.0.0` (`silverscript-kinetic-0.1.0`) covenant
 * scripts and ABIs.
 *
 * STRICT CONTAINMENT INVARIANT:
 * - Used EXCLUSIVELY to reconstruct already-deployed `v1.0.0` covenants from params-only recovery
 *   formats (`KKCV1` v1 on-chain payloads, `kaspa-kinetic-pass-qr-v1` compact QRs) and to reconcile
 *   mutated `v1.0.0` state against live on-chain UTXOs so users can execute **terminal exits only**.
 * - NEVER used to deploy new covenants, `topUp`, `checkIn`, `initiateUnvault`, or continue any `v1`
 *   covenant state. All non-exit operations on `v1` covenants are hard-blocked via
 *   [assertLegacyV1ExitAllowed].
 */
object LegacyV1ExitReconstructor {
    private val VERSIONED_P2SH_PREFIX = byteArrayOf(0x00, 0x00, KaspaAddress.OP_BLAKE2B, 0x20)
    private val VERSIONED_P2SH_SUFFIX = byteArrayOf(KaspaAddress.OP_EQUAL)

    const val LEGACY_V1_BANNER_MESSAGE: String =
        "Legacy v1.0 template — settle and recreate for v1.0.1 security"

    /**
     * Returns `true` iff [entryName] is an authorized **terminal exit** on a legacy `v1.0.0`
     * covenant. Creation, `topUp`, `checkIn`, `initiateUnvault`, and continuing spends are
     * unconditionally forbidden on legacy `v1.0.0` covenants.
     */
    fun isAllowedLegacyV1Exit(
        templateId: CovenantTemplateId,
        entryName: String,
        outputCount: Int = 1,
        hasCovenantContinuation: Boolean = false,
        vaultStage: Int = 0,
    ): Boolean {
        if (hasCovenantContinuation) return false
        return when (templateId) {
            CovenantTemplateId.CLAWBACK_VAULT -> when (entryName) {
                "alarmClawback" -> true
                "completeUnvault" -> vaultStage == 1
                else -> false
            }
            CovenantTemplateId.DEAD_MANS_SWITCH -> entryName == "ownerReclaim" || entryName == "heirClaim"
            CovenantTemplateId.DAILY_SPEND_LIMIT -> entryName == "ownerReclaim"
            CovenantTemplateId.COLD_WHITELIST -> entryName == "spend" && outputCount == 1
            CovenantTemplateId.HODL_TIMELOCK -> entryName == "unlock"
            CovenantTemplateId.GOAL_PIGGY_BANK -> entryName == "unlockGoal" || entryName == "unlockFallback"
            CovenantTemplateId.RECURRING_ALLOWANCE -> entryName == "cancelReclaim" ||
                (entryName == "withdraw" && outputCount == 1)
        }
    }

    /**
     * Throws [IllegalStateException] if a caller attempts a non-exit operation (`topUp`, `checkIn`,
     * `initiateUnvault`, partial continuation, etc.) on a legacy `v1.0.0` covenant.
     */
    fun assertLegacyV1ExitAllowed(
        covenant: TrackedCovenant,
        entryName: String,
        outputCount: Int = 1,
        hasCovenantContinuation: Boolean = false,
    ) {
        if (!covenant.isLegacyV1) return
        if (!isAllowedLegacyV1Exit(
                templateId = covenant.templateId,
                entryName = entryName,
                outputCount = outputCount,
                hasCovenantContinuation = hasCovenantContinuation,
                vaultStage = covenant.params.vaultStage,
            )
        ) {
            throw IllegalStateException(
                "Legacy v1.0 covenants are exit-only ($entryName is blocked). " +
                    "Settle this vault to your wallet and recreate it using the hardened v1.0.1 template.",
            )
        }
    }

    /**
     * Deterministically reconstructs the exact `v1.0.0` (`silverscript-kinetic-0.1.0`) redeem
     * script and ABI for an already-deployed legacy covenant so its on-chain BLAKE2b script hash
     * matches and terminal exit transactions can be constructed and verified.
     */
    fun reconstructForExitOnly(
        templateId: CovenantTemplateId,
        params: CovenantParams,
        network: KaspaNetwork,
    ): CompiledCovenantBundle {
        val ownerPk = decodePubKey32(params.ownerPubKeyHex, "ownerPubKey")
        val entries = LinkedHashMap<String, SilEntryArtifact>()
        val runtimeFields = ArrayList<SilFieldArtifact>()
        val scriptBuilder = KaspaScriptBuilder()
        val silSource: String

        val isKeylessTimeSub = templateId == CovenantTemplateId.RECURRING_ALLOWANCE &&
            CovenantCompiler.isKeylessTimeBasedSubscription(params)
        val cleanSaltHex = params.vaultSaltHex.trim()
        val saltBytes: ByteArray? = if (cleanSaltHex.isNotEmpty() && cleanSaltHex.length % 2 == 0) {
            runCatching { KaspaCrypto.hexToBytes(cleanSaltHex) }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        if (!isKeylessTimeSub && saltBytes != null) {
            scriptBuilder.pushData(saltBytes)
            scriptBuilder.op(KaspaOpcodes.OP_DROP)
        }

        fun addEntryDef(name: String, sig: String, paramSpecs: List<Pair<String, String>>): ByteArray {
            val tag = SilAbiCodec.computeKcc01DispatchTag(sig)
            entries[name] = SilEntryArtifact(
                dispatchTag = KaspaCrypto.bytesToHex(tag),
                signature = sig,
                params = paramSpecs.map { SilFieldArtifact(it.first, it.second) },
            )
            return tag
        }

        fun emitDispatchChain(branches: List<Pair<ByteArray, KaspaScriptBuilder.() -> Unit>>) {
            branches.forEachIndexed { idx, (tag, body) ->
                if (idx < branches.lastIndex) {
                    scriptBuilder.op(KaspaOpcodes.OP_DUP)
                    scriptBuilder.pushData(tag)
                    scriptBuilder.op(KaspaOpcodes.OP_EQUAL)
                    scriptBuilder.op(KaspaOpcodes.OP_IF)
                    scriptBuilder.op(KaspaOpcodes.OP_DROP)
                    scriptBuilder.body()
                    scriptBuilder.op(KaspaOpcodes.OP_ELSE)
                } else {
                    scriptBuilder.pushData(tag)
                    scriptBuilder.op(KaspaOpcodes.OP_EQUALVERIFY)
                    scriptBuilder.body()
                }
            }
            repeat((branches.size - 1).coerceAtLeast(0)) {
                scriptBuilder.op(KaspaOpcodes.OP_ENDIF)
            }
        }

        fun KaspaScriptBuilder.emitLegacyStatefulTopUp(pk: ByteArray) {
            pushInt(0L)
            op(KaspaOpcodes.OP_TXOUTPUTSPK)
            op(KaspaOpcodes.OP_TXINPUTINDEX)
            op(KaspaOpcodes.OP_TXINPUTSPK)
            op(KaspaOpcodes.OP_EQUALVERIFY)
            op(KaspaOpcodes.OP_TXINPUTINDEX)
            op(KaspaOpcodes.OP_INPUTCOVENANTID)
            pushInt(0L)
            op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
            op(KaspaOpcodes.OP_EQUALVERIFY)
            pushInt(0L)
            op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
            op(KaspaOpcodes.OP_TXINPUTINDEX)
            op(KaspaOpcodes.OP_TXINPUTAMOUNT)
            op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
            op(KaspaOpcodes.OP_VERIFY)
            pushData(pk)
            op(KaspaOpcodes.OP_CHECKSIG)
        }

        fun KaspaScriptBuilder.emitLegacyStatelessTopUp(pk: ByteArray) {
            pushInt(0L)
            op(KaspaOpcodes.OP_TXOUTPUTSPK)
            op(KaspaOpcodes.OP_TXINPUTINDEX)
            op(KaspaOpcodes.OP_TXINPUTSPK)
            op(KaspaOpcodes.OP_EQUALVERIFY)
            pushInt(0L)
            op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
            op(KaspaOpcodes.OP_TXINPUTINDEX)
            op(KaspaOpcodes.OP_TXINPUTAMOUNT)
            op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
            op(KaspaOpcodes.OP_VERIFY)
            pushData(pk)
            op(KaspaOpcodes.OP_CHECKSIG)
        }

        when (templateId) {
            CovenantTemplateId.CLAWBACK_VAULT -> {
                val alarmPk = decodePubKey32(params.alarmPubKeyHex.ifBlank { params.ownerPubKeyHex }, "alarmPubKey")
                val recoverySpk = decodeVersionedSpk(params.recoveryAddress.ifBlank { params.ownerAddress }, network)
                val delayDaa = params.unvaultDelayDaa.coerceIn(10L, CovenantCompiler.MAX_HODL_LOCK_DAA)
                runtimeFields += SilFieldArtifact("stage", "int")
                val tagUnvault = addEntryDef("initiateUnvault", "initiateUnvault(sig)", listOf("hotSig" to "sig"))
                val tagComplete = addEntryDef("completeUnvault", "completeUnvault(sig)", listOf("hotSig" to "sig"))
                val tagClawback = addEntryDef("alarmClawback", "alarmClawback(sig)", listOf("alarmSig" to "sig"))
                val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))

                emitDispatchChain(
                    listOf(
                        tagUnvault to {
                            pushInt(params.vaultStage.toLong())
                            pushInt(0L)
                            op(KaspaOpcodes.OP_NUMEQUALVERIFY)
                            op(KaspaOpcodes.OP_TXINPUTINDEX)
                            op(KaspaOpcodes.OP_INPUTCOVENANTID)
                            pushInt(0L)
                            op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                            op(KaspaOpcodes.OP_EQUALVERIFY)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagComplete to {
                            pushInt(params.vaultStage.toLong())
                            pushInt(1L)
                            op(KaspaOpcodes.OP_NUMEQUALVERIFY)
                            pushInt(delayDaa)
                            op(KaspaOpcodes.OP_CHECKSEQUENCEVERIFY)
                            if (params.pendingUnvaultDestAddress.isNotBlank()) {
                                val destSpk = decodeVersionedSpk(params.pendingUnvaultDestAddress, network)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                pushData(destSpk)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                            }
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagClawback to {
                            pushInt(0L)
                            op(KaspaOpcodes.OP_TXOUTPUTSPK)
                            pushData(recoverySpk)
                            op(KaspaOpcodes.OP_EQUALVERIFY)
                            pushData(alarmPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagTopUp to { emitLegacyStatefulTopUp(ownerPk) },
                    ),
                )
                silSource = "// Legacy v1.0 ClawbackVault (Exit-Only)"
            }

            CovenantTemplateId.DEAD_MANS_SWITCH -> {
                val heirSpk = decodeVersionedSpk(params.heirAddress.ifBlank { params.ownerAddress }, network)
                val heirPk = resolveAddressPubKeyOrFallback(params.heirAddress, params.heirPubKeyHex, ownerPk)
                val useTimeMode = CovenantCompiler.isKeylessTimeBasedDeadMansSwitch(params)
                val useKeylessCsv = CovenantCompiler.isKeylessCsvDeadMansSwitch(params)
                val deadlineMs = params.inactivityDeadlineMs
                val timeoutDaa = params.inactivityDaa.coerceIn(10L, CovenantCompiler.MAX_HODL_LOCK_DAA)
                val tagCheckIn = addEntryDef("checkIn", "checkIn(sig)", listOf("ownerSig" to "sig"))
                val tagReclaim = addEntryDef("ownerReclaim", "ownerReclaim(sig)", listOf("ownerSig" to "sig"))
                val tagClaim = if (useTimeMode || useKeylessCsv) {
                    addEntryDef("heirClaim", "heirClaim()", emptyList())
                } else {
                    addEntryDef("heirClaim", "heirClaim(sig)", listOf("heirSig" to "sig"))
                }
                val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))

                emitDispatchChain(
                    listOf(
                        tagCheckIn to {
                            if (useTimeMode) {
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_INPUTCOVENANTID)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                pushData(ownerPk)
                                op(KaspaOpcodes.OP_CHECKSIG)
                            } else {
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_TXINPUTSPK)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_INPUTCOVENANTID)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                pushData(ownerPk)
                                op(KaspaOpcodes.OP_CHECKSIG)
                            }
                        },
                        tagReclaim to {
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagClaim to {
                            when {
                                useTimeMode -> {
                                    pushInt(deadlineMs)
                                    op(KaspaOpcodes.OP_CHECKLOCKTIMEVERIFY)
                                    pushInt(0L)
                                    op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                    pushData(heirSpk)
                                    op(KaspaOpcodes.OP_EQUALVERIFY)
                                    pushInt(0L)
                                    op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                    op(KaspaOpcodes.OP_TXINPUTINDEX)
                                    op(KaspaOpcodes.OP_TXINPUTAMOUNT)
                                    pushInt(CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)
                                    op(KaspaOpcodes.OP_SUB)
                                    op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                    op(KaspaOpcodes.OP_VERIFY)
                                    op(KaspaOpcodes.OP_TRUE)
                                }
                                useKeylessCsv -> {
                                    pushInt(timeoutDaa)
                                    op(KaspaOpcodes.OP_CHECKSEQUENCEVERIFY)
                                    pushInt(0L)
                                    op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                    pushData(heirSpk)
                                    op(KaspaOpcodes.OP_EQUALVERIFY)
                                    pushInt(0L)
                                    op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                    op(KaspaOpcodes.OP_TXINPUTINDEX)
                                    op(KaspaOpcodes.OP_TXINPUTAMOUNT)
                                    pushInt(CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)
                                    op(KaspaOpcodes.OP_SUB)
                                    op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                    op(KaspaOpcodes.OP_VERIFY)
                                    op(KaspaOpcodes.OP_TRUE)
                                }
                                else -> {
                                    pushInt(timeoutDaa)
                                    op(KaspaOpcodes.OP_CHECKSEQUENCEVERIFY)
                                    pushInt(0L)
                                    op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                    pushData(heirSpk)
                                    op(KaspaOpcodes.OP_EQUALVERIFY)
                                    pushData(heirPk)
                                    op(KaspaOpcodes.OP_CHECKSIG)
                                }
                            }
                        },
                        tagTopUp to { emitLegacyStatefulTopUp(ownerPk) },
                    ),
                )
                silSource = "// Legacy v1.0 DeadMansSwitch (Exit-Only)"
            }

            CovenantTemplateId.DAILY_SPEND_LIMIT -> {
                val cap = params.dailyCapSompi.coerceAtLeast(DUST_LIMIT_SOMPI)
                val remaining = (cap - params.spentInWindowSompi).coerceAtLeast(0L)
                val windowDaa = params.windowDaa.coerceAtLeast(10L)
                val bypassUnlockTimeMs = params.fullWithdrawUnlockTimeMs
                val bypassUnlockDaa = params.fullWithdrawUnlockDaa.coerceAtLeast(0L)
                runtimeFields += SilFieldArtifact("spent_in_window", "int")
                runtimeFields += SilFieldArtifact("window_start_daa", "int")
                val tagSpend = addEntryDef("spendWithinLimit", "spendWithinLimit(sig)", listOf("ownerSig" to "sig"))
                val tagResetSpend = addEntryDef("spendAfterReset", "spendAfterReset(sig)", listOf("ownerSig" to "sig"))
                val tagReclaim = addEntryDef("ownerReclaim", "ownerReclaim(sig)", listOf("ownerSig" to "sig"))
                val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))

                emitDispatchChain(
                    listOf(
                        tagSpend to {
                            pushInt(0L)
                            op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                            pushInt(remaining.coerceAtLeast(1L))
                            op(KaspaOpcodes.OP_LESSTHANOREQUAL)
                            op(KaspaOpcodes.OP_VERIFY)
                            op(KaspaOpcodes.OP_TXOUTPUTCOUNT)
                            pushInt(2L)
                            op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                            op(KaspaOpcodes.OP_IF)
                            op(KaspaOpcodes.OP_TXINPUTINDEX)
                            op(KaspaOpcodes.OP_INPUTCOVENANTID)
                            pushInt(1L)
                            op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                            op(KaspaOpcodes.OP_EQUALVERIFY)
                            op(KaspaOpcodes.OP_ENDIF)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagResetSpend to {
                            pushInt(windowDaa)
                            op(KaspaOpcodes.OP_CHECKSEQUENCEVERIFY)
                            pushInt(0L)
                            op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                            pushInt(cap)
                            op(KaspaOpcodes.OP_LESSTHANOREQUAL)
                            op(KaspaOpcodes.OP_VERIFY)
                            op(KaspaOpcodes.OP_TXOUTPUTCOUNT)
                            pushInt(2L)
                            op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                            op(KaspaOpcodes.OP_IF)
                            op(KaspaOpcodes.OP_TXINPUTINDEX)
                            op(KaspaOpcodes.OP_INPUTCOVENANTID)
                            pushInt(1L)
                            op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                            op(KaspaOpcodes.OP_EQUALVERIFY)
                            op(KaspaOpcodes.OP_ENDIF)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagReclaim to {
                            when {
                                bypassUnlockTimeMs >= CovenantCompiler.LOCK_TIME_THRESHOLD -> {
                                    pushInt(bypassUnlockTimeMs)
                                    op(KaspaOpcodes.OP_CHECKLOCKTIMEVERIFY)
                                }
                                bypassUnlockDaa > 0L -> {
                                    pushInt(bypassUnlockDaa)
                                    op(KaspaOpcodes.OP_CHECKLOCKTIMEVERIFY)
                                }
                                else -> {
                                    pushInt(windowDaa)
                                    op(KaspaOpcodes.OP_CHECKSEQUENCEVERIFY)
                                }
                            }
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagTopUp to { emitLegacyStatefulTopUp(ownerPk) },
                    ),
                )
                silSource = "// Legacy v1.0 DailySpendLimit (Exit-Only)"
            }

            CovenantTemplateId.COLD_WHITELIST -> {
                val addrs = params.whitelistAddresses
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .ifEmpty { listOf(params.ownerAddress) }
                    .take(3)
                val spks = addrs.map { decodeVersionedSpk(it, network) }
                val tagSpend = addEntryDef("spend", "spend(sig)", listOf("ownerSig" to "sig"))
                val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))

                emitDispatchChain(
                    listOf(
                        tagSpend to {
                            pushInt(0L)
                            op(KaspaOpcodes.OP_TXOUTPUTSPK)
                            spks.forEachIndexed { idx, spk ->
                                if (idx == 0) {
                                    if (spks.size > 1) op(KaspaOpcodes.OP_DUP)
                                    pushData(spk)
                                    op(KaspaOpcodes.OP_EQUAL)
                                } else {
                                    op(KaspaOpcodes.OP_SWAP)
                                    if (idx < spks.lastIndex) op(KaspaOpcodes.OP_DUP)
                                    pushData(spk)
                                    op(KaspaOpcodes.OP_EQUAL)
                                    if (idx < spks.lastIndex) {
                                        op(KaspaOpcodes.OP_ROT)
                                        op(KaspaOpcodes.OP_BOOLOR)
                                    } else {
                                        op(KaspaOpcodes.OP_BOOLOR)
                                    }
                                }
                            }
                            op(KaspaOpcodes.OP_VERIFY)
                            op(KaspaOpcodes.OP_TXOUTPUTCOUNT)
                            pushInt(2L)
                            op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                            op(KaspaOpcodes.OP_IF)
                            pushInt(1L)
                            op(KaspaOpcodes.OP_TXOUTPUTSPK)
                            op(KaspaOpcodes.OP_TXINPUTINDEX)
                            op(KaspaOpcodes.OP_TXINPUTSPK)
                            op(KaspaOpcodes.OP_EQUALVERIFY)
                            op(KaspaOpcodes.OP_ENDIF)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagTopUp to { emitLegacyStatelessTopUp(ownerPk) },
                    ),
                )
                silSource = "// Legacy v1.0 ColdWhitelist (Exit-Only)"
            }

            CovenantTemplateId.HODL_TIMELOCK -> {
                val useTimeLock = params.unlockTimeMs >= CovenantCompiler.LOCK_TIME_THRESHOLD
                val lockVal = if (useTimeLock) params.unlockTimeMs else params.unlockDaa.coerceAtLeast(1L)
                val tagUnlock = addEntryDef("unlock", "unlock(sig)", listOf("ownerSig" to "sig"))
                val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))

                emitDispatchChain(
                    listOf(
                        tagUnlock to {
                            pushInt(lockVal)
                            op(KaspaOpcodes.OP_CHECKLOCKTIMEVERIFY)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagTopUp to { emitLegacyStatelessTopUp(ownerPk) },
                    ),
                )
                silSource = "// Legacy v1.0 HodlTimelock (Exit-Only)"
            }

            CovenantTemplateId.GOAL_PIGGY_BANK -> {
                val goal = params.targetGoalSompi.coerceAtLeast(DUST_LIMIT_SOMPI)
                val useTimeFallback = params.fallbackUnlockTimeMs >= CovenantCompiler.LOCK_TIME_THRESHOLD
                val fallbackVal = if (useTimeFallback) params.fallbackUnlockTimeMs else params.fallbackUnlockDaa.coerceAtLeast(1L)
                val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))
                val tagGoal = addEntryDef("unlockGoal", "unlockGoal(sig)", listOf("ownerSig" to "sig"))
                val tagFallback = addEntryDef("unlockFallback", "unlockFallback(sig)", listOf("ownerSig" to "sig"))

                emitDispatchChain(
                    listOf(
                        tagTopUp to { emitLegacyStatefulTopUp(ownerPk) },
                        tagGoal to {
                            op(KaspaOpcodes.OP_TXINPUTINDEX)
                            op(KaspaOpcodes.OP_TXINPUTAMOUNT)
                            pushInt(goal)
                            op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                            op(KaspaOpcodes.OP_VERIFY)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                        tagFallback to {
                            pushInt(fallbackVal)
                            op(KaspaOpcodes.OP_CHECKLOCKTIMEVERIFY)
                            pushData(ownerPk)
                            op(KaspaOpcodes.OP_CHECKSIG)
                        },
                    ),
                )
                silSource = "// Legacy v1.0 GoalPiggyBank (Exit-Only)"
            }

            CovenantTemplateId.RECURRING_ALLOWANCE -> {
                val recSpk = decodeVersionedSpk(params.recipientAddress.ifBlank { params.ownerAddress }, network)
                val recPk = resolveAddressPubKeyOrFallback(params.recipientAddress, params.recipientPubKeyHex, ownerPk)
                val allowance = params.allowanceSompi.coerceAtLeast(DUST_LIMIT_SOMPI)
                if (isKeylessTimeSub) {
                    val nextDue8 = KaspaScriptBuilder.serializeScriptInt(params.nextDueTimeMs, fixedLen = 8)
                    val intervalMs = params.intervalMs.coerceAtLeast(60_000L)
                    runtimeFields += SilFieldArtifact("next_due_time_ms", "int")
                    val tagWithdraw = addEntryDef("withdraw", "withdraw(byte[])", listOf("scriptSuffix" to "byte[]"))
                    val tagCancel = addEntryDef("cancelReclaim", "cancelReclaim(sig)", listOf("ownerSig" to "sig"))
                    val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))

                    scriptBuilder.pushRawBytes(nextDue8)
                    scriptBuilder.op(KaspaOpcodes.OP_SWAP)
                    if (saltBytes != null) {
                        scriptBuilder.pushData(saltBytes)
                        scriptBuilder.op(KaspaOpcodes.OP_DROP)
                    }
                    emitDispatchChain(
                        listOf(
                            tagWithdraw to {
                                op(KaspaOpcodes.OP_DUP)
                                op(KaspaOpcodes.OP_CHECKLOCKTIMEVERIFY)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                pushData(recSpk)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                pushInt(allowance)
                                op(KaspaOpcodes.OP_LESSTHANOREQUAL)
                                op(KaspaOpcodes.OP_VERIFY)
                                op(KaspaOpcodes.OP_TXOUTPUTCOUNT)
                                pushInt(2L)
                                op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                op(KaspaOpcodes.OP_IF)
                                val minLoopPayout = (allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI).coerceAtLeast(DUST_LIMIT_SOMPI)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                pushInt(minLoopPayout)
                                op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                op(KaspaOpcodes.OP_VERIFY)
                                pushInt(1L)
                                op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_TXINPUTAMOUNT)
                                pushInt(allowance + CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)
                                op(KaspaOpcodes.OP_SUB)
                                op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                op(KaspaOpcodes.OP_VERIFY)
                                op(KaspaOpcodes.OP_2DUP)
                                pushInt(8L)
                                op(KaspaOpcodes.OP_SWAP)
                                op(KaspaOpcodes.OP_CAT)
                                op(KaspaOpcodes.OP_SWAP)
                                op(KaspaOpcodes.OP_CAT)
                                op(KaspaOpcodes.OP_BLAKE2B)
                                pushData(VERSIONED_P2SH_PREFIX)
                                op(KaspaOpcodes.OP_SWAP)
                                op(KaspaOpcodes.OP_CAT)
                                pushData(VERSIONED_P2SH_SUFFIX)
                                op(KaspaOpcodes.OP_CAT)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_TXINPUTSPK)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                op(KaspaOpcodes.OP_BIN2NUM)
                                pushInt(intervalMs)
                                op(KaspaOpcodes.OP_ADD)
                                pushInt(8L)
                                op(KaspaOpcodes.OP_NUM2BIN)
                                pushInt(8L)
                                op(KaspaOpcodes.OP_SWAP)
                                op(KaspaOpcodes.OP_CAT)
                                op(KaspaOpcodes.OP_SWAP)
                                op(KaspaOpcodes.OP_CAT)
                                op(KaspaOpcodes.OP_BLAKE2B)
                                pushData(VERSIONED_P2SH_PREFIX)
                                op(KaspaOpcodes.OP_SWAP)
                                op(KaspaOpcodes.OP_CAT)
                                pushData(VERSIONED_P2SH_SUFFIX)
                                op(KaspaOpcodes.OP_CAT)
                                pushInt(1L)
                                op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_INPUTCOVENANTID)
                                pushInt(1L)
                                op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                op(KaspaOpcodes.OP_TRUE)
                                op(KaspaOpcodes.OP_ELSE)
                                op(KaspaOpcodes.OP_2DROP)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_TXINPUTAMOUNT)
                                pushInt(CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)
                                op(KaspaOpcodes.OP_SUB)
                                op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                op(KaspaOpcodes.OP_VERIFY)
                                op(KaspaOpcodes.OP_TRUE)
                                op(KaspaOpcodes.OP_ENDIF)
                            },
                            tagCancel to {
                                op(KaspaOpcodes.OP_DROP)
                                pushData(ownerPk)
                                op(KaspaOpcodes.OP_CHECKSIG)
                            },
                            tagTopUp to {
                                op(KaspaOpcodes.OP_DROP)
                                emitLegacyStatefulTopUp(ownerPk)
                            },
                        ),
                    )
                    silSource = "// Legacy v1.0 RecurringAllowance (Exit-Only)"
                } else {
                    val period = params.periodDaa.coerceIn(10L, CovenantCompiler.MAX_HODL_LOCK_DAA)
                    val tagWithdraw = addEntryDef("withdraw", "withdraw(sig)", listOf("recipientSig" to "sig"))
                    val tagCancel = addEntryDef("cancelReclaim", "cancelReclaim(sig)", listOf("ownerSig" to "sig"))
                    val tagTopUp = addEntryDef("topUp", "topUp(sig)", listOf("ownerSig" to "sig"))
                    emitDispatchChain(
                        listOf(
                            tagWithdraw to {
                                pushInt(period)
                                op(KaspaOpcodes.OP_CHECKSEQUENCEVERIFY)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                pushData(recSpk)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                pushInt(0L)
                                op(KaspaOpcodes.OP_TXOUTPUTAMOUNT)
                                pushInt(allowance)
                                op(KaspaOpcodes.OP_LESSTHANOREQUAL)
                                op(KaspaOpcodes.OP_VERIFY)
                                op(KaspaOpcodes.OP_TXOUTPUTCOUNT)
                                pushInt(2L)
                                op(KaspaOpcodes.OP_GREATERTHANOREQUAL)
                                op(KaspaOpcodes.OP_IF)
                                pushInt(1L)
                                op(KaspaOpcodes.OP_TXOUTPUTSPK)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_TXINPUTSPK)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                op(KaspaOpcodes.OP_TXINPUTINDEX)
                                op(KaspaOpcodes.OP_INPUTCOVENANTID)
                                pushInt(1L)
                                op(KaspaOpcodes.OP_OUTPUTCOVENANTID)
                                op(KaspaOpcodes.OP_EQUALVERIFY)
                                op(KaspaOpcodes.OP_ENDIF)
                                pushData(recPk)
                                op(KaspaOpcodes.OP_CHECKSIG)
                            },
                            tagCancel to {
                                pushData(ownerPk)
                                op(KaspaOpcodes.OP_CHECKSIG)
                            },
                            tagTopUp to { emitLegacyStatefulTopUp(ownerPk) },
                        ),
                    )
                    silSource = "// Legacy v1.0 RecurringAllowance CSV (Exit-Only)"
                }
            }
        }

        val redeemScript = scriptBuilder.toByteArray()
        val redeemHash = KaspaCrypto.blake2b256(redeemScript, domainKey = null)
        val redeemHashHex = KaspaCrypto.bytesToHex(redeemHash)
        val p2shSpk = KaspaAddress.p2shScriptPublicKey(redeemScript)
        val p2shAddr = KaspaAddress.encodeScriptHash(redeemHash, network)
        val templateHash = SilAbiCodec.computeTemplateHash(redeemScript, ByteArray(0))

        val abi = SilAbiArtifact(
            schemaVersion = SIL_ABI_SCHEMA_VERSION,
            compilerVersion = SIL_COMPILER_VERSION_V1,
            contracts = mapOf(
                templateId.contractName to SilContractArtifact(
                    sourcePath = "${templateId.id}.sil",
                    runtimeState = SilRuntimeStateArtifact(
                        source = templateId.contractName,
                        fields = runtimeFields,
                    ),
                    entries = entries,
                    compiled = SilCompiledContractArtifact(
                        bytecodeHex = KaspaCrypto.bytesToHex(redeemScript),
                        templateHashHex = KaspaCrypto.bytesToHex(templateHash),
                        stateSpan = SilStateSpanArtifact(offset = 0, len = 0),
                    ),
                ),
            ),
        )

        return CompiledCovenantBundle(
            templateId = templateId,
            silSource = silSource,
            redeemScript = redeemScript,
            redeemScriptHashHex = redeemHashHex,
            p2shScriptPubKey = p2shSpk,
            p2shAddress = p2shAddr,
            abiArtifact = abi,
        )
    }

    private fun decodePubKey32(hex: String, label: String): ByteArray {
        val bytes = runCatching { KaspaCrypto.hexToBytes(hex.trim()) }.getOrNull()
        require(bytes != null && bytes.size == 32) { "$label must be a 32-byte x-only Schnorr public key" }
        return bytes
    }

    private fun resolveAddressPubKeyOrFallback(address: String, pubKeyHex: String, fallback: ByteArray): ByteArray {
        val cleanHex = pubKeyHex.trim()
        if (cleanHex.length == 64) {
            runCatching { KaspaCrypto.hexToBytes(cleanHex) }.getOrNull()?.takeIf { it.size == 32 }?.let { return it }
        }
        val decoded = KaspaAddress.decode(address)
        if (decoded != null && decoded.version == KaspaAddress.VERSION_PUBKEY && decoded.payload.size == 32) {
            return decoded.payload
        }
        return fallback
    }

    private fun decodeVersionedSpk(address: String, network: KaspaNetwork): ByteArray {
        val decoded = KaspaAddress.decode(address)
            ?: throw IllegalArgumentException("Invalid Kaspa address: $address")
        val converted = if (decoded.prefix != network.hrp) {
            KaspaAddress.decode(KaspaAddress.convertNetworkPrefix(address, network)) ?: decoded
        } else {
            decoded
        }
        return KaspaScriptVm.encodeVersionedSpk(0, converted.toScriptPublicKey())
    }
}
