package com.fy1ng.fy1otp.imap

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

sealed class ImapWirePart {
    data class Text(val value: String) : ImapWirePart()

    class Literal(
        val bytes: ByteArray,
        val declaredLength: Int,
        val truncated: Boolean = false,
    ) : ImapWirePart() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Literal) return false
            return declaredLength == other.declaredLength &&
                truncated == other.truncated &&
                bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var res = bytes.contentHashCode()
            res = 31 * res + declaredLength
            res = 31 * res + truncated.hashCode()
            return res
        }

        override fun toString(): String =
            "Literal(kept=${bytes.size}, declared=$declaredLength, truncated=$truncated)"
    }
}

data class ImapWireResponse(
    val parts: List<ImapWirePart>,
) {
    val firstLine: String
        get() = (parts.firstOrNull() as? ImapWirePart.Text)?.value.orEmpty()

    val metadataLine: String
        get() = parts.filterIsInstance<ImapWirePart.Text>().joinToString(" ") { it.value }

    val literals: List<ImapWirePart.Literal>
        get() = parts.filterIsInstance<ImapWirePart.Literal>()
}

class ImapProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Pure byte-level RFC 3501 IMAP wire reader operating directly on [BufferedInputStream].
 *
 * Strictly distinguishes CRLF lines from exact `{N}\r\n` octet literals (capped at [maxLiteralBytes],
 * default 256 KiB per literal), ensuring arbitrary binary / GB18030 / UTF-8 payloads containing lines
 * like `* 99 EXISTS` or `A001 OK` can NEVER desynchronize IMAP framing.
 */
class ImapWireReader(
    rawInput: InputStream,
    private val maxLiteralBytes: Int = MAX_LITERAL_BYTES,
    private val maxAbsoluteLiteralBytes: Int = MAX_ABSOLUTE_LITERAL_BYTES,
    private val maxLineBytes: Int = MAX_LINE_BYTES,
) {
    private val input: BufferedInputStream =
        rawInput as? BufferedInputStream ?: BufferedInputStream(rawInput, 16 * 1024)

    /**
     * Reads one complete logical RFC 3501 response frame (initial CRLF line plus any attached
     * `{N}\r\n<N octets>` literals and their trailing continuation segments).
     * Returns `null` on clean EOF before any bytes of the response were read.
     */
    @Throws(IOException::class)
    fun readResponse(): ImapWireResponse? {
        val firstLineBytes = readRawLineBytes() ?: return null
        val firstLine = String(firstLineBytes, StandardCharsets.ISO_8859_1)
        val parts = ArrayList<ImapWirePart>(4)
        parts.add(ImapWirePart.Text(firstLine))

        // Continuation (`+ ...`), untagged status (`* OK/NO/BAD/BYE/PREAUTH ...`), and tagged
        // status (`A001 OK/NO/BAD ...`) lines carry human-readable resp-text, never trailing literals.
        if (isStatusOrContinuationLine(firstLine)) {
            return ImapWireResponse(parts)
        }

        var currentLine = firstLine
        var literalCount = 0
        while (true) {
            val literalLen = parseTrailingLiteralSize(currentLine) ?: break
            literalCount++
            if (literalCount > MAX_LITERALS_PER_RESPONSE) {
                throw ImapProtocolException("IMAP response exceeded max literal count ($MAX_LITERALS_PER_RESPONSE)")
            }
            if (literalLen < 0 || literalLen > maxAbsoluteLiteralBytes) {
                throw ImapProtocolException("IMAP literal length $literalLen exceeds safety limit")
            }

            val literal = readExactLiteral(literalLen)
            parts.add(literal)

            val continuationBytes = readRawLineBytes()
                ?: throw EOFException("Unexpected EOF immediately after IMAP literal of $literalLen bytes")
            val continuation = String(continuationBytes, StandardCharsets.ISO_8859_1)
            parts.add(ImapWirePart.Text(continuation))
            currentLine = continuation
        }

        return ImapWireResponse(parts)
    }

    @Throws(IOException::class)
    private fun readRawLineBytes(): ByteArray? {
        val buf = ByteArrayOutputStream(128)
        var readAny = false
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (!readAny) return null
                break
            }
            readAny = true
            if (b == '\n'.code) {
                break
            }
            if (buf.size() >= maxLineBytes) {
                throw ImapProtocolException("IMAP wire line exceeded $maxLineBytes bytes")
            }
            buf.write(b)
        }
        val raw = buf.toByteArray()
        return if (raw.isNotEmpty() && raw[raw.lastIndex] == '\r'.code.toByte()) {
            raw.copyOf(raw.size - 1)
        } else {
            raw
        }
    }

    @Throws(IOException::class)
    private fun readExactLiteral(declaredLength: Int): ImapWirePart.Literal {
        val keepLength = minOf(declaredLength, maxLiteralBytes)
        val kept = ByteArray(keepLength)
        var offset = 0
        while (offset < keepLength) {
            val n = input.read(kept, offset, keepLength - offset)
            if (n < 0) {
                throw EOFException("Unexpected EOF inside IMAP literal ($offset/$declaredLength bytes)")
            }
            offset += n
        }

        var remaining = declaredLength - keepLength
        val truncated = remaining > 0
        if (truncated) {
            val discardBuf = ByteArray(minOf(remaining, 8192))
            while (remaining > 0) {
                val n = input.read(discardBuf, 0, minOf(remaining, discardBuf.size))
                if (n < 0) {
                    throw EOFException("Unexpected EOF while draining oversized IMAP literal ($remaining remaining)")
                }
                remaining -= n
            }
        }
        return ImapWirePart.Literal(
            bytes = kept,
            declaredLength = declaredLength,
            truncated = truncated,
        )
    }

    companion object {
        const val MAX_LITERAL_BYTES = 256 * 1024
        const val MAX_ABSOLUTE_LITERAL_BYTES = 16 * 1024 * 1024
        const val MAX_LINE_BYTES = 64 * 1024
        const val MAX_LITERALS_PER_RESPONSE = 32

        private val reUntaggedStatus = Regex("""^\*\s+(?i)(OK|NO|BAD|BYE|PREAUTH)(?:\s|$)""")
        private val reTaggedStatus = Regex("""^[A-Za-z0-9._-]+\s+(?i)(OK|NO|BAD)(?:\s|$)""")

        internal fun isStatusOrContinuationLine(line: String): Boolean {
            if (line.startsWith("+ ") || line == "+") return true
            if (reUntaggedStatus.containsMatchIn(line)) return true
            if (!line.startsWith("*") && reTaggedStatus.containsMatchIn(line)) return true
            return false
        }

        /**
         * Parses an RFC 3501 `{N}` (or RFC 2088 `{N+}`) literal size marker at the very end of a line.
         * Returns `null` if the line does not end with a valid literal marker.
         */
        internal fun parseTrailingLiteralSize(line: String): Int? {
            if (line.length < 3 || line[line.lastIndex] != '}') return null
            var endDigits = line.lastIndex - 1
            if (endDigits >= 0 && line[endDigits] == '+') {
                endDigits--
            }
            if (endDigits < 0) return null
            var startDigits = endDigits
            while (startDigits >= 0 && line[startDigits] in '0'..'9') {
                startDigits--
            }
            val openBrace = startDigits
            if (openBrace < 0 || line[openBrace] != '{') return null
            val digitCount = endDigits - openBrace
            if (digitCount <= 0 || digitCount > 10) return null
            if (openBrace > 0) {
                val before = line[openBrace - 1]
                if (before != ' ' && before != '(' && before != ')' && before != '\t') {
                    return null
                }
            }
            val parsed = line.substring(openBrace + 1, endDigits + 1).toLongOrNull() ?: return null
            if (parsed < 0L || parsed > Int.MAX_VALUE.toLong()) {
                return Int.MAX_VALUE
            }
            return parsed.toInt()
        }
    }
}
