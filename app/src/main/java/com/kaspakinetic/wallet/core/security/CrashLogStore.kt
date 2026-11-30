package com.kaspakinetic.wallet.core.security

import android.content.Context
import com.kaspakinetic.wallet.core.crypto.Bip39
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight uncaught exception recorder that persists the last stack trace locally
 * with strict secret redaction on BOTH write and read/export (HW-08), so mnemonics,
 * private keys, extended private keys, and sensitive file/content URIs never leak via
 * "Copy Last Crash Log".
 */
object CrashLogStore {
    private const val FILE_NAME = "last_crash_log.txt"
    private const val MAX_CRASH_LOG_CHARS = 32_768

    private val EXT_PRV_REGEX = Regex(
        """\b(?:xprv|kprv|tprv|yprv|zprv|ktrv|kdrv|uprv|vprv)[1-9A-HJ-NP-Za-km-z]{60,130}\b""",
    )
    private val LABELED_SECRET_REGEX = Regex(
        """(?i)\b(mnemonic|seed|passphrase|password|pin|privkey|private_?key|secret|backup_?key|auth_?token|authorization|bearer)\s*[:=]\s*("[^"]*"|'[^']*'|[^\s,;\}\]]+)""",
    )
    private val LONG_HEX_REGEX = Regex("""\b(?:0x)?[0-9a-fA-F]{64,}\b""")
    private val SENSITIVE_URI_REGEX = Regex(
        """(?:content|file)://[^\s'"\)\]\},;]+|/(?:data/user/\d+|storage/emulated/\d+|sdcard)/[^\s'"\)\]\},;]+""",
        RegexOption.IGNORE_CASE,
    )
    private val URL_QUERY_SECRET_REGEX = Regex(
        """(?i)([?&](?:token|key|secret|pass|password|auth|sig|seed)=)[^&\s'"\)]+""",
    )
    private val WORD_TOKEN_REGEX = Regex("""[a-zA-Z]+""")

    /**
     * Redacts BIP-39 mnemonics (12+ consecutive valid BIP-39 words), extended private keys,
     * labeled secret fields, 64+ hex keys/secrets, and sensitive local/content URIs.
     */
    fun redactSensitiveText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        out = redactBip39MnemonicRuns(out)
        out = EXT_PRV_REGEX.replace(out, "[REDACTED_EXT_PRV]")
        out = LABELED_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}=[REDACTED]" }
        out = SENSITIVE_URI_REGEX.replace(out, "[REDACTED_URI]")
        out = URL_QUERY_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = LONG_HEX_REGEX.replace(out, "[REDACTED_HEX]")
        return if (out.length > MAX_CRASH_LOG_CHARS) {
            out.substring(0, MAX_CRASH_LOG_CHARS) + "\n...[truncated]"
        } else {
            out
        }
    }

    private fun redactBip39MnemonicRuns(input: String): String {
        val matches = WORD_TOKEN_REGEX.findAll(input).toList()
        if (matches.size < 12) return input
        val redactRanges = ArrayList<IntRange>()
        var runStartIdx = -1
        var runCount = 0

        fun flushRun(endIdxExclusive: Int) {
            if (runCount >= 12 && runStartIdx >= 0) {
                val startChar = matches[runStartIdx].range.first
                val endChar = matches[endIdxExclusive - 1].range.last
                redactRanges.add(startChar..endChar)
            }
            runStartIdx = -1
            runCount = 0
        }

        for (i in matches.indices) {
            val m = matches[i]
            val token = m.value
            val isWord = token.length in 3..8 && token.all { it in 'a'..'z' || it in 'A'..'Z' } &&
                Bip39.isValidWord(token)
            val separatedByWhitespaceOrPunct = if (runCount > 0) {
                val prevEnd = matches[i - 1].range.last + 1
                val between = input.substring(prevEnd, m.range.first)
                between.isNotEmpty() && between.length <= 6 && between.all { it.isWhitespace() || it == ',' || it == ';' || it == '-' }
            } else {
                true
            }
            if (isWord && separatedByWhitespaceOrPunct) {
                if (runCount == 0) runStartIdx = i
                runCount++
            } else {
                flushRun(i)
                if (isWord) {
                    runStartIdx = i
                    runCount = 1
                }
            }
        }
        flushRun(matches.size)
        if (redactRanges.isEmpty()) return input

        val sb = StringBuilder(input.length)
        var cursor = 0
        for (range in redactRanges) {
            if (range.first > cursor) sb.append(input, cursor, range.first)
            sb.append("[REDACTED_MNEMONIC]")
            cursor = range.last + 1
        }
        if (cursor < input.length) sb.append(input, cursor, input.length)
        return sb.toString()
    }

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                val pw = PrintWriter(sw)
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())
                pw.println("Kaspa Kinetic Crash Log ($ts)")
                pw.println("Thread: ${thread.name}")
                throwable.printStackTrace(pw)
                pw.flush()
                val sanitized = redactSensitiveText(sw.toString())
                File(appContext.filesDir, FILE_NAME).writeText(sanitized, Charsets.UTF_8)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrashLog(context: Context): String? = runCatching {
        val f = File(context.applicationContext.filesDir, FILE_NAME)
        if (f.exists() && f.length() > 0L) redactSensitiveText(f.readText(Charsets.UTF_8)) else null
    }.getOrNull()

    fun clearLastCrashLog(context: Context) {
        runCatching {
            File(context.applicationContext.filesDir, FILE_NAME).delete()
        }
    }
}
