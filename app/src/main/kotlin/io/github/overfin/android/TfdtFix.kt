package io.github.overfin.android

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.EOFException

// A conversion's segments (fragmented MP4, made by Jellyfin's ffmpeg)
// can start a little before zero: the first fragment's decode time (tfdt,
// version 1) is then negative in a field that can't be, which Media3
// refuses ("Top bit not zero"; browsers let it pass). Each segment's moof
// boxes are read whole (they're small) and such a time is made zero; the
// rest passes as it comes. Files and TS segments are left alone.
@OptIn(UnstableApi::class)
class TfdtFix(private val upstream: DataSource) : DataSource {
    private var active = false

    // Bytes ready to give (a box's header, or a whole moof), and how much
    // of the current box's payload still passes straight through.
    private var pending = ByteArray(0)
    private var pendingAt = 0
    private var passing = 0L
    private var ended = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val length = upstream.open(dataSpec)
        active = dataSpec.position == 0L && (dataSpec.uri.path ?: "").endsWith(".mp4")
        pending = ByteArray(0)
        pendingAt = 0
        passing = 0
        ended = false
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!active) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        while (true) {
            if (pendingAt < pending.size) {
                val n = minOf(length, pending.size - pendingAt)
                System.arraycopy(pending, pendingAt, buffer, offset, n)
                pendingAt += n
                return n
            }
            if (passing != 0L) {
                val want = if (passing < 0) length else minOf(length.toLong(), passing).toInt()
                val n = upstream.read(buffer, offset, want)
                if (n == C.RESULT_END_OF_INPUT) return n
                if (passing > 0) passing -= n
                return n
            }
            if (ended || !nextBox()) return C.RESULT_END_OF_INPUT
        }
    }

    // nextBox reads the next top-level box's header: a moof is read whole
    // and mended, anything else passes. False at the end of the segment.
    private fun nextBox(): Boolean {
        val header = ByteArray(8)
        val got = readFully(header, 0, 8, atBoundary = true)
        if (got == 0) {
            ended = true
            return false
        }
        var size = u32(header, 0)
        val type = String(header, 4, 4, Charsets.US_ASCII)
        var head = header
        if (size == 1L) {
            val large = ByteArray(8)
            readFully(large, 0, 8, atBoundary = false)
            size = u64(large, 0)
            head = header + large
        }
        val body = if (size == 0L) -1L else size - head.size
        if (type == "moof" && body in 0..MAX_MOOF) {
            val moof = ByteArray(body.toInt())
            readFully(moof, 0, moof.size, atBoundary = false)
            mend(moof, 0, moof.size)
            pending = head + moof
        } else {
            pending = head
            passing = body
        }
        pendingAt = 0
        return true
    }

    // readFully reads n bytes; at a box boundary, nothing at all is the
    // segment's end (0), anything less than n a broken segment.
    private fun readFully(b: ByteArray, off: Int, n: Int, atBoundary: Boolean): Int {
        var done = 0
        while (done < n) {
            val r = upstream.read(b, off + done, n - done)
            if (r == C.RESULT_END_OF_INPUT) {
                if (done == 0 && atBoundary) return 0
                throw EOFException("segment ended inside a box")
            }
            done += r
        }
        return done
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = TfdtFix(upstream.createDataSource())
    }

    companion object {
    // mend walks boxes inside a container (moof, traf) and makes a
        // negative version-1 tfdt zero.
            fun mend(b: ByteArray, from: Int, to: Int) {
            var at = from
            while (at + 8 <= to) {
                val size = u32(b, at).toInt()
                if (size < 8 || at + size > to) return
                when (String(b, at + 4, 4, Charsets.US_ASCII)) {
                    "traf" -> mend(b, at + 8, at + size)
                    "tfdt" -> if (size >= 20 && b[at + 8].toInt() == 1 && b[at + 12] < 0) {
                        for (i in at + 12 until at + 20) b[i] = 0
                    }
                }
                at += size
            }
        }

        // A moof larger than this isn't read whole (it passes as it is).
        private const val MAX_MOOF = 4L shl 20

        fun u32(b: ByteArray, at: Int): Long =
            ((b[at].toLong() and 0xFF) shl 24) or ((b[at + 1].toLong() and 0xFF) shl 16) or
                ((b[at + 2].toLong() and 0xFF) shl 8) or (b[at + 3].toLong() and 0xFF)

        fun u64(b: ByteArray, at: Int): Long = (u32(b, at) shl 32) or u32(b, at + 4)
    }
}
