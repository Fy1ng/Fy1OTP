package com.fy1ng.fy1otp.imap

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

data class ParsedEmailMessage(
    val subject: String = "",
    val fromAddress: String = "",
    val fromName: String = "",
    val dateHeader: String = "",
    val textBody: String = "",
    val htmlBody: String = "",
)

/**
 * Pure-Kotlin RFC 5322 / RFC 2045 / RFC 2047 MIME email parser (zero external dependencies):
 * - Header/body separation and multipart boundary splitting strictly on raw bytes so GB18030/GBK
 *   payloads are never corrupted by premature UTF-8 decoding.
 * - RFC 2047 `=?charset?B/Q?...?=` decoding (including adjacent encoded-word whitespace folding
 *   and split multibyte runs).
 * - Recursive multipart (`mixed`, `alternative`, `related`, etc.) traversal while skipping
 *   binary `attachment` parts and capping extracted text/HTML parts to [MAX_PART_BYTES].
 * - Base64, Quoted-Printable, and `UTF-8`/`GB18030`/`GBK`/`ISO-8859-1` charset decoding.
 */
object MimeEmailParser {

    const val MAX_PART_BYTES = 256 * 1024
    private const val MAX_MIME_DEPTH = 8

    private val reRfc2047Word = Regex("""=\?([^?\s]+)\?([BbQq])\?([^?\s]*)\?=""")
    private val reEmailInHeader = Regex("""([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})""")

    fun parse(raw: ByteArray): ParsedEmailMessage {
        if (raw.isEmpty()) return ParsedEmailMessage()

        val (headerBytes, bodyBytes) = splitHeaderAndBody(raw)
        val headers = parseHeaders(headerBytes)

        val subject = decodeHeaderValue(headers["subject"].orEmpty()).trim()
        val dateHeader = decodeHeaderValue(headers["date"].orEmpty()).trim()
        val (fromName, fromAddress) = parseFromHeader(headers["from"].orEmpty())

        val textParts = ArrayList<String>(2)
        val htmlParts = ArrayList<String>(2)
        extractParts(
            headers = headers,
            bodyBytes = bodyBytes,
            depth = 0,
            textParts = textParts,
            htmlParts = htmlParts,
        )

        return ParsedEmailMessage(
            subject = subject,
            fromAddress = fromAddress,
            fromName = fromName,
            dateHeader = dateHeader,
            textBody = textParts.joinToString("\n").trim(),
            htmlBody = htmlParts.joinToString("\n").trim(),
        )
    }

    private fun extractParts(
        headers: Map<String, String>,
        bodyBytes: ByteArray,
        depth: Int,
        textParts: MutableList<String>,
        htmlParts: MutableList<String>,
    ) {
        if (depth > MAX_MIME_DEPTH || bodyBytes.isEmpty()) return

        val disposition = headers["content-disposition"]?.trim()?.lowercase().orEmpty()
        if (disposition.startsWith("attachment")) {
            return
        }

        val ctRaw = headers["content-type"].orEmpty()
        val ct = parseContentType(ctRaw)
        val mediaType = ct.mediaType

        if (mediaType.startsWith("multipart/")) {
            val boundary = ct.params["boundary"]?.trim().orEmpty()
            if (boundary.isEmpty()) return
            val children = splitMultipartBytes(bodyBytes, boundary)
            for (childRaw in children) {
                val (childHeaderBytes, childBodyBytes) = splitHeaderAndBody(childRaw)
                val childHeaders = parseHeaders(childHeaderBytes)
                extractParts(
                    headers = childHeaders,
                    bodyBytes = childBodyBytes,
                    depth = depth + 1,
                    textParts = textParts,
                    htmlParts = htmlParts,
                )
            }
            return
        }

        if (mediaType == "message/rfc822") {
            val (innerHeaderBytes, innerBodyBytes) = splitHeaderAndBody(bodyBytes)
            val innerHeaders = parseHeaders(innerHeaderBytes)
            extractParts(innerHeaders, innerBodyBytes, depth + 1, textParts, htmlParts)
            return
        }

        if (mediaType != "text/plain" && mediaType != "text/html") {
            return
        }

        val transferEncoding = headers["content-transfer-encoding"]?.trim()?.lowercase().orEmpty()
        val limitedBody = if (bodyBytes.size > MAX_PART_BYTES * 2) {
            bodyBytes.copyOf(MAX_PART_BYTES * 2)
        } else {
            bodyBytes
        }
        val decodedBytes = when (transferEncoding) {
            "base64" -> decodeBase64Lenient(limitedBody)
            "quoted-printable" -> decodeQuotedPrintable(limitedBody)
            else -> limitedBody
        }
        val boundedBytes = if (decodedBytes.size > MAX_PART_BYTES) {
            decodedBytes.copyOf(MAX_PART_BYTES)
        } else {
            decodedBytes
        }
        val text = decodeBodyText(boundedBytes, ct.params["charset"])
        if (text.isBlank()) return
        if (mediaType == "text/plain") {
            textParts.add(text)
        } else {
            htmlParts.add(text)
        }
    }

    internal fun splitHeaderAndBody(raw: ByteArray): Pair<ByteArray, ByteArray> {
        // Handle leading blank line (no headers)
        if (raw.size >= 2 && raw[0] == '\r'.code.toByte() && raw[1] == '\n'.code.toByte()) {
            return ByteArray(0) to raw.copyOfRange(2, raw.size)
        }
        if (raw.isNotEmpty() && raw[0] == '\n'.code.toByte()) {
            return ByteArray(0) to raw.copyOfRange(1, raw.size)
        }

        var i = 0
        while (i < raw.size) {
            if (i + 3 < raw.size &&
                raw[i] == '\r'.code.toByte() &&
                raw[i + 1] == '\n'.code.toByte() &&
                raw[i + 2] == '\r'.code.toByte() &&
                raw[i + 3] == '\n'.code.toByte()
            ) {
                return raw.copyOfRange(0, i) to raw.copyOfRange(i + 4, raw.size)
            }
            if (i + 1 < raw.size &&
                raw[i] == '\n'.code.toByte() &&
                raw[i + 1] == '\n'.code.toByte()
            ) {
                return raw.copyOfRange(0, i) to raw.copyOfRange(i + 2, raw.size)
            }
            i++
        }
        // Fallback: check if content looks like header lines or plain raw text without headers
        val probe = String(raw, 0, minOf(raw.size, 256), StandardCharsets.ISO_8859_1)
        val firstLine = probe.substringBefore('\n').trimEnd('\r')
        return if (firstLine.contains(':') && !firstLine.startsWith(" ")) {
            raw to ByteArray(0)
        } else {
            ByteArray(0) to raw
        }
    }

    internal fun parseHeaders(headerBytes: ByteArray): Map<String, String> {
        if (headerBytes.isEmpty()) return emptyMap()
        val rawStr = String(headerBytes, StandardCharsets.ISO_8859_1)
        val unfolded = ArrayList<String>(16)
        for (rawLine in rawStr.split('\n')) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) continue
            if ((line[0] == ' ' || line[0] == '\t') && unfolded.isNotEmpty()) {
                val prev = unfolded[unfolded.lastIndex]
                unfolded[unfolded.lastIndex] = "$prev ${line.trimStart(' ', '\t')}"
            } else {
                unfolded.add(line)
            }
        }
        val map = LinkedHashMap<String, String>(unfolded.size)
        for (line in unfolded) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            if (!map.containsKey(name)) {
                map[name] = value
            }
        }
        return map
    }

    /**
     * Decodes RFC 2047 `=?charset?B/Q?...?=` encoded words, folding linear whitespace between
     * adjacent encoded words and recovering legacy raw UTF-8 / GB18030 non-ASCII header bytes.
     */
    fun decodeHeaderValue(rawIso88591: String): String {
        if (rawIso88591.isEmpty()) return ""

        val matches = reRfc2047Word.findAll(rawIso88591).toList()
        if (matches.isEmpty()) {
            return decodeUnencodedHeaderBytes(rawIso88591)
        }

        val out = StringBuilder(rawIso88591.length)
        var cursor = 0
        var idx = 0
        while (idx < matches.size) {
            val m = matches[idx]
            val gap = rawIso88591.substring(cursor, m.range.first)
            // RFC 2047 §6.2: ignore linear whitespace strictly between two encoded-words.
            if (cursor == 0 || gap.isNotBlank()) {
                out.append(decodeUnencodedHeaderBytes(gap))
            }

            // Merge consecutive encoded words sharing the same resolved charset so split
            // multibyte UTF-8 / GB18030 sequences decode cleanly without replacement chars.
            val firstCharset = resolveCharset(m.groupValues[1])
            val bytesBuf = ByteArrayOutputStream(64)
            bytesBuf.write(decodeEncodedWordBytes(m.groupValues[2], m.groupValues[3]))
            var lastEnd = m.range.last + 1

            while (idx + 1 < matches.size) {
                val next = matches[idx + 1]
                val between = rawIso88591.substring(lastEnd, next.range.first)
                if (between.isNotBlank()) break
                val nextCharset = resolveCharset(next.groupValues[1])
                if (nextCharset != firstCharset) break
                bytesBuf.write(decodeEncodedWordBytes(next.groupValues[2], next.groupValues[3]))
                lastEnd = next.range.last + 1
                idx++
            }

            out.append(String(bytesBuf.toByteArray(), firstCharset))
            cursor = lastEnd
            idx++
        }

        if (cursor < rawIso88591.length) {
            out.append(decodeUnencodedHeaderBytes(rawIso88591.substring(cursor)))
        }
        return out.toString()
    }

    private fun decodeUnencodedHeaderBytes(rawIso88591: String): String {
        if (rawIso88591.all { it.code < 0x80 }) return rawIso88591
        val rawBytes = rawIso88591.toByteArray(StandardCharsets.ISO_8859_1)
        return decodeBytesWithAutoFallback(rawBytes)
    }

    private fun decodeEncodedWordBytes(encoding: String, payload: String): ByteArray {
        return if (encoding.equals("B", ignoreCase = true)) {
            decodeBase64Lenient(payload.toByteArray(StandardCharsets.ISO_8859_1))
        } else {
            // Q-encoding: '_' represents space 0x20, '=XX' represents hex octet
            val out = ByteArrayOutputStream(payload.length)
            var i = 0
            while (i < payload.length) {
                val ch = payload[i]
                when {
                    ch == '_' -> {
                        out.write(' '.code)
                        i++
                    }
                    ch == '=' && i + 2 < payload.length -> {
                        val hi = hexDigit(payload[i + 1])
                        val lo = hexDigit(payload[i + 2])
                        if (hi >= 0 && lo >= 0) {
                            out.write((hi shl 4) or lo)
                            i += 3
                        } else {
                            out.write(ch.code and 0xFF)
                            i++
                        }
                    }
                    else -> {
                        out.write(ch.code and 0xFF)
                        i++
                    }
                }
            }
            out.toByteArray()
        }
    }

    internal fun parseFromHeader(rawFrom: String): Pair<String, String> {
        if (rawFrom.isBlank()) return "" to ""
        val decoded = decodeHeaderValue(rawFrom).trim()
        val lt = decoded.lastIndexOf('<')
        val gt = if (lt >= 0) decoded.indexOf('>', lt) else -1
        if (lt >= 0 && gt > lt) {
            val addr = decoded.substring(lt + 1, gt).trim()
            val display = decoded.substring(0, lt).trim().trim('"', '\'').trim()
            return display to addr
        }
        val emailMatch = reEmailInHeader.find(decoded)
        if (emailMatch != null) {
            val addr = emailMatch.groupValues[1].trim()
            val parenStart = decoded.indexOf('(')
            val parenEnd = decoded.lastIndexOf(')')
            val display = if (parenStart >= 0 && parenEnd > parenStart) {
                decoded.substring(parenStart + 1, parenEnd).trim().trim('"', '\'')
            } else {
                ""
            }
            return display to addr
        }
        return "" to decoded
    }

    internal data class ContentTypeHeader(
        val mediaType: String,
        val params: Map<String, String>,
    )

    internal fun parseContentType(raw: String): ContentTypeHeader {
        if (raw.isBlank()) return ContentTypeHeader("text/plain", emptyMap())
        val segments = splitHeaderParams(raw)
        val mediaType = segments.firstOrNull()?.trim()?.lowercase().orEmpty().ifEmpty { "text/plain" }
        val params = LinkedHashMap<String, String>(4)
        for (idx in 1 until segments.size) {
            val seg = segments[idx].trim()
            val eq = seg.indexOf('=')
            if (eq <= 0) continue
            val key = seg.substring(0, eq).trim().lowercase()
            var value = seg.substring(eq + 1).trim()
            if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
                value = value.substring(1, value.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            } else {
                value = value.trim('"', '\'')
            }
            params[key] = value
        }
        return ContentTypeHeader(mediaType, params)
    }

    private fun splitHeaderParams(raw: String): List<String> {
        val out = ArrayList<String>(4)
        val cur = StringBuilder()
        var inQuotes = false
        var escaped = false
        for (ch in raw) {
            when {
                escaped -> {
                    cur.append(ch)
                    escaped = false
                }
                ch == '\\' && inQuotes -> {
                    cur.append(ch)
                    escaped = true
                }
                ch == '"' -> {
                    inQuotes = !inQuotes
                    cur.append(ch)
                }
                ch == ';' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    internal fun splitMultipartBytes(body: ByteArray, boundary: String): List<ByteArray> {
        val marker = "--$boundary".toByteArray(StandardCharsets.ISO_8859_1)
        if (marker.isEmpty() || body.size < marker.size) return emptyList()

        val parts = ArrayList<ByteArray>(4)
        val markerPositions = ArrayList<Int>(8)

        var pos = 0
        while (pos <= body.size - marker.size) {
            val found = indexOfBytes(body, marker, pos)
            if (found < 0) break
            val atLineStart = found == 0 || body[found - 1] == '\n'.code.toByte()
            if (atLineStart) {
                markerPositions.add(found)
            }
            pos = found + marker.size
        }

        for (i in markerPositions.indices) {
            val startMarker = markerPositions[i]
            val afterMarker = startMarker + marker.size
            // Closing boundary `--boundary--`
            if (afterMarker + 1 < body.size &&
                body[afterMarker] == '-'.code.toByte() &&
                body[afterMarker + 1] == '-'.code.toByte()
            ) {
                break
            }
            // Advance past optional trailing spaces and CRLF/LF on boundary line
            var partStart = afterMarker
            while (partStart < body.size &&
                (body[partStart] == ' '.code.toByte() || body[partStart] == '\t'.code.toByte())
            ) {
                partStart++
            }
            if (partStart < body.size && body[partStart] == '\r'.code.toByte()) partStart++
            if (partStart < body.size && body[partStart] == '\n'.code.toByte()) partStart++

            val nextMarker = markerPositions.getOrNull(i + 1) ?: body.size
            var partEnd = nextMarker
            if (partEnd > partStart && body[partEnd - 1] == '\n'.code.toByte()) partEnd--
            if (partEnd > partStart && body[partEnd - 1] == '\r'.code.toByte()) partEnd--

            if (partEnd > partStart) {
                parts.add(body.copyOfRange(partStart, partEnd))
            }
        }
        return parts
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        val maxStart = haystack.size - needle.size
        var i = fromIndex
        outer@ while (i <= maxStart) {
            if (haystack[i] == needle[0]) {
                for (j in 1 until needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        i++
                        continue@outer
                    }
                }
                return i
            }
            i++
        }
        return -1
    }

    internal fun decodeQuotedPrintable(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(raw.size)
        var i = 0
        while (i < raw.size) {
            val b = raw[i].toInt() and 0xFF
            if (b == '='.code) {
                // Soft line break: `=\r\n` or `=\n` (with optional trailing spaces before line break)
                var j = i + 1
                while (j < raw.size && (raw[j] == ' '.code.toByte() || raw[j] == '\t'.code.toByte())) {
                    j++
                }
                if (j < raw.size && raw[j] == '\r'.code.toByte() && j + 1 < raw.size && raw[j + 1] == '\n'.code.toByte()) {
                    i = j + 2
                    continue
                }
                if (j < raw.size && raw[j] == '\n'.code.toByte()) {
                    i = j + 1
                    continue
                }
                if (i + 2 < raw.size) {
                    val hi = hexDigit((raw[i + 1].toInt() and 0xFF).toChar())
                    val lo = hexDigit((raw[i + 2].toInt() and 0xFF).toChar())
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
            }
            out.write(b)
            i++
        }
        return out.toByteArray()
    }

    internal fun decodeBase64Lenient(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream((raw.size * 3) / 4 + 4)
        var acc = 0
        var bits = 0
        for (b in raw) {
            val c = b.toInt() and 0xFF
            if (c == '='.code) break
            val v = when (c) {
                in 'A'.code..'Z'.code -> c - 'A'.code
                in 'a'.code..'z'.code -> c - 'a'.code + 26
                in '0'.code..'9'.code -> c - '0'.code + 52
                '+'.code, '-'.code -> 62
                '/'.code, '_'.code -> 63
                else -> -1
            }
            if (v < 0) continue
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun decodeBodyText(bytes: ByteArray, declaredCharset: String?): String {
        if (bytes.isEmpty()) return ""
        val cleanName = declaredCharset?.trim()?.trim('"', '\'').orEmpty()
        if (cleanName.isNotEmpty()) {
            return String(bytes, resolveCharset(cleanName))
        }
        return decodeBytesWithAutoFallback(bytes)
    }

    private fun decodeBytesWithAutoFallback(bytes: ByteArray): String {
        // Strict UTF-8 first; if malformed (common on GBK/GB18030 mails omitting charset), fall back to GB18030.
        try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
        }
        return String(bytes, gb18030Charset())
    }

    fun resolveCharset(rawName: String?): Charset {
        val n = rawName?.trim()?.trim('"', '\'')?.lowercase().orEmpty()
        return when (n) {
            "", "utf-8", "utf8", "us-ascii", "ascii" -> StandardCharsets.UTF_8
            "gb18030", "gb_18030", "gbk", "cp936", "ms936", "windows-936",
            "gb2312", "gb_2312", "gb_2312-80", "csgb2312", "hz-gb-2312" -> gb18030Charset()
            "iso-8859-1", "latin1", "latin-1" -> StandardCharsets.ISO_8859_1
            "windows-1252", "cp1252" -> charsetOrFallback("windows-1252", StandardCharsets.ISO_8859_1)
            "big5", "big5-hkscs", "csbig5" -> charsetOrFallback("Big5", StandardCharsets.UTF_8)
            "shift_jis", "shift-jis", "sjis", "cp932" -> charsetOrFallback("Shift_JIS", StandardCharsets.UTF_8)
            "euc-jp", "eucjp" -> charsetOrFallback("EUC-JP", StandardCharsets.UTF_8)
            "iso-2022-jp" -> charsetOrFallback("ISO-2022-JP", StandardCharsets.UTF_8)
            "euc-kr", "ks_c_5601-1987", "cp949" -> charsetOrFallback("EUC-KR", StandardCharsets.UTF_8)
            else -> charsetOrFallback(n, StandardCharsets.UTF_8)
        }
    }

    private fun gb18030Charset(): Charset =
        charsetOrFallback("GB18030", charsetOrFallback("GBK", StandardCharsets.UTF_8))

    private fun charsetOrFallback(name: String, fallback: Charset): Charset {
        return try {
            if (Charset.isSupported(name)) Charset.forName(name) else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
