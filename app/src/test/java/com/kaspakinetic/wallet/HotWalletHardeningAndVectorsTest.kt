package com.kaspakinetic.wallet

import com.kaspakinetic.wallet.core.crypto.Bip39
import com.kaspakinetic.wallet.core.crypto.KaspaAddress
import com.kaspakinetic.wallet.core.crypto.KaspaCrypto
import com.kaspakinetic.wallet.core.model.KaspaNetwork
import com.kaspakinetic.wallet.core.model.NodeConfig
import com.kaspakinetic.wallet.core.model.NodeConnectionMode
import com.kaspakinetic.wallet.core.model.SOMPI_PER_KAS
import com.kaspakinetic.wallet.core.model.UtxoItem
import com.kaspakinetic.wallet.core.network.OkHttpKaspaNetworkGateway
import com.kaspakinetic.wallet.core.security.AuthPolicyDecision
import com.kaspakinetic.wallet.core.security.AuthPolicyEvaluator
import com.kaspakinetic.wallet.core.security.CrashLogStore
import com.kaspakinetic.wallet.core.security.InMemoryPinLockoutStore
import com.kaspakinetic.wallet.core.security.PinLockoutController
import com.kaspakinetic.wallet.core.security.ScopedAuthGrantManager
import com.kaspakinetic.wallet.core.tx.KaspaMassAndTx
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 4 Hot-Wallet Hardening (HW-01–HW-10) & Official Cryptographic Vector Suite (BIP-39 / BIP-32 / BIP-340).
 */
class HotWalletHardeningAndVectorsTest {

    private val net = KaspaNetwork.TESTNET_10
    private val senderPriv = ByteArray(32) { (it + 7).toByte() }
    private val senderPub = KaspaCrypto.xOnlyPublicKey(senderPriv)
    private val senderAddr = KaspaAddress.encodePubKey(senderPub, net)
    private val senderSpkHex = KaspaCrypto.bytesToHex(KaspaAddress.decode(senderAddr)!!.toScriptPublicKey())

    private val changePriv = ByteArray(32) { (it + 19).toByte() }
    private val changePub = KaspaCrypto.xOnlyPublicKey(changePriv)
    private val changeAddr = KaspaAddress.encodePubKey(changePub, net)

    private val recPriv = ByteArray(32) { (it + 31).toByte() }
    private val recPub = KaspaCrypto.xOnlyPublicKey(recPriv)
    private val recAddr = KaspaAddress.encodePubKey(recPub, net)

    private val attackerPriv = ByteArray(32) { (it + 53).toByte() }
    private val attackerAddr = KaspaAddress.encodePubKey(KaspaCrypto.xOnlyPublicKey(attackerPriv), net)

    private fun makeUtxo(amountSompi: Long, txId: String = "aa".repeat(32), index: Int = 0): UtxoItem = UtxoItem(
        address = senderAddr,
        transactionId = txId,
        index = index,
        amountSompi = amountSompi,
        scriptPublicKeyHex = senderSpkHex,
        scriptPublicKeyVersion = 0,
    )

    // =========================================================================
    // 1. HW-04: PreparedTx Signing-Boundary Revalidation & No (0,0) Fallback
    // =========================================================================

    @Test
    fun hw04_preparedTxTamperingWrongScopeUnownedChangeAndWrongKeyAllFailClosed() {
        val utxo = makeUtxo(10L * SOMPI_PER_KAS)
        val prepared = KaspaMassAndTx.prepareSend(
            network = net,
            availableUtxos = listOf(utxo),
            recipientAddress = recAddr,
            changeAddress = changeAddr,
            amountSompi = 3L * SOMPI_PER_KAS,
            feeRate = 1.0,
            walletId = "wallet-A",
            sessionEpoch = 42L,
        )

        val validLookup: (String) -> ByteArray? = { addr -> if (addr == senderAddr) senderPriv.copyOf() else null }
        val ownedAddrs = setOf(senderAddr, changeAddr)

        // Baseline valid signing passes
        val signed = KaspaMassAndTx.signPreparedTransaction(
            prepared = prepared,
            expectedNetwork = net,
            expectedWalletId = "wallet-A",
            expectedSessionEpoch = 42L,
            ownedChangeAddresses = ownedAddrs,
            keyLookup = validLookup,
        )
        assertEquals(64, signed.transactionId.length)

        // Tampered recipient, amount, change address, fee, totalInput, mass, walletId, network, epoch, reviewHash MUST ALL FAIL!
        val tamperedCases = listOf(
            "recipient" to prepared.copy(recipientAddress = attackerAddr),
            "amount" to prepared.copy(amountSompi = prepared.amountSompi + 100L),
            "changeAddress" to prepared.copy(changeAddress = attackerAddr),
            "fee" to prepared.copy(feeSompi = prepared.feeSompi + 100L),
            "totalInput" to prepared.copy(totalInputSompi = prepared.totalInputSompi + 1L),
            "mass" to prepared.copy(massBreakdown = prepared.massBreakdown.copy(normalizedMass = prepared.massBreakdown.normalizedMass + 1L)),
            "reviewHash" to prepared.copy(reviewHash = "00".repeat(32)),
        )
        for ((label, mutated) in tamperedCases) {
            assertTrue(
                "Tampering $label must fail closed at signPreparedTransaction",
                runCatching {
                    KaspaMassAndTx.signPreparedTransaction(mutated, net, "wallet-A", 42L, ownedAddrs, validLookup)
                }.isFailure,
            )
        }

        // Scope mismatches (walletId, network, sessionEpoch, unowned changeAddress)
        assertTrue(runCatching { KaspaMassAndTx.signPreparedTransaction(prepared, KaspaNetwork.MAINNET, "wallet-A", 42L, ownedAddrs, validLookup) }.isFailure)
        assertTrue(runCatching { KaspaMassAndTx.signPreparedTransaction(prepared, net, "wallet-B", 42L, ownedAddrs, validLookup) }.isFailure)
        assertTrue(runCatching { KaspaMassAndTx.signPreparedTransaction(prepared, net, "wallet-A", 43L, ownedAddrs, validLookup) }.isFailure)
        assertTrue(runCatching { KaspaMassAndTx.signPreparedTransaction(prepared, net, "wallet-A", 42L, setOf(senderAddr), validLookup) }.isFailure)

        // Missing derivation key (null) fails closed — and wrong derived key (e.g. blind (0,0) fallback) fails SPK pubkey check!
        assertTrue(
            "Missing key lookup must fail closed",
            runCatching { KaspaMassAndTx.signPreparedTransaction(prepared, net, "wallet-A", 42L, ownedAddrs) { null } }.isFailure,
        )
        assertTrue(
            "Wrong private key not matching input SPK must throw SecurityException",
            runCatching { KaspaMassAndTx.signPreparedTransaction(prepared, net, "wallet-A", 42L, ownedAddrs) { attackerPriv.copyOf() } }.exceptionOrNull() is SecurityException,
        )
    }

    @Test
    fun hw04_ordinarySendRejectsDuplicateOutpointsNonP2pkScriptsAndCovenantBoundUtxos() {
        val dup = makeUtxo(5L * SOMPI_PER_KAS)
        assertTrue(
            "Duplicate custom selected outpoints must fail closed",
            runCatching {
                KaspaMassAndTx.prepareSend(
                    network = net,
                    availableUtxos = listOf(dup, dup),
                    customSelectedUtxos = listOf(dup, dup),
                    recipientAddress = recAddr,
                    changeAddress = changeAddr,
                    amountSompi = 6L * SOMPI_PER_KAS,
                    feeRate = 1.0,
                )
            }.isFailure,
        )

        // Non-P2PK script (P2SH 35-byte aa20...87) rejected
        val p2shSpk = KaspaAddress.p2shScriptPublicKey(byteArrayOf(0x51))
        val p2shAddr = KaspaAddress.encodeScriptHash(KaspaCrypto.blake2b256(byteArrayOf(0x51)), net)
        val p2shUtxo = UtxoItem(p2shAddr, "bb".repeat(32), 0, 5L * SOMPI_PER_KAS, KaspaCrypto.bytesToHex(p2shSpk))
        assertTrue(
            "Non-P2PK script UTXO must be rejected on ordinary send path",
            runCatching {
                KaspaMassAndTx.prepareSend(
                    network = net,
                    availableUtxos = listOf(p2shUtxo),
                    recipientAddress = recAddr,
                    changeAddress = changeAddr,
                    amountSompi = 1L * SOMPI_PER_KAS,
                    feeRate = 1.0,
                )
            }.isFailure,
        )

        // Covenant-bound UTXO rejected on ordinary send path
        val covUtxo = makeUtxo(5L * SOMPI_PER_KAS).copy(covenantId = "cc".repeat(32))
        assertTrue(
            "Covenant-bound UTXO must not be spent via ordinary send",
            runCatching {
                KaspaMassAndTx.prepareSend(
                    network = net,
                    availableUtxos = listOf(covUtxo),
                    recipientAddress = recAddr,
                    changeAddress = changeAddr,
                    amountSompi = 1L * SOMPI_PER_KAS,
                    feeRate = 1.0,
                )
            }.isFailure,
        )
    }

    // =========================================================================
    // 2. HW-05: Sub-1 KAS Fee Caps, Clamped RPC Fee Rates, Send-All Convergence
    // =========================================================================

    @Test
    fun hw05_subKasFeeGuardsRpcFeeRateClampingAndSendAllConvergence() {
        // Untrusted RPC fee rate clamping
        assertEquals(1.0, KaspaMassAndTx.clampUntrustedFeeRate(Double.NaN), 0.0)
        assertEquals(1.0, KaspaMassAndTx.clampUntrustedFeeRate(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(1.0, KaspaMassAndTx.clampUntrustedFeeRate(-50.0), 0.0)
        assertEquals(KaspaMassAndTx.MAX_SAFE_RPC_FEE_RATE_SOMPI_PER_GRAM, KaspaMassAndTx.clampUntrustedFeeRate(1e9), 0.0)

        // Excessive RPC fee rate rejected directly in prepareSend
        assertTrue(
            "Absurd feeRate > MAX_SAFE_RPC_FEE_RATE must throw",
            runCatching {
                KaspaMassAndTx.prepareSend(net, listOf(makeUtxo(10L * SOMPI_PER_KAS)), recAddr, changeAddr, 1L * SOMPI_PER_KAS, feeRate = 999_999.0)
            }.isFailure,
        )

        // < 1 KAS fee guards block 0.5 KAS fee on 0.5 KAS transfer and 0.02 KAS fee on 0.03 KAS transfer!
        assertTrue(
            "0.20 KAS fee on 0.50 KAS send must trigger < 1 KAS cap",
            runCatching {
                KaspaMassAndTx.validateNormalSendFeeGuard(feeSompi = 20_000_000L, amountSompi = 50_000_000L)
            }.isFailure,
        )
        assertTrue(
            "0.02 KAS fee on 0.03 KAS send (> 50%) must trigger proportional sub-1 KAS cap",
            runCatching {
                KaspaMassAndTx.validateNormalSendFeeGuard(feeSompi = 2_000_000L, amountSompi = 3_000_000L)
            }.isFailure,
        )
        assertTrue(
            "0.01 KAS fee on 0.005 KAS send must trigger tiny-send absolute cap (0.005 KAS)",
            runCatching {
                KaspaMassAndTx.validateNormalSendFeeGuard(feeSompi = 1_000_000L, amountSompi = 500_000L)
            }.isFailure,
        )
        // Normal low fees on sub-1 KAS transfers pass cleanly!
        KaspaMassAndTx.validateNormalSendFeeGuard(feeSompi = 10_000L, amountSompi = 50_000_000L)
        KaspaMassAndTx.validateNormalSendFeeGuard(feeSompi = 5_000L, amountSompi = 500_000L)

        // Valid sendAll converges cleanly; extreme feeRate on tiny balance fails cleanly (never returns amountSompi=0!)
        val okSendAll = KaspaMassAndTx.prepareSend(
            network = net,
            availableUtxos = listOf(makeUtxo(2L * SOMPI_PER_KAS)),
            recipientAddress = recAddr,
            changeAddress = changeAddr,
            amountSompi = 0L,
            feeRate = 1.0,
            sendAll = true,
        )
        assertTrue(okSendAll.isSendAll && okSendAll.amountSompi > 190_000_000L)
        assertTrue(
            "Send-all that cannot pay fee/converge must throw instead of returning 0-amount tx",
            runCatching {
                KaspaMassAndTx.prepareSend(
                    network = net,
                    availableUtxos = listOf(makeUtxo(50_000L)),
                    recipientAddress = recAddr,
                    changeAddress = changeAddr,
                    amountSompi = 0L,
                    feeRate = 500.0,
                    sendAll = true,
                )
            }.isFailure,
        )
    }

    // =========================================================================
    // 3. HW-01 & HW-02: Fail-Closed Auth, Scoped Auth Grants, Persistent PIN Lockout
    // =========================================================================

    @Test
    fun hw01_hw02_failClosedAuthScopedGrantsAndPersistentPinLockout() {
        // HW-01: AuthPolicyEvaluator MUST FAIL CLOSED when biometrics enabled, unavailable, and no PIN
        assertEquals(
            AuthPolicyDecision.FAIL_CLOSED_BIOMETRIC_UNAVAILABLE,
            AuthPolicyEvaluator.evaluate(hasPin = false, biometricsEnabled = true, biometricAvailable = false),
        )
        assertEquals(AuthPolicyDecision.REQUIRE_PIN, AuthPolicyEvaluator.evaluate(true, true, false))
        assertEquals(AuthPolicyDecision.REQUIRE_BIOMETRIC, AuthPolicyEvaluator.evaluate(false, true, true))
        assertEquals(AuthPolicyDecision.ALLOW_UNPROTECTED, AuthPolicyEvaluator.evaluate(false, false, false))

        // HW-01: ScopedAuthGrantManager single-use, TTL, walletId/scope/epoch binding, revokeAll
        var fakeNow = 1_000_000L
        val mgr = ScopedAuthGrantManager(ttlMs = 15_000L, clockMs = { fakeNow })
        val tok = mgr.grant(walletId = "w1", scopeKey = "hash123", sessionEpoch = 5L)
        assertFalse("Wrong walletId rejected", mgr.consume("w2", "hash123", 5L, tok))
        assertFalse("Wrong scopeKey rejected", mgr.consume("w1", "hash999", 5L, tok))
        assertFalse("Wrong epoch rejected", mgr.consume("w1", "hash123", 6L, tok))
        assertTrue("Exact scope consumes once", mgr.consume("w1", "hash123", 5L, tok))
        assertFalse("Replay of same single-use token rejected", mgr.consume("w1", "hash123", 5L, tok))

        val expTok = mgr.grant("w1", "reveal_seed", 5L)
        fakeNow += 20_000L
        assertFalse("Expired token rejected", mgr.consume("w1", "reveal_seed", 5L, expTok))

        val revTok = mgr.grant("w1", "reveal_seed", 5L)
        mgr.revokeAll()
        assertFalse("Revoked token rejected", mgr.consume("w1", "reveal_seed", 5L, revTok))

        // HW-02: PinLockoutController persists across restart (new controller instance sharing same store!)
        val sharedStore = InMemoryPinLockoutStore()
        var clock = 5_000_000L
        val c1 = PinLockoutController(sharedStore) { clock }
        repeat(4) { assertEquals(0L, c1.recordFailure(clock)) }
        assertFalse(c1.isLockedOut(clock))
        assertEquals(30_000L, c1.recordFailure(clock)) // 5th failure -> 30s lockout
        assertTrue(c1.isLockedOut(clock))

        // Simulate app restart with new PinLockoutController reading persisted store
        val c2 = PinLockoutController(sharedStore) { clock }
        assertEquals(5, c2.failedAttempts())
        assertEquals(30_000L, c2.remainingLockoutMs(clock))
        clock += 31_000L
        assertFalse(c2.isLockedOut(clock))
        assertEquals(120_000L, c2.recordFailure(clock)) // 6th failure -> 2m lockout
        c2.recordSuccess()
        assertEquals(0, c2.failedAttempts())
        assertEquals(0L, c2.remainingLockoutMs(clock))
    }

    // =========================================================================
    // 4. HW-03, HW-06, HW-07: Partial REST Batch Failure & Total Outage Fail-Closed
    // =========================================================================

    @Test
    fun hw06_hw07_partialRestUtxoBatchFailureAndActiveAddressOutageThrowInsteadOfTruncating() = runBlocking {
        val utxoBatchCalls = AtomicInteger(0)
        val running = AtomicBoolean(true)
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val reqLine = reader.readLine().orEmpty()
                        var contentLen = 0
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLen > 0) {
                            val buf = CharArray(contentLen)
                            var rem = contentLen
                            while (rem > 0) {
                                val r = reader.read(buf, contentLen - rem, rem)
                                if (r <= 0) break
                                rem -= r
                            }
                        }
                        val (status, body) = when {
                            reqLine.contains("/addresses/utxos") -> {
                                val callNum = utxoBatchCalls.incrementAndGet()
                                if (callNum == 1) {
                                    "200 OK" to """[{"address":"$senderAddr","outpoint":{"transactionId":"${"11".repeat(32)}","index":0},"utxoEntry":{"amount":"100000000","scriptPublicKey":{"version":0,"scriptPublicKey":"$senderSpkHex"},"blockDaaScore":"100","isCoinbase":false}}]"""
                                } else {
                                    "500 Internal Server Error" to "Internal Server Error"
                                }
                            }
                            else -> "503 Service Unavailable" to "Service Unavailable"
                        }
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.UTF_8))
                            write(bodyBytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val port = server.localPort
            // Configure CUSTOM pointing gRPC to closed port 1 (instant refusal) and REST to local mock server
            val cfg = NodeConfig(
                network = net,
                connectionMode = NodeConnectionMode.CUSTOM,
                useCustomNode = true,
                customGrpcHostPort = "127.0.0.1:1",
                customGrpcUseTls = false,
                customRestUrl = "http://127.0.0.1:$port",
            )
            val gateway = OkHttpKaspaNetworkGateway()
            // Build 55 distinct valid addresses -> forces 2 REST batches (50 + 5); batch 1 = 200 OK, batch 2 = 500 ERR!
            val addrs = (0 until 55).map { i ->
                val pk = ByteArray(32) { ((it + i + 1) and 0xFF).toByte() }
                KaspaAddress.encodePubKey(KaspaCrypto.xOnlyPublicKey(pk), net)
            }
            val utxoRes = runCatching { gateway.getUtxos(cfg, addrs) }
            assertTrue("Partial REST batch failure MUST throw instead of returning batch-1 truncated UTXOs", utxoRes.isFailure)
            assertEquals("Both batches should have been attempted before failing on batch 2", 2, utxoBatchCalls.get())

            // HW-07: getActiveAddresses MUST throw when both gRPC and REST fail (never silently return emptySet!)
            val activeRes = runCatching { gateway.getActiveAddresses(cfg, addrs.take(3)) }
            assertTrue("Total RPC/REST outage in getActiveAddresses MUST throw", activeRes.isFailure)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.join(1_000L)
        }
    }

    // =========================================================================
    // 5. HW-08: CrashLogStore Secret Redaction
    // =========================================================================

    @Test
    fun hw08_crashLogRedactsMnemonicsExtPrivKeysHexSecretsAndSensitiveUris() {
        val mnemonic12 = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val mnemonic24 = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art"
        val fakeXprv = "xprv9s21ZrQH143K3QTDL4LXw2F7HEK3wJUD2nW2nRk4stbPy6cq3jPPqjiChkVvvNKmPGJxWUtg6LnF5kejMRNNU3TGtRBeJgk33yuGBxrMPHi"
        val fakeKprv = "kprv5y2qurnacZb5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1zB5qR4jP1z"
        val fakePrivHex = "b7e151628aed2a6abf7158809cf4f3c762e7160f38b4da56a784d9045190cfef"
        val rawCrash = """
            Kaspa Kinetic Crash Log (2026-11-30 09:00:00 UTC)
            java.lang.IllegalStateException: Failed restoring $mnemonic12
            backup24=$mnemonic24
            key=$fakeXprv alt=$fakeKprv priv=$fakePrivHex
            passphrase="super-secret-passphrase" pin=123456
            uri=content://com.android.externalstorage.documents/tree/primary%3ABackups/secret.kinetic
            path=/data/user/0/com.kaspakinetic.wallet/files/vault.json
            https://example.invalid/sync?token=abc123secret&ok=1
                at com.kaspakinetic.wallet.viewmodel.WalletViewModel.sync(WalletViewModel.kt:123)
        """.trimIndent()

        val redacted = CrashLogStore.redactSensitiveText(rawCrash)
        assertFalse("12-word mnemonic must be redacted", redacted.contains("abandon abandon abandon"))
        assertFalse("24-word mnemonic must be redacted", redacted.contains("art"))
        assertFalse("xprv must be redacted", redacted.contains("xprv9s21"))
        assertFalse("kprv must be redacted", redacted.contains("kprv5y2q"))
        assertFalse("64-hex private key must be redacted", redacted.contains(fakePrivHex))
        assertFalse("passphrase must be redacted", redacted.contains("super-secret-passphrase"))
        assertFalse("pin must be redacted", redacted.contains("123456"))
        assertFalse("content URI must be redacted", redacted.contains("content://"))
        assertFalse("/data/user path must be redacted", redacted.contains("/data/user/0"))
        assertFalse("URL token param must be redacted", redacted.contains("abc123secret"))
        assertTrue("Normal Kotlin stack frame must be preserved", redacted.contains("WalletViewModel.sync(WalletViewModel.kt:123)"))
    }

    // =========================================================================
    // 6. Official Independent Cryptographic Vectors (BIP-39, BIP-32, BIP-340)
    // =========================================================================

    @Test
    fun officialVectors_bip39_bip32_bip340() {
        // --- BIP-39 Official Trezor Vectors (12-word & 24-word with passphrase "TREZOR") ---
        val m12 = Bip39.entropyToMnemonic(ByteArray(16))
        assertEquals("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", m12)
        assertEquals(
            "c55257c360c07c72029aebc1b53c05ed0362ada38ead3e3e9efa3708e53495531f09a6987599d18264c1e1c92f2cf141630c7a3c4ab7c81b2f001698e7463b04",
            KaspaCrypto.bytesToHex(Bip39.mnemonicToSeed(m12, "TREZOR")),
        )
        val m24 = Bip39.entropyToMnemonic(ByteArray(32))
        assertEquals("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art", m24)
        assertEquals(
            "bda85446c68413707090a52022edd26a1c9462295029f2e60cd7c4f2bbd3097170af7a4d73245cafa9c3cca8d561a7c3de6f5d4a10be8ed2a5e608d68f92fcc8",
            KaspaCrypto.bytesToHex(Bip39.mnemonicToSeed(m24, "TREZOR")),
        )

        // --- BIP-32 Official Test Vector 1 ---
        val bip32Seed = KaspaCrypto.hexToBytes("000102030405060708090a0b0c0d0e0f")
        val master = KaspaCrypto.HdNode.fromSeed(bip32Seed)
        try {
            assertEquals(
                "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8",
                master.toExtendedPublicKeyWithVersion(KaspaCrypto.XPUB_BITCOIN_VERSION),
            )
            val m0h = master.derivePath("m/0'")
            assertEquals(
                "xpub68Gmy5EdvgibQVfPdqkBBCHxA5htiqg55crXYuXoQRKfDBFA1WEjWgP6LHhwBZeNK1VTsfTFUHCdrfp1bgwQ9xv5ski8PX9rL2dZXvgGDnw",
                m0h.toExtendedPublicKeyWithVersion(KaspaCrypto.XPUB_BITCOIN_VERSION),
            )
            m0h.zeroize()
            val m0h1 = master.derivePath("m/0'/1")
            assertEquals(
                "xpub6ASuArnXKPbfEwhqN6e3mwBcDTgzisQN1wXN9BJcM47sSikHjJf3UFHKkNAWbWMiGj7Wf5uMash7SyYq527Hqck2AxYysAA7xmALppuCkwQ",
                m0h1.toExtendedPublicKeyWithVersion(KaspaCrypto.XPUB_BITCOIN_VERSION),
            )
            m0h1.zeroize()
            val m0h12h = master.derivePath("m/0'/1/2'")
            assertEquals(
                "xpub6D4BDPcP2GT577Vvch3R8wDkScZWzQzMMUm3PWbmWvVJrZwQY4VUNgqFJPMM3No2dFDFGTsxxpG5uJh7n7epu4trkrX7x7DogT5Uv6fcLW5",
                m0h12h.toExtendedPublicKeyWithVersion(KaspaCrypto.XPUB_BITCOIN_VERSION),
            )
            m0h12h.zeroize()
        } finally {
            master.zeroize()
        }

        // --- BIP-340 Official Schnorr Signing & Verification Vectors #0, #1, #2, #3 ---
        data class Bip340Vec(val sec: String, val pub: String, val aux: String, val msg: String, val sig: String)
        val vectors = listOf(
            Bip340Vec(
                sec = "0000000000000000000000000000000000000000000000000000000000000003",
                pub = "f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9",
                aux = "0000000000000000000000000000000000000000000000000000000000000000",
                msg = "0000000000000000000000000000000000000000000000000000000000000000",
                sig = "e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca821525f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0",
            ),
            Bip340Vec(
                sec = "b7e151628aed2a6abf7158809cf4f3c762e7160f38b4da56a784d9045190cfef",
                pub = "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                aux = "0000000000000000000000000000000000000000000000000000000000000001",
                msg = "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                sig = "6896bd60eeae296db48a229ff71dfe071bde413e6d43f917dc8dcf8c78de33418906d11ac976abccb20b091292bff4ea897efcb639ea871cfa95f6de339e4b0a",
            ),
            Bip340Vec(
                sec = "c90fdaa22168c234c4c6628b80dc1cd129024e088a67cc74020bbea63b14e5c9",
                pub = "dd308afec5777e13121fa72b9cc1b7cc0139715309b086c960e18fd969774eb8",
                aux = "c87aa53824b4d7ae2eb035a2b5bbbccc080e76cdc6d1692c4b0b62d798e6d906",
                msg = "7e2d58d8b3bcdf1abadec7829054f90dda9805aab56c77333024b9d0a508b75c",
                sig = "5831aaeed7b44bb74e5eab94ba9d4294c49bcf2a60728d8b4c200f50dd313c1bab745879a5ad954a72c45a91c3a51d3c7adea98d82f8481e0e1e03674a6f3fb7",
            ),
            Bip340Vec(
                sec = "0b432b2677937381aef05bb02a66ecd012773062cf3fa2549e44f58ed2401710",
                pub = "25d1dff95105f5253c4022f628a996ad3a0d95fbf21d468a1b33f8c160d8f517",
                aux = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                msg = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                sig = "7eb0509757e246f19449885651611cb965ecc1a187dd51b64fda1edc9637d5ec97582b9cb13db3933705b32ba982af5af25fd78881ebb32771fc5922efc66ea3",
            ),
        )
        for ((idx, v) in vectors.withIndex()) {
            val sec = KaspaCrypto.hexToBytes(v.sec)
            val pub = KaspaCrypto.xOnlyPublicKey(sec)
            assertEquals("BIP-340 vec #$idx pubkey", v.pub, KaspaCrypto.bytesToHex(pub))
            val sig = KaspaCrypto.signSchnorr(sec, KaspaCrypto.hexToBytes(v.msg), KaspaCrypto.hexToBytes(v.aux))
            assertEquals("BIP-340 vec #$idx deterministic sig", v.sig, KaspaCrypto.bytesToHex(sig))
            assertTrue("BIP-340 vec #$idx verify", KaspaCrypto.verifySchnorr(pub, KaspaCrypto.hexToBytes(v.msg), sig))
            // Mutate 1 bit -> MUST fail verification
            val badSig = sig.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
            assertFalse("BIP-340 vec #$idx mutated sig must fail", KaspaCrypto.verifySchnorr(pub, KaspaCrypto.hexToBytes(v.msg), badSig))
        }
    }

    // =========================================================================
    // 7. v1.0.1 Three-Tier Node Fallback, One-Time Migration & 12-Language Audit
    // =========================================================================

    @Test
    fun v101_threeTierNodeFallbackOrder_oneTimeMigration_and12LanguageCoverage() = runBlocking {
        // 1. Three-tier failover order: Tier 1 encrypted TLS gRPC -> Tier 2 community plaintext gRPC -> Tier 3 REST (empty gRPC list)
        val tls1 = com.kaspakinetic.wallet.core.model.NodeEndpoint("toccata.kaspium.io", 443, useTls = true)
        val tls2 = com.kaspakinetic.wallet.core.model.NodeEndpoint("node.kaspium.io", 443, useTls = true)
        val comm1 = com.kaspakinetic.wallet.core.model.NodeEndpoint("198.51.100.10", 16110, useTls = false)
        val comm2 = com.kaspakinetic.wallet.core.model.NodeEndpoint("198.51.100.11", 16110, useTls = false)
        val customEp = com.kaspakinetic.wallet.core.model.NodeEndpoint("192.168.1.50", 16110, useTls = false)

        val tlsFirstPlan = OkHttpKaspaNetworkGateway.planEndpointOrder(
            mode = NodeConnectionMode.TLS_ONLY,
            tlsEndpoints = listOf(tls1, tls2),
            communityEndpoints = listOf(comm1, comm2),
        )
        assertEquals(listOf(tls1, tls2, comm1, comm2), tlsFirstPlan)

        val autoScanPlan = OkHttpKaspaNetworkGateway.planEndpointOrder(
            mode = NodeConnectionMode.AUTOMATIC_SCAN,
            tlsEndpoints = listOf(tls1, tls2),
            communityEndpoints = listOf(comm1, comm2),
        )
        assertEquals(listOf(comm1, comm2, tls1, tls2), autoScanPlan)

        val customPlan = OkHttpKaspaNetworkGateway.planEndpointOrder(
            mode = NodeConnectionMode.CUSTOM,
            tlsEndpoints = listOf(tls1, tls2),
            communityEndpoints = listOf(comm1, comm2),
            customEndpoint = customEp,
        )
        assertEquals(listOf(customEp), customPlan)

        // Verify live OkHttpKaspaNetworkGateway.resolveEndpointSequenceForTest with pre-seeded community nodes:
        // Tier 1 TLS endpoints ALWAYS precede Tier 2 community plaintext endpoints!
        val pool = com.kaspakinetic.wallet.core.network.KaspaNodePool(
            cacheStore = com.kaspakinetic.wallet.core.network.InMemoryNodePoolCacheStore(),
        )
        pool.recordSuccess(KaspaNetwork.MAINNET, comm1, latencyMs = 25L, isSynced = true, isUtxoIndexed = true)
        pool.recordSuccess(KaspaNetwork.MAINNET, comm2, latencyMs = 45L, isSynced = true, isUtxoIndexed = true)
        val gateway = OkHttpKaspaNetworkGateway(nodePool = pool)
        val mainnetTlsFirstSeq = gateway.resolveEndpointSequenceForTest(
            NodeConfig(network = KaspaNetwork.MAINNET, connectionMode = NodeConnectionMode.TLS_ONLY),
            maxSteps = 4,
        )
        assertEquals("Expected 2 Tier-1 TLS + 2 Tier-2 community endpoints", 4, mainnetTlsFirstSeq.size)
        assertTrue("First 2 attempts MUST be Tier 1 encrypted TLS gRPC", mainnetTlsFirstSeq[0].useTls && mainnetTlsFirstSeq[1].useTls)
        assertFalse("Attempt 3 MUST fall back to Tier 2 community plaintext gRPC before REST", mainnetTlsFirstSeq[2].useTls)
        assertEquals(comm1.key, mainnetTlsFirstSeq[2].key)
        assertFalse("Attempt 4 MUST try next Tier 2 community plaintext gRPC before REST", mainnetTlsFirstSeq[3].useTls)
        assertEquals(comm2.key, mainnetTlsFirstSeq[3].key)

        // 2. One-time v1.0.0 -> v1.0.1 node default migration
        val oldV100Auto = NodeConfig(network = KaspaNetwork.MAINNET, connectionMode = NodeConnectionMode.AUTOMATIC_SCAN)
        val (migratedAuto, changedAuto) = com.kaspakinetic.wallet.data.repository.WalletDataRepository.migrateNodeConfigForV101(
            current = oldV100Auto,
            alreadyMigrated = false,
        )
        assertTrue("Old v1.0.0 AUTOMATIC_SCAN default must migrate once", changedAuto)
        assertEquals(NodeConnectionMode.TLS_ONLY, migratedAuto.effectiveConnectionMode)

        // Custom node config MUST be preserved untouched!
        val customCfg = NodeConfig(
            network = KaspaNetwork.MAINNET,
            connectionMode = NodeConnectionMode.CUSTOM,
            useCustomNode = true,
            customGrpcHostPort = "192.168.1.50:16110",
            customGrpcUseTls = false,
        )
        val (migratedCustom, changedCustom) = com.kaspakinetic.wallet.data.repository.WalletDataRepository.migrateNodeConfigForV101(
            current = customCfg,
            alreadyMigrated = false,
        )
        assertFalse("CUSTOM node must NEVER be overwritten by migration", changedCustom)
        assertEquals(customCfg, migratedCustom)

        // After one-time flag is set, manually switching back to AUTOMATIC_SCAN persists!
        val (postMigrationAuto, changedAfter) = com.kaspakinetic.wallet.data.repository.WalletDataRepository.migrateNodeConfigForV101(
            current = oldV100Auto,
            alreadyMigrated = true,
        )
        assertFalse("Once migrated, user's manual switch back to AUTOMATIC_SCAN must persist", changedAfter)
        assertEquals(NodeConnectionMode.AUTOMATIC_SCAN, postMigrationAuto.effectiveConnectionMode)

        // 3. All 12 locales resolve every newly added/updated v1.0.1 string cleanly with zero English fallback leaks
        val en = com.kaspakinetic.wallet.ui.locale.KaspaWalletStrings()
        val allLocales = listOf(
            java.util.Locale.ENGLISH,
            java.util.Locale("es"),
            java.util.Locale.SIMPLIFIED_CHINESE,
            java.util.Locale.TRADITIONAL_CHINESE,
            java.util.Locale.JAPANESE,
            java.util.Locale.KOREAN,
            java.util.Locale.FRENCH,
            java.util.Locale.GERMAN,
            java.util.Locale("pt"),
            java.util.Locale("ru"),
            java.util.Locale("ar"),
            java.util.Locale("fil"),
        )
        for (loc in allLocales) {
            val s = com.kaspakinetic.wallet.ui.locale.resolveKaspaWalletStrings(loc)
            val checked = listOf(
                "covIntroRecurringWhat" to (s.covIntroRecurringWhat to en.covIntroRecurringWhat),
                "nodeModeTlsOnlyTitle" to (s.nodeModeTlsOnlyTitle to en.nodeModeTlsOnlyTitle),
                "nodeModeTlsOnlyDesc" to (s.nodeModeTlsOnlyDesc to en.nodeModeTlsOnlyDesc),
                "nodeModeAutoScanTitle" to (s.nodeModeAutoScanTitle to en.nodeModeAutoScanTitle),
                "nodeModeAutoScanDesc" to (s.nodeModeAutoScanDesc to en.nodeModeAutoScanDesc),
                "tlsPlaintextFallbackTitle" to (s.tlsPlaintextFallbackTitle to en.tlsPlaintextFallbackTitle),
                "tlsPlaintextFallbackBody" to (s.tlsPlaintextFallbackBody to en.tlsPlaintextFallbackBody),
                "pinLockoutWaitFmt" to (s.pinLockoutWaitFmt to en.pinLockoutWaitFmt),
                "biometricUnavailableSigningError" to (s.biometricUnavailableSigningError to en.biometricUnavailableSigningError),
                "biometricUnavailableSeedError" to (s.biometricUnavailableSeedError to en.biometricUnavailableSeedError),
                "biometricVerifyContextError" to (s.biometricVerifyContextError to en.biometricVerifyContextError),
                "seedRevealFailedError" to (s.seedRevealFailedError to en.seedRevealFailedError),
                "covOwnAddressWarning" to (s.covOwnAddressWarning to en.covOwnAddressWarning),
                "covDailyRollingWindowCreateHint" to (s.covDailyRollingWindowCreateHint to en.covDailyRollingWindowCreateHint),
                "covDailyRollingWindowDetailHint" to (s.covDailyRollingWindowDetailHint to en.covDailyRollingWindowDetailHint),
                "covGoalExternalDepositHint" to (s.covGoalExternalDepositHint to en.covGoalExternalDepositHint),
                "covSubscriptionRolloverHintFmt" to (s.covSubscriptionRolloverHintFmt to en.covSubscriptionRolloverHintFmt),
                "covSubscriptionMinAllowanceErrorFmt" to (s.covSubscriptionMinAllowanceErrorFmt to en.covSubscriptionMinAllowanceErrorFmt),
                "covDmsTopUpResetsTimerHint" to (s.covDmsTopUpResetsTimerHint to en.covDmsTopUpResetsTimerHint),
                "covLegacyV1Banner" to (s.covLegacyV1Banner to en.covLegacyV1Banner),
            )
            for ((key, pair) in checked) {
                assertTrue("[$loc] $key must not be blank", pair.first.isNotBlank())
                if (loc != java.util.Locale.ENGLISH) {
                    assertFalse("[$loc] $key must be translated (found English fallback)", pair.first == pair.second)
                }
            }
            // Verify formatted strings do not throw
            assertTrue(com.kaspakinetic.wallet.ui.locale.safeFormatLocalized(s.pinLockoutWaitFmt, "30s").contains("30s"))
            assertTrue(com.kaspakinetic.wallet.ui.locale.safeFormatLocalized(s.covSubscriptionRolloverHintFmt, "KAS").contains("KAS"))
            assertTrue(com.kaspakinetic.wallet.ui.locale.safeFormatLocalized(s.covSubscriptionMinAllowanceErrorFmt, "KAS").contains("KAS"))
        }
    }
}
