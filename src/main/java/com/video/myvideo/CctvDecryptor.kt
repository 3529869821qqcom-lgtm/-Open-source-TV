package com.video.myvideo

/**
 * CCTV 直播 TS 分片解密（mode 1）。
 *
 * 与网络上流传的还原方案一致：
 *  - 只处理 nal_unit_type = 1/5、长度 > 128 的 NAL；
 *  - 先去一层外层防竞争字节（00 00 03 xx → 00 00，只去一次，不循环）；
 *  - 密钥直接取 NAL[16:32]（该区域不参与加密）；
 *  - 从 NAL 偏移 32 开始，每 80 字节用 TEA 解 8 字节，直到末尾；
 *  - 解密后在原 TS 包内原位写回，剩余部分补 0（长度不变，PTS/PCR/音频都不动）。
 *
 * 判断依据：SPS 的第 3 个字节低 2 位 == 1 表示 mode 1；否则整片原样透传。
 */
object CctvDecryptor {

    private const val TS_PACKET = 188
    private val DELTA = 0x9e3779b9.toInt()
    private val START_SUM = 0xe3779b90.toInt()

    data class Result(val data: ByteArray, val mode: String, val slices: Int)

    /** 解密一个 TS 分片。返回的数组可能与入参是同一个对象（原位改写）。 */
    fun decryptSegment(buf: ByteArray): Result {
        val videoPid = parsePmtVideoPid(buf)
        val pid = if (videoPid > 0) videoPid else 0x100

        // 1) 把视频 PID 的 PES 负载按 TS 顺序拼成一段 ES
        val pieces = ArrayList<Piece>(buf.size / TS_PACKET)
        var esLen = 0
        var p = 0
        while (p + TS_PACKET <= buf.size) {
            if (u8(buf[p]) != 0x47) { p += TS_PACKET; continue }
            val pid2 = ((u8(buf[p + 1]) and 0x1f) shl 8) or u8(buf[p + 2])
            if (pid2 != pid) { p += TS_PACKET; continue }
            val pusi = (u8(buf[p + 1]) and 0x40) != 0
            val afc = (u8(buf[p + 3]) ushr 4) and 3
            if (afc == 0 || afc == 2) { p += TS_PACKET; continue }
            var off = p + 4
            if (afc == 3) off += 1 + u8(buf[p + 4])
            if (off >= p + TS_PACKET) { p += TS_PACKET; continue }
            if (pusi) {
                if (!(u8(buf[off]) == 0 && u8(buf[off + 1]) == 0 && u8(buf[off + 2]) == 1)) {
                    p += TS_PACKET; continue
                }
                val hl = 9 + u8(buf[off + 8])
                if (off + hl > p + TS_PACKET) { p += TS_PACKET; continue }
                off += hl
            }
            val len = p + TS_PACKET - off
            pieces.add(Piece(esLen, len, off))
            esLen += len
            p += TS_PACKET
        }
        if (pieces.isEmpty()) return Result(buf, "no-video", 0)

        val es = ByteArray(esLen)
        for (pc in pieces) System.arraycopy(buf, pc.tsStart, es, pc.esStart, pc.len)

        // 2) 切 NAL，用 SPS 判断加密模式
        val nals = splitNals(es)
        var mode = 0
        for (n in nals) {
            if ((u8(es[n[0]]) and 0x1f) == 7 && n[1] - n[0] > 4) {
                mode = u8(es[n[0] + 2]) and 3
                break
            }
        }
        if (mode != 1) return Result(buf, "plain(mode=$mode)", 0)

        // 3) 逐片解密
        var slices = 0
        for (n in nals) {
            val start = n[0]
            var end = n[1]
            val ty = u8(es[start]) and 0x1f
            if (ty != 1 && ty != 5) continue
            while (end - start > 2 && u8(es[end - 1]) == 0 && u8(es[end - 2]) == 0) end--
            if (end - start < 129) continue

            val d = removeOuterEscape(es, start, end)
            if (d.size < 32) continue
            val key = intArrayOf(le32(d, 16), le32(d, 20), le32(d, 24), le32(d, 28))
            var off = 32
            while (off + 8 <= d.size) {
                tea16Decrypt(d, off, key)
                off += 80
            }
            System.arraycopy(d, 0, es, start, d.size)
            if (d.size < end - start) java.util.Arrays.fill(es, start + d.size, end, 0.toByte())
            slices++
        }

        // 4) 原位写回 TS
        for (pc in pieces) System.arraycopy(es, pc.esStart, buf, pc.tsStart, pc.len)
        return Result(buf, "decrypted", slices)
    }

    // ---------------- TS / NAL ----------------

    private class Piece(val esStart: Int, val len: Int, val tsStart: Int)

    /** 从 PAT/PMT 里取视频 PID（stream_type = 0x1B H.264） */
    private fun parsePmtVideoPid(buf: ByteArray): Int {
        var pmtPid = -1
        var videoPid = -1
        var p = 0
        while (p + TS_PACKET <= buf.size) {
            if (u8(buf[p]) != 0x47) { p += TS_PACKET; continue }
            val pid = ((u8(buf[p + 1]) and 0x1f) shl 8) or u8(buf[p + 2])
            val pusi = (u8(buf[p + 1]) and 0x40) != 0
            if (!pusi) { p += TS_PACKET; continue }
            val afc = (u8(buf[p + 3]) ushr 4) and 3
            if (afc == 0 || afc == 2) { p += TS_PACKET; continue }
            var off = p + 4
            if (afc == 3) off += 1 + u8(buf[p + 4])
            if (off >= p + TS_PACKET) { p += TS_PACKET; continue }
            if (u8(buf[off]) != 0x00) { p += TS_PACKET; continue }
            val sec = off + 1 + u8(buf[off])

            if (pid == 0 && pmtPid < 0) {
                val len = ((u8(buf[sec + 1]) and 0x0f) shl 8) or u8(buf[sec + 2])
                var i = sec + 8
                val end = sec + 3 + len - 4
                while (i < end) {
                    val prog = (u8(buf[i]) shl 8) or u8(buf[i + 1])
                    val ppid = ((u8(buf[i + 2]) and 0x1f) shl 8) or u8(buf[i + 3])
                    if (prog != 0) { pmtPid = ppid; break }
                    i += 4
                }
            } else if (pid == pmtPid && videoPid < 0) {
                val len = ((u8(buf[sec + 1]) and 0x0f) shl 8) or u8(buf[sec + 2])
                var i = sec + 12 + (((u8(buf[sec + 10]) and 0x0f) shl 8) or u8(buf[sec + 11]))
                val end = sec + 3 + len - 4
                while (i + 5 <= end) {
                    val st = u8(buf[i])
                    val epid = ((u8(buf[i + 1]) and 0x1f) shl 8) or u8(buf[i + 2])
                    val esl = ((u8(buf[i + 3]) and 0x0f) shl 8) or u8(buf[i + 4])
                    if (st == 0x1b) { videoPid = epid; break }
                    i += 5 + esl
                }
            }
            if (pmtPid >= 0 && videoPid >= 0) break
            p += TS_PACKET
        }
        return videoPid
    }

    /** 返回每个 NAL 的 [start, end)，start 指向 NAL 头（跳过起始码） */
    private fun splitNals(es: ByteArray): ArrayList<IntArray> {
        val out = ArrayList<IntArray>()
        var i = 0
        while (i + 3 < es.size) {
            val zero1 = u8(es[i]) == 0 && u8(es[i + 1]) == 0
            val sc3 = zero1 && u8(es[i + 2]) == 1
            val sc4 = zero1 && u8(es[i + 2]) == 0 && u8(es[i + 3]) == 1
            if (sc3 || sc4) {
                val start = i + if (sc3) 3 else 4
                var j = start
                while (j + 2 < es.size) {
                    if (u8(es[j]) == 0 && u8(es[j + 1]) == 0 &&
                        (u8(es[j + 2]) == 1 ||
                            (u8(es[j + 2]) == 0 && j + 3 < es.size && u8(es[j + 3]) == 1))
                    ) break
                    j++
                }
                out.add(intArrayOf(start, j))
                i = j
            } else {
                i++
            }
        }
        return out
    }

    /** 去掉一层外层防竞争字节：00 00 03 (00..03) → 00 00，只过一遍 */
    private fun removeOuterEscape(src: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(to - from)
        var n = 0
        var i = from
        while (i < to) {
            if (i - from >= 2 && u8(src[i]) == 3 && u8(src[i - 1]) == 0 && u8(src[i - 2]) == 0 &&
                i + 1 < to && u8(src[i + 1]) <= 3
            ) {
                i++
                continue
            }
            out[n++] = src[i]
            i++
        }
        return if (n == out.size) out else out.copyOf(n)
    }

    // ---------------- TEA ----------------

    private fun tea16Decrypt(b: ByteArray, off: Int, key: IntArray) {
        var l = le32(b, off)
        var r = le32(b, off + 4)
        var sum = START_SUM
        var i = 0
        while (i < 16) {
            r -= (((l shl 4) + key[2]) xor (l + sum) xor ((l ushr 5) + key[3]))
            l -= (((r shl 4) + key[0]) xor (r + sum) xor ((r ushr 5) + key[1]))
            sum -= DELTA
            i++
        }
        putLe32(b, off, l)
        putLe32(b, off + 4, r)
    }

    private fun u8(v: Byte): Int = v.toInt() and 0xff

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or
            ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or
            ((b[o + 3].toInt() and 0xff) shl 24)

    private fun putLe32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
        b[o + 2] = ((v ushr 16) and 0xff).toByte()
        b[o + 3] = ((v ushr 24) and 0xff).toByte()
    }
}
