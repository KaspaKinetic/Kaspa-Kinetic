package com.kaspakinetic.wallet.core.covenants

import com.kaspakinetic.wallet.core.crypto.KaspaAddress
import com.kaspakinetic.wallet.core.crypto.KaspaCrypto
import com.kaspakinetic.wallet.core.model.DUST_LIMIT_SOMPI
import com.kaspakinetic.wallet.core.model.KaspaNetwork
import com.kaspakinetic.wallet.core.model.UtxoItem
import com.kaspakinetic.wallet.core.tx.KaspaMassAndTx

/**
 * Pure, testable builder for user-initiated **keyless** (0-KAS claimable) Kaspa L1 covenant claims:
 * - Recurring Allowance / Subscription `withdraw(scriptSuffix)` (once server `pastMedianTime > nextDueTimeMs`)
 * - Dead Man's Switch `heirClaim()` (v3.8 permanent fixed-address `OP_CHECKSEQUENCEVERIFY` once server
 *   `virtualDaaScore - utxo.blockDaaScore >= inactivityDaa`, OR legacy `tx.time` CLTV once
 *   server `pastMedianTime > inactivityDeadlineMs`)
 *
 * Requires ZERO wallet unlock, ZERO seed/private keys, and ZERO extra wallet UTXOs because the
 * Toccata miner fee is deducted directly from the covenant UTXO itself. Executed strictly when
 * the user taps Claim (zero background auto-send workers).
 */
object CovenantKeylessExecutor {

    /**
     * Builds & locally VM-verifies a keyless claim tx if [covenant] is currently finalized against
     * Kaspa's real server-reported [pastMedianTimeMs] (`tx.time`) or [virtualDaaScore] (relative CSV),
     * or returns `null` if not yet finalized.
     */
    fun buildDueKeylessTx(
        covenant: TrackedCovenant,
        covenantUtxo: UtxoItem,
        pastMedianTimeMs: Long,
        preferredEntry: String? = null,
        virtualDaaScore: Long = 0L,
    ): Pair<PreparedCovenantTx, TrackedCovenant>? {
        val network = covenant.network
        val totalSompi = covenantUtxo.amountSompi
        if (totalSompi <= DUST_LIMIT_SOMPI) return null
        val wallNowMs = System.currentTimeMillis()

        return when (covenant.templateId) {
            CovenantTemplateId.RECURRING_ALLOWANCE -> {
                if (!CovenantCompiler.isKeylessTimeBasedSubscription(covenant.params)) return null
                if (preferredEntry != null && preferredEntry != "withdraw") return null
                if (!CovenantCompiler.isTimeLockReady(covenant.params.nextDueTimeMs, pastMedianTimeMs)) return null
                val recAddr = covenant.params.recipientAddress.ifBlank { covenant.params.ownerAddress }
                val recSpk = decodeForNetworkSpk(recAddr, network) ?: return null
                val redeemBytes = KaspaCrypto.hexToBytes(covenant.currentRedeemScriptHex)
                val scriptSuffix = CovenantCompiler.extractSubscriptionScriptSuffix(redeemBytes)
                val allowance = covenant.params.allowanceSompi.coerceAtLeast(DUST_LIMIT_SOMPI)

                var estFeeLoop = CovenantCompiler.estimateSpendFeeSompi(
                    covenant = covenant,
                    covenantUtxo = covenantUtxo,
                    entryName = "withdraw",
                    outputAmountsSompi = listOf(allowance, (totalSompi - allowance).coerceAtLeast(DUST_LIMIT_SOMPI)),
                    hasCovenantOutput = true,
                    isKeyless = true,
                    extraSigScriptBytes = scriptSuffix.size + 4,
                ).coerceAtMost(CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)
                var estFeeDrain = CovenantCompiler.estimateSpendFeeSompi(
                    covenant = covenant,
                    covenantUtxo = covenantUtxo,
                    entryName = "withdraw",
                    outputAmountsSompi = listOf(totalSompi),
                    hasCovenantOutput = false,
                    isKeyless = true,
                    extraSigScriptBytes = scriptSuffix.size + 4,
                ).coerceAtMost(CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)

                var prepared: PreparedCovenantTx? = null
                var updatedCov: TrackedCovenant? = null
                val minLoopPayout = (allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI).coerceAtLeast(DUST_LIMIT_SOMPI)
                repeat(3) {
                    // Exact RA-03 boundary rule:
                    // - If totalSompi <= allowance + MAX_KEYLESS_FEE_SOMPI: clean 1-output terminal drain
                    //   (payout <= allowance AND fee <= MAX_KEYLESS_FEE_SOMPI always holds!).
                    // - If totalSompi > allowance + MAX_KEYLESS_FEE_SOMPI: loop continuation (never allowed on legacy v1).
                    val shouldLoop = totalSompi > allowance + CovenantCompiler.MAX_KEYLESS_FEE_SOMPI
                    if (shouldLoop && covenant.isLegacyV1) {
                        LegacyV1ExitReconstructor.assertLegacyV1ExitAllowed(
                            covenant = covenant,
                            entryName = "withdraw",
                            outputCount = 2,
                            hasCovenantContinuation = true,
                        )
                    }
                    val outs: List<KaspaMassAndTx.TxOutput>
                    val candidateUpdated: TrackedCovenant

                    if (shouldLoop) {
                        val nextParams = covenant.params.copy(
                            nextDueTimeMs = covenant.params.nextDueTimeMs + covenant.params.intervalMs,
                        )
                        val nextBundle = CovenantCompiler.compile(
                            templateId = CovenantTemplateId.RECURRING_ALLOWANCE,
                            params = nextParams,
                            network = network,
                        )
                        val nextRedeemHex = KaspaCrypto.bytesToHex(nextBundle.redeemScript)
                        // If full `allowance` leaves < DUST_LIMIT_SOMPI after fee, trim payout slightly within
                        // `[allowance - MAX_KEYLESS_FEE_SOMPI, allowance]` so remainder >= DUST_LIMIT_SOMPI (zero dust stranding).
                        val loopPayout = if (totalSompi - allowance - estFeeLoop >= DUST_LIMIT_SOMPI) {
                            allowance
                        } else {
                            (totalSompi - estFeeLoop - DUST_LIMIT_SOMPI).coerceIn(minLoopPayout, allowance)
                        }
                        val remainder = totalSompi - loopPayout - estFeeLoop
                        if (remainder < DUST_LIMIT_SOMPI) return null
                        outs = listOf(
                            KaspaMassAndTx.TxOutput(
                                valueSompi = loopPayout,
                                scriptPublicKeyVersion = 0,
                                scriptPublicKey = recSpk,
                                address = recAddr,
                            ),
                            KaspaMassAndTx.TxOutput(
                                valueSompi = remainder,
                                scriptPublicKeyVersion = 0,
                                scriptPublicKey = nextBundle.p2shScriptPubKey,
                                address = nextBundle.p2shAddress,
                                covenant = covenant.covenantIdHex?.let {
                                    KaspaMassAndTx.CovenantBinding(authorizingInput = 0, covenantIdHex = it)
                                },
                            ),
                        )
                        candidateUpdated = covenant.copy(
                            currentP2shAddress = nextBundle.p2shAddress,
                            currentRedeemScriptHex = nextRedeemHex,
                            redeemScriptHashHex = nextBundle.redeemScriptHashHex,
                            silSource = nextBundle.silSource,
                            abiArtifact = nextBundle.abiArtifact,
                            params = nextParams,
                            knownRedeemScriptsHex = (covenant.knownRedeemScriptsHex + nextRedeemHex).distinct(),
                            liveBalanceSompi = remainder,
                            liveStatus = CovenantStatus.ACTIVE,
                            lastUpdatedAtMs = wallNowMs,
                            templateVersion = COVENANT_TEMPLATE_VERSION_V2,
                        )
                    } else {
                        val payout = (totalSompi - estFeeDrain).coerceAtMost(allowance)
                        if (payout < DUST_LIMIT_SOMPI) return null
                        outs = listOf(
                            KaspaMassAndTx.TxOutput(
                                valueSompi = payout,
                                scriptPublicKeyVersion = 0,
                                scriptPublicKey = recSpk,
                                address = recAddr,
                            ),
                        )
                        candidateUpdated = covenant.copy(
                            liveBalanceSompi = 0L,
                            liveStatus = CovenantStatus.SETTLED,
                            lastUpdatedAtMs = wallNowMs,
                        )
                    }

                    val built = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = covenant,
                        covenantUtxo = covenantUtxo,
                        entryName = "withdraw",
                        outputs = outs,
                        lockTime = covenant.params.nextDueTimeMs,
                        sequence = 0L,
                        currentTimeMs = pastMedianTimeMs,
                        signerPrivateKeys = emptyList(),
                        extraScriptArgs = listOf(SilArgValue.BytesVal(scriptSuffix)),
                    )
                    prepared = built
                    updatedCov = candidateUpdated
                    val exactNeeded = KaspaMassAndTx.requiredStandardFeeWithHeadroomSompi(
                        tx = built.rawTx,
                        feeRateSompiPerGram = KaspaMassAndTx.TOCCATA_MIN_FEE_RATE_SOMPI_PER_GRAM,
                        maxFeeCapSompi = CovenantCompiler.MAX_KEYLESS_FEE_SOMPI,
                    )
                    if (built.feeSompi >= exactNeeded) {
                        return@repeat
                    }
                    if (shouldLoop) {
                        estFeeLoop = exactNeeded
                    } else {
                        estFeeDrain = exactNeeded
                    }
                }
                val finalPrepared = prepared ?: return null
                val finalUpdated = updatedCov ?: return null
                finalPrepared to finalUpdated.copy(
                    liveUtxoTxId = if (finalUpdated.liveStatus == CovenantStatus.ACTIVE) finalPrepared.txId else null,
                    liveUtxoIndex = if (finalUpdated.liveStatus == CovenantStatus.ACTIVE) 1 else null,
                )
            }

            CovenantTemplateId.DEAD_MANS_SWITCH -> {
                val isTimeMode = covenant.isLegacyV1 && CovenantCompiler.isKeylessTimeBasedDeadMansSwitch(covenant.params)
                val isCsvMode = !covenant.isLegacyV1 || CovenantCompiler.isKeylessCsvDeadMansSwitch(covenant.params)
                if (!isTimeMode && !isCsvMode) return null
                if (preferredEntry != null && preferredEntry != "heirClaim") return null
                val rawTimeout = if (covenant.params.inactivityDaa > 0L) {
                    covenant.params.inactivityDaa
                } else {
                    (covenant.params.inactivityDurationMs / 1_000L) * CovenantCompiler.DAA_BLOCKS_PER_SECOND
                }
                val timeoutDaa = rawTimeout.coerceIn(10L, CovenantCompiler.MAX_HODL_LOCK_DAA)
                if (isTimeMode) {
                    if (!CovenantCompiler.isTimeLockReady(covenant.params.inactivityDeadlineMs, pastMedianTimeMs)) return null
                } else {
                    if (!CovenantCompiler.isRelativeDaaLockReady(covenantUtxo.blockDaaScore, timeoutDaa, virtualDaaScore)) return null
                }
                val heirAddr = covenant.params.heirAddress.ifBlank { covenant.params.ownerAddress }
                val heirSpk = decodeForNetworkSpk(heirAddr, network) ?: return null
                var estFee = CovenantCompiler.estimateSpendFeeSompi(
                    covenant = covenant,
                    covenantUtxo = covenantUtxo,
                    entryName = "heirClaim",
                    outputAmountsSompi = listOf(totalSompi),
                    hasCovenantOutput = false,
                    isKeyless = true,
                ).coerceAtMost(CovenantCompiler.MAX_KEYLESS_FEE_SOMPI)

                var prepared: PreparedCovenantTx? = null
                repeat(3) {
                    val payout = totalSompi - estFee
                    if (payout < DUST_LIMIT_SOMPI) return null
                    val outs = listOf(
                        KaspaMassAndTx.TxOutput(
                            valueSompi = payout,
                            scriptPublicKeyVersion = 0,
                            scriptPublicKey = heirSpk,
                            address = heirAddr,
                        ),
                    )
                    val built = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = covenant,
                        covenantUtxo = covenantUtxo,
                        entryName = "heirClaim",
                        outputs = outs,
                        lockTime = if (isTimeMode) covenant.params.inactivityDeadlineMs else 0L,
                        sequence = if (isCsvMode) timeoutDaa else 0L,
                        virtualDaaScore = if (isCsvMode) virtualDaaScore else 0L,
                        currentTimeMs = if (isTimeMode) pastMedianTimeMs else 0L,
                        signerPrivateKeys = emptyList(),
                    )
                    prepared = built
                    val exactNeeded = KaspaMassAndTx.requiredStandardFeeWithHeadroomSompi(
                        tx = built.rawTx,
                        feeRateSompiPerGram = KaspaMassAndTx.TOCCATA_MIN_FEE_RATE_SOMPI_PER_GRAM,
                        maxFeeCapSompi = CovenantCompiler.MAX_KEYLESS_FEE_SOMPI,
                    )
                    if (built.feeSompi >= exactNeeded) {
                        return@repeat
                    }
                    estFee = exactNeeded
                }
                val finalPrepared = prepared ?: return null
                val updated = covenant.copy(
                    liveBalanceSompi = 0L,
                    liveUtxoTxId = null,
                    liveUtxoIndex = null,
                    liveStatus = CovenantStatus.SETTLED,
                    lastUpdatedAtMs = wallNowMs,
                )
                finalPrepared to updated
            }

            else -> null
        }
    }

    private fun decodeForNetworkSpk(address: String, network: KaspaNetwork): ByteArray? {
        val decoded = KaspaAddress.decode(address.trim()) ?: return null
        val target = if (decoded.prefix != network.hrp) {
            KaspaAddress.decode(KaspaAddress.convertNetworkPrefix(address.trim(), network)) ?: decoded
        } else {
            decoded
        }
        return target.toScriptPublicKey()
    }
}
