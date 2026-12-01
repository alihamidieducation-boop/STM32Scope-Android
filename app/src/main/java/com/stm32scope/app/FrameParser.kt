package com.stm32scope.app

import java.io.ByteArrayOutputStream

data class ScopeFrame(
    val ch1: FloatArray,
    val ch2: FloatArray?,
    val sampleRateHz: Int,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Dual-mode parser for STM32H562 USB CDC / UART streams:
 *
 * 1) BINARY FRAMED MODE (recommended for DMA + ADC burst speeds):
 *    [0]     0xAA  (SYNC_0)
 *    [1]     0x55  (SYNC_1)
 *    [2]     flags (bit 0: 0 = 1 channel, 1 = 2 interleaved channels)
 *    [3..4]  uint16_t sampleCount (little-endian, total samples per channel, max 8192)
 *    [5..8]  uint32_t sampleRateHz (little-endian)
 *    [9..]   uint16_t rawAdc[] (12-bit 0..4095, little-endian; interleaved CH1,CH2 if 2ch)
 *    [last]  uint8_t checksum (XOR of bytes [2 .. last-1])
 *
 * 2) ASCII STREAM MODE (for quick printf/UART testing):
 *    Lines like "2048\n" or "1.65\n" or "2048,1024\n".
 *    Automatically converts 0..4095 integers using vRef, or passes floats <= 3.5V directly.
 */
class FrameParser(
    private val onFrameReady: (ScopeFrame) -> Unit
) {
    enum class Protocol { BINARY, ASCII }

    @Volatile var protocol: Protocol = Protocol.BINARY
    @Volatile var vRef: Float = 3.3f
    @Volatile var adcMax: Float = 4095f
    @Volatile var asciiSampleRateHz: Int = 10_000
    @Volatile var asciiFrameSize: Int = 256

    // Binary ring/staging buffer
    private var binBuf = ByteArray(65536)
    private var binLen = 0

    // ASCII accumulator
    private val asciiLineBuf = StringBuilder(64)
    private val asciiCh1 = FloatArray(512)
    private val asciiCh2 = FloatArray(512)
    private var asciiIdx = 0
    private var asciiHasCh2 = false

    @Synchronized
    fun reset() {
        binLen = 0
        asciiLineBuf.clear()
        asciiIdx = 0
        asciiHasCh2 = false
    }

    @Synchronized
    fun feed(data: ByteArray, length: Int = data.size) {
        if (length <= 0) return
        when (protocol) {
            Protocol.BINARY -> feedBinary(data, length)
            Protocol.ASCII -> feedAscii(data, length)
        }
    }

    private fun feedBinary(data: ByteArray, length: Int) {
        // Grow or reset if buffer overflows
        if (binLen + length > binBuf.size) {
            if (length >= binBuf.size) {
                binLen = 0
                return
            }
            // Drop oldest bytes to prevent OOM
            val keep = binBuf.size / 2
            System.arraycopy(binBuf, binLen - keep, binBuf, 0, keep)
            binLen = keep
        }
        System.arraycopy(data, 0, binBuf, binLen, length)
        binLen += length

        var offset = 0
        while (binLen - offset >= 10) {
            // Find sync header 0xAA 0x55
            if (binBuf[offset] != 0xAA.toByte() || binBuf[offset + 1] != 0x55.toByte()) {
                offset++
                continue
            }

            val flags = binBuf[offset + 2].toInt() and 0xFF
            val numChannels = if ((flags and 0x01) != 0) 2 else 1
            val sampleCount = ((binBuf[offset + 3].toInt() and 0xFF)
                    or ((binBuf[offset + 4].toInt() and 0xFF) shl 8))

            // Sanity-check sample count
            if (sampleCount < 16 || sampleCount > 8192) {
                offset += 2
                continue
            }

            val payloadBytes = sampleCount * numChannels * 2
            val totalFrameBytes = 9 + payloadBytes + 1

            // Wait for complete packet
            if (binLen - offset < totalFrameBytes) {
                break
            }

            // Verify XOR checksum (byte 2 through end of payload)
            var xor = 0
            val checksumIndex = offset + totalFrameBytes - 1
            for (i in (offset + 2) until checksumIndex) {
                xor = xor xor (binBuf[i].toInt() and 0xFF)
            }
            val expectedXor = binBuf[checksumIndex].toInt() and 0xFF
            val skipChecksum = (flags and 0x80) != 0

            if (!skipChecksum && xor != expectedXor) {
                // False sync or corrupted frame — slide past sync
                offset += 2
                continue
            }

            val sampleRateHz = ((binBuf[offset + 5].toInt() and 0xFF)
                    or ((binBuf[offset + 6].toInt() and 0xFF) shl 8)
                    or ((binBuf[offset + 7].toInt() and 0xFF) shl 16)
                    or ((binBuf[offset + 8].toInt() and 0xFF) shl 24))
                .coerceIn(100, 50_000_000)

            val scale = vRef / adcMax
            val ch1 = FloatArray(sampleCount)
            val ch2 = if (numChannels == 2) FloatArray(sampleCount) else null
            var p = offset + 9

            if (numChannels == 1) {
                for (i in 0 until sampleCount) {
                    val raw = (binBuf[p].toInt() and 0xFF) or ((binBuf[p + 1].toInt() and 0xFF) shl 8)
                    ch1[i] = (raw and 0x0FFF) * scale
                    p += 2
                }
            } else {
                for (i in 0 until sampleCount) {
                    val raw1 = (binBuf[p].toInt() and 0xFF) or ((binBuf[p + 1].toInt() and 0xFF) shl 8)
                    val raw2 = (binBuf[p + 2].toInt() and 0xFF) or ((binBuf[p + 3].toInt() and 0xFF) shl 8)
                    ch1[i] = (raw1 and 0x0FFF) * scale
                    ch2!![i] = (raw2 and 0x0FFF) * scale
                    p += 4
                }
            }

            onFrameReady(ScopeFrame(ch1, ch2, sampleRateHz))
            offset += totalFrameBytes
        }

        // Compact remaining partial frame to start of buffer
        if (offset > 0) {
            val remaining = binLen - offset
            if (remaining > 0) {
                System.arraycopy(binBuf, offset, binBuf, 0, remaining)
            }
            binLen = remaining
        }
    }

    private fun feedAscii(data: ByteArray, length: Int) {
        val targetSize = asciiFrameSize.coerceIn(64, asciiCh1.size)
        for (i in 0 until length) {
            val c = (data[i].toInt() and 0xFF).toChar()
            if (c == '\n' || c == '\r') {
                if (asciiLineBuf.isNotEmpty()) {
                    parseAsciiLine(asciiLineBuf.toString().trim(), targetSize)
                    asciiLineBuf.clear()
                }
            } else if (asciiLineBuf.length < 48) {
                asciiLineBuf.append(c)
            }
        }
    }

    private fun parseAsciiLine(line: String, targetSize: Int) {
        if (line.isEmpty()) return
        val parts = line.split(',', ';', ' ', '\t').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return

        val v1 = parseAsciiValue(parts[0]) ?: return
        asciiCh1[asciiIdx] = v1
        if (parts.size >= 2) {
            val v2 = parseAsciiValue(parts[1])
            if (v2 != null) {
                asciiCh2[asciiIdx] = v2
                asciiHasCh2 = true
            }
        }
        asciiIdx++

        if (asciiIdx >= targetSize) {
            val out1 = asciiCh1.copyOf(targetSize)
            val out2 = if (asciiHasCh2) asciiCh2.copyOf(targetSize) else null
            asciiIdx = 0
            onFrameReady(ScopeFrame(out1, out2, asciiSampleRateHz))
        }
    }

    private fun parseAsciiValue(token: String): Float? {
        val value = token.toFloatOrNull() ?: return null
        return if (token.contains('.') && value <= 10f) {
            value
        } else {
            (value / adcMax) * vRef
        }
    }
}
