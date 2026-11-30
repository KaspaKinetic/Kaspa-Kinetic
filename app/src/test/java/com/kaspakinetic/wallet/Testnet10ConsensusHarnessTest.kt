package com.kaspakinetic.wallet

import com.kaspakinetic.wallet.core.covenants.COVENANT_TEMPLATE_VERSION_V2
import com.kaspakinetic.wallet.core.covenants.CompiledCovenantBundle
import com.kaspakinetic.wallet.core.covenants.CovenantCompiler
import com.kaspakinetic.wallet.core.covenants.CovenantKeylessExecutor
import com.kaspakinetic.wallet.core.covenants.CovenantParams
import com.kaspakinetic.wallet.core.covenants.CovenantTemplateId
import com.kaspakinetic.wallet.core.covenants.KaspaScriptBuilder
import com.kaspakinetic.wallet.core.covenants.TrackedCovenant
import com.kaspakinetic.wallet.core.crypto.Bip39
import com.kaspakinetic.wallet.core.crypto.KaspaAddress
import com.kaspakinetic.wallet.core.crypto.KaspaCrypto
import com.kaspakinetic.wallet.core.model.DerivationKind
import com.kaspakinetic.wallet.core.model.KaspaNetwork
import com.kaspakinetic.wallet.core.model.NodeConfig
import com.kaspakinetic.wallet.core.model.NodeConnectionMode
import com.kaspakinetic.wallet.core.model.SOMPI_PER_KAS
import com.kaspakinetic.wallet.core.model.UtxoItem
import com.kaspakinetic.wallet.core.network.OkHttpKaspaNetworkGateway
import com.kaspakinetic.wallet.core.tx.KaspaMassAndTx
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Standalone Live Testnet-10 / Rusty-Kaspa Consensus Verification Harness (Phase 4).
 *
 * Strictly uses dedicated Testnet-10-only keys from `TN10_TEST_MNEMONIC` (never mainnet / user keys).
 * NEVER logs, prints, or persists `TN10_TEST_MNEMONIC`.
 * - If `TN10_TEST_MNEMONIC` is unset or unfunded (< 50 tKAS), prints the derived `kaspatest:...`
 *   address to fund from a Testnet-10 faucet and exits cleanly (so offline unit tests never flake).
 * - When funded, submits BOTH all valid lifecycle transitions AND all real adversarial attack
 *   transactions against live funded v2 covenant UTXOs on Testnet-10, asserting and logging the
 *   exact verbatim `rusty-kaspa` consensus rejection error for every attack and confirmed `txId`s
 *   for every valid transition.
 */
class Testnet10ConsensusHarnessTest {

    private val net = KaspaNetwork.TESTNET_10

    private data class RawInSpec(
        val bundle: CompiledCovenantBundle,
        val utxo: UtxoItem,
        val entryName: String,
        val signerPriv: ByteArray? = null,
        val extraArgs: List<ByteArray> = emptyList(),
        val sequence: Long = 0L,
    )

    private fun buildNodeConfig(): NodeConfig {
        val customGrpc = System.getenv("TN10_GRPC_ENDPOINT")?.trim().orEmpty()
        return if (customGrpc.isNotEmpty()) {
            val useTls = customGrpc.startsWith("grpcs://", ignoreCase = true) || customGrpc.endsWith(":443")
            NodeConfig(
                network = net,
                connectionMode = NodeConnectionMode.CUSTOM,
                useCustomNode = true,
                customGrpcHostPort = customGrpc,
                customGrpcUseTls = useTls,
            )
        } else {
            NodeConfig(
                network = net,
                connectionMode = NodeConnectionMode.AUTOMATIC_SCAN,
                useCustomNode = false,
            )
        }
    }

    private fun buildRawAttackJson(
        inputs: List<RawInSpec>,
        outputs: List<KaspaMassAndTx.TxOutput>,
        lockTime: Long = 0L,
        extraP2pkInputs: List<Pair<UtxoItem, ByteArray>> = emptyList(),
    ): String {
        val covenantTxInputs = inputs.map { spec ->
            KaspaMassAndTx.TxInput(
                outpointTxId = spec.utxo.transactionId,
                outpointIndex = spec.utxo.index,
                signatureScript = ByteArray(0),
                sequence = spec.sequence,
                sigOpCount = 0,
                utxo = spec.utxo,
                computeBudget = 40,
            )
        }
        val extraTxInputs = extraP2pkInputs.map { (utxo, _) ->
            KaspaMassAndTx.TxInput(
                outpointTxId = utxo.transactionId,
                outpointIndex = utxo.index,
                signatureScript = ByteArray(0),
                sequence = 0L,
                sigOpCount = 1,
                utxo = utxo,
            )
        }
        val unsigned = KaspaMassAndTx.RawTx(
            version = 1,
            inputs = covenantTxInputs + extraTxInputs,
            outputs = outputs,
            lockTime = lockTime,
        )
        val signedInputs = unsigned.inputs.mapIndexed { idx, inp ->
            if (idx < inputs.size) {
                val spec = inputs[idx]
                val entry = spec.bundle.abiArtifact.contracts[spec.bundle.templateId.contractName]!!.entries[spec.entryName]!!
                val tag = KaspaCrypto.hexToBytes(entry.dispatchTag)
                val sb = KaspaScriptBuilder()
                spec.extraArgs.forEach { sb.pushData(it) }
                if (spec.signerPriv != null) {
                    val sigHash = KaspaMassAndTx.computeSigHashAll(unsigned, idx)
                    val sig64 = KaspaCrypto.signSchnorr(spec.signerPriv, sigHash)
                    sb.pushData(sig64 + byteArrayOf(KaspaMassAndTx.SIG_HASH_ALL))
                }
                sb.pushData(tag)
                sb.pushData(spec.bundle.redeemScript)
                inp.copy(signatureScript = sb.toByteArray())
            } else {
                val (_, priv) = extraP2pkInputs[idx - inputs.size]
                val sigHash = KaspaMassAndTx.computeSigHashAll(unsigned, idx)
                val sig64 = KaspaCrypto.signSchnorr(priv, sigHash)
                val sigScript = byteArrayOf(65) + sig64 + byteArrayOf(KaspaMassAndTx.SIG_HASH_ALL)
                inp.copy(signatureScript = sigScript)
            }
        }
        return KaspaMassAndTx.toRestSubmitJson(unsigned.copy(inputs = signedInputs))
    }

    private suspend fun assertConsensusRejectsAttack(
        gateway: OkHttpKaspaNetworkGateway,
        cfg: NodeConfig,
        attackLabel: String,
        submitJson: String,
    ) {
        var result: Result<String> = Result.failure(IllegalStateException("unattempted"))
        for (attempt in 1..4) {
            delay(300L)
            result = runCatching { gateway.submitTransaction(cfg, submitJson) }
            val msg = result.exceptionOrNull()?.message.orEmpty().lowercase()
            if (result.isFailure && (msg.contains("rate limit") || msg.contains("429"))) {
                delay(1_500L * attempt)
                continue
            }
            break
        }
        assertTrue(
            "CRITICAL: Live Testnet-10 rusty-kaspa ACCEPTED adversarial attack '$attackLabel' (txId=${result.getOrNull()})!",
            result.isFailure,
        )
        val reason = result.exceptionOrNull()?.message ?: "rejected"
        println("[TN10 ATTACK REJECTED] $attackLabel => $reason")
        // Verify rejection is a real consensus/script/lock/covenant rule — NOT malformed JSON, bad signature,
        // orphan, rate limit, non-standard fee, dust, or KIP-9 mass rejection!
        val lower = reason.lowercase()
        assertTrue("Attack '$attackLabel' was not a rusty-kaspa Rejected transaction error: $reason", lower.contains("rejected transaction"))
        assertFalse("Attack '$attackLabel' failed due to rate limit instead of script rule: $reason", lower.contains("rate limit") || lower.contains("429"))
        assertFalse("Attack '$attackLabel' failed due to orphan/missing input instead of script rule: $reason", lower.contains("orphan"))
        assertFalse("Attack '$attackLabel' failed due to malformed JSON instead of script rule: $reason", lower.contains("json") || lower.contains("deserialize") || lower.contains("invalid character"))
        assertFalse("Attack '$attackLabel' failed due to bad signature instead of script rule: $reason", lower.contains("invalid signature"))
        assertFalse("Attack '$attackLabel' failed due to mempool standardness/fee instead of script rule: $reason", lower.contains("is not standard") || lower.contains("under the required amount"))
        assertFalse("Attack '$attackLabel' failed due to mass/dust instead of script rule: $reason", lower.contains("mass") || lower.contains("dust") || lower.contains("more than total input"))
    }

    private suspend fun waitForConfirmedUtxo(
        gateway: OkHttpKaspaNetworkGateway,
        cfg: NodeConfig,
        address: String,
        expectedTxId: String,
        covenantId: String? = null,
        expectedIndex: Int? = null,
        timeoutMs: Long = 45_000L,
    ): UtxoItem {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val fromCov = if (!covenantId.isNullOrBlank()) {
                runCatching { gateway.getUtxosByCovenantIdsStrict(cfg, listOf(covenantId)) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val foundCov = fromCov.firstOrNull {
                it.transactionId.equals(expectedTxId, ignoreCase = true) &&
                    (expectedIndex == null || it.index == expectedIndex)
            }
            if (foundCov != null && foundCov.blockDaaScore > 0L) return foundCov

            val fromAddr = runCatching { gateway.getUtxosGrpcOnly(cfg, listOf(address)) }
                .getOrElse { runCatching { gateway.getUtxos(cfg, listOf(address)) }.getOrDefault(emptyList()) }
            val foundAddr = fromAddr.firstOrNull {
                it.transactionId.equals(expectedTxId, ignoreCase = true) &&
                    (expectedIndex == null || it.index == expectedIndex)
            }
            if (foundAddr != null && foundAddr.blockDaaScore > 0L) {
                return if (foundAddr.covenantId.isNullOrBlank() && !covenantId.isNullOrBlank()) {
                    foundAddr.copy(covenantId = covenantId)
                } else {
                    foundAddr
                }
            }
            delay(1_200L)
        }
        error("Timed out waiting for Testnet-10 confirmation of txId=$expectedTxId at $address")
    }

    private suspend fun waitForDaaAtLeast(
        gateway: OkHttpKaspaNetworkGateway,
        cfg: NodeConfig,
        targetDaa: Long,
        timeoutMs: Long = 35_000L,
    ): Long {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val daa = runCatching { gateway.getLiveBlockDagSnapshot(cfg)?.virtualDaaScore }.getOrNull() ?: 0L
            if (daa >= targetDaa) return daa
            delay(1_000L)
        }
        error("Timed out waiting for Testnet-10 virtualDaaScore >= $targetDaa")
    }

    private fun makeTracked(
        bundle: CompiledCovenantBundle,
        params: CovenantParams,
        covenantIdHex: String?,
        utxo: UtxoItem,
    ): TrackedCovenant = TrackedCovenant(
        canonicalKey = CovenantCompiler.canonicalKeyFor(net, bundle.templateId, covenantIdHex, bundle.redeemScriptHashHex),
        walletId = "tn10",
        network = net,
        templateId = bundle.templateId,
        label = bundle.templateId.contractName,
        covenantIdHex = covenantIdHex,
        currentP2shAddress = bundle.p2shAddress,
        currentRedeemScriptHex = KaspaCrypto.bytesToHex(bundle.redeemScript),
        redeemScriptHashHex = bundle.redeemScriptHashHex,
        silSource = bundle.silSource,
        abiArtifact = bundle.abiArtifact,
        params = params,
        liveBalanceSompi = utxo.amountSompi,
        liveUtxoTxId = utxo.transactionId,
        liveUtxoIndex = utxo.index,
        liveUtxoBlockDaaScore = utxo.blockDaaScore,
        templateVersion = COVENANT_TEMPLATE_VERSION_V2,
    )

    @Test
    fun liveTestnet10ConsensusVerificationHarness() = runBlocking {
        val rawMnemonic = System.getenv("TN10_TEST_MNEMONIC")?.trim().orEmpty()
        if (rawMnemonic.isEmpty()) {
            println("====================================================================")
            println("[TN10 HARNESS] TN10_TEST_MNEMONIC is not set — skipping live L1 run.")
            println("To run live Testnet-10 consensus verification against rusty-kaspa:")
            println("  TN10_TEST_MNEMONIC=\"<disposable testnet-10 phrase>\" \\")
            println("  ./gradlew :app:testDebugUnitTest --tests \"com.kaspakinetic.wallet.Testnet10ConsensusHarnessTest\" --info --no-daemon")
            println("====================================================================")
            return@runBlocking
        }

        val mnemonic = Bip39.normalizePhrase(rawMnemonic)
        require(Bip39.validateMnemonic(mnemonic)) { "TN10_TEST_MNEMONIC is not a valid BIP-39 mnemonic" }
        val seed = Bip39.mnemonicToSeed(mnemonic, "")
        try {
            val cfg = buildNodeConfig()
            val gateway = OkHttpKaspaNetworkGateway()
            try {
                // Force pool discovery so we connect to a live synced UTXO-indexed TN10 gRPC node
                gateway.refreshNodePoolIfNeeded(cfg, force = true)
                val health = gateway.checkNodeHealth(cfg)
                println("[TN10 HARNESS] Connected node: ${health.activeEndpoint} (${health.transportUsed}, version=${health.serverVersion}, DAA=${health.virtualDaaScore})")

                // Preflight balance scan across standard receive 0..5, change 0..5, and legacy 972 derivations
                data class CandidateKey(val kind: DerivationKind, val chain: Int, val index: Int, val addr: String)
                val candidates = ArrayList<CandidateKey>().apply {
                    for (idx in 0..5) add(CandidateKey(DerivationKind.STANDARD_111111, 0, idx, KaspaCrypto.deriveAddressFromSeed(seed, 0, idx, DerivationKind.STANDARD_111111, net)))
                    for (idx in 0..5) add(CandidateKey(DerivationKind.STANDARD_111111, 1, idx, KaspaCrypto.deriveAddressFromSeed(seed, 1, idx, DerivationKind.STANDARD_111111, net)))
                    add(CandidateKey(DerivationKind.LEGACY_972_KDX, 0, 0, KaspaCrypto.deriveAddressFromSeed(seed, 0, 0, DerivationKind.LEGACY_972_KDX, net)))
                    add(CandidateKey(DerivationKind.LEGACY_972_BIP44, 0, 0, KaspaCrypto.deriveAddressFromSeed(seed, 0, 0, DerivationKind.LEGACY_972_BIP44, net)))
                }
                val discoveredUtxos = gateway.getUtxos(cfg, candidates.map { it.addr }).filter { !it.isCoinbase && it.amountSompi > 0L }
                val fundedCandidate = candidates.firstOrNull { c -> discoveredUtxos.any { it.address == c.addr } }
                    ?: candidates.first()
                val fundedUtxos = discoveredUtxos.filter { it.address == fundedCandidate.addr }
                val totalSompi = fundedUtxos.sumOf { it.amountSompi }
                println("[TN10 HARNESS] Active funding address (${fundedCandidate.kind} ${fundedCandidate.chain}/${fundedCandidate.index}): ${fundedCandidate.addr}")
                println("[TN10 HARNESS] Live balance: ${totalSompi / SOMPI_PER_KAS.toDouble()} tKAS (${fundedUtxos.size} UTXOs)")
                if (totalSompi < 50L * SOMPI_PER_KAS) {
                    println("[TN10 HARNESS] Insufficient tKAS (< 50 tKAS). Fund ${fundedCandidate.addr} from a TN10 faucet and re-run.")
                    return@runBlocking
                }

                val ownerPriv = KaspaCrypto.derivePrivateKeyFromSeed(seed, fundedCandidate.chain, fundedCandidate.index, fundedCandidate.kind)
                val ownerPub = KaspaCrypto.xOnlyPublicKey(ownerPriv)
                val ownerPubHex = KaspaCrypto.bytesToHex(ownerPub)
                val ownerAddr = fundedCandidate.addr
                val ownerSpk = KaspaAddress.decode(ownerAddr)!!.toScriptPublicKey()

                val alarmPriv = KaspaCrypto.derivePrivateKeyFromSeed(seed, 0, 10, fundedCandidate.kind)
                val alarmPubHex = KaspaCrypto.bytesToHex(KaspaCrypto.xOnlyPublicKey(alarmPriv))
                val recoveryPriv = KaspaCrypto.derivePrivateKeyFromSeed(seed, 0, 11, fundedCandidate.kind)
                val recoveryAddr = KaspaAddress.encodePubKey(KaspaCrypto.xOnlyPublicKey(recoveryPriv), net)
                val recoverySpk = KaspaAddress.decode(recoveryAddr)!!.toScriptPublicKey()
                val attackerPriv = KaspaCrypto.derivePrivateKeyFromSeed(seed, 0, 12, fundedCandidate.kind)
                val attackerAddr = KaspaAddress.encodePubKey(KaspaCrypto.xOnlyPublicKey(attackerPriv), net)
                val attackerSpk = KaspaAddress.decode(attackerAddr)!!.toScriptPublicKey()

                val keyLookup: (String) -> ByteArray? = { addr ->
                    when (addr) {
                        ownerAddr -> ownerPriv.copyOf()
                        recoveryAddr -> recoveryPriv.copyOf()
                        else -> null
                    }
                }

                suspend fun freshWalletUtxos(): List<UtxoItem> {
                    val deadline = System.currentTimeMillis() + 20_000L
                    while (System.currentTimeMillis() < deadline) {
                        val list = runCatching { gateway.getUtxosGrpcOnly(cfg, listOf(ownerAddr)) }
                            .getOrElse { gateway.getUtxos(cfg, listOf(ownerAddr)) }
                            .filter { !it.isCoinbase && it.amountSompi >= 5L * SOMPI_PER_KAS }
                            .sortedByDescending { it.amountSompi }
                        if (list.isNotEmpty()) return list
                        delay(1_200L)
                    }
                    error("No confirmed >= 5 tKAS wallet UTXOs available at $ownerAddr")
                }

                suspend fun submitAndWaitDeploy(bundle: CompiledCovenantBundle, depositSompi: Long): Pair<UtxoItem, String?> {
                    val deploy = CovenantCompiler.buildAndSignDeployTxV1(
                        bundle = bundle,
                        amountSompi = depositSompi,
                        fundingUtxos = freshWalletUtxos(),
                        changeAddress = ownerAddr,
                        network = net,
                        keyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, deploy.submitJson)
                    val utxo = waitForConfirmedUtxo(gateway, cfg, bundle.p2shAddress, deploy.txId, deploy.covenantIdHex)
                    // Wait for wallet change UTXO confirmation too so next deploy never spends an unconfirmed outpoint
                    if (deploy.rawTx.outputs.size >= 2) {
                        waitForConfirmedUtxo(gateway, cfg, ownerAddr, deploy.txId, expectedIndex = 1)
                    }
                    return utxo to deploy.covenantIdHex
                }

                suspend fun liveSnap(): Pair<Long, Long> {
                    val snap = gateway.getLiveBlockDagSnapshot(cfg)
                    val daa = snap?.virtualDaaScore?.takeIf { it > 0L } ?: gateway.checkNodeHealth(cfg).virtualDaaScore
                    val pmt = snap?.pastMedianTimeMs?.takeIf { it >= CovenantCompiler.LOCK_TIME_THRESHOLD } ?: System.currentTimeMillis()
                    return daa to pmt
                }

                // =================================================================
                // 0. Ordinary Version-0 P2PK Self-Send
                // =================================================================
                run {
                    val prep = KaspaMassAndTx.prepareSend(
                        network = net, availableUtxos = freshWalletUtxos(),
                        recipientAddress = ownerAddr, changeAddress = ownerAddr,
                        amountSompi = 5L * SOMPI_PER_KAS,
                        feeRate = KaspaMassAndTx.TOCCATA_MIN_FEE_RATE_SOMPI_PER_GRAM.toDouble(),
                        walletId = "tn10-harness", sessionEpoch = 1L,
                    )
                    val signed = KaspaMassAndTx.signPreparedTransaction(
                        prepared = prep, expectedNetwork = net, expectedWalletId = "tn10-harness",
                        expectedSessionEpoch = 1L, ownedChangeAddresses = setOf(ownerAddr), keyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, signed.submitJson)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, signed.transactionId, expectedIndex = 0)
                    println("[TN10 VALID CONFIRMED] Ordinary v0 Send => txId=${signed.transactionId}")
                }

                // =================================================================
                // 1. ColdWhitelist v2: Deploy x2 -> Attacks (extra non-whitelisted out,
                //    fee burn, multi-input topUp drain) -> Valid topUp -> partial spend -> full sweep
                // =================================================================
                run {
                    val params = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        whitelistAddresses = listOf(recoveryAddr, ownerAddr),
                    )
                    val b = CovenantCompiler.compile(CovenantTemplateId.COLD_WHITELIST, params, net)
                    val (uA, _) = submitAndWaitDeploy(b, 5L * SOMPI_PER_KAS)
                    val (uB, _) = submitAndWaitDeploy(b, 5L * SOMPI_PER_KAS)
                    println("[TN10 VALID CONFIRMED] ColdWhitelist v2 deploy #1 => txId=${uA.transactionId}")
                    println("[TN10 VALID CONFIRMED] ColdWhitelist v2 deploy #2 => txId=${uB.transactionId}")

                    // Attack 1a: Extra non-whitelisted output (outputs[2] stealing funds)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ColdWhitelist extra non-whitelisted outputs[2] (T06)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b, uA, "spend", ownerPriv)),
                            listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, b.p2shScriptPubKey, b.p2shAddress),
                                KaspaMassAndTx.TxOutput(uA.amountSompi - 2L * SOMPI_PER_KAS - 600_000L, 0, attackerSpk, attackerAddr),
                            ),
                        ),
                    )
                    // Attack 1b: Excessive fee burn (> MAX_PROTECTED_FEE)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ColdWhitelist excessive fee burn (T12)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b, uA, "spend", ownerPriv)),
                            listOf(KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr)),
                        ),
                    )
                    // Attack 1c: Multi-input topUp shared-outputs[0] drain (inputs[0]=uA, inputs[1]=uB -> outputs[0]=5 KAS, outputs[1]=4.99 KAS attacker!)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ColdWhitelist multi-input topUp shared-output drain (T07)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b, uA, "topUp", ownerPriv), RawInSpec(b, uB, "topUp", ownerPriv)),
                            listOf(
                                KaspaMassAndTx.TxOutput(uA.amountSompi, 0, b.p2shScriptPubKey, b.p2shAddress),
                                KaspaMassAndTx.TxOutput(uB.amountSompi - 500_000L, 0, attackerSpk, attackerAddr),
                            ),
                        ),
                    )

                    // Attack 1d (V2-CW-01): 0.05 KAS siphon into non-whitelisted outputs[2] on partial spend
                    val cwAttackFund = freshWalletUtxos().first()
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ColdWhitelist 0.05 KAS partial-spend siphon into outputs[2] (V2-CW-01)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b, uA, "spend", ownerPriv)),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA.amountSompi - 2L * SOMPI_PER_KAS - 5_000_000L, 0, b.p2shScriptPubKey, b.p2shAddress),
                                KaspaMassAndTx.TxOutput(cwAttackFund.amountSompi + 4_000_000L, 0, attackerSpk, attackerAddr),
                            ),
                            extraP2pkInputs = listOf(cwAttackFund to ownerPriv),
                        ),
                    )
                    // Attack 1e (V2-CW-01): 0.05 KAS fee burn on partial spend (outputs[0] + outputs[1] = inputs[0] - 0.05 KAS)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ColdWhitelist 0.05 KAS partial-spend fee burn (V2-CW-01)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b, uA, "spend", ownerPriv)),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA.amountSompi - 2L * SOMPI_PER_KAS - 5_000_000L, 0, b.p2shScriptPubKey, b.p2shAddress),
                            ),
                        ),
                    )
                    // Attack 1f (V2-CW-01): 2-output self-funded sweep with non-vault outputs[1]
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ColdWhitelist 2-output self-funded sweep with non-vault outputs[1] (V2-CW-01)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b, uA, "spend", ownerPriv)),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(uA.amountSompi - 5_000_000L, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(cwAttackFund.amountSompi + 4_000_000L, 0, attackerSpk, attackerAddr),
                            ),
                            extraP2pkInputs = listOf(cwAttackFund to ownerPriv),
                        ),
                    )

                    // Valid topUp (with external wallet funding input + wallet change!)
                    val extUtxo = freshWalletUtxos().first()
                    val tA = makeTracked(b, params, null, uA)
                    val topUpTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = tA, covenantUtxo = uA, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(uA.amountSompi + 1L * SOMPI_PER_KAS, 0, b.p2shScriptPubKey, b.p2shAddress),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUpTx.submitJson)
                    val uA2 = waitForConfirmedUtxo(gateway, cfg, b.p2shAddress, topUpTx.txId)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUpTx.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] ColdWhitelist v2 topUp => txId=${topUpTx.txId}")

                    // Valid zero-leak partial spend (V2-CW-01: outputs[0]+outputs[1] == inputs[0], external P2PK fee + change at outputs[2])
                    val partExtUtxo = freshWalletUtxos().first()
                    val partTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, null, uA2), covenantUtxo = uA2, entryName = "spend",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(2L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                            KaspaMassAndTx.TxOutput(uA2.amountSompi - 2L * SOMPI_PER_KAS, 0, b.p2shScriptPubKey, b.p2shAddress),
                            KaspaMassAndTx.TxOutput(partExtUtxo.amountSompi - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(partExtUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, partTx.submitJson)
                    val uA3 = waitForConfirmedUtxo(gateway, cfg, b.p2shAddress, partTx.txId, expectedIndex = 1)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, partTx.txId, expectedIndex = 2)
                    println("[TN10 VALID CONFIRMED] ColdWhitelist v2 external-fee partial spend (V2-CW-01) => txId=${partTx.txId}")

                    // Valid external-fee full sweep of uA3 (outputs[0] == inputs[0] + wallet change at outputs[1])
                    val sweepExtUtxo = freshWalletUtxos().first()
                    val sweepA = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, null, uA3), covenantUtxo = uA3, entryName = "spend",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(uA3.amountSompi, 0, ownerSpk, ownerAddr),
                            KaspaMassAndTx.TxOutput(sweepExtUtxo.amountSompi - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(sweepExtUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, sweepA.submitJson)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, sweepA.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] ColdWhitelist v2 external-fee full sweep => txId=${sweepA.txId}")

                    // Valid self-funded 1-output full sweep of uB (0-KAS wallet fallback, tx.outputs.length == 1)
                    val sweepB = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, null, uB), covenantUtxo = uB, entryName = "spend",
                        outputs = listOf(KaspaMassAndTx.TxOutput(uB.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, sweepB.submitJson)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, sweepB.txId)
                    println("[TN10 VALID CONFIRMED] ColdWhitelist v2 self-funded 1-output full sweep => txId=${sweepB.txId}")
                }

                // =================================================================
                // 2. GoalPiggyBank v2: Deploy below goal + stray unbound UTXO ->
                //    Attacks (rogue 2nd KIP-20 continuation, unbound zero-hash topUp) ->
                //    Valid topUp to reach goal -> Valid unlockGoal + 2nd vault unlockFallback
                // =================================================================
                run {
                    val (curDaa, curPmt) = liveSnap()
                    val params = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        targetGoalSompi = 5L * SOMPI_PER_KAS,
                        fallbackUnlockTimeMs = curPmt + 3_600_000L,
                    )
                    val b = CovenantCompiler.compile(CovenantTemplateId.GOAL_PIGGY_BANK, params, net)
                    val (u, covId) = submitAndWaitDeploy(b, 3L * SOMPI_PER_KAS)
                    println("[TN10 VALID CONFIRMED] GoalPiggyBank v2 deploy => txId=${u.transactionId}")

                    // Send a plain unbound v0 UTXO straight to GoalPiggyBank P2SH to test live unbound zero-hash spoofing!
                    val unboundPrep = KaspaMassAndTx.prepareSend(
                        network = net, availableUtxos = freshWalletUtxos(),
                        recipientAddress = b.p2shAddress, changeAddress = ownerAddr,
                        amountSompi = 2L * SOMPI_PER_KAS,
                        feeRate = KaspaMassAndTx.TOCCATA_MIN_FEE_RATE_SOMPI_PER_GRAM.toDouble(),
                    )
                    val unboundSigned = KaspaMassAndTx.signPreparedTransaction(unboundPrep, expectedNetwork = net, keyLookup = keyLookup)
                    gateway.submitTransaction(cfg, unboundSigned.submitJson)
                    val unboundUtxo = waitForConfirmedUtxo(gateway, cfg, b.p2shAddress, unboundSigned.transactionId, covenantId = null, expectedIndex = 0)
                        .copy(covenantId = null)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, unboundSigned.transactionId, expectedIndex = 1)

                    // Attack 2a: Extra KIP-20 authorized continuation output on topUp (T09)
                    val attackFundUtxo = freshWalletUtxos().first()
                    assertConsensusRejectsAttack(
                        gateway, cfg, "GoalPiggyBank extra KIP-20 authorized continuation output (T09)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b, u, "topUp", ownerPriv)),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(u.amountSompi, 0, b.p2shScriptPubKey, b.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId!!)),
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, attackerSpk, attackerAddr, KaspaMassAndTx.CovenantBinding(0, covId)),
                                KaspaMassAndTx.TxOutput(attackFundUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                            ),
                            extraP2pkInputs = listOf(attackFundUtxo to ownerPriv),
                        ),
                    )
                    // Attack 2b: Unbound 32-zero-byte OpInputCovenantId spoofing on stateful topUp (T11)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "GoalPiggyBank unbound zero-hash OpInputCovenantId spoofing (T11)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b, unboundUtxo, "topUp", ownerPriv)),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(unboundUtxo.amountSompi, 0, b.p2shScriptPubKey, b.p2shAddress),
                                KaspaMassAndTx.TxOutput(attackFundUtxo.amountSompi - 1_000_000L, 0, ownerSpk, ownerAddr),
                            ),
                            extraP2pkInputs = listOf(attackFundUtxo to ownerPriv),
                        ),
                    )
                    // Attack 2c: Premature unlockGoal (3 KAS < 5 KAS target)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "GoalPiggyBank premature unlockGoal below target (T03)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b, u, "unlockGoal", ownerPriv)),
                            listOf(KaspaMassAndTx.TxOutput(u.amountSompi - 500_000L, 0, ownerSpk, ownerAddr)),
                        ),
                    )

                    // Valid topUp (+2.5 KAS from wallet -> 5.5 KAS >= 5 KAS goal!)
                    val extUtxo = freshWalletUtxos().first()
                    val topUp = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, covId, u), covenantUtxo = u, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(u.amountSompi + 250_000_000L, 0, b.p2shScriptPubKey, b.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 250_000_000L - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUp.submitJson)
                    val u2 = waitForConfirmedUtxo(gateway, cfg, b.p2shAddress, topUp.txId, covId)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUp.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] GoalPiggyBank v2 topUp => txId=${topUp.txId}")

                    // Valid unlockGoal!
                    val goalTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, covId, u2), covenantUtxo = u2, entryName = "unlockGoal",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u2.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, goalTx.submitJson)
                    println("[TN10 VALID CONFIRMED] GoalPiggyBank v2 unlockGoal => txId=${goalTx.txId}")

                    // Valid unlockFallback on a 2nd short-DAA GoalPiggyBank!
                    val fbDaa = curDaa + 15L
                    val fbParams = params.copy(
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        fallbackUnlockTimeMs = 0L,
                        fallbackUnlockDaa = fbDaa,
                    )
                    val bFb = CovenantCompiler.compile(CovenantTemplateId.GOAL_PIGGY_BANK, fbParams, net)
                    val (uFb, fbCovId) = submitAndWaitDeploy(bFb, 2L * SOMPI_PER_KAS)
                    val liveDaaNow = waitForDaaAtLeast(gateway, cfg, fbDaa + 2L)
                    val fbTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(bFb, fbParams, fbCovId, uFb), covenantUtxo = uFb, entryName = "unlockFallback",
                        outputs = listOf(KaspaMassAndTx.TxOutput(uFb.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        lockTime = fbDaa, virtualDaaScore = liveDaaNow, signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, fbTx.submitJson)
                    println("[TN10 VALID CONFIRMED] GoalPiggyBank v2 unlockFallback => txId=${fbTx.txId}")
                }

                // =================================================================
                // 3. HodlTimelock v2: Deploy -> Attack (premature unlock) -> Valid topUp -> Valid unlock
                // =================================================================
                run {
                    val (curDaa, _) = liveSnap()
                    val unlockDaa = curDaa + 35L
                    val params = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        unlockDaa = unlockDaa,
                    )
                    val b = CovenantCompiler.compile(CovenantTemplateId.HODL_TIMELOCK, params, net)
                    val (u, _) = submitAndWaitDeploy(b, 2L * SOMPI_PER_KAS)
                    println("[TN10 VALID CONFIRMED] HodlTimelock v2 deploy => txId=${u.transactionId}")

                    assertConsensusRejectsAttack(
                        gateway, cfg, "HodlTimelock premature unlock (T03)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b, u, "unlock", ownerPriv)),
                            listOf(KaspaMassAndTx.TxOutput(u.amountSompi - 500_000L, 0, ownerSpk, ownerAddr)),
                            lockTime = unlockDaa - 1L,
                        ),
                    )
                    val extUtxo = freshWalletUtxos().first()
                    val topUp = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, null, u), covenantUtxo = u, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(u.amountSompi + 1L * SOMPI_PER_KAS, 0, b.p2shScriptPubKey, b.p2shAddress),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUp.submitJson)
                    val u2 = waitForConfirmedUtxo(gateway, cfg, b.p2shAddress, topUp.txId)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUp.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] HodlTimelock v2 topUp => txId=${topUp.txId}")

                    val liveDaaNow = waitForDaaAtLeast(gateway, cfg, unlockDaa + 2L)
                    val unlock = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b, params, null, u2), covenantUtxo = u2, entryName = "unlock",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u2.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        lockTime = unlockDaa, virtualDaaScore = liveDaaNow, signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, unlock.submitJson)
                    println("[TN10 VALID CONFIRMED] HodlTimelock v2 unlock => txId=${unlock.txId}")
                }

                // =================================================================
                // 4. ClawbackVault v2: Deploy #1 & #2 -> Attacks (Stage 0 completeUnvault,
                //    forged Stage 1, initiation drain, Stage 1 topUp, underpaid & misdirected alarm) ->
                //    Valid Stage 0 topUp -> initiateUnvault -> completeUnvault (#1) & alarmClawback (#2)
                // =================================================================
                run {
                    val delayDaa = 15L
                    val params0 = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        alarmPubKeyHex = alarmPubHex, recoveryAddress = recoveryAddr,
                        unvaultDelayDaa = delayDaa, vaultStage = 0,
                    )
                    val b0 = CovenantCompiler.compile(CovenantTemplateId.CLAWBACK_VAULT, params0, net)
                    val b1 = CovenantCompiler.compile(CovenantTemplateId.CLAWBACK_VAULT, params0.copy(vaultStage = 1), net)
                    val forgedS1 = CovenantCompiler.compile(
                        CovenantTemplateId.CLAWBACK_VAULT,
                        params0.copy(vaultStage = 1, unvaultDelayDaa = 10L, recoveryAddress = attackerAddr),
                        net,
                    )
                    val sfx = CovenantCompiler.extractStatePrefixScriptSuffix(b0.redeemScript)

                    val (u0, covId) = submitAndWaitDeploy(b0, 4L * SOMPI_PER_KAS)
                    println("[TN10 VALID CONFIRMED] ClawbackVault v2 deploy #1 => txId=${u0.transactionId}")

                    assertConsensusRejectsAttack(
                        gateway, cfg, "ClawbackVault Stage 0 direct completeUnvault",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "completeUnvault", ownerPriv, sequence = delayDaa)),
                            listOf(KaspaMassAndTx.TxOutput(u0.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ClawbackVault forged Stage 1 successor (T14)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "initiateUnvault", ownerPriv, extraArgs = listOf(sfx))),
                            listOf(KaspaMassAndTx.TxOutput(u0.amountSompi - 600_000L, 0, forgedS1.p2shScriptPubKey, forgedS1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId!!))),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ClawbackVault initiation balance drain (T06/T12)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "initiateUnvault", ownerPriv, extraArgs = listOf(sfx))),
                            listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                                KaspaMassAndTx.TxOutput(u0.amountSompi - 1L * SOMPI_PER_KAS - 600_000L, 0, attackerSpk, attackerAddr),
                            ),
                        ),
                    )

                    // Valid Stage 0 topUp
                    val extUtxo = freshWalletUtxos().first()
                    val topUp0 = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b0, params0, covId, u0), covenantUtxo = u0, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(u0.amountSompi + 1L * SOMPI_PER_KAS, 0, b0.p2shScriptPubKey, b0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUp0.submitJson)
                    val u0b = waitForConfirmedUtxo(gateway, cfg, b0.p2shAddress, topUp0.txId, covId)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUp0.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] ClawbackVault v2 Stage 0 topUp => txId=${topUp0.txId}")

                    // Valid Stage 0 -> Stage 1 initiateUnvault
                    val initTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b0, params0, covId, u0b), covenantUtxo = u0b, entryName = "initiateUnvault",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u0b.amountSompi - 800_000L, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId))),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, initTx.submitJson)
                    val u1 = waitForConfirmedUtxo(gateway, cfg, b1.p2shAddress, initTx.txId, covId)
                    println("[TN10 VALID CONFIRMED] ClawbackVault v2 initiateUnvault => txId=${initTx.txId}")

                    // Attacks on Stage 1: topUp rejected, misdirected & underpaid alarmClawback rejected!
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ClawbackVault Stage 1 topUp attempt",
                        buildRawAttackJson(
                            listOf(RawInSpec(b1, u1, "topUp", ownerPriv)),
                            listOf(KaspaMassAndTx.TxOutput(u1.amountSompi - 600_000L, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId))),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ClawbackVault misdirected alarmClawback (T05)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b1, u1, "alarmClawback", alarmPriv)),
                            listOf(KaspaMassAndTx.TxOutput(u1.amountSompi - 600_000L, 0, attackerSpk, attackerAddr)),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "ClawbackVault underpaid alarmClawback (T06/T12)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b1, u1, "alarmClawback", alarmPriv)),
                            listOf(KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr)),
                        ),
                    )

                    // Wait delayDaa -> Valid Stage 1 completeUnvault!
                    val liveDaaNow = waitForDaaAtLeast(gateway, cfg, u1.blockDaaScore + delayDaa + 2L)
                    val completeTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b1, params0.copy(vaultStage = 1), covId, u1), covenantUtxo = u1, entryName = "completeUnvault",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u1.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        sequence = delayDaa, virtualDaaScore = liveDaaNow, signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, completeTx.submitJson)
                    println("[TN10 VALID CONFIRMED] ClawbackVault v2 completeUnvault => txId=${completeTx.txId}")

                    // Vault #2: Stage 0 -> Stage 1 -> Valid alarmClawback!
                    val params2 = params0.copy(vaultSaltHex = CovenantCompiler.generateVaultSaltHex())
                    val b20 = CovenantCompiler.compile(CovenantTemplateId.CLAWBACK_VAULT, params2, net)
                    val b21 = CovenantCompiler.compile(CovenantTemplateId.CLAWBACK_VAULT, params2.copy(vaultStage = 1), net)
                    val (u20, covId2) = submitAndWaitDeploy(b20, 3L * SOMPI_PER_KAS)
                    val init2 = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b20, params2, covId2, u20), covenantUtxo = u20, entryName = "initiateUnvault",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u20.amountSompi - 800_000L, 0, b21.p2shScriptPubKey, b21.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId2!!))),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, init2.submitJson)
                    val u21 = waitForConfirmedUtxo(gateway, cfg, b21.p2shAddress, init2.txId, covId2)
                    val alarmTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b21, params2.copy(vaultStage = 1), covId2, u21), covenantUtxo = u21, entryName = "alarmClawback",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u21.amountSompi - 600_000L, 0, recoverySpk, recoveryAddr)),
                        signerPrivateKeys = listOf(alarmPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, alarmTx.submitJson)
                    println("[TN10 VALID CONFIRMED] ClawbackVault v2 alarmClawback => txId=${alarmTx.txId}")
                }

                // =================================================================
                // 5. DailySpendLimit v2: Deploy -> Attacks (forged spent=0, drained balance,
                //    premature spendAfterReset) -> Valid spendWithinLimit -> Valid topUp
                //    preserving spent prefix -> Wait windowDaa -> Valid spendAfterReset -> ownerReclaim
                // =================================================================
                run {
                    val (curDaa, _) = liveSnap()
                    val windowDaa = 100L // ~10s at 10 BPS on Testnet-10 so premature CSV attacks run strictly before maturity
                    val bypassDaa = curDaa + 280L
                    val params0 = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        dailyCapSompi = 2L * SOMPI_PER_KAS, windowDaa = windowDaa, spentInWindowSompi = 0L,
                        fullWithdrawUnlockDaa = bypassDaa,
                    )
                    val b0 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, params0, net)
                    val b1 = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, params0.copy(spentInWindowSompi = 1L * SOMPI_PER_KAS), net)
                    val sfx = CovenantCompiler.extractStatePrefixScriptSuffix(b0.redeemScript)

                    val (u0, covId) = submitAndWaitDeploy(b0, 5L * SOMPI_PER_KAS)
                    println("[TN10 VALID CONFIRMED] DailySpendLimit v2 deploy => txId=${u0.transactionId}")

                    // Run premature CSV attacks IMMEDIATELY after deploy while utxo age (~10-20 DAA) << windowDaa (100 DAA)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DailySpendLimit premature spendAfterReset (sequence < windowDaa CSV script check) (T03)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "spendAfterReset", ownerPriv, extraArgs = listOf(sfx), sequence = windowDaa - 1L)),
                            listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                                KaspaMassAndTx.TxOutput(u0.amountSompi - 1L * SOMPI_PER_KAS - 1_500_000L, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId!!)),
                            ),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DailySpendLimit premature spendAfterReset (unmatured relative DAA lock) (T03)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "spendAfterReset", ownerPriv, extraArgs = listOf(sfx), sequence = windowDaa)),
                            listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                                KaspaMassAndTx.TxOutput(u0.amountSompi - 1L * SOMPI_PER_KAS - 1_500_000L, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                            ),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DailySpendLimit forged spent=0 successor (T14)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                            listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                                KaspaMassAndTx.TxOutput(u0.amountSompi - 1L * SOMPI_PER_KAS - 1_500_000L, 0, b0.p2shScriptPubKey, b0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                            ),
                        ),
                    )
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DailySpendLimit terminal close exceeding cap (V2-DSL-01)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b0, u0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                            listOf(KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr)),
                        ),
                    )
                    // Attack (V2-DSL-01): 0.05 KAS uncounted siphon into outputs[2] trying to only count outputs[0] (1 KAS) instead of total outflow (1.05 KAS)
                    val dslAttackFund = freshWalletUtxos().first()
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DailySpendLimit 0.05 KAS uncounted siphon into outputs[2] (V2-DSL-01)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b0, u0, "spendWithinLimit", ownerPriv, extraArgs = listOf(sfx))),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                                KaspaMassAndTx.TxOutput(u0.amountSompi - 1L * SOMPI_PER_KAS - 5_000_000L, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                                KaspaMassAndTx.TxOutput(dslAttackFund.amountSompi + 4_000_000L, 0, attackerSpk, attackerAddr),
                            ),
                            extraP2pkInputs = listOf(dslAttackFund to ownerPriv),
                        ),
                    )

                    // Valid spendWithinLimit (V2-DSL-01 external fee: outputs[0]=1 KAS, outputs[1]=4 KAS -> exact outflow = 1 KAS!)
                    val spend1FeeUtxo = freshWalletUtxos().first()
                    val spend1 = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b0, params0, covId, u0), covenantUtxo = u0, entryName = "spendWithinLimit",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                            KaspaMassAndTx.TxOutput(u0.amountSompi - 1L * SOMPI_PER_KAS, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                            KaspaMassAndTx.TxOutput(spend1FeeUtxo.amountSompi - 1_500_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(spend1FeeUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, spend1.submitJson)
                    val u1 = waitForConfirmedUtxo(gateway, cfg, b1.p2shAddress, spend1.txId, covId, expectedIndex = 1)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, spend1.txId, expectedIndex = 2)
                    println("[TN10 VALID CONFIRMED] DailySpendLimit v2 spendWithinLimit (external fee, V2-DSL-01) => txId=${spend1.txId}")

                    // Valid topUp preserving spent=1 KAS prefix!
                    val extUtxo = freshWalletUtxos().first()
                    val topUpDsl = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b1, params0.copy(spentInWindowSompi = 1L * SOMPI_PER_KAS), covId, u1), covenantUtxo = u1, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(u1.amountSompi + 1L * SOMPI_PER_KAS, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUpDsl.submitJson)
                    val u2 = waitForConfirmedUtxo(gateway, cfg, b1.p2shAddress, topUpDsl.txId, covId)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUpDsl.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] DailySpendLimit v2 topUp => txId=${topUpDsl.txId}")

                    // Wait windowDaa -> Valid vault-funded spendAfterReset (strict outflow = 1 KAS recipient + 0.015 KAS fee = 1.015 KAS!)
                    val resetOutflow = 1L * SOMPI_PER_KAS + 1_500_000L
                    val bResetNext = CovenantCompiler.compile(CovenantTemplateId.DAILY_SPEND_LIMIT, params0.copy(spentInWindowSompi = resetOutflow), net)
                    val liveDaaNow = waitForDaaAtLeast(gateway, cfg, u2.blockDaaScore + windowDaa + 2L)
                    val resetTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b1, params0.copy(spentInWindowSompi = 1L * SOMPI_PER_KAS), covId, u2), covenantUtxo = u2, entryName = "spendAfterReset",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, ownerSpk, ownerAddr),
                            KaspaMassAndTx.TxOutput(u2.amountSompi - resetOutflow, 0, bResetNext.p2shScriptPubKey, bResetNext.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId)),
                        ),
                        sequence = windowDaa, virtualDaaScore = liveDaaNow, signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, resetTx.submitJson)
                    val u3 = waitForConfirmedUtxo(gateway, cfg, bResetNext.p2shAddress, resetTx.txId, covId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] DailySpendLimit v2 spendAfterReset (vault-funded outflow, V2-DSL-01) => txId=${resetTx.txId}")

                    // Wait bypassDaa -> Valid ownerReclaim!
                    val reclaimDaa = waitForDaaAtLeast(gateway, cfg, bypassDaa + 2L)
                    val reclaimTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(bResetNext, params0.copy(spentInWindowSompi = resetOutflow), covId, u3), covenantUtxo = u3, entryName = "ownerReclaim",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u3.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        lockTime = bypassDaa, virtualDaaScore = reclaimDaa, signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, reclaimTx.submitJson)
                    println("[TN10 VALID CONFIRMED] DailySpendLimit v2 ownerReclaim => txId=${reclaimTx.txId}")
                }

                // =================================================================
                // 6. DeadMansSwitch v2: Deploy #1 & #2 (distinct covenant IDs, same heir) ->
                //    Attacks (underpaid checkIn, cross-instance multi-input heirClaim drain) ->
                //    Valid topUp -> Valid checkIn -> Valid keyless heirClaim (#1) & ownerReclaim (#2)
                // =================================================================
                run {
                    val inactivityDaa = 15L
                    val params1 = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        heirAddress = recoveryAddr, inactivityDaa = inactivityDaa, keylessCsvHeir = true,
                    )
                    val params2 = params1.copy(vaultSaltHex = CovenantCompiler.generateVaultSaltHex())
                    val b1 = CovenantCompiler.compile(CovenantTemplateId.DEAD_MANS_SWITCH, params1, net)
                    val b2 = CovenantCompiler.compile(CovenantTemplateId.DEAD_MANS_SWITCH, params2, net)
                    val (u1, covId1) = submitAndWaitDeploy(b1, 3L * SOMPI_PER_KAS)
                    val (u2, covId2) = submitAndWaitDeploy(b2, 3L * SOMPI_PER_KAS)
                    println("[TN10 VALID CONFIRMED] DeadMansSwitch v2 deploy #1 => txId=${u1.transactionId}")

                    // Attack 6a: Underpaid checkIn (T06/T12)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DeadMansSwitch underpaid checkIn (T06/T12)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b1, u1, "checkIn", ownerPriv)),
                            listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId1!!)),
                                KaspaMassAndTx.TxOutput(u1.amountSompi - 1L * SOMPI_PER_KAS - 600_000L, 0, attackerSpk, attackerAddr),
                            ),
                        ),
                    )

                    // Wait for BOTH u1 & u2 to mature past inactivityDaa -> Attack 6b & 6c
                    val matureDaa = waitForDaaAtLeast(gateway, cfg, maxOf(u1.blockDaaScore, u2.blockDaaScore) + inactivityDaa + 2L)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DeadMansSwitch cross-instance multi-input heirClaim drain (T08)",
                        buildRawAttackJson(
                            listOf(RawInSpec(b1, u1, "heirClaim", sequence = inactivityDaa), RawInSpec(b2, u2, "heirClaim", sequence = inactivityDaa)),
                            listOf(
                                KaspaMassAndTx.TxOutput(u1.amountSompi - 400_000L, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(u2.amountSompi - 400_000L, 0, attackerSpk, attackerAddr),
                            ),
                        ),
                    )
                    // Attack 6c (Keyless anti-skim): Extra attacker output skimming 0.01 KAS on heirClaim
                    val dmsSkimFund = freshWalletUtxos().first()
                    assertConsensusRejectsAttack(
                        gateway, cfg, "DeadMansSwitch keyless 0.01 KAS executor skim into outputs[1] (Keyless Anti-Skim)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(b1, u1, "heirClaim", sequence = inactivityDaa)),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(u1.amountSompi - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(dmsSkimFund.amountSompi + 500_000L, 0, attackerSpk, attackerAddr),
                            ),
                            extraP2pkInputs = listOf(dmsSkimFund to ownerPriv),
                        ),
                    )

                    // Valid topUp on #1
                    val extUtxo = freshWalletUtxos().first()
                    val topUpDms = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b1, params1, covId1, u1), covenantUtxo = u1, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(u1.amountSompi + 1L * SOMPI_PER_KAS, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId1)),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUpDms.submitJson)
                    val u1b = waitForConfirmedUtxo(gateway, cfg, b1.p2shAddress, topUpDms.txId, covId1)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUpDms.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] DeadMansSwitch v2 topUp => txId=${topUpDms.txId}")

                    // Valid checkIn on #1
                    val checkIn = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b1, params1, covId1, u1b), covenantUtxo = u1b, entryName = "checkIn",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u1b.amountSompi - 600_000L, 0, b1.p2shScriptPubKey, b1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covId1))),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, checkIn.submitJson)
                    val u1c = waitForConfirmedUtxo(gateway, cfg, b1.p2shAddress, checkIn.txId, covId1)
                    println("[TN10 VALID CONFIRMED] DeadMansSwitch v2 checkIn => txId=${checkIn.txId}")

                    // Wait CSV after checkIn -> Valid keyless heirClaim on #1!
                    val postCheckInDaa = waitForDaaAtLeast(gateway, cfg, u1c.blockDaaScore + inactivityDaa + 2L)
                    val (_, pmtNow) = liveSnap()
                    val heirClaim = CovenantKeylessExecutor.buildDueKeylessTx(
                        covenant = makeTracked(b1, params1, covId1, u1c), covenantUtxo = u1c,
                        pastMedianTimeMs = pmtNow, virtualDaaScore = postCheckInDaa,
                    )!!
                    gateway.submitTransaction(cfg, heirClaim.first.submitJson)
                    println("[TN10 VALID CONFIRMED] DeadMansSwitch v2 keyless heirClaim => txId=${heirClaim.first.txId}")

                    // Valid ownerReclaim on #2!
                    val reclaimDms = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(b2, params2, covId2, u2), covenantUtxo = u2, entryName = "ownerReclaim",
                        outputs = listOf(KaspaMassAndTx.TxOutput(u2.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, reclaimDms.submitJson)
                    println("[TN10 VALID CONFIRMED] DeadMansSwitch v2 ownerReclaim => txId=${reclaimDms.txId}")
                }

                // =================================================================
                // 7. RecurringAllowance v2: Deploy #1 (loop + cancel) & #2 (cross-instance attack + terminal drain) ->
                //    Attacks (0.02 KAS double-fee-slack, dust payout griefing, forged suffix, cross-instance multi-input drain) ->
                //    Valid topUp -> Valid keyless withdraw loop -> Valid keyless terminal drain -> Valid cancelReclaim
                // =================================================================
                run {
                    val (_, pmtNow) = liveSnap()
                    val dueMs = pmtNow - 10_000L
                    val intervalMs = 60_000L
                    val allowance = 2L * SOMPI_PER_KAS
                    val paramsA = CovenantParams(
                        ownerPubKeyHex = ownerPubHex, ownerAddress = ownerAddr,
                        vaultSaltHex = CovenantCompiler.generateVaultSaltHex(),
                        recipientAddress = recoveryAddr, allowanceSompi = allowance,
                        nextDueTimeMs = dueMs, intervalMs = intervalMs,
                    )
                    val paramsB = paramsA.copy(vaultSaltHex = CovenantCompiler.generateVaultSaltHex())
                    val bA0 = CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, paramsA, net)
                    val bA1 = CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, paramsA.copy(nextDueTimeMs = dueMs + intervalMs), net)
                    val bB0 = CovenantCompiler.compile(CovenantTemplateId.RECURRING_ALLOWANCE, paramsB, net)
                    val forgedNext = CovenantCompiler.compile(
                        CovenantTemplateId.RECURRING_ALLOWANCE,
                        paramsA.copy(recipientAddress = attackerAddr, nextDueTimeMs = dueMs + intervalMs),
                        net,
                    )
                    val sfxA = CovenantCompiler.extractStatePrefixScriptSuffix(bA0.redeemScript)
                    val sfxB = CovenantCompiler.extractStatePrefixScriptSuffix(bB0.redeemScript)
                    val sfxForged = CovenantCompiler.extractStatePrefixScriptSuffix(forgedNext.redeemScript)

                    val (uA0, covIdA) = submitAndWaitDeploy(bA0, 5L * SOMPI_PER_KAS)
                    val (uB0, covIdB) = submitAndWaitDeploy(bB0, 150_000_000L) // 1.5 KAS -> terminal drain!
                    println("[TN10 VALID CONFIRMED] RecurringAllowance v2 deploy #1 => txId=${uA0.transactionId}")

                    // Attack 7a: 0.02 KAS double-fee-slack theft (T12) — funded with external input so all outputs >= 1 KAS (low KIP-9 mass)
                    val raAttackFund = freshWalletUtxos().first()
                    assertConsensusRejectsAttack(
                        gateway, cfg, "RecurringAllowance 0.02 KAS double-fee-slack theft (T12)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(bA0, uA0, "withdraw", extraArgs = listOf(sfxA))),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA0.amountSompi - allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, bA1.p2shScriptPubKey, bA1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA!!)),
                                KaspaMassAndTx.TxOutput(raAttackFund.amountSompi + 1_200_000L, 0, attackerSpk, attackerAddr),
                            ),
                            lockTime = dueMs,
                            extraP2pkInputs = listOf(raAttackFund to ownerPriv),
                        ),
                    )
                    // Attack 7a2 (Keyless anti-skim): Extra attacker output skimming <= 0.01 KAS on continuing withdraw
                    assertConsensusRejectsAttack(
                        gateway, cfg, "RecurringAllowance continuing 0.01 KAS executor skim into outputs[2] (Keyless Anti-Skim)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(bA0, uA0, "withdraw", extraArgs = listOf(sfxA))),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA0.amountSompi - allowance - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, bA1.p2shScriptPubKey, bA1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                                KaspaMassAndTx.TxOutput(raAttackFund.amountSompi + 500_000L, 0, attackerSpk, attackerAddr),
                            ),
                            lockTime = dueMs,
                            extraP2pkInputs = listOf(raAttackFund to ownerPriv),
                        ),
                    )
                    // Attack 7a3 (Keyless anti-skim): Extra attacker output skimming <= 0.01 KAS on terminal withdraw
                    assertConsensusRejectsAttack(
                        gateway, cfg, "RecurringAllowance terminal 0.01 KAS executor skim into outputs[1] (Keyless Anti-Skim)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(bB0, uB0, "withdraw", extraArgs = listOf(sfxB))),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(uB0.amountSompi - CovenantCompiler.MAX_KEYLESS_FEE_SOMPI, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(raAttackFund.amountSompi + 500_000L, 0, attackerSpk, attackerAddr),
                            ),
                            lockTime = dueMs,
                            extraP2pkInputs = listOf(raAttackFund to ownerPriv),
                        ),
                    )
                    // Attack 7b: Underpaid payout griefing (1 KAS < minLoopPayout 1.99 KAS) (T12)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "RecurringAllowance underpaid payout griefing (T12)",
                        buildRawAttackJson(
                            inputs = listOf(RawInSpec(bA0, uA0, "withdraw", extraArgs = listOf(sfxA))),
                            outputs = listOf(
                                KaspaMassAndTx.TxOutput(1L * SOMPI_PER_KAS, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA0.amountSompi - 1L * SOMPI_PER_KAS - 500_000L, 0, bA1.p2shScriptPubKey, bA1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                            ),
                            lockTime = dueMs,
                        ),
                    )
                    // Attack 7c: Forged suffix swapping recipient (T14)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "RecurringAllowance forged suffix tampering (T14)",
                        buildRawAttackJson(
                            listOf(RawInSpec(bA0, uA0, "withdraw", extraArgs = listOf(sfxForged))),
                            listOf(
                                KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA0.amountSompi - allowance - 500_000L, 0, forgedNext.p2shScriptPubKey, forgedNext.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                            ),
                            lockTime = dueMs,
                        ),
                    )
                    // Attack 7d: Cross-instance multi-input permissionless withdraw drain (T08)
                    assertConsensusRejectsAttack(
                        gateway, cfg, "RecurringAllowance cross-instance multi-input withdraw drain (T08)",
                        buildRawAttackJson(
                            listOf(
                                RawInSpec(bA0, uA0, "withdraw", extraArgs = listOf(sfxA)),
                                RawInSpec(bB0, uB0, "withdraw", extraArgs = listOf(sfxB)),
                            ),
                            listOf(
                                KaspaMassAndTx.TxOutput(allowance, 0, recoverySpk, recoveryAddr),
                                KaspaMassAndTx.TxOutput(uA0.amountSompi - allowance - 500_000L, 0, bA1.p2shScriptPubKey, bA1.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                                KaspaMassAndTx.TxOutput(uB0.amountSompi - 300_000L, 0, attackerSpk, attackerAddr),
                            ),
                            lockTime = dueMs,
                        ),
                    )

                    // Valid topUp on #1
                    val extUtxo = freshWalletUtxos().first()
                    val topUpRa = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(bA0, paramsA, covIdA, uA0), covenantUtxo = uA0, entryName = "topUp",
                        outputs = listOf(
                            KaspaMassAndTx.TxOutput(uA0.amountSompi + 1L * SOMPI_PER_KAS, 0, bA0.p2shScriptPubKey, bA0.p2shAddress, KaspaMassAndTx.CovenantBinding(0, covIdA)),
                            KaspaMassAndTx.TxOutput(extUtxo.amountSompi - 1L * SOMPI_PER_KAS - 1_000_000L, 0, ownerSpk, ownerAddr),
                        ),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                        extraFundingUtxos = listOf(extUtxo),
                        extraKeyLookup = keyLookup,
                    )
                    gateway.submitTransaction(cfg, topUpRa.submitJson)
                    val uA0b = waitForConfirmedUtxo(gateway, cfg, bA0.p2shAddress, topUpRa.txId, covIdA)
                    waitForConfirmedUtxo(gateway, cfg, ownerAddr, topUpRa.txId, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] RecurringAllowance v2 topUp => txId=${topUpRa.txId}")

                    // Valid keyless withdraw (continuation loop!) on #1
                    val (_, pmtLoop) = liveSnap()
                    val pullLoop = CovenantKeylessExecutor.buildDueKeylessTx(
                        covenant = makeTracked(bA0, paramsA, covIdA, uA0b), covenantUtxo = uA0b, pastMedianTimeMs = pmtLoop,
                    )!!
                    gateway.submitTransaction(cfg, pullLoop.first.submitJson)
                    val uA1 = waitForConfirmedUtxo(gateway, cfg, bA1.p2shAddress, pullLoop.first.txId, covIdA, expectedIndex = 1)
                    println("[TN10 VALID CONFIRMED] RecurringAllowance v2 keyless withdraw (loop) => txId=${pullLoop.first.txId}")

                    // Valid keyless withdraw (terminal drain!) on #2
                    val pullTerm = CovenantKeylessExecutor.buildDueKeylessTx(
                        covenant = makeTracked(bB0, paramsB, covIdB, uB0), covenantUtxo = uB0, pastMedianTimeMs = pmtLoop,
                    )!!
                    gateway.submitTransaction(cfg, pullTerm.first.submitJson)
                    println("[TN10 VALID CONFIRMED] RecurringAllowance v2 keyless withdraw (terminal) => txId=${pullTerm.first.txId}")

                    // Valid owner cancelReclaim on #1
                    val cancelTx = CovenantCompiler.buildSignAndVerifySpendTxV1(
                        covenant = makeTracked(bA1, paramsA.copy(nextDueTimeMs = dueMs + intervalMs), covIdA, uA1), covenantUtxo = uA1, entryName = "cancelReclaim",
                        outputs = listOf(KaspaMassAndTx.TxOutput(uA1.amountSompi - 600_000L, 0, ownerSpk, ownerAddr)),
                        signerPrivateKeys = listOf(ownerPriv.copyOf()),
                    )
                    gateway.submitTransaction(cfg, cancelTx.submitJson)
                    println("[TN10 VALID CONFIRMED] RecurringAllowance v2 cancelReclaim => txId=${cancelTx.txId}")
                }

                println("====================================================================")
                println("[TN10 HARNESS] ALL 7 HARDENED v2 TEMPLATES + ALL ADVERSARIAL ATTACKS VERIFIED ON LIVE TESTNET-10!")
                println("====================================================================")
            } finally {
                gateway.closeConnections()
            }
        } finally {
            seed.fill(0)
        }
    }
}
