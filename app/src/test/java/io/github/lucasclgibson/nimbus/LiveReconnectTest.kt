package io.github.lucasclgibson.nimbus

import io.github.lucasclgibson.nimbus.core.HttpStatusException
import io.github.lucasclgibson.nimbus.player.LiveRecording
import io.github.lucasclgibson.nimbus.player.RingStore
import io.github.lucasclgibson.nimbus.player.Ts
import io.github.lucasclgibson.nimbus.player.TsKeyframes
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream

/**
 * Live TV: a reconnect that sends again what's already recorded (a provider's start-up burst, or one whose
 * source has stalled and repeats the same stretch) must not be played twice.
 */
class LiveReconnectTest {
    private fun ts(name: String): ByteArray = javaClass.getResourceAsStream("/ts/$name")!!.readBytes()

    private val clean = ts("clean.ts")
    private val restamped = ts("spliced.ts").copyOfRange(clean.size, 2 * clean.size)

    private class ArrayRing(override val capacity: Long) : RingStore {
        private val data = ByteArray(capacity.toInt())
        override fun write(pos: Long, b: ByteArray, off: Int, len: Int) = System.arraycopy(b, off, data, pos.toInt(), len)
        override fun read(pos: Long, b: ByteArray, off: Int, len: Int) = System.arraycopy(data, pos.toInt(), b, off, len)
        override fun close() = Unit
    }

    /** Delivers [bytes] up to [dropAt], then fails like a reset connection (or ends cleanly if [dropAt] is null). */
    private class Feed(private val bytes: ByteArray, private val dropAt: Int?) : InputStream() {
        private var pos = 0
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val stop = dropAt ?: bytes.size
            if (pos >= stop) {
                if (dropAt != null) throw IOException("connection reset")
                return -1
            }
            val n = minOf(len, stop - pos, 7_000)
            System.arraycopy(bytes, pos, b, off, n)
            pos += n
            return n
        }
    }

    /** Records a live channel whose connections serve [responses] in turn, then refuse (404) so it stops. */
    private fun live(carried: Map<Int, Long> = emptyMap(), vararg responses: () -> InputStream): LiveRecording {
        var served = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val base = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            if (served >= responses.size) {
                served++
                return@addInterceptor base.code(404).message("Not Found").body("".toResponseBody()).build()
            }
            val feed = responses[served++]()
            base.code(200).message("OK")
                .body(object : ResponseBody() {
                    private val src = feed.source().buffer()
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long = -1
                    override fun source(): BufferedSource = src
                })
                .build()
        }.build()
        val rec = LiveRecording(ArrayRing(8L shl 20), http, "http://live.test/1.ts", "test", "", carriedClock = carried)
        rec.start()
        val until = System.currentTimeMillis() + 20_000
        while (!rec.finished && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue("recording finished", rec.finished)
        assertEquals(responses.size + 1, served)
        return rec
    }

    private fun bytesOf(rec: LiveRecording): ByteArray {
        val out = ByteArray(rec.written.toInt())
        var pos = 0
        while (pos < out.size) pos += rec.read(pos.toLong(), out, pos, out.size - pos)
        return out
    }

    private fun videoPid(b: ByteArray): Int {
        val k = TsKeyframes()
        var p = 0
        while (k.videoPid < 0 && p + Ts.PACKET <= b.size) {
            k.feed(b, p, p.toLong())
            p += Ts.PACKET
        }
        return k.videoPid
    }

    /** Video timestamps in [b] from [from] to [to]. */
    private fun videoTimestamps(b: ByteArray, from: Int, to: Int, pid: Int): List<Long> {
        val out = ArrayList<Long>()
        var p = from
        while (p + Ts.PACKET <= to) {
            val t = Ts.pesTimestamp(b, p)
            if (t >= 0 && Ts.pid(b, p) == pid) out += t
            p += Ts.PACKET
        }
        return out
    }

    /** Is the access unit starting at [at] a start point (judged with the stream map from [b]'s start)? */
    private fun isKeyframe(b: ByteArray, at: Int): Boolean {
        val k = TsKeyframes()
        var p = 0
        while (p + Ts.PACKET <= minOf(b.size, 64 * Ts.PACKET)) {
            k.feed(b, p, -1) // the stream map
            p += Ts.PACKET
        }
        p = at
        var verdict = TsKeyframes.NONE
        while (verdict == TsKeyframes.NONE && p + Ts.PACKET <= b.size) {
            verdict = k.feed(b, p, p.toLong())
            p += Ts.PACKET
        }
        return verdict == TsKeyframes.KEY && k.decidedOffset == at.toLong()
    }

    @Test
    fun reconnectThatSendsAgainWhatWeHaveIsSkippedToTheNextKeyframe() {
        val rec = live(responses = *arrayOf({ Feed(clean, dropAt = 150_001) }, { Feed(clean, dropAt = null) }))
        assertEquals(1, rec.repeatsTrimmed)
        val data = bytesOf(rec)
        val segs = rec.segmentList()
        assertEquals(2, segs.size)
        val second = segs[1].offset.toInt()
        val pid = videoPid(clean)
        // The second part starts on a complete picture, newer than anything in the first part.
        assertTrue("video starts at $second", Ts.startsVideo(data, second))
        assertTrue("keyframe at $second", isKeyframe(data, second))
        val before = videoTimestamps(data, 0, second, pid)
        val after = videoTimestamps(data, second, data.size, pid)
        val newest = before.maxWith { a, b -> Ts.delta(a, b).sign() }
        assertTrue("nothing shown twice", after.all { Ts.delta(it, newest) > 0 })
        // No more than one programme's worth: nothing repeated.
        assertTrue("written ${data.size} vs ${clean.size}", data.size <= clean.size)
        assertTrue("written ${data.size} vs ${clean.size}", data.size > clean.size - 120_000)
        // Rewinding/joining at the second part's start lands on its keyframe.
        assertEquals(segs[1].offset, rec.entryPoint(segs[1].offset))
    }

    @Test
    fun reconnectWithOnlyNewProgrammeKeepsEverything() {
        val cut = (clean.size / Ts.PACKET / 2) * Ts.PACKET
        val first = clean.copyOfRange(0, cut)
        val rest = clean.copyOfRange(cut, clean.size)
        val rec = live(responses = *arrayOf({ Feed(first, dropAt = null) }, { Feed(rest, dropAt = null) }))
        assertEquals(0, rec.repeatsTrimmed)
        assertArrayEquals(clean, bytesOf(rec))
    }

    @Test
    fun reconnectWithAnotherClockKeepsEverything() {
        val pid = videoPid(clean)
        val gap = Ts.delta(videoTimestamps(restamped, 0, restamped.size, pid).first(), videoTimestamps(clean, 0, clean.size, pid).last())
        assertTrue("fixture: clocks ${gap / 90} ms apart", gap > 0 || gap < -60_000L * 90)
        val rec = live(responses = *arrayOf({ Feed(clean, dropAt = 150_001) }, { Feed(restamped, dropAt = null) }))
        assertEquals(0, rec.repeatsTrimmed)
        val segs = rec.segmentList()
        assertEquals(2, segs.size)
        assertEquals(restamped.size.toLong(), rec.written - segs[1].offset)
    }

    @Test
    fun aRestartedRecordingSkipsWhatTheLastOneShowed() {
        val old = live(responses = *arrayOf({ Feed(clean, dropAt = 150_001) }))
        val rec = live(old.seenClock(), { Feed(clean, dropAt = null) })
        assertEquals(1, rec.repeatsTrimmed)
        val data = bytesOf(rec)
        assertEquals(1, rec.segmentList().size)
        assertTrue("keyframe first", isKeyframe(data, 0))
        val pid = videoPid(clean)
        val newest = videoTimestamps(bytesOf(old), 0, old.written.toInt(), pid).maxWith { a, b -> Ts.delta(a, b).sign() }
        assertTrue(videoTimestamps(data, 0, data.size, pid).all { Ts.delta(it, newest) > 0 })
    }

    @Test
    fun aStoppedRecordingSaysWhy() {
        val rec = live(responses = *arrayOf({ Feed(clean, dropAt = null) }))
        try {
            rec.read(rec.written, ByteArray(Ts.PACKET), 0, Ts.PACKET)
            fail("expected the recording's error")
        } catch (e: LiveRecording.StoppedException) {
            assertEquals(404, (e.cause as HttpStatusException).code)
        }
    }

    private fun Long.sign(): Int = if (this > 0) 1 else if (this < 0) -1 else 0
}
