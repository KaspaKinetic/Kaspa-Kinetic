package com.kaspakinetic.wallet

import com.kaspakinetic.wallet.core.covenants.COVENANT_TEMPLATE_VERSION_V1
import com.kaspakinetic.wallet.core.covenants.COVENANT_TEMPLATE_VERSION_V2
import com.kaspakinetic.wallet.core.covenants.CompiledCovenantBundle
import com.kaspakinetic.wallet.core.covenants.CovenantCompiler
import com.kaspakinetic.wallet.core.covenants.CovenantKeylessExecutor
import com.kaspakinetic.wallet.core.covenants.CovenantParams
import com.kaspakinetic.wallet.core.covenants.CovenantTemplateId
import com.kaspakinetic.wallet.core.covenants.KaspaScriptBuilder
import com.kaspakinetic.wallet.core.covenants.KaspaScriptVm
import com.kaspakinetic.wallet.core.covenants.KineticBackupEngine
import com.kaspakinetic.wallet.core.covenants.LegacyV1ExitReconstructor
import com.kaspakinetic.wallet.core.covenants.SIL_COMPILER_VERSION
import com.kaspakinetic.wallet.core.covenants.TrackedCovenant
import com.kaspakinetic.wallet.core.crypto.KaspaAddress
import com.kaspakinetic.wallet.core.crypto.KaspaCrypto
import com.kaspakinetic.wallet.core.model.KaspaNetwork
import com.kaspakinetic.wallet.core.model.SOMPI_PER_KAS
import com.kaspakinetic.wallet.core.model.UtxoItem
import com.kaspakinetic.wallet.core.tx.KaspaMassAndTx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4 Adversarial Covenant Security Suite (T01–T20):
 *
 * Proves for every entrypoint across all 7 consumer covenants that:
 * 1. Vulnerable v1.0.0 bytecode (via [LegacyV1ExitReconstructor]) ACCEPTS the known exploit, AND
 * 2. Hardened v2 bytecode (via [CovenantCompiler.compile]) REJECTS the exact same exploit for the
 *    specific intended consensus opcode/reason (never a generic parse/signature error), AND
 * 3. Legitimate positive transitions (including external P2PK fee inputs + ordinary change,
 *    exact lock boundaries, and legacy v1 terminal exits) PASS cleanly.
 */
class AdversarialCovenantSecurityTest {

    private val net = KaspaNetwork.TESTNET_10
    private val ownerPriv = ByteArray(32) { (it + 11).toByte() }
    private val ownerPub = KaspaCrypto.xOnlyPublicKey(ownerPriv)
    private val ownerPubHex = KaspaCrypto.bytesToHex(ownerPub)
    private val ownerAddr = KaspaAddress.encodePubKey(ownerPub, net)
    private val ownerSpk = KaspaAddress.decode(ownerAddr)!!.toScriptPublicKey()

    private val alarmPriv = ByteArray(32) { (it + 41).toByte() }
    private val alarmPub = KaspaCrypto.xOnlyPublicKey(alarmPriv)
    private val alarmPubHex = KaspaCrypto.bytesToHex(alarmPub)
    private val alarmAddr = KaspaAddress.encodePubKey(alarmPub, net)

    private val recoveryPriv = ByteArray(32) { (it + 71).toByte() }
    private val recoveryPub = KaspaCrypto.xOnlyPublicKey(recoveryPriv)
    private val recoveryAddr = KaspaAddress.encodePubKey(recoveryPub, net)
    private val recoverySpk = KaspaAddress.decode(recoveryAddr)!!.toScriptPublicKey()

    private val attackerPriv = ByteArray(32) { (it + 101).toByte() }
    private val attackerPub = KaspaCrypto.xOnlyPublicKey(attackerPriv)
    private val attackerAddr = KaspaAddress.encodePubKey(attackerPub, net)
    private val attackerSpk = KaspaAddress.decode(attackerAddr)!!.toScriptPublicKey()

    private val covIdA = "aa".repeat(32)
    private val covIdB = "bb".repeat(32)
    private val saltHex = "0102030405060708090a0b0c0d0e0f10"

    private fun makeUtxo(
        bundle: CompiledCovenantBundle,
        amountSompi: Long,
        txId: String = "11".repeat(32),
        index: Int = 0,
        blockDaaScore: Long = 1_000_000L,
        covenantId: String? = covIdA,
    ): UtxoItem = UtxoItem(
        address = bundle.p2shAddress,
        transactionId = txId,
        index = index,
        amountSompi = amountSompi,
        scriptPublicKeyHex = KaspaCrypto.bytesToHex(bundle.p2shScriptPubKey),
        scriptPublicKeyVersion = 0,
        blockDaaScore = blockDaaScore,
        covenantId = covenantId,
    )

    private fun makeTracked(
        bundle: CompiledCovenantBundle,
        params: CovenantParams,
        version: Int,
        covenantId: String? = covIdA,
        balanceSompi: Long = 10L * SOMPI_PER_KAS,
        blockDaa: Long = 1_000_000L,
    ): TrackedCovenant = TrackedCovenant(
        canonicalKey = CovenantCompiler.canonicalKeyFor(net, bundle.templateId, covenantId, bundle.redeemScriptHashHex),
        walletId = "w1",
        network = net,
        templateId = bundle.templateId,
        label = bundle.templateId.contractName,
        covenantIdHex = covenantId,
        currentP2shAddress = bundle.p2shAddress,
        currentRedeemScriptHex = KaspaCrypto.bytesToHex(bundle.redeemScript),
        redeemScriptHashHex = bundle.redeemScriptHashHex,
        silSource = bundle.silSource,
        abiArtifact = bundle.abiArtifact,
        params = params,
        liveBalanceSompi = balanceSompi,
        liveUtxoTxId = "11".repeat(32),
        liveUtxoIndex = 0,
        liveUtxoBlockDaaScore = blockDaa,
        templateVersion = version,
    )

    private data class CovenantInputSpec(
        val bundle: CompiledCovenantBundle,
        val utxo: UtxoItem,
        val entryName: String,
        val signerPriv: ByteArray? = null, // null = keyless
        val extraArgs: List<ByteArray> = emptyList(),
        val sequence: Long = 0L,
        val isPlainP2pk: Boolean = false,
    )

    /**
     * Builds & signs a raw Transaction v1 with arbitrary multi-input / adversarial layout and runs
     * [KaspaScriptVm.verifyCovenantInput] on [verifyInputIndex] (never failing on sig/serialization).
     */
    private fun signAndVerifyRaw(
        inputs: List<CovenantInputSpec>,
        outputs: List<KaspaMassAndTx.TxOutput>,
        verifyInputIndex: Int = 0,
        lockTime: Long = 0L,
        virtualDaaScore: Long = 1_000_000L,
        currentTimeMs: Long = 1_800_000_000_000L,
    ): KaspaScriptVm.VmResult {
        val unsigned = KaspaMassAndTx.RawTx(
            version = 1,
            inputs = inputs.map { spec ->
                KaspaMassAndTx.TxInput(
                    outpointTxId = spec.utxo.transactionId,
                    outpointIndex = spec.utxo.index,
                    signatureScript = ByteArray(0),
                    sequence = spec.sequence,
                    sigOpCount = 0,
                    utxo = spec.utxo,
                    computeBudget = 40,
                )
            },
            outputs = outputs,
            lockTime = lockTime,
        )
        val signedInputs = unsigned.inputs.mapIndexed { idx, inp ->
            val spec = inputs[idx]
            if (spec.isPlainP2pk) {
                val sigHash = KaspaMassAndTx.computeSigHashAll(unsigned, idx)
                val sig64 = KaspaCrypto.signSchnorr(spec.signerPriv!!, sigHash)
                val sigScript = ByteArray(66).apply {
                    this[0] = 65.toByte()
                    sig64.copyInto(this, 1)
                    this[65] = KaspaMassAndTx.SIG_HASH_ALL
                }
                inp.copy(signatureScript = sigScript)
            } else {
                val contract = spec.bundle.abiArtifact.contracts[spec.bundle.templateId.contractName]!!
                val entry = contract.entries[spec.entryName]
                    ?: error("Entry ${spec.entryName} not found in ${spec.bundle.templateId.contractName}")
                val tag = KaspaCrypto.hexToBytes(entry.dispatchTag)
                val sb = KaspaScriptBuilder()
                for (arg in spec.extraArgs) {
                    sb.pushData(arg)
                }
                if (spec.signerPriv != null) {
                    val sigHash = KaspaMassAndTx.computeSigHashAll(unsigned, idx)
                    val sig64 = KaspaCrypto.signSchnorr(spec.signerPriv, sigHash)
                    sb.pushData(sig64 + byteArrayOf(KaspaMassAndTx.SIG_HASH_ALL))
                }
                sb.pushData(tag)
                sb.pushData(spec.bundle.redeemScript)
                inp.copy(signatureScript = sb.toByteArray())
            }
        }
        val signedTx = unsigned.copy(inputs = signedInputs)
        return KaspaScriptVm.verifyP2shInput(
            tx = signedTx,
            inputIndex = verifyInputIndex,
            virtualDaaScore = virtualDaaScore,
            enforceCommittedBudget = false,
            currentTimeMs = currentTimeMs,
        )
    }

    private fun assertRejectedWithReason(res: KaspaScriptVm.VmResult, vararg expectedSubstrings: String) {
        assertFalse("Expected VM rejection, got success", res.success)
        val err = res.error.orEmpty()
        assertTrue(
            "Rejection reason '$err' did not match expected ${expectedSubstrings.toList()}",
            expectedSubstrings.any { err.contains(it, ignoreCase = true) },
        )
        assertFalse("Must not fail due to parse/signature error: $err", err.contains("signature", ignoreCase = true))
    }

    // =========================================================================
    // 1. ColdWhitelist (T06, T07, T12, T13 + max whitelist / <= 520 B ceiling)
    // =========================================================================

    @Test
    fun t_coldWhitelist_blocksExtraNonWhitelistedOutputFeeBurnAndMultiInputTopUp_allowsValidFlows() {
        val params = CovenantParams(
            ownerPubKeyHex = ownerPubHex,
            ownerAddress = ownerAddr,
            vaultSaltHex = saltHex,
            whitelistAddresses = listOf(recoveryAddr),
        )
        val v1 = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.COLD_WHITELIST, params, net)
        val v2 = CovenantCompiler.compile(CovenantTemplateId.COLD_WHITELIST, params, net)
        val u1 = makeUtxo(v1, 10L * SOMPI_PER_KAS, covenantId = null)
        val u2 = makeUtxo(v2, 10L * SOMPI_PER_KAS, covenantId = null)

        // Attack A (T06): 1-dust decoy to whitelisted outputs[0] + 1-dust vault change outputs[1] + 9.99 KAS stolen to attacker outputs[2]
        val attackOutputsV1 = listOf(
            KaspaMassAndTx.TxOutput(100_000L, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(100_000L, 0, v1.p2shScriptPubKey, v1.p2shAddress),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 500_000L, 0, attackerSpk, attackerAddr),
        )
        val attackOutputsV2 = listOf(
            KaspaMassAndTx.TxOutput(100_000L, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(100_000L, 0, v2.p2shScriptPubKey, v2.p2shAddress),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 500_000L, 0, attackerSpk, attackerAddr),
        )
        assertTrue("v1 ColdWhitelist accepts non-whitelisted outputs[2] drain", signAndVerifyRaw(listOf(CovenantInputSpec(v1, u1, "spend", ownerPriv)), attackOutputsV1).success)
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2, "spend", ownerPriv)), attackOutputsV2),
            "Required amount/threshold not met",
        )

        // Attack B (T12): Excessive fee burn (1 KAS sent to whitelisted outputs[0], 9 KAS burned to miner fee)
        val burnOutputs = listOf(KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr))
        assertTrue("v1 ColdWhitelist accepts 9 KAS fee burn", signAndVerifyRaw(listOf(CovenantInputSpec(v1, u1, "spend", ownerPriv)), burnOutputs).success)
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2, "spend", ownerPriv)), burnOutputs),
            "Required amount/threshold not met",
        )

        // Attack C (T07): Multi-input topUp shared-outputs[0] drain (inputs[0]=10 KAS, inputs[1]=10 KAS -> outputs[0]=10 KAS, outputs[1]=9.99 KAS to attacker)
        val u1b = makeUtxo(v1, 10L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = null)
        val u2b = makeUtxo(v2, 10L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = null)
        val topUpDrainV1 = listOf(
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS, 0, v1.p2shScriptPubKey, v1.p2shAddress),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
        )
        val topUpDrainV2 = listOf(
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS, 0, v2.p2shScriptPubKey, v2.p2shAddress),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
        )
        assertTrue(
            "v1 ColdWhitelist topUp accepts inputIndex=1 shared-output drain",
            signAndVerifyRaw(listOf(CovenantInputSpec(v1, u1, "topUp", ownerPriv), CovenantInputSpec(v1, u1b, "topUp", ownerPriv)), topUpDrainV1, verifyInputIndex = 1).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2, "topUp", ownerPriv), CovenantInputSpec(v2, u2b, "topUp", ownerPriv)), topUpDrainV2, verifyInputIndex = 1),
            "OP_NUMEQUALVERIFY",
        )

        // Attack A2 (V2-CW-01): 0.05 KAS siphon into non-whitelisted outputs[2] on partial spend REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2, "spend", ownerPriv)),
                listOf(
                    KaspaMassAndTx.TxOutput(4L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(6L * SOMPI_PER_KAS - 5_000_000L, 0, v2.p2shScriptPubKey, v2.p2shAddress),
                    KaspaMassAndTx.TxOutput(4_500_000L, 0, attackerSpk, attackerAddr),
                ),
            ),
            "Required amount/threshold not met",
        )

        // Attack A3 (V2-CW-01): 0.05 KAS fee burn on partial spend (outputs[0] + outputs[1] = inputs[0] - 0.05 KAS) REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2, "spend", ownerPriv)),
                listOf(
                    KaspaMassAndTx.TxOutput(4L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(6L * SOMPI_PER_KAS - 5_000_000L, 0, v2.p2shScriptPubKey, v2.p2shAddress),
                ),
            ),
            "Required amount/threshold not met",
        )

        // Attack A4 (V2-CW-01): 2-output self-funded sweep with non-vault outputs[1] (siphoning within 0.05 KAS slack) REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2, "spend", ownerPriv)),
                listOf(
                    KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 5_000_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(4_500_000L, 0, attackerSpk, attackerAddr),
                ),
            ),
            "scriptPubKey mismatch",
        )

        // Positive (T13 + V2-CW-01): Self-funded 1-output full sweep, external-fee full sweep, AND external-fee partial spend!
        assertTrue(
            "v2 self-funded 1-output full sweep passes",
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2, "spend", ownerPriv)), listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr))).success,
        )
        val extFeeUtxo = UtxoItem(ownerAddr, "33".repeat(32), 0, 1L * SOMPI_PER_KAS, KaspaCrypto.bytesToHex(ownerSpk))
        assertTrue(
            "v2 external-fee full sweep + ordinary wallet change (outputs[1]) passes",
            signAndVerifyRaw(
                inputs = listOf(
                    CovenantInputSpec(v2, u2, "spend", ownerPriv),
                    CovenantInputSpec(v2, extFeeUtxo, "spend", ownerPriv, isPlainP2pk = true),
                ),
                outputs = listOf(
                    KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(99_000_000L, 0, ownerSpk, ownerAddr),
                ),
                verifyInputIndex = 0,
            ).success,
        )
        assertTrue(
            "v2 partial spend with external P2PK fee input + ordinary wallet change (outputs[2]) passes (T13/V2-CW-01)",
            signAndVerifyRaw(
                inputs = listOf(
                    CovenantInputSpec(v2, u2, "spend", ownerPriv),
                    CovenantInputSpec(v2, extFeeUtxo, "spend", ownerPriv, isPlainP2pk = true),
                ),
                outputs = listOf(
                    KaspaMassAndTx.TxOutput(4L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(6L * SOMPI_PER_KAS, 0, v2.p2shScriptPubKey, v2.p2shAddress),
                    KaspaMassAndTx.TxOutput(99_000_000L, 0, ownerSpk, ownerAddr),
                ),
                verifyInputIndex = 0,
            ).success,
        )

        // > 3 whitelist addresses rejected at compile time & all 7 v2 scripts <= 520 B
        val addr4 = KaspaAddress.encodePubKey(KaspaCrypto.xOnlyPublicKey(ByteArray(32) { (it + 150).toByte() }), net)
        assertTrue(
            "ColdWhitelist > 3 addresses must throw",
            runCatching {
                CovenantCompiler.compile(
                    CovenantTemplateId.COLD_WHITELIST,
                    params.copy(whitelistAddresses = listOf(ownerAddr, alarmAddr, recoveryAddr, addr4)),
                    net,
                )
            }.isFailure,
        )
    }

    // =========================================================================
    // 2. RecurringAllowance (T07, T08, T12, T14, T16, T17)
    // =========================================================================

    @Test
    fun t_recurringAllowance_blocksMultiInputDrainGriefingSuffixTamperAndSmallAllowance_enforcesBoundaries() {
        val dueMs = 1_800_000_000_000L
        val intervalMs = 86_400_000L
        val allowance = 2L * SOMPI_PER_KAS
        val params = CovenantParams(
            ownerPubKeyHex = ownerPubHex,
            ownerAddress = ownerAddr,
            vaultSaltHex = saltHex,
            recipientAddress = recoveryAddr,
            allowanceSompi = allowance,
            nextDueTimeMs = dueMs,
            intervalMs = intervalMs,
        )
        val v1 = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.RECURRING_ALLOWANCE, params, net)
        val v1Next = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.RECURRING_ALLOWANCE, params.copy(nextDueTimeMs = dueMs + intervalMs), net)
        val v2 = CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, params, net)
        val v2Next = CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, params.copy(nextDueTimeMs = dueMs + intervalMs), net)
        val v1Suffix = CovenantCompiler.extractStatePrefixScriptSuffix(v1.redeemScript)
        val v2Suffix = CovenantCompiler.extractStatePrefixScriptSuffix(v2.redeemScript)

        // Attack A (T07): Same-lineage multi-input permissionless withdraw drain on continuation branch
        val u1a = makeUtxo(v1, 10L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = covIdA)
        val u1b = makeUtxo(v1, 10L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = covIdA)
        val u2a = makeUtxo(v2, 10L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = covIdA)
        val u2b = makeUtxo(v2, 10L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = covIdA)
        val sameLineageDrainV1 = listOf(
            KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(8L * SOMPI_PER_KAS - 500_000L, 0, v1Next.p2shScriptPubKey, v1Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 100_000L, 0, attackerSpk, attackerAddr),
        )
        val sameLineageDrainV2 = listOf(
            KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(8L * SOMPI_PER_KAS - 500_000L, 0, v2Next.p2shScriptPubKey, v2Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 100_000L, 0, attackerSpk, attackerAddr),
        )
        assertTrue(
            "v1 RecurringAllowance accepts same-lineage multi-input withdraw (inputIndex=1)",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v1, u1a, "withdraw", extraArgs = listOf(v1Suffix)), CovenantInputSpec(v1, u1b, "withdraw", extraArgs = listOf(v1Suffix))),
                sameLineageDrainV1, verifyInputIndex = 1, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(v2Suffix)), CovenantInputSpec(v2, u2b, "withdraw", extraArgs = listOf(v2Suffix))),
                sameLineageDrainV2, verifyInputIndex = 0, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ),
            "OP_NUMEQUALVERIFY",
        )
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(v2Suffix)), CovenantInputSpec(v2, u2b, "withdraw", extraArgs = listOf(v2Suffix))),
                sameLineageDrainV2, verifyInputIndex = 1, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ),
            "OP_NUMEQUALVERIFY",
        )

        // Attack B (T08): Cross-instance multi-input permissionless terminal withdraw drain (distinct covIdA & covIdB paying same recipient in 1 shared output!)
        val u1aTerm = makeUtxo(v1, 2L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = covIdA)
        val u1bCross = makeUtxo(v1, 2L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = covIdB)
        val u2aTerm = makeUtxo(v2, 2L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = covIdA)
        val u2bCross = makeUtxo(v2, 2L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = covIdB)
        val crossTermOut = listOf(
            KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS - 300_000L, 0, recoverySpk, recoveryAddr),
        )
        assertTrue(
            "v1 RecurringAllowance accepts cross-instance terminal multi-input drain (inputIndex=1)",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v1, u1aTerm, "withdraw", extraArgs = listOf(v1Suffix)), CovenantInputSpec(v1, u1bCross, "withdraw", extraArgs = listOf(v1Suffix))),
                crossTermOut, verifyInputIndex = 1, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2aTerm, "withdraw", extraArgs = listOf(v2Suffix)), CovenantInputSpec(v2, u2bCross, "withdraw", extraArgs = listOf(v2Suffix))),
                crossTermOut, verifyInputIndex = 1, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ),
            "OP_NUMEQUALVERIFY",
        )

        // Attack C1 (T12): v1 double-fee-slack exploit (0.02 KAS slack: outputs[0] = allowance - 0.01, outputs[1] = in0 - allowance - 0.01, stealing 0.015 KAS to attacker!)
        val doubleSlackV1 = listOf(
            KaspaMassAndTx.TxOutput(allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, v1Next.p2shScriptPubKey, v1Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(1_500_000L, 0, attackerSpk, attackerAddr),
        )
        val doubleSlackV2 = listOf(
            KaspaMassAndTx.TxOutput(allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, v2Next.p2shScriptPubKey, v2Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(1_500_000L, 0, attackerSpk, attackerAddr),
        )
        assertTrue(
            "v1 RecurringAllowance accepts 0.02 KAS double-fee-slack theft",
            signAndVerifyRaw(listOf(CovenantInputSpec(v1, u1a, "withdraw", extraArgs = listOf(v1Suffix))), doubleSlackV1, lockTime = dueMs, currentTimeMs = dueMs + 1000L).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(v2Suffix))), doubleSlackV2, lockTime = dueMs, currentTimeMs = dueMs + 1000L),
            "OP_NUMEQUALVERIFY", "Required amount/threshold not met",
        )

        // Attack C1b (Keyless anti-skim): Extra attacker output skimming <= 0.01 KAS on continuing withdraw REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(v2Suffix))),
                listOf(
                    KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, v2Next.p2shScriptPubKey, v2Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(700_000L, 0, attackerSpk, attackerAddr),
                ),
                lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ),
            "OP_NUMEQUALVERIFY",
        )
        // Attack C1c (Keyless anti-skim): Extra attacker output skimming <= 0.01 KAS on terminal withdraw REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2aTerm, "withdraw", extraArgs = listOf(v2Suffix))),
                listOf(
                    KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(700_000L, 0, attackerSpk, attackerAddr),
                ),
                lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ),
            "OP_NUMEQUALVERIFY",
        )
        // Positive (Keyless external sponsor): 0 sompi deducted from inputs[0] -> sponsor change output ALLOWED!
        val sponsorUtxo = UtxoItem(ownerAddr, "88".repeat(32), 0, 1L * SOMPI_PER_KAS, KaspaCrypto.bytesToHex(ownerSpk))
        assertTrue(
            "Continuing RecurringAllowance with external fee sponsor (0 vault deduction) passes",
            signAndVerifyRaw(
                inputs = listOf(
                    CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(v2Suffix)),
                    CovenantInputSpec(v2, sponsorUtxo, "withdraw", ownerPriv, isPlainP2pk = true),
                ),
                outputs = listOf(
                    KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - allowance, 0, v2Next.p2shScriptPubKey, v2Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(99_000_000L, 0, ownerSpk, ownerAddr),
                ),
                verifyInputIndex = 0, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ).success,
        )
        assertTrue(
            "Terminal RecurringAllowance with external fee sponsor (0 vault deduction) passes",
            signAndVerifyRaw(
                inputs = listOf(
                    CovenantInputSpec(v2, u2aTerm, "withdraw", extraArgs = listOf(v2Suffix)),
                    CovenantInputSpec(v2, sponsorUtxo, "withdraw", ownerPriv, isPlainP2pk = true),
                ),
                outputs = listOf(
                    KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(99_000_000L, 0, ownerSpk, ownerAddr),
                ),
                verifyInputIndex = 0, lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ).success,
        )

        // Attack C2 (T12): 1-sompi/dust payout griefing on v2 continuation branch rejected
        val griefOutputsV2 = listOf(
            KaspaMassAndTx.TxOutput(10_000L, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 500_000L, 0, v2Next.p2shScriptPubKey, v2Next.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(v2Suffix))), griefOutputsV2, lockTime = dueMs, currentTimeMs = dueMs + 1000L),
            "Required amount/threshold not met",
        )

        // Attack D (T14): Altered suffix (trying to swap recipient to attacker in continuation)
        val forgedNext = CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, params.copy(recipientAddress = attackerAddr, nextDueTimeMs = dueMs + intervalMs), net)
        val forgedSuffix = CovenantCompiler.extractStatePrefixScriptSuffix(forgedNext.redeemScript)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "withdraw", extraArgs = listOf(forgedSuffix))),
                listOf(
                    KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(8L * SOMPI_PER_KAS - 500_000L, 0, forgedNext.p2shScriptPubKey, forgedNext.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                ),
                lockTime = dueMs, currentTimeMs = dueMs + 1000L,
            ),
            "scriptPubKey mismatch",
        )

        // Boundary (T16): Exact terminal boundary (inputs[0].value == allowance + MAX_KEYLESS_FEE_SOMPI) & dust residual clamping
        val trackedV2 = makeTracked(v2, params, COVENANT_TEMPLATE_VERSION_V2)
        val exactTermUtxo = makeUtxo(v2, allowance + CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, covenantId = covIdA)
        val termPlan = CovenantKeylessExecutor.buildDueKeylessTx(trackedV2, exactTermUtxo, pastMedianTimeMs = dueMs + 1000L)
        assertNotNull("Exact terminal boundary must build cleanly", termPlan)
        assertEquals("Exact terminal boundary must produce 1 output (terminal close)", 1, termPlan!!.first.rawTx.outputs.size)
        assertTrue(termPlan.first.vmResult!!.success)

        // Dust residual just above terminal boundary (allowance + MAX_KEYLESS_FEE + 1_000 sompi) must clamp payout to loop cleanly without stranding funds!
        val dustEdgeUtxo = makeUtxo(v2, allowance + CovenantCompiler.MAX_KEYLESS_FEE_SOMPI + 1_000L, covenantId = covIdA)
        val dustPlan = CovenantKeylessExecutor.buildDueKeylessTx(trackedV2, dustEdgeUtxo, pastMedianTimeMs = dueMs + 1000L)
        assertNotNull("Dust residual edge must loop cleanly via payout clamping", dustPlan)
        assertEquals(2, dustPlan!!.first.rawTx.outputs.size)
        assertTrue(dustPlan.first.vmResult!!.success)

        // T17: Creating RecurringAllowance < 0.02 KAS rejected
        assertTrue(
            "Allowance < 0.02 KAS must be rejected",
            runCatching {
                CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, params.copy(allowanceSompi = 1_000_000L), net)
            }.isFailure,
        )
    }

    // =========================================================================
    // 3. GoalPiggyBank & HodlTimelock (T03, T04, T07, T09, T11)
    // =========================================================================

    @Test
    fun t_goalPiggyBankAndHodl_blocksMultiInputTopUpRogueContinuationUnboundSpoof_allowsBoundaryAndMultiUtxoSweep() {
        val goal = 5L * SOMPI_PER_KAS
        val unlockMs = 1_800_000_000_000L
        val goalParams = CovenantParams(
            ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr, vaultSaltHex = saltHex,
            targetGoalSompi = goal, fallbackUnlockTimeMs = unlockMs,
        )
        val gV1 = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.GOAL_PIGGY_BANK, goalParams, net)
        val gV2 = CovenantCompiler.compile(CovenantTemplateId.GOAL_PIGGY_BANK, goalParams, net)
        val gU1a = makeUtxo(gV1, 3L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = covIdA)
        val gU1b = makeUtxo(gV1, 3L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = covIdA)
        val gU2a = makeUtxo(gV2, 3L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = covIdA)
        val gU2b = makeUtxo(gV2, 3L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = covIdA)

        // Attack A (T07): Multi-input topUp drain
        val drainV1 = listOf(
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, gV1.p2shScriptPubKey, gV1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
        )
        val drainV2 = listOf(
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, gV2.p2shScriptPubKey, gV2.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
        )
        assertTrue("v1 GoalPiggyBank topUp accepts multi-input drain", signAndVerifyRaw(listOf(CovenantInputSpec(gV1, gU1a, "topUp", ownerPriv), CovenantInputSpec(gV1, gU1b, "topUp", ownerPriv)), drainV1, verifyInputIndex = 1).success)
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(gV2, gU2a, "topUp", ownerPriv), CovenantInputSpec(gV2, gU2b, "topUp", ownerPriv)), drainV2, verifyInputIndex = 0),
            "OP_NUMEQUALVERIFY",
        )

        // Attack B (T09): Extra KIP-20 authorized continuation output spawned on topUp (outputs[0] + rogue outputs[1] bound to covIdA)
        val rogueContV1 = listOf(
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, gV1.p2shScriptPubKey, gV1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(100_000L, 0, attackerSpk, attackerAddr, KaspaMassAndTx.CovenantBinding(0, covIdA)),
        )
        val rogueContV2 = listOf(
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, gV2.p2shScriptPubKey, gV2.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
            KaspaMassAndTx.TxOutput(100_000L, 0, attackerSpk, attackerAddr, KaspaMassAndTx.CovenantBinding(0, covIdA)),
        )
        assertTrue("v1 GoalPiggyBank topUp accepts rogue second KIP-20 continuation output", signAndVerifyRaw(listOf(CovenantInputSpec(gV1, gU1a, "topUp", ownerPriv)), rogueContV1).success)
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(gV2, gU2a, "topUp", ownerPriv)), rogueContV2),
            "OP_NUMEQUALVERIFY",
        )

        // Attack C (T11): Unbound 32-zero-byte OpInputCovenantId spoofing on stateful topUp
        val unboundUtxo = makeUtxo(gV2, 3L * SOMPI_PER_KAS, covenantId = null)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(gV2, unboundUtxo, "topUp", ownerPriv)),
                listOf(KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, gV2.p2shScriptPubKey, gV2.p2shAddress)),
            ),
            "OP_NUMEQUALVERIFY",
        )

        // T03 / T04 + Multi-UTXO matured owner sweep on HodlTimelock
        val hodlParams = CovenantParams(ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr, vaultSaltHex = saltHex, unlockTimeMs = unlockMs)
        val hV2 = CovenantCompiler.compile(CovenantTemplateId.HODL_TIMELOCK, hodlParams, net)
        val hU1 = makeUtxo(hV2, 2L * SOMPI_PER_KAS, txId = "11".repeat(32), covenantId = null)
        val hU2 = makeUtxo(hV2, 2L * SOMPI_PER_KAS, txId = "22".repeat(32), covenantId = null)
        // Premature unlock (T03)
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(hV2, hU1, "unlock", ownerPriv)), listOf(KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr)), lockTime = unlockMs - 1L, currentTimeMs = unlockMs - 1L),
            "CLTV", "Time-lock", "not yet reached",
        )
        // Exact boundary unlock (T04: rusty-kaspa finalizes tx.lockTime at pastMedianTime > tx.lockTime) & multi-UTXO matured sweep at inputIndex=1
        assertTrue(
            "Exact boundary HodlTimelock multi-UTXO owner sweep passes at inputIndex=1",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(hV2, hU1, "unlock", ownerPriv), CovenantInputSpec(hV2, hU2, "unlock", ownerPriv)),
                listOf(KaspaMassAndTx.TxOutput(4L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr)),
                verifyInputIndex = 1, lockTime = unlockMs, currentTimeMs = unlockMs + 1L,
            ).success,
        )
    }

    // =========================================================================
    // 4. DailySpendLimit (T03, T04, T06, T07, T12, T14, T15)
    // =========================================================================

    @Test
    fun t_dailySpendLimit_enforcesCumulativeCapRollingCsvResetSuffixAuthConservationAndTopUpPrefix() {
        val cap = 5L * SOMPI_PER_KAS
        val windowDaa = 600L
        val baseParams = CovenantParams(
            ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr, vaultSaltHex = saltHex,
            dailyCapSompi = cap, windowDaa = windowDaa, spentInWindowSompi = 0L,
            fullWithdrawUnlockTimeMs = 1_900_000_000_000L,
        )
        val v1S0 = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams, net)
        val v2S0 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams, net)
        val v2S3 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams.copy(spentInWindowSompi = 3L * SOMPI_PER_KAS), net)
        val v2S5 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams.copy(spentInWindowSompi = 5L * SOMPI_PER_KAS), net)
        val sfx = CovenantCompiler.extractStatePrefixScriptSuffix(v2S0.redeemScript)

        val u1S0 = makeUtxo(v1S0, 10L * SOMPI_PER_KAS, blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u2S0 = makeUtxo(v2S0, 10L * SOMPI_PER_KAS, blockDaaScore = 1_000_000L, covenantId = covIdA)

        // Attack A (T14/T15): Forged successor script resetting spent_in_window back to 0!
        val forgeResetV1 = listOf(
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, attackerSpk, attackerAddr),
            KaspaMassAndTx.TxOutput(7L * SOMPI_PER_KAS - 1_000_000L, 0, v1S0.p2shScriptPubKey, v1S0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
        )
        val forgeResetV2 = listOf(
            KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, attackerSpk, attackerAddr),
            KaspaMassAndTx.TxOutput(7L * SOMPI_PER_KAS - 1_000_000L, 0, v2S0.p2shScriptPubKey, v2S0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
        )
        assertTrue("v1 DailySpendLimit accepts forged spent=0 successor", signAndVerifyRaw(listOf(CovenantInputSpec(v1S0, u1S0, "spendWithinLimit", ownerPriv)), forgeResetV1).success)
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2S0, u2S0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))), forgeResetV2),
            "scriptPubKey mismatch",
        )

        // Attack A2 (V2-DSL-01): 0.05 KAS uncounted siphon into outputs[2] with tiny outputs[0] (trying to advance spent by only outputs[0]!) REJECTED!
        val v2S001 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams.copy(spentInWindowSompi = 1_000_000L), net)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(
                    KaspaMassAndTx.TxOutput(1_000_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 6_000_000L, 0, v2S001.p2shScriptPubKey, v2S001.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(4_500_000L, 0, attackerSpk, attackerAddr),
                ),
            ),
            "scriptPubKey mismatch",
        )
        // Attack A3 (V2-DSL-01): 0.05 KAS siphon into outputs[2] pushing total outflow over remaining cap (spent=5 KAS, cap=5 KAS) REJECTED!
        val u2S499 = makeUtxo(
            CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams.copy(spentInWindowSompi = 499_000_000L), net),
            5L * SOMPI_PER_KAS, blockDaaScore = 1_000_000L, covenantId = covIdA,
        )
        val v2S499 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams.copy(spentInWindowSompi = 499_000_000L), net)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S499, u2S499, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(
                    KaspaMassAndTx.TxOutput(100_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 5_000_000L, 0, v2S5.p2shScriptPubKey, v2S5.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(4_500_000L, 0, attackerSpk, attackerAddr),
                ),
            ),
            "OP_VERIFY", "LESSTHANOREQUAL", "cap", "limit",
        )
        // Attack A4 (V2-DSL-01): No-op / underflow continuation (outputs[1].value >= inputs[0].value -> outflow <= 0) REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(
                    KaspaMassAndTx.TxOutput(100_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS, 0, v2S0.p2shScriptPubKey, v2S0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                ),
            ),
            "Condition failed", "GREATERTHAN", "OP_VERIFY",
        )

        // Valid sequential spend #1 (0 -> 3 KAS with external P2PK fee input so 0 fee eats into cap!)
        val dslExtFeeUtxo = UtxoItem(ownerAddr, "44".repeat(32), 0, 1L * SOMPI_PER_KAS, KaspaCrypto.bytesToHex(ownerSpk))
        assertTrue(
            "Spend #1 (0 -> 3 KAS, externally fee-funded) passes",
            signAndVerifyRaw(
                inputs = listOf(
                    CovenantInputSpec(v2S0, u2S0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx)),
                    CovenantInputSpec(v2S0, dslExtFeeUtxo, "spendWithinLimit", ownerPriv, isPlainP2pk = true),
                ),
                outputs = listOf(
                    KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(7L * SOMPI_PER_KAS, 0, v2S3.p2shScriptPubKey, v2S3.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(99_000_000L, 0, ownerSpk, ownerAddr),
                ),
                verifyInputIndex = 0,
            ).success,
        )
        // Valid sequential spend #2 (3 -> 5 KAS, vault-funded: 1.99 KAS recipient + 0.01 KAS fee = 2.00 KAS exact outflow -> spent=5 KAS!)
        val u2S3 = makeUtxo(v2S3, 7L * SOMPI_PER_KAS, blockDaaScore = 1_000_010L, covenantId = covIdA)
        assertTrue(
            "Spend #2 (3 -> 5 KAS, exact cumulative cap via strict outflow) passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S3, u2S3, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(
                    KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS, 0, v2S5.p2shScriptPubKey, v2S5.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                ),
            ).success,
        )
        val u2S5 = makeUtxo(v2S5, 5L * SOMPI_PER_KAS, blockDaaScore = 1_000_020L, covenantId = covIdA)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S5, u2S5, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr)),
            ),
            "Required amount/threshold not met", "OP_VERIFY", "GREATERTHANOREQUAL", "cap", "limit",
        )

        // Attack B (V2-DSL-01 terminal close): Terminal close exceeding remaining cap (oldSpent=0, in0=10 KAS > 5 KAS cap) REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr)),
            ),
            "Required amount/threshold not met",
        )
        // Attack B2 (V2-DSL-01 terminal close on spendAfterReset): in0=10 KAS > 5 KAS cap REJECTED even after windowDaa!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "spendAfterReset", ownerPriv, extraArgs = listOf(sfx), sequence = windowDaa)),
                listOf(KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr)),
                virtualDaaScore = 1_000_000L + windowDaa,
            ),
            "Required amount/threshold not met",
        )
        // Positive terminal close: oldSpent=3 KAS + in0=2 KAS <= 5 KAS cap SUCCEEDS!
        val u2S3Small = makeUtxo(v2S3, 2L * SOMPI_PER_KAS, blockDaaScore = 1_000_010L, covenantId = covIdA)
        assertTrue(
            "Terminal close within remaining cap (3 + 2 <= 5 KAS) passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S3, u2S3Small, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                listOf(KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr)),
            ).success,
        )

        // Rolling CSV spendAfterReset: premature (T03) rejected; exact windowDaa (T04) accepted (strict outflow = 5 - 2 = 3 KAS)!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S5, u2S5, "spendAfterReset", ownerPriv, extraArgs = listOf(sfx), sequence = windowDaa)),
                listOf(
                    KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, v2S3.p2shScriptPubKey, v2S3.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                ),
                virtualDaaScore = 1_000_020L + windowDaa - 1L,
            ),
            "CSV", "Relative lock", "age", "sequence",
        )
        assertTrue(
            "Rolling CSV spendAfterReset at exact ageDaa == windowDaa passes (T04)",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S5, u2S5, "spendAfterReset", ownerPriv, extraArgs = listOf(sfx), sequence = windowDaa)),
                listOf(
                    KaspaMassAndTx.TxOutput(3L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, v2S3.p2shScriptPubKey, v2S3.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                ),
                virtualDaaScore = 1_000_020L + windowDaa,
            ).success,
        )

        // topUp preserves exact spent_in_window prefix (cannot reset spent=3 back to spent=0) + blocks multi-input drain (T07)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S3, u2S3, "topUp", ownerPriv)),
                listOf(KaspaMassAndTx.TxOutput(8L * SOMPI_PER_KAS, 0, v2S0.p2shScriptPubKey, v2S0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA))),
            ),
            "scriptPubKey mismatch",
        )
        assertTrue(
            "topUp preserving exact spent=3 prefix passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S3, u2S3, "topUp", ownerPriv)),
                listOf(KaspaMassAndTx.TxOutput(8L * SOMPI_PER_KAS, 0, v2S3.p2shScriptPubKey, v2S3.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA))),
            ).success,
        )
    }

    // =========================================================================
    // 5. ClawbackVault (Stage 0/1 transitions, T05, T06, T12, T14, T15)
    // =========================================================================

    @Test
    fun t_clawbackVault_blocksStageBypassForgedStage1DrainStage1TopUpAndMisdirectedAlarm() {
        val delayDaa = 1_000L
        val params0 = CovenantParams(
            ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr, vaultSaltHex = saltHex,
            alarmPubKeyHex = alarmPubHex, recoveryAddress = recoveryAddr,
            unvaultDelayDaa = delayDaa, vaultStage = 0,
        )
        val v1S0 = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.CLAWBACK_VAULT, params0, net)
        val v2S0 = CovenantCompiler.compile(CovenantTemplateId.CLAWBACK_VAULT, params0, net)
        val v2S1 = CovenantCompiler.compile(CovenantTemplateId.CLAWBACK_VAULT, params0.copy(vaultStage = 1), net)
        val sfx = CovenantCompiler.extractStatePrefixScriptSuffix(v2S0.redeemScript)

        val u1S0 = makeUtxo(v1S0, 10L * SOMPI_PER_KAS, blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u2S0 = makeUtxo(v2S0, 10L * SOMPI_PER_KAS, blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u2S1 = makeUtxo(v2S1, 10L * SOMPI_PER_KAS - 1_000_000L, blockDaaScore = 1_000_000L, covenantId = covIdA)

        // Attack A: Direct completeUnvault on Stage 0 MUST FAIL
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "completeUnvault", ownerPriv, sequence = delayDaa)),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr)),
                virtualDaaScore = 1_005_000L,
            ),
            "OP_NUMEQUALVERIFY",
        )

        // Attack B (T14/T15): Forged Stage 1 with shortened unvaultDelayDaa=10 & altered recoveryAddress!
        val forgedS1 = CovenantCompiler.compile(
            CovenantTemplateId.CLAWBACK_VAULT,
            params0.copy(vaultStage = 1, unvaultDelayDaa = 10L, recoveryAddress = attackerAddr),
            net,
        )
        assertTrue(
            "v1 ClawbackVault initiateUnvault accepts forged Stage 1 with delay=10 & attacker recovery",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v1S0, u1S0, "initiateUnvault", ownerPriv)),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, forgedS1.p2shScriptPubKey, forgedS1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA))),
            ).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "initiateUnvault", ownerPriv, extraArgs = listOf(sfx))),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, forgedS1.p2shScriptPubKey, forgedS1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA))),
            ),
            "scriptPubKey mismatch",
        )

        // Attack C (T06/T12): Initiation balance drain (1 KAS to Stage 1, 8.99 KAS stolen to attacker outputs[1])
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "initiateUnvault", ownerPriv, extraArgs = listOf(sfx))),
                listOf(
                    KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, v2S1.p2shScriptPubKey, v2S1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(9L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
                ),
            ),
            "Required amount/threshold not met",
        )

        // Attack D: Stage 1 topUp attempt rejected (stage == 0 required so CSV cannot be reset)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S1, u2S1, "topUp", ownerPriv)),
                listOf(KaspaMassAndTx.TxOutput(11L * SOMPI_PER_KAS, 0, v2S1.p2shScriptPubKey, v2S1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA))),
            ),
            "OP_NUMEQUALVERIFY",
        )

        // Attack E (T05/T06/T12): Misdirected or underpaid alarmClawback rejected
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S1, u2S1, "alarmClawback", alarmPriv)),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 2_000_000L, 0, attackerSpk, attackerAddr)),
            ),
            "scriptPubKey mismatch",
        )
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S1, u2S1, "alarmClawback", alarmPriv)),
                listOf(KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr)),
            ),
            "Required amount/threshold not met",
        )

        // Positive: Stage 0 -> Stage 1 -> completeUnvault (after delay) AND alarmClawback on BOTH Stage 0 & Stage 1 PASS!
        assertTrue(
            "Valid Stage 0 -> Stage 1 passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "initiateUnvault", ownerPriv, extraArgs = listOf(sfx))),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, v2S1.p2shScriptPubKey, v2S1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA))),
            ).success,
        )
        assertTrue(
            "Valid Stage 1 completeUnvault after delayDaa passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S1, u2S1, "completeUnvault", ownerPriv, sequence = delayDaa)),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 2_000_000L, 0, ownerSpk, ownerAddr)),
                virtualDaaScore = 1_000_000L + delayDaa,
            ).success,
        )
        assertTrue(
            "Valid Stage 0 alarmClawback passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S0, u2S0, "alarmClawback", alarmPriv)),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr)),
            ).success,
        )
        assertTrue(
            "Valid Stage 1 alarmClawback passes",
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2S1, u2S1, "alarmClawback", alarmPriv)),
                listOf(KaspaMassAndTx.TxOutput(10L * SOMPI_PER_KAS - 2_000_000L, 0, recoverySpk, recoveryAddr)),
            ).success,
        )
    }

    // =========================================================================
    // 6. DeadMansSwitch (T03, T05, T06, T07, T08, T12)
    // =========================================================================

    @Test
    fun t_deadMansSwitch_blocksMultiInputHeirDrainPrematureWrongHeirUnderpaidCheckInAndTopUpDrain() {
        val inactivityDaa = 600L
        val params = CovenantParams(
            ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr, vaultSaltHex = saltHex,
            heirAddress = recoveryAddr, inactivityDaa = inactivityDaa, keylessCsvHeir = true,
        )
        val v1 = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.DEAD_MANS_SWITCH, params, net)
        val v2 = CovenantCompiler.compile(CovenantTemplateId.DEAD_MANS_SWITCH, params, net)

        val u1a = makeUtxo(v1, 5L * SOMPI_PER_KAS, txId = "11".repeat(32), blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u1bSame = makeUtxo(v1, 5L * SOMPI_PER_KAS, txId = "22".repeat(32), blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u1bCross = makeUtxo(v1, 5L * SOMPI_PER_KAS, txId = "33".repeat(32), blockDaaScore = 1_000_000L, covenantId = covIdB)

        val u2a = makeUtxo(v2, 5L * SOMPI_PER_KAS, txId = "11".repeat(32), blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u2bSame = makeUtxo(v2, 5L * SOMPI_PER_KAS, txId = "22".repeat(32), blockDaaScore = 1_000_000L, covenantId = covIdA)
        val u2bCross = makeUtxo(v2, 5L * SOMPI_PER_KAS, txId = "33".repeat(32), blockDaaScore = 1_000_000L, covenantId = covIdB)

        val heirDrainOuts = listOf(
            KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 300_000L, 0, recoverySpk, recoveryAddr),
            KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 100_000L, 0, attackerSpk, attackerAddr),
        )
        val matureDaa = 1_000_000L + inactivityDaa

        // Attack A (T07): Same-lineage multi-input permissionless heirClaim drain
        assertTrue(
            "v1 DMS accepts same-lineage multi-input heirClaim drain",
            signAndVerifyRaw(listOf(CovenantInputSpec(v1, u1a, "heirClaim", sequence = inactivityDaa), CovenantInputSpec(v1, u1bSame, "heirClaim", sequence = inactivityDaa)), heirDrainOuts, verifyInputIndex = 1, virtualDaaScore = matureDaa).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa), CovenantInputSpec(v2, u2bSame, "heirClaim", sequence = inactivityDaa)), heirDrainOuts, verifyInputIndex = 0, virtualDaaScore = matureDaa),
            "OP_NUMEQUALVERIFY",
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa), CovenantInputSpec(v2, u2bSame, "heirClaim", sequence = inactivityDaa)), heirDrainOuts, verifyInputIndex = 1, virtualDaaScore = matureDaa),
            "OP_NUMEQUALVERIFY",
        )

        // Attack B (T08): Cross-instance multi-input permissionless heirClaim drain
        assertTrue(
            "v1 DMS accepts cross-instance multi-input heirClaim drain",
            signAndVerifyRaw(listOf(CovenantInputSpec(v1, u1a, "heirClaim", sequence = inactivityDaa), CovenantInputSpec(v1, u1bCross, "heirClaim", sequence = inactivityDaa)), heirDrainOuts, verifyInputIndex = 1, virtualDaaScore = matureDaa).success,
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa), CovenantInputSpec(v2, u2bCross, "heirClaim", sequence = inactivityDaa)), heirDrainOuts, verifyInputIndex = 1, virtualDaaScore = matureDaa),
            "OP_NUMEQUALVERIFY",
        )

        // Attack C (T03 & T05): Premature heirClaim & wrong heir SPK
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa)), listOf(KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 300_000L, 0, recoverySpk, recoveryAddr)), virtualDaaScore = matureDaa - 1L),
            "CSV", "Relative lock", "age", "sequence",
        )
        assertRejectedWithReason(
            signAndVerifyRaw(listOf(CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa)), listOf(KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 300_000L, 0, attackerSpk, attackerAddr)), virtualDaaScore = matureDaa),
            "scriptPubKey mismatch",
        )

        // Attack D (T06/T12): Underpaid checkIn (1 KAS kept in vault, 3.99 KAS stolen to attacker)
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "checkIn", ownerPriv)),
                listOf(
                    KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, v2.p2shScriptPubKey, v2.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(4L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
                ),
            ),
            "Required amount/threshold not met",
        )

        // Attack E (T07): Multi-input topUp drain
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "topUp", ownerPriv), CovenantInputSpec(v2, u2bSame, "topUp", ownerPriv)),
                listOf(
                    KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS, 0, v2.p2shScriptPubKey, v2.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                    KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 1_000_000L, 0, attackerSpk, attackerAddr),
                ),
                verifyInputIndex = 1,
            ),
            "OP_NUMEQUALVERIFY",
        )

        // Attack F (Keyless anti-skim): Extra attacker output skimming <= 0.01 KAS on heirClaim REJECTED!
        assertRejectedWithReason(
            signAndVerifyRaw(
                listOf(CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa)),
                listOf(
                    KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(700_000L, 0, attackerSpk, attackerAddr),
                ),
                virtualDaaScore = matureDaa,
            ),
            "OP_NUMEQUALVERIFY",
        )
        // Positive (Keyless external sponsor): 0 sompi deducted from inputs[0] -> sponsor change output ALLOWED!
        val dmsSponsorUtxo = UtxoItem(ownerAddr, "99".repeat(32), 0, 1L * SOMPI_PER_KAS, KaspaCrypto.bytesToHex(ownerSpk))
        assertTrue(
            "DeadMansSwitch heirClaim with external fee sponsor (0 vault deduction) passes",
            signAndVerifyRaw(
                inputs = listOf(
                    CovenantInputSpec(v2, u2a, "heirClaim", sequence = inactivityDaa),
                    CovenantInputSpec(v2, dmsSponsorUtxo, "heirClaim", ownerPriv, isPlainP2pk = true),
                ),
                outputs = listOf(
                    KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                    KaspaMassAndTx.TxOutput(99_000_000L, 0, ownerSpk, ownerAddr),
                ),
                verifyInputIndex = 0, virtualDaaScore = matureDaa,
            ).success,
        )
    }

    // =========================================================================
    // 7. Legacy v1 Exit-Only Enforcement, .kpass Secret Guard, Metadata (T20)
    // =========================================================================

    @Test
    fun t20_legacyV1ExitOnlyEnforced_kpassRejectsSecrets_andV2MetadataMatchesBytecode() {
        val dueMs = 1_800_000_000_000L
        val baseParams = CovenantParams(
            ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr, vaultSaltHex = saltHex,
            alarmPubKeyHex = alarmPubHex, recoveryAddress = recoveryAddr, unvaultDelayDaa = 1_000L, vaultStage = 0,
            heirAddress = recoveryAddr, inactivityDaa = 600L, keylessCsvHeir = true,
            dailyCapSompi = 5L * SOMPI_PER_KAS, windowDaa = 600L, fullWithdrawUnlockTimeMs = dueMs,
            whitelistAddresses = listOf(recoveryAddr),
            unlockTimeMs = dueMs,
            targetGoalSompi = 5L * SOMPI_PER_KAS, fallbackUnlockTimeMs = dueMs,
            recipientAddress = recoveryAddr, allowanceSompi = 2L * SOMPI_PER_KAS, nextDueTimeMs = dueMs, intervalMs = 86_400_000L,
        )

        // 1. Legacy v1 continuation / non-exit actions MUST hard-throw!
        val clawV1 = makeTracked(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.CLAWBACK_VAULT, baseParams, net), baseParams, COVENANT_TEMPLATE_VERSION_V1)
        val dmsV1 = makeTracked(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.DEAD_MANS_SWITCH, baseParams, net), baseParams, COVENANT_TEMPLATE_VERSION_V1)
        val dslV1 = makeTracked(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.DAILY_SPEND_LIMIT, baseParams, net), baseParams, COVENANT_TEMPLATE_VERSION_V1)
        val cwV1 = makeTracked(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.COLD_WHITELIST, baseParams, net), baseParams, COVENANT_TEMPLATE_VERSION_V1, covenantId = null)
        val recV1 = makeTracked(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.RECURRING_ALLOWANCE, baseParams, net), baseParams, COVENANT_TEMPLATE_VERSION_V1)

        val blockedPairs = listOf(
            Triple(clawV1, "initiateUnvault", true),
            Triple(clawV1, "topUp", true),
            Triple(dmsV1, "checkIn", true),
            Triple(dmsV1, "topUp", true),
            Triple(dslV1, "spendWithinLimit", true),
            Triple(dslV1, "spendAfterReset", true),
            Triple(dslV1, "topUp", true),
            Triple(cwV1, "topUp", true),
            Triple(cwV1, "spend", true), // partial loop with continuation output
            Triple(recV1, "withdraw", true), // looping withdraw with continuation output
            Triple(recV1, "topUp", true),
        )
        for ((cov, entry, hasCont) in blockedPairs) {
            val outCount = if (hasCont) 2 else 1
            assertFalse(
                "Legacy v1 ${cov.templateId}.$entry (cont=$hasCont) must be blocked",
                LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(cov.templateId, entry, outputCount = outCount, hasCovenantContinuation = hasCont, vaultStage = cov.params.vaultStage),
            )
            assertTrue(
                "assertLegacyV1ExitAllowed must throw for ${cov.templateId}.$entry",
                runCatching { LegacyV1ExitReconstructor.assertLegacyV1ExitAllowed(cov, entry, outputCount = outCount, hasCovenantContinuation = hasCont) }.isFailure,
            )
        }

        // Keyless executor MUST also block looping withdraw on legacy v1 RecurringAllowance (10 KAS > 2 KAS allowance)
        val recV1UtxoLoop = makeUtxo(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.RECURRING_ALLOWANCE, baseParams, net), 10L * SOMPI_PER_KAS, covenantId = covIdA)
        assertTrue(
            "Keyless executor must throw on legacy v1 looping RecurringAllowance",
            runCatching { CovenantKeylessExecutor.buildDueKeylessTx(recV1, recV1UtxoLoop, pastMedianTimeMs = dueMs + 1000L) }.isFailure,
        )

        // 2. Legacy v1 terminal exits MUST succeed!
        val clawV1S1Params = baseParams.copy(vaultStage = 1)
        val clawV1S1Bundle = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.CLAWBACK_VAULT, clawV1S1Params, net)
        val clawV1S1 = makeTracked(clawV1S1Bundle, clawV1S1Params, COVENANT_TEMPLATE_VERSION_V1)
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(clawV1.templateId, "alarmClawback", 1, false, 0))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(clawV1S1.templateId, "completeUnvault", 1, false, 1))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(dmsV1.templateId, "ownerReclaim", 1, false, 0))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(dmsV1.templateId, "heirClaim", 1, false, 0))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(dslV1.templateId, "ownerReclaim", 1, false, 0))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(cwV1.templateId, "spend", 1, false, 0))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(recV1.templateId, "cancelReclaim", 1, false, 0))
        assertTrue(LegacyV1ExitReconstructor.isAllowedLegacyV1Exit(recV1.templateId, "withdraw", 1, false, 0))

        // Execute actual legacy v1 terminal exits through buildSignAndVerifySpendTxV1!
        val cwV1Bundle = LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.COLD_WHITELIST, baseParams, net)
        val cwSweep = CovenantCompiler.buildSignAndVerifySpendTxV1(
            covenant = cwV1,
            covenantUtxo = makeUtxo(cwV1Bundle, 5L * SOMPI_PER_KAS, covenantId = null),
            entryName = "spend",
            outputs = listOf(KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 1_000_000L, 0, recoverySpk, recoveryAddr)),
            signerPrivateKeys = listOf(ownerPriv),
        )
        assertTrue("Legacy v1 ColdWhitelist 1-output full sweep must succeed", cwSweep.vmResult!!.success)

        val clawComplete = CovenantCompiler.buildSignAndVerifySpendTxV1(
            covenant = clawV1S1,
            covenantUtxo = makeUtxo(clawV1S1Bundle, 5L * SOMPI_PER_KAS, blockDaaScore = 1_000_000L, covenantId = covIdA),
            entryName = "completeUnvault",
            outputs = listOf(KaspaMassAndTx.TxOutput(5L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr)),
            sequence = 1_000L, virtualDaaScore = 1_002_000L, signerPrivateKeys = listOf(ownerPriv),
        )
        assertTrue("Legacy v1 ClawbackVault Stage-1 completeUnvault must succeed", clawComplete.vmResult!!.success)

        // Legacy v1 RecurringAllowance final terminal drain (1.5 KAS <= 2.0 KAS allowance) must succeed!
        val recV1UtxoFinal = makeUtxo(LegacyV1ExitReconstructor.reconstructForExitOnly(CovenantTemplateId.RECURRING_ALLOWANCE, baseParams, net), 150_000_000L, covenantId = covIdA)
        val recFinal = CovenantKeylessExecutor.buildDueKeylessTx(recV1, recV1UtxoFinal, pastMedianTimeMs = dueMs + 1000L)
        assertNotNull("Legacy v1 RecurringAllowance terminal drain must succeed", recFinal)
        assertTrue(recFinal!!.first.vmResult!!.success)

        // 3. .kpass rejects private material on import/export
        for (secretSnippet in listOf(
            """{"format":"kaspa-kinetic-pass-v1","mnemonic":"abandon abandon"}""",
            """{"format":"kaspa-kinetic-pass-v1","note":"xprv9s21ZrQH143K3QTDL4LXw2F7HEK3wJUD2nW2nRk4stbPy6cq3jPPqjiChkVvvNKmPGJxWUtg6LnF5kejMRNNU3TGtRBeJgk33yuGBxrMPHi"}""",
            """{"format":"kaspa-kinetic-pass-v1","privateKey":"deadbeef"}""",
        )) {
            assertTrue(
                ".kpass parser must reject private material snippet: $secretSnippet",
                runCatching { KineticBackupEngine.parseSharedPassJson(secretSnippet) }.isFailure,
            )
        }

        // 4. All 7 v2 templates emit silverscript-kinetic-0.2.0, <= 520 B, faithful silSource, and accurate state_span
        for (tid in CovenantTemplateId.entries) {
            val b = CovenantCompiler.compile(tid, baseParams, net)
            assertTrue("${tid.contractName} must be <= 520 B (was ${b.redeemScript.size})", b.redeemScript.size <= CovenantCompiler.MAX_REDEEM_SCRIPT_BYTES)
            assertEquals(SIL_COMPILER_VERSION, b.abiArtifact.compilerVersion)
            assertTrue("${tid.contractName} silSource must declare ^0.2.0", b.silSource.contains("pragma silverscript ^0.2.0;"))
            val span = b.abiArtifact.contracts[tid.contractName]!!.compiled.stateSpan
            val expectedLen = if (tid in setOf(CovenantTemplateId.CLAWBACK_VAULT, CovenantTemplateId.DAILY_SPEND_LIMIT, CovenantTemplateId.RECURRING_ALLOWANCE)) 9 else 0
            assertEquals("${tid.contractName} state_span.offset", 0, span.offset)
            assertEquals("${tid.contractName} state_span.len", expectedLen, span.len)
        }
    }
}
