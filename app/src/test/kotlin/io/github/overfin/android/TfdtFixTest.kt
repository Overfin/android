package io.github.overfin.android

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class TfdtFixTest {
    private fun box(type: String, vararg body: ByteArray): ByteArray {
        val payload = body.fold(ByteArray(0)) { a, b -> a + b }
        val size = 8 + payload.size
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
            type.toByteArray(Charsets.US_ASCII) + payload
    }

    private fun tfdt(version: Int, time: ByteArray) = box("tfdt", byteArrayOf(version.toByte(), 0, 0, 0), time)

    private val negative = byteArrayOf(-1, -1, -1, -1, -1, -1, -8, 0) // -2048
    private val positive = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0)

    private fun mended(moof: ByteArray): ByteArray = moof.copyOf().also { TfdtFix.mend(it, 8, it.size) }

    @Test
    fun negativeStartBecomesZero() {
        val moof = box("moof", box("mfhd", ByteArray(8)), box("traf", box("tfhd", ByteArray(8)), tfdt(1, negative)))
        val want = box("moof", box("mfhd", ByteArray(8)), box("traf", box("tfhd", ByteArray(8)), tfdt(1, ByteArray(8))))
        assertArrayEquals(want, mended(moof))
    }

    @Test
    fun otherTimesLeftAlone() {
        val ok = box("moof", box("traf", tfdt(1, positive)))
        assertArrayEquals(ok, mended(ok))
        // Version 0 is 32 bits, unsigned: nothing to mend.
        val v0 = box("moof", box("traf", tfdt(0, byteArrayOf(-1, -1, -8, 0))))
        assertArrayEquals(v0, mended(v0))
        // A broken box stops the walk.
        val broken = box("moof", byteArrayOf(0, 0, 0, 99) + "traf".toByteArray())
        assertArrayEquals(broken, mended(broken))
    }
}
