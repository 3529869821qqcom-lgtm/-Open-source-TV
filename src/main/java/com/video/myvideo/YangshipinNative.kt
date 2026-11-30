package com.video.myvideo

import android.content.Context
import android.util.Log

/**
 * 央视频 CMGPlayer 解密 wasm 的 JNI 封装。
 *
 * 算法本体是 wasm 里的字节码虚拟机，wasm2c 已编译成 libysp.so；
 * 这里只负责加载三个内存 blob 并调用解密导出函数。
 */
object YangshipinNative {

    private const val TAG = "YSP_NATIVE"

    @Volatile
    private var ready = false

    @Volatile
    private var tried = false

    @Synchronized
    fun ensureInit(ctx: Context): Boolean {
        if (ready) return true
        if (tried) return false
        tried = true
        return try {
            System.loadLibrary("ysp")
            val a = ctx.applicationContext.assets
            val stat = a.open("ysp/static.bin").use { it.readBytes() }
            val vm = a.open("ysp/vmblob.bin").use { it.readBytes() }
            val init = a.open("ysp/init.bin").use { it.readBytes() }
            val r = nativeInit(stat, vm, init)
            ready = r == 0
            Log.i(TAG, "nativeInit=$r ready=$ready")
            if (ready) selftest(ctx)
            ready
        } catch (t: Throwable) {
            Log.e(TAG, "初始化失败: ${t.javaClass.simpleName}: ${t.message}", t)
            false
        }
    }

    /** 原地解密一个 NAL，返回 VM 返回值（<0 表示失败） */
    fun decryptNal(nal: ByteArray): Int = nativeDecrypt(nal, nal.size)

    /** 只解密 nal 的前 len 字节（不额外分配数组，配合复用缓冲区减少 GC） */
    fun decryptNal(nal: ByteArray, len: Int): Int = nativeDecrypt(nal, len)

    /**
     * 用一段固定的加密 NAL 自检：解密后 offset 32 起应为 c0 c4 cd ea 30 da 6e 08。
     * 这段样本是浏览器里实际喂给 jsdecLive8 的数据，与官方播放逐字节一致。
     */
    private fun selftest(ctx: Context) {
        try {
            val pre = ctx.applicationContext.assets.open("ysp/selftest.bin").use { it.readBytes() }
            val buf = pre.copyOf()
            val ret = nativeDecrypt(buf, buf.size)
            val got = buf.copyOfRange(32, 40)
            val expect = byteArrayOf(
                0xc0.toByte(), 0xc4.toByte(), 0xcd.toByte(), 0xea.toByte(),
                0x30, 0xda.toByte(), 0x6e, 0x08
            )
            val ok = got.contentEquals(expect)
            // 自检会推进 VM 内部游标，必须重建实例，否则第一个 IDR 只有一半数据被解密（灰屏）
            val reset = nativeReset()
            Log.i(TAG, "自检 ret=$ret ${if (ok) "PASS" else "FAIL"} got=${hex(got)} expect=${hex(expect)} 重置=$reset")
        } catch (t: Throwable) {
            Log.e(TAG, "自检异常: ${t.message}", t)
        }
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (v in b) sb.append(String.format("%02x", v.toInt() and 0xff))
        return sb.toString()
    }

    private external fun nativeInit(stat: ByteArray, vm: ByteArray, init: ByteArray): Int
    private external fun nativeReset(): Int
    private external fun nativeDecrypt(nal: ByteArray, len: Int): Int
}
