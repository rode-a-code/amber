package app.amethyst.core.audio

import kotlin.random.Random

/**
 * An Ogg Opus stream written as its packets are made (RFC 7845), for a recording that goes to
 * the server while it is recorded: the identification header ([opusHead], as the encoder gives
 * it) as the first page, the tags as the second, then the audio in pages of about
 * [packetsPerPage] packets - ten, 200 ms - each handed to [page] as it is finished, so the
 * bytes are on their way while the user speaks. [finish] ends the stream.
 *
 * A page's granule position counts the stream's samples at 48 kHz from the header's pre-skip
 * on, up to the end of its last packet; the decoder trims by it. Every page carries its CRC:
 * the Ogg CRC-32, polynomial 0x04c11db7 unreflected with no initial value - the same bytes a
 * reference encoder writes for the same packets ([buildPage]).
 */
class OggOpusWriter(
    private val opusHead: ByteArray,
    private val page: (ByteArray) -> Unit,
    private val packetsPerPage: Int = PACKETS_PER_PAGE,
    private val serial: Int = Random.nextInt(),
) {
    /** The samples at [SAMPLE_RATE] the header skips at the start of the stream: where its granule count begins. */
    private val preskip = preskipOf(opusHead)

    init {
        require(opusHead.size >= OPUS_HEAD_BYTES && opusHead.hasAt(0, OPUS_HEAD)) { "not an Opus identification header" }
        page(buildPage(listOf(opusHead), granule = 0, bos = true, eos = false, serial = serial, sequence = 0))
        page(buildPage(listOf(tags()), granule = 0, bos = false, eos = false, serial = serial, sequence = 1))
    }

    private var sequence = 2
    private var packets = 0L
    private val pending = ArrayList<ByteArray>()
    private var pendingSegments = 0
    private var finished = false

    /** One encoded packet of [SAMPLES_PER_PACKET] samples (20 ms), in order. Nothing once [finish] ran. */
    @Synchronized
    fun packet(packet: ByteArray) {
        if (finished) return
        val segments = lacing(packet.size).size
        if (pending.isNotEmpty() && (pending.size >= packetsPerPage || pendingSegments + segments > MAX_SEGMENTS)) flush(eos = false)
        pending += packet
        pendingSegments += segments
        packets++
    }

    /** The stream ends: the packets still waiting go out as its last page, marked EOS. Idempotent. */
    @Synchronized
    fun finish() {
        if (finished) return
        flush(eos = true)
        finished = true
    }

    private fun flush(eos: Boolean) {
        page(buildPage(pending, granule = preskip + packets * SAMPLES_PER_PACKET, bos = false, eos = eos, serial = serial, sequence = sequence++))
        pending.clear()
        pendingSegments = 0
    }

    companion object {
        /** Opus streams are counted at 48 kHz whatever was recorded: [SAMPLES_PER_PACKET] a packet, 20 ms. */
        const val SAMPLE_RATE = 48_000
        const val SAMPLES_PER_PACKET = 960L

        /** Packets to a page: 200 ms, about 600 bytes at 24 kbit/s. */
        const val PACKETS_PER_PAGE = 10

        /** An Ogg page's segment table has 255 entries at most. */
        const val MAX_SEGMENTS = 255

        /** What the tags page names as the encoder's maker. */
        const val VENDOR = "sayEmber"

        private const val POLY = 0x04c11db7
        private const val OGG_MAGIC = "OggS"
        private const val OPUS_HEAD = "OpusHead"
        private const val OPUS_TAGS = "OpusTags"

        /** An identification header is 19 bytes at the least: the signature, the version, the channels, the pre-skip, the rates and the gain. */
        private const val OPUS_HEAD_BYTES = 19

        /**
         * The lacing values of a packet of [size] bytes: 255 for every full segment, the rest -
         * and a 0 after an exact multiple of 255, which would else read as "to be continued".
         */
        fun lacing(size: Int): IntArray {
            val full = size / 255
            return IntArray(full + 1) { if (it < full) 255 else size - full * 255 }
        }

        /**
         * One Ogg page: its 27-byte header, the lacing values of [packets] (at most
         * [MAX_SEGMENTS]), the packets, and the CRC over all of it. [granule] in samples at
         * [SAMPLE_RATE]; [bos] for the stream's first page, [eos] for its last.
         */
        internal fun buildPage(packets: List<ByteArray>, granule: Long, bos: Boolean, eos: Boolean, serial: Int, sequence: Int): ByteArray {
            val lacing = IntArray(packets.sumOf { lacing(it.size).size })
            var at = 0
            packets.forEach { packet -> lacing(packet.size).forEach { lacing[at++] = it } }
            val bodyBytes = packets.sumOf { it.size }
            val out = ByteArray(HEADER_BYTES + lacing.size + bodyBytes)
            OGG_MAGIC.forEachIndexed { i, c -> out[i] = c.code.toByte() }
            out[VERSION_AT] = 0
            out[TYPE_AT] = ((if (bos) BOS else 0) or (if (eos) EOS else 0)).toByte()
            putInt(out, GRANULE_AT, granule)
            putInt(out, GRANULE_AT + 4, granule ushr 32)
            putInt(out, SERIAL_AT, serial.toLong() and 0xffffffffL)
            putInt(out, SEQUENCE_AT, sequence.toLong() and 0xffffffffL)
            // The CRC field is zero while the checksum is made, then holds it.
            out[SEGMENTS_AT] = lacing.size.toByte()
            at = SEGMENTS_AT + 1
            lacing.forEach { out[at++] = it.toByte() }
            packets.forEach { packet -> packet.copyInto(out, at); at += packet.size }
            putInt(out, CRC_AT, crc32(out).toLong() and 0xffffffffL)
            return out
        }

        /** The Ogg CRC of [bytes]: 0x04c11db7, unreflected, no initial value, no final xor. */
        internal fun crc32(bytes: ByteArray): Int {
            var crc = 0
            for (b in bytes) {
                crc = crc xor ((b.toInt() and 0xff) shl 24)
                // The top bit set is a negative Int.
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor POLY else crc shl 1 }
            }
            return crc
        }

        /** The tags packet: the vendor string, and no user comments. */
        fun tags(vendor: String = VENDOR): ByteArray {
            val name = vendor.encodeToByteArray()
            val out = ByteArray(OPUS_TAGS.length + 4 + name.size + 4)
            OPUS_TAGS.forEachIndexed { i, c -> out[i] = c.code.toByte() }
            putInt(out, OPUS_TAGS.length, name.size.toLong())
            name.copyInto(out, OPUS_TAGS.length + 4)
            putInt(out, OPUS_TAGS.length + 4 + name.size, 0)
            return out
        }

        /** The pre-skip an identification header names: samples at [SAMPLE_RATE] skipped at the start. */
        fun preskipOf(opusHead: ByteArray): Int =
            if (opusHead.size >= PRESKIP_AT + 2) (opusHead[PRESKIP_AT].toInt() and 0xff) or ((opusHead[PRESKIP_AT + 1].toInt() and 0xff) shl 8) else 0

        private const val HEADER_BYTES = 27
        private const val VERSION_AT = 4
        private const val TYPE_AT = 5
        private const val GRANULE_AT = 6
        private const val SERIAL_AT = 14
        private const val SEQUENCE_AT = 18
        private const val CRC_AT = 22
        private const val SEGMENTS_AT = 26
        private const val PRESKIP_AT = 10
        private const val BOS = 0x02
        private const val EOS = 0x04

        private fun putInt(out: ByteArray, at: Int, value: Long) {
            out[at] = value.toByte()
            out[at + 1] = (value shr 8).toByte()
            out[at + 2] = (value shr 16).toByte()
            out[at + 3] = (value shr 24).toByte()
        }

        private fun ByteArray.hasAt(offset: Int, ascii: String): Boolean =
            offset + ascii.length <= size && ascii.indices.all { this[offset + it] == ascii[it].code.toByte() }
    }
}

/**
 * Compresses a recording as it is made, for a body that goes out while the recording runs -
 * Ogg Opus through Android's MediaCodec in the app; an interface, so :core stays pure JVM and
 * [app.amethyst.core.engine.LiveDictation] can be tested with a fake. One recording at a time.
 */
interface StreamingEncoder {
    /**
     * Opens the encoder for mono 16-bit PCM at [sampleRate] Hz, and [page]s - finished Ogg pages
     * ([OggOpusWriter]) - start flowing to the sink the encoder was made with. False when this
     * phone cannot encode at all; nothing is written then.
     */
    fun start(sampleRate: Int): Boolean

    /**
     * The first [count] samples of [pcm], 16-bit mono, in recording order. The array is handed
     * over - never kept by the caller - and must not block: it is called on the capture thread.
     */
    fun feed(pcm: ShortArray, count: Int)

    /**
     * No more audio: the last packets out, the stream ended. False when the encoder failed
     * along the way - what it wrote is not a recording's whole stream, and nothing is to be
     * made of it. Waits for the encoder's own thread.
     */
    fun finish(): Boolean

    /** Lets go of the encoder at once, whatever is still in it; the recording is not wanted. */
    fun close()
}
