package com.gathin.tvhome.transfer

import java.nio.charset.StandardCharsets

/**
 * Zero-dependency ISO/IEC 18004 Byte-mode QR Code encoder (Versions 1..6, Error Correction Level M).
 * Supports payloads up to 106 UTF-8 bytes — ideal for LAN transfer URLs without pulling in ZXing.
 */
object QrMatrix {
    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val blocks: Int,
        val dataPerBlock: Int,
        val ecPerBlock: Int,
        val alignCenter: Int // -1 for Version 1 (no alignment pattern)
    ) {
        val totalDataCodewords: Int get() = blocks * dataPerBlock
        val maxBytePayload: Int get() = totalDataCodewords - 2
    }

    private val SPECS = arrayOf(
        VersionSpec(1, 21, 1, 16, 10, -1),
        VersionSpec(2, 25, 1, 28, 16, 18),
        VersionSpec(3, 29, 1, 44, 26, 22),
        VersionSpec(4, 33, 2, 32, 18, 26),
        VersionSpec(5, 37, 2, 43, 24, 30),
        VersionSpec(6, 41, 4, 27, 16, 34)
    )

    // GF(256) log/antilog tables for primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D).
    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var v = 1
        for (i in 0 until 255) {
            GF_EXP[i] = v
            GF_LOG[v] = i
            v = v shl 1
            if ((v and 0x100) != 0) v = v xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    class Matrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    fun encode(text: String): Matrix {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val spec = SPECS.firstOrNull { bytes.size <= it.maxBytePayload }
            ?: throw IllegalArgumentException("QR payload exceeds 106 bytes (${bytes.size})")

        val codewords = buildCodewords(bytes, spec)
        val size = spec.size
        val base = BooleanArray(size * size)
        val isFunc = BooleanArray(size * size)

        placeFunctionPatterns(size, spec.alignCenter, base, isFunc)
        placeDataBits(size, codewords, base, isFunc)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestGrid = base
        for (mask in 0 until 8) {
            val candidate = base.clone()
            applyMask(size, mask, candidate, isFunc)
            placeFormatInfo(size, mask, candidate)
            val penalty = scorePenalty(size, candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestGrid = candidate
            }
        }
        placeFormatInfo(size, bestMask, bestGrid)
        return Matrix(size, bestGrid)
    }

    private fun buildCodewords(payload: ByteArray, spec: VersionSpec): ByteArray {
        val totalData = spec.totalDataCodewords
        val bits = BooleanArray(totalData * 8)
        var pos = 0
        fun push(value: Int, width: Int) {
            for (i in width - 1 downTo 0) bits[pos++] = ((value ushr i) and 1) != 0
        }
        push(0b0100, 4) // Byte mode
        push(payload.size, 8)
        for (b in payload) push(b.toInt() and 0xFF, 8)
        val term = minOf(4, bits.size - pos)
        pos += term
        val rem = pos % 8
        if (rem != 0) pos += (8 - rem)

        val dataBytes = ByteArray(totalData)
        for (i in 0 until pos / 8) {
            var v = 0
            for (b in 0 until 8) if (bits[i * 8 + b]) v = v or (1 shl (7 - b))
            dataBytes[i] = v.toByte()
        }
        var padIdx = pos / 8
        var padByte = 0xEC
        while (padIdx < totalData) {
            dataBytes[padIdx++] = padByte.toByte()
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }

        val gen = rsGenerator(spec.ecPerBlock)
        val dataBlocks = Array(spec.blocks) { b ->
            dataBytes.copyOfRange(b * spec.dataPerBlock, (b + 1) * spec.dataPerBlock)
        }
        val ecBlocks = Array(spec.blocks) { b -> rsRemainder(dataBlocks[b], gen) }

        val out = ByteArray(spec.blocks * (spec.dataPerBlock + spec.ecPerBlock))
        var o = 0
        for (i in 0 until spec.dataPerBlock) {
            for (b in 0 until spec.blocks) out[o++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.blocks) out[o++] = ecBlocks[b][i]
        }
        return out
    }

    internal fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val root = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    internal fun rsRemainder(data: ByteArray, gen: IntArray): ByteArray {
        val deg = gen.size - 1
        val rem = IntArray(deg)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, deg - 1)
            rem[deg - 1] = 0
            if (factor != 0) {
                for (j in 0 until deg) rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return ByteArray(deg) { rem[it].toByte() }
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

    private fun placeFunctionPatterns(size: Int, alignCenter: Int, grid: BooleanArray, isFunc: BooleanArray) {
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                grid[y * size + x] = dark
                isFunc[y * size + x] = true
            }
        }
        // 3 Finder patterns + 1-module white separators
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunc(cx + dx, cy + dy, d != 2 && d != 4)
                }
            }
        }
        finder(3, 3)
        finder(size - 4, 3)
        finder(3, size - 4)

        // Timing patterns
        for (i in 8 until size - 8) {
            setFunc(i, 6, i % 2 == 0)
            setFunc(6, i, i % 2 == 0)
        }

        // Alignment pattern (Versions 2..6 have a single alignment center at (alignCenter, alignCenter))
        if (alignCenter > 0) {
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunc(alignCenter + dx, alignCenter + dy, d != 1)
                }
            }
        }

        // Reserve format info strips + fixed dark module
        for (i in 0..8) {
            if (i != 6) { setFunc(i, 8, false); setFunc(8, i, false) }
        }
        for (i in 0 until 8) setFunc(size - 1 - i, 8, false)
        for (i in 0 until 7) setFunc(8, size - 1 - i, false)
        setFunc(8, size - 8, true) // ISO/IEC 18004 fixed dark module
    }

    private fun placeDataBits(size: Int, codewords: ByteArray, grid: BooleanArray, isFunc: BooleanArray) {
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var upward = true
        var col = size - 1
        while (col > 0) {
            if (col == 6) col-- // Skip vertical timing column
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val x = col - dx
                    val idx = y * size + x
                    if (!isFunc[idx]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else false
                        grid[idx] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            col -= 2
        }
    }

    private fun applyMask(size: Int, mask: Int, grid: BooleanArray, isFunc: BooleanArray) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (isFunc[idx]) continue
                val invert = when (mask) {
                    0 -> (y + x) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (y + x) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> (y * x) % 2 + (y * x) % 3 == 0
                    6 -> (((y * x) % 2) + ((y * x) % 3)) % 2 == 0
                    else -> (((y + x) % 2) + ((y * x) % 3)) % 2 == 0
                }
                if (invert) grid[idx] = !grid[idx]
            }
        }
    }

    /** Computes 15-bit ISO/IEC 18004 format information for EC Level M (`00`) and mask `0..7`. */
    internal fun formatInfoBits(mask: Int): Int {
        val data = mask and 0x7 // EC Level M = 00 -> (00 << 3) | mask
        var rem = data shl 10
        for (i in 4 downTo 0) {
            if ((rem and (1 shl (i + 10))) != 0) rem = rem xor (0x537 shl i)
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun placeFormatInfo(size: Int, mask: Int, grid: BooleanArray) {
        val bits = formatInfoBits(mask)
        fun bit(pos: Int) = ((bits ushr pos) and 1) != 0
        // Copy 1: around top-left finder (bits 14..7 horizontal, 6..0 vertical)
        val topLeftCols = intArrayOf(0, 1, 2, 3, 4, 5, 7, 8)
        for (i in 0 until 8) grid[8 * size + topLeftCols[i]] = bit(14 - i)
        val topLeftRows = intArrayOf(7, 5, 4, 3, 2, 1, 0)
        for (i in 0 until 7) grid[topLeftRows[i] * size + 8] = bit(6 - i)
        // Copy 2: bottom-left vertical (bits 14..8) + top-right horizontal (bits 7..0)
        for (i in 0 until 7) grid[(size - 1 - i) * size + 8] = bit(14 - i)
        for (i in 0 until 8) grid[8 * size + (size - 8 + i)] = bit(7 - i)
    }

    private fun scorePenalty(size: Int, grid: BooleanArray): Int {
        var score = 0
        // N1: runs of >= 5 same-colored modules in rows and columns
        for (y in 0 until size) {
            var run = 1
            for (x in 1 until size) {
                if (grid[y * size + x] == grid[y * size + x - 1]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score += 1
                } else run = 1
            }
        }
        for (x in 0 until size) {
            var run = 1
            for (y in 1 until size) {
                if (grid[y * size + x] == grid[(y - 1) * size + x]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score += 1
                } else run = 1
            }
        }
        // N2: 2x2 same-colored blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = grid[y * size + x]
                if (c == grid[y * size + x + 1] && c == grid[(y + 1) * size + x] && c == grid[(y + 1) * size + x + 1]) {
                    score += 3
                }
            }
        }
        // N4: dark/light ratio balance
        var dark = 0
        for (b in grid) if (b) dark++
        val pct = dark * 100 / grid.size
        score += (kotlin.math.abs(pct - 50) / 5) * 10
        return score
    }
}
