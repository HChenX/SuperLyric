/*
 * This file is part of SuperLyric.
 *
 * SuperLyric is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2025-2026 HChenX
 */
package com.hchen.superlyric.kernel.decode

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 纯 JVM 音频内嵌歌词读取器。
 *
 * 支持 ID3v2 (v2.2/v2.3/v2.4 `USLT`/`ULT`/`SYLT`)、FLAC (`VORBIS_COMMENT`)、
 * Ogg Vorbis/Opus (`OpusTags`/`vorbis`) 与 MP4/M4A (`moov/udta/meta/ilst/©lyr` 及 `----`)。
 * 封面与媒体载荷采用流式跳过，避免在内存里缓冲整首音频文件。
 */
object AudioTagLyricsReader {
    private const val MAX_TAG_BYTES = 2 * 1024 * 1024
    private const val HEADER_PROBE_BYTES = 12
    private const val MAX_OGG_PAGES = 64

    private val LRC_TIMESTAMP = Regex("""\[\d{1,3}:\d{2}""")
    private val VORBIS_COMMENT_PREFIX = byteArrayOf(0x03, 'v'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte())
    private val OPUS_TAGS_PREFIX = "OpusTags".toByteArray(StandardCharsets.US_ASCII)
    private val LYRIC_KEYS = setOf("LYRICS", "SYNCEDLYRICS", "UNSYNCEDLYRICS")
    private val MP4_LYR_TYPE = byteArrayOf(0xA9.toByte(), 'l'.code.toByte(), 'y'.code.toByte(), 'r'.code.toByte())

    fun read(input: InputStream): String? {
        val header = readAtMost(input, HEADER_PROBE_BYTES)
        if (header.size < 4) return null
        val fullStream = SequenceInputStream(ByteArrayInputStream(header), input)
        val raw = when {
            header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte() ->
                readId3v2(fullStream)

            header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() && header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte() ->
                readFlac(fullStream)

            header[0] == 'O'.code.toByte() && header[1] == 'g'.code.toByte() && header[2] == 'g'.code.toByte() && header[3] == 'S'.code.toByte() ->
                readOgg(fullStream)

            header.size >= 8 &&
                header[4] == 'f'.code.toByte() &&
                header[5] == 't'.code.toByte() &&
                header[6] == 'y'.code.toByte() &&
                header[7] == 'p'.code.toByte() ->
                readMp4(fullStream)

            else -> null
        }
        return normalize(raw)
    }

    private fun readId3v2(input: InputStream): String? {
        val header = readFullyOrNull(input, 10) ?: return null
        val major = header[3].toInt() and 0xFF
        if (major !in 2..4) return null
        val flags = header[5].toInt() and 0xFF
        val tagSize = readSynchsafeInt(header, 6)
        if (tagSize <= 0 || tagSize > MAX_TAG_BYTES) return null

        var tagData = readFullyOrNull(input, tagSize) ?: return null
        if (major <= 3 && (flags and 0x80) != 0) {
            tagData = undoUnsync(tagData)
        }

        var offset = 0
        if (major >= 3 && (flags and 0x40) != 0) {
            if (offset + 4 > tagData.size) return null
            val extSkip = if (major == 3) {
                4 + readIntBE(tagData, offset)
            } else {
                readSynchsafeInt(tagData, offset)
            }
            if (extSkip < 4 || offset + extSkip > tagData.size) return null
            offset += extSkip
        }

        val candidates = ArrayList<String>()
        val headerLen = if (major == 2) 6 else 10
        while (offset + headerLen <= tagData.size) {
            if (tagData[offset].toInt() == 0) break
            val id = if (major == 2) {
                String(tagData, offset, 3, StandardCharsets.ISO_8859_1)
            } else {
                String(tagData, offset, 4, StandardCharsets.ISO_8859_1)
            }
            val frameSize = when (major) {
                2 -> readU24BE(tagData, offset + 3)
                3 -> readIntBE(tagData, offset + 4)
                else -> readSynchsafeInt(tagData, offset + 4)
            }
            val formatFlags = if (major >= 3) tagData[offset + 9].toInt() and 0xFF else 0
            offset += headerLen
            if (frameSize <= 0 || offset + frameSize > tagData.size) break

            val rawFrame = tagData.copyOfRange(offset, offset + frameSize)
            offset += frameSize

            if (id != "USLT" && id != "ULT" && id != "SYLT") continue

            var frameData = if (major == 4 && (formatFlags and 0x02) != 0) {
                undoUnsync(rawFrame)
            } else {
                rawFrame
            }
            if (major == 4 && (formatFlags and 0x01) != 0) {
                if (frameData.size <= 4) continue
                frameData = frameData.copyOfRange(4, frameData.size)
            }

            val text = when (id) {
                "USLT", "ULT" -> parseUslt(frameData)
                "SYLT" -> parseSylt(frameData)
                else -> null
            }
            if (!text.isNullOrBlank()) candidates += text
        }
        return pickBestCandidate(candidates)
    }

    private fun parseUslt(data: ByteArray): String? {
        if (data.size < 5) return null
        val encoding = data[0].toInt() and 0xFF
        val descStart = 4
        val textStart = skipNullTerminated(data, descStart, encoding) ?: return null
        if (textStart >= data.size) return null
        return decodeId3Text(data, textStart, data.size - textStart, encoding)
    }

    private fun parseSylt(data: ByteArray): String? {
        if (data.size < 7) return null
        val encoding = data[0].toInt() and 0xFF
        val timestampFormat = data[4].toInt() and 0xFF
        if (timestampFormat != 2) return null // 仅支持毫秒时间戳。
        var pos = skipNullTerminated(data, 6, encoding) ?: return null
        val builder = StringBuilder()
        while (pos < data.size) {
            val endText = findNullTerminator(data, pos, encoding) ?: break
            val line = decodeId3Text(data, pos, endText - pos, encoding)
            val afterText = endText + terminatorWidth(encoding)
            if (afterText + 4 > data.size) break
            val timeMs = readIntBE(data, afterText).toLong() and 0xFFFFFFFFL
            pos = afterText + 4
            val cleaned = line.replace('\n', ' ').trim()
            if (cleaned.isNotEmpty()) {
                builder.append(formatLrcTimestamp(timeMs)).append(cleaned).append('\n')
            }
        }
        return builder.toString().takeIf { it.isNotBlank() }
    }

    private fun readFlac(input: InputStream): String? {
        if (skipFully(input, 4L) != 4L) return null
        val candidates = ArrayList<String>()
        while (true) {
            val b0 = input.read()
            if (b0 < 0) break
            val isLast = (b0 and 0x80) != 0
            val blockType = b0 and 0x7F
            val lenBytes = readFullyOrNull(input, 3) ?: break
            val length = readU24BE(lenBytes, 0)
            if (blockType == 4 && length in 1..MAX_TAG_BYTES) {
                val block = readFullyOrNull(input, length) ?: break
                collectVorbisComments(block, 0, block.size, candidates)
            } else if (skipFully(input, length.toLong()) != length.toLong()) {
                break
            }
            if (isLast) break
        }
        return pickBestCandidate(candidates)
    }

    private fun readOgg(input: InputStream): String? {
        val commentPacket = java.io.ByteArrayOutputStream()
        var packetIndex = 0
        var pages = 0
        while (pages < MAX_OGG_PAGES) {
            val pageHeader = readFullyOrNull(input, 27) ?: break
            if (pageHeader[0] != 'O'.code.toByte() || pageHeader[1] != 'g'.code.toByte() ||
                pageHeader[2] != 'g'.code.toByte() || pageHeader[3] != 'S'.code.toByte()
            ) {
                break
            }
            val segmentCount = pageHeader[26].toInt() and 0xFF
            val segments = readFullyOrNull(input, segmentCount) ?: break
            for (i in 0 until segmentCount) {
                val segLen = segments[i].toInt() and 0xFF
                if (packetIndex == 1 && segLen > 0) {
                    if (commentPacket.size() + segLen > MAX_TAG_BYTES) return null
                    val chunk = readFullyOrNull(input, segLen) ?: return null
                    commentPacket.write(chunk)
                } else if (segLen > 0 && skipFully(input, segLen.toLong()) != segLen.toLong()) {
                    return null
                }
                if (segLen < 255) {
                    if (packetIndex == 1) {
                        val packet = commentPacket.toByteArray()
                        val offset = when {
                            startsWith(packet, VORBIS_COMMENT_PREFIX) -> VORBIS_COMMENT_PREFIX.size
                            startsWith(packet, OPUS_TAGS_PREFIX) -> OPUS_TAGS_PREFIX.size
                            else -> return null
                        }
                        val candidates = ArrayList<String>()
                        collectVorbisComments(packet, offset, packet.size, candidates)
                        return pickBestCandidate(candidates)
                    }
                    packetIndex++
                }
            }
            pages++
        }
        return null
    }

    private fun collectVorbisComments(
        data: ByteArray,
        start: Int,
        end: Int,
        out: MutableList<String>,
    ) {
        var pos = start
        if (pos + 4 > end) return
        val vendorLen = readIntLE(data, pos)
        pos += 4
        if (vendorLen < 0 || pos + vendorLen > end) return
        pos += vendorLen
        if (pos + 4 > end) return
        val count = readIntLE(data, pos)
        pos += 4
        if (count < 0) return
        repeat(count) {
            if (pos + 4 > end) return
            val len = readIntLE(data, pos)
            pos += 4
            if (len < 0 || pos + len > end) return
            val entry = String(data, pos, len, StandardCharsets.UTF_8)
            pos += len
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).uppercase(Locale.US)
                if (key in LYRIC_KEYS) {
                    val value = entry.substring(eq + 1)
                    if (value.isNotBlank()) out += value
                }
            }
        }
    }

    private fun readMp4(input: InputStream): String? {
        while (true) {
            val header = readBoxHeader(input) ?: return null
            if (header.type == "moov") {
                return readMp4Container(input, header.payloadSize)
            }
            if (header.payloadSize < 0) return null
            if (skipFully(input, header.payloadSize) != header.payloadSize) return null
        }
    }

    private fun readMp4Container(input: InputStream, containerSize: Long): String? {
        var remaining = containerSize
        while (remaining < 0 || remaining >= 8) {
            val header = readBoxHeader(input) ?: return null
            val totalBoxSize = if (header.payloadSize < 0) -1L else header.headerSize + header.payloadSize
            if (remaining >= 0) {
                if (totalBoxSize < 0 || totalBoxSize > remaining) return null
                remaining -= totalBoxSize
            }
            if (header.type == "udta" && header.payloadSize in 1..MAX_TAG_BYTES.toLong()) {
                val udta = readFullyOrNull(input, header.payloadSize.toInt()) ?: return null
                val found = parseMp4Udta(udta, 0, udta.size)
                if (found != null) return found
            } else if (header.payloadSize >= 0) {
                if (skipFully(input, header.payloadSize) != header.payloadSize) return null
            } else {
                return null
            }
        }
        return null
    }

    private fun parseMp4Udta(data: ByteArray, start: Int, end: Int): String? {
        var pos = start
        while (pos + 8 <= end) {
            val box = readMemBox(data, pos, end) ?: break
            if (box.type == "meta" && box.payloadStart + 4 <= box.end) {
                val found = parseMp4Meta(data, box.payloadStart + 4, box.end)
                if (found != null) return found
            }
            pos = box.end
        }
        return null
    }

    private fun parseMp4Meta(data: ByteArray, start: Int, end: Int): String? {
        var pos = start
        while (pos + 8 <= end) {
            val box = readMemBox(data, pos, end) ?: break
            if (box.type == "ilst") {
                return parseMp4Ilst(data, box.payloadStart, box.end)
            }
            pos = box.end
        }
        return null
    }

    private fun parseMp4Ilst(data: ByteArray, start: Int, end: Int): String? {
        var fallback: String? = null
        var pos = start
        while (pos + 8 <= end) {
            val box = readMemBox(data, pos, end) ?: break
            val isCopyrightLyr = box.typeBytes.contentEquals(MP4_LYR_TYPE)
            if (isCopyrightLyr) {
                val text = readMp4DataBox(data, box.payloadStart, box.end)
                if (!text.isNullOrBlank()) return text
            } else if (box.type == "----" && fallback == null) {
                val text = readMp4FreeformLyrics(data, box.payloadStart, box.end)
                if (!text.isNullOrBlank()) fallback = text
            }
            pos = box.end
        }
        return fallback
    }

    private fun readMp4FreeformLyrics(data: ByteArray, start: Int, end: Int): String? {
        var isLyrics = false
        var pos = start
        while (pos + 8 <= end) {
            val box = readMemBox(data, pos, end) ?: break
            if (box.type == "name" && box.payloadStart + 4 < box.end) {
                val name = String(data, box.payloadStart + 4, box.end - box.payloadStart - 4, StandardCharsets.UTF_8)
                isLyrics = name.equals("LYRICS", ignoreCase = true)
            } else if (isLyrics && box.type == "data" && box.payloadStart + 8 < box.end) {
                return String(data, box.payloadStart + 8, box.end - box.payloadStart - 8, StandardCharsets.UTF_8)
            }
            pos = box.end
        }
        return null
    }

    private fun readMp4DataBox(data: ByteArray, start: Int, end: Int): String? {
        var pos = start
        while (pos + 8 <= end) {
            val box = readMemBox(data, pos, end) ?: break
            if (box.type == "data" && box.payloadStart + 8 < box.end) {
                return String(data, box.payloadStart + 8, box.end - box.payloadStart - 8, StandardCharsets.UTF_8)
            }
            pos = box.end
        }
        return null
    }

    private data class StreamBoxHeader(val type: String, val headerSize: Long, val payloadSize: Long)

    private data class MemBox(val type: String, val typeBytes: ByteArray, val payloadStart: Int, val end: Int)

    private fun readBoxHeader(input: InputStream): StreamBoxHeader? {
        val base = readFullyOrNull(input, 8) ?: return null
        val size32 = readIntBE(base, 0).toLong() and 0xFFFFFFFFL
        val type = String(base, 4, 4, StandardCharsets.ISO_8859_1)
        return when (size32) {
            0L -> StreamBoxHeader(type, 8L, -1L)
            1L -> {
                val ext = readFullyOrNull(input, 8) ?: return null
                val size64 = readLongBE(ext, 0)
                if (size64 < 16L) return null
                StreamBoxHeader(type, 16L, size64 - 16L)
            }

            else -> {
                if (size32 < 8L) return null
                StreamBoxHeader(type, 8L, size32 - 8L)
            }
        }
    }

    private fun readMemBox(data: ByteArray, pos: Int, limit: Int): MemBox? {
        val size32 = readIntBE(data, pos).toLong() and 0xFFFFFFFFL
        val typeBytes = data.copyOfRange(pos + 4, pos + 8)
        val type = String(typeBytes, StandardCharsets.ISO_8859_1)
        val (headerSize, totalSize) = when (size32) {
            0L -> 8 to (limit - pos).toLong()
            1L -> {
                if (pos + 16 > limit) return null
                16 to readLongBE(data, pos + 8)
            }

            else -> 8 to size32
        }
        if (totalSize < headerSize || pos + totalSize > limit) return null
        return MemBox(type, typeBytes, pos + headerSize, (pos + totalSize).toInt())
    }

    private fun pickBestCandidate(candidates: List<String>): String? =
        candidates.firstOrNull { LRC_TIMESTAMP.containsMatchIn(it) } ?: candidates.firstOrNull()

    private fun normalize(raw: String?): String? =
        raw?.trim()
            ?.replace("\r\n", "\n")
            ?.replace('\r', '\n')
            ?.takeIf { it.isNotEmpty() && it != "<unknown>" }

    private fun formatLrcTimestamp(timeMs: Long): String {
        val safe = timeMs.coerceAtLeast(0L)
        val minutes = safe / 60_000L
        val seconds = (safe / 1_000L) % 60L
        val millis = safe % 1_000L
        return String.format(Locale.US, "[%02d:%02d.%03d]", minutes, seconds, millis)
    }

    private fun decodeId3Text(data: ByteArray, offset: Int, length: Int, encoding: Int): String {
        if (length <= 0) return ""
        val end = offset + length
        return when (encoding) {
            1 -> decodeUtf16WithBom(data, offset, length)
            2 -> String(data, offset, length, StandardCharsets.UTF_16BE)
            3 -> String(data, offset, length, StandardCharsets.UTF_8)
            else -> String(data, offset, length, StandardCharsets.ISO_8859_1)
        }.trimEnd { it == '\u0000' }.let { text ->
            if (end > offset && text.startsWith('\uFEFF')) text.substring(1) else text
        }
    }

    private fun decodeUtf16WithBom(data: ByteArray, offset: Int, length: Int): String {
        if (length >= 2) {
            val b0 = data[offset].toInt() and 0xFF
            val b1 = data[offset + 1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return String(data, offset + 2, length - 2, StandardCharsets.UTF_16LE)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return String(data, offset + 2, length - 2, StandardCharsets.UTF_16BE)
            }
        }
        return String(data, offset, length, Charset.forName("UTF-16"))
    }

    private fun skipNullTerminated(data: ByteArray, start: Int, encoding: Int): Int? {
        val term = findNullTerminator(data, start, encoding) ?: return null
        return term + terminatorWidth(encoding)
    }

    private fun findNullTerminator(data: ByteArray, start: Int, encoding: Int): Int? {
        val width = terminatorWidth(encoding)
        var i = start
        while (i + width <= data.size) {
            if (width == 1) {
                if (data[i].toInt() == 0) return i
            } else {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) return i
            }
            i += width
        }
        return null
    }

    private fun terminatorWidth(encoding: Int): Int = if (encoding == 1 || encoding == 2) 2 else 1

    private fun undoUnsync(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var write = 0
        var i = 0
        while (i < data.size) {
            val b = data[i]
            out[write++] = b
            if ((b.toInt() and 0xFF) == 0xFF && i + 1 < data.size && data[i + 1].toInt() == 0x00) {
                i += 2
            } else {
                i++
            }
        }
        return if (write == data.size) out else out.copyOf(write)
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    private fun readAtMost(input: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val read = input.read(buffer, total, maxBytes - total)
            if (read < 0) break
            total += read
        }
        return if (total == maxBytes) buffer else buffer.copyOf(total)
    }

    private fun readFullyOrNull(input: InputStream, length: Int): ByteArray? {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return buffer
    }

    private fun skipFully(input: InputStream, count: Long): Long {
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                if (input.read() < 0) break
                remaining--
            }
        }
        return count - remaining
    }

    private fun readSynchsafeInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)

    private fun readU24BE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 16) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            (data[offset + 2].toInt() and 0xFF)

    private fun readIntBE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readLongBE(data: ByteArray, offset: Int): Long {
        val hi = readIntBE(data, offset).toLong() and 0xFFFFFFFFL
        val lo = readIntBE(data, offset + 4).toLong() and 0xFFFFFFFFL
        return (hi shl 32) or lo
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
}
