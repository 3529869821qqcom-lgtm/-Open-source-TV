package com.video.myvideo

import android.content.Context
import android.util.Log

/**
 * 央视频（yangshipin）H.264 直播 TS 分片解密。
 *
 * 与 [CctvDecryptor] 的旧版 TEA 方案不同：央视频把算法放在 CMGPlayer.wasm 的字节码 VM 里，
 * 这里直接调用编进 App 的 libysp.so（wasm2c），逐个 NAL 原位解密。
 *
 * 处理流程：TS → 拼视频 ES → 切 NAL → 对 type 1/5 的 NAL 调 native 解密 → 原位写回。
 */
object YspDecryptor {

    private const val TS_PACKET = 188

    data class Result(val data: ByteArray, val slices: Int, val ok: Boolean)

    /** 本地代理会用 3 个线程并发下载分片，但 VM 内部游标是全局的，必须整段串行解密 */
    private val vmLock = Any()

    fun decryptSegment(ctx: Context, buf: ByteArray): Result = synchronized(vmLock) {
        decryptLocked(ctx, buf)
    }

    private fun decryptLocked(ctx: Context, buf: ByteArray): Result {
        if (!YangshipinNative.ensureInit(ctx)) return Result(buf, 0, false)
        val tStart = System.currentTimeMillis()

        val videoPid = parsePmtVideoPid(buf)
        val pid = if (videoPid > 0) videoPid else 0x100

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
        if (pieces.isEmpty()) return Result(buf, 0, false)

        val es = ByteArray(esLen)
        for (pc in pieces) System.arraycopy(buf, pc.tsStart, es, pc.esStart, pc.len)

        val nals = splitNals(es)
        var slices = 0
        var soOk = 0
        var soFail = 0
        var soLastRet = Int.MIN_VALUE
        var soLastLen = 0
        // 复用一个 NAL 缓冲区：每个分片 125 个 slice，逐片 copyOfRange 会产生大量垃圾触发 GC
        var scratch = ByteArray(0)
        for (n in nals) {
            val start = n[0]
            val end = n[1]
            if (end - start < 33) continue
            val ty = u8(es[start]) and 0x1f
            if (ty != 1 && ty != 5) continue

            // 实测：必须直接解密原始 NAL，去掉 00 00 03 再解会让整块宏块数据错位（灰屏）
            // 去掉尾部 00 00 填充（TS stuffing / trailing_zero_8bits），否则会被当成数据多解一块
            var e2 = end
            while (e2 - start > 2 && u8(es[e2 - 1]) == 0 && u8(es[e2 - 2]) == 0) e2--
            val len = e2 - start
            if (len > scratch.size) scratch = ByteArray(len)
            System.arraycopy(es, start, scratch, 0, len)
            val r = YangshipinNative.decryptNal(scratch, len)
            soLastRet = r
            soLastLen = len
            if (r < 0) { soFail++; continue }
            soOk++
            System.arraycopy(scratch, 0, es, start, len)
            slices++
        }
        val retTag = when {
            soLastRet < 0 -> "RET=失败"
            soLastRet == soLastLen -> "RET=OK"
            else -> "RET!=LEN"
        }
        val soInfo = "so=$soOk/$soFail(lastRet=$soLastRet,len=$soLastLen,$retTag)"
        Log.i("YSP_DIAG", "so层执行: $soInfo")

        for (pc in pieces) System.arraycopy(es, pc.esStart, buf, pc.tsStart, pc.len)

        Log.i("YSP_DIAG", "解密总耗时 ${System.currentTimeMillis() - tStart}ms slices=$slices ts=${buf.size}B")

        return Result(buf, slices, soOk > 0)
    }

    // ---------------- TS / NAL ----------------

    private class Piece(val esStart: Int, val len: Int, val tsStart: Int)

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

    private fun u8(v: Byte): Int = v.toInt() and 0xff
}
