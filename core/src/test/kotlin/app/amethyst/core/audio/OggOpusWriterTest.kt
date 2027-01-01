package app.amethyst.core.audio

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The pages [OggOpusWriter] makes are the ones a reference encoder makes: the vectors are from
 * an Ogg Opus file libsndfile 1.2.2 wrote through soundfile (48 kHz, mono, 1.05 s of a tone).
 */
class OggOpusWriterTest {

    private object Reference {
        /** Page 0: BOS, granule 0, one segment of 19 - "OpusHead", version 1, mono, pre-skip 312, 48 kHz. */
        val headPage = hex(
            "4f676753000200000000000000008c48a779000000008c8b63a301134f707573486561640101380180bb0000000000",
        )

        /** Page 3: EOS, granule 50712, four segments of 151 - the file's last four packets. */
        val lastPage = hex(
            "4f676753000418c60000000000008c48a77903000000909c84aa0497979797f8acacdd4cc13f0b9524fcb297477721ed5042" +
                "2cc3790f2b0142291a5261f707dcc54406293aae2833c471e070510504d6b6d4fd7477507de7d30bfd390d983f11a7e57c38" +
                "48b3f69509882ff03136f3bcb5da72f12a2b672c9c4a8a0e3a2931fe1462b5927ffe58d5704d2e7c1ac13b7a1d0e7f2cb1f7" +
                "43a2719fc685efc94da2a476e48b514fcdd71f9a7922f2bd8abc89c11502a9aef8adb2f07e12635889187af6e6cc6e2abe15" +
                "e52d971d68c2da79cfbb4a6202d054a3740b7d177bb41aa51e2c7cd5c52256b4c4d0402d7d6c73ba91f00cad9f200fe6b9da" +
                "9f2ba6c4862fd680b96dabd67305e2f9a9f174f8d411d4d921ad5f0158ffa7dfcccaf6503bd2acb0752e5da490aecb21df32" +
                "d48e3e067b24874fd5cd6543e11e36f6e1168da81ed325a55a4963e58ac081d5aef8acacdd601413f120520bdbd51665c8a6" +
                "d3932b2d074502b913093e49f053867a3500f4c8fec4f4416c49763b91c833303aec6f05efda0219aa78510c414c9a3c2347" +
                "bfb707e99d6d5c98de7f260998db3a516f2958115bfdb60e46ec1cbb28fffcd6c6fe5ea8bae9da76abb3d494ff8f34955d2a" +
                "16d94e83780e7c056893f789a17e3889bf4a7e05ca79aab3e69dd5905fb8fe0761aef8b50dc2b1e91b7a154261571cea0e71" +
                "1dcb1bb40633f545d2582d1d3e635a4402f0fbd58bc5659917504227dfdc32788e873f84c635b32df4a1badfc7b97bce8065" +
                "9630abbac4e96a5ad632cfcef28ca9ded8095c2dc88ee235847efef0be92710dc163d6c72a55e7a51259191570b5dc7ebae9" +
                "092d5707dad9b079a5e6964003b96a09545d23cf7932a4a1bc2432c08ee204eb95332c",
        )

        const val SERIAL = 0x79a7488c

        fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        val head = headPage.copyOfRange(28, 47)

        val lastPackets = (0 until 4).map { lastPage.copyOfRange(31 + it * 151, 31 + (it + 1) * 151) }
    }

    @Test
    fun `the identification header's page is the one the reference encoder wrote`() {
        val page = OggOpusWriter.buildPage(listOf(Reference.head), granule = 0, bos = true, eos = false, serial = Reference.SERIAL, sequence = 0)
        assertContentEquals(Reference.headPage, page)
    }

    @Test
    fun `the last page - four packets, EOS, its granule - is the reference one too`() {
        val page = OggOpusWriter.buildPage(Reference.lastPackets, granule = 50_712, bos = false, eos = true, serial = Reference.SERIAL, sequence = 3)
        assertContentEquals(Reference.lastPage, page)
    }

    @Test
    fun `the crc is the ogg one - nothing for no bytes, the reference's for its pages`() {
        assertEquals(0, OggOpusWriter.crc32(ByteArray(0)))
        for (page in listOf(Reference.headPage, Reference.lastPage)) {
            val zeroed = page.copyOf().also { it[22] = 0; it[23] = 0; it[24] = 0; it[25] = 0 }
            val expected = (page[22].toLong() and 0xff) or ((page[23].toLong() and 0xff) shl 8) or ((page[24].toLong() and 0xff) shl 16) or ((page[25].toLong() and 0xff) shl 24)
            assertEquals(expected, OggOpusWriter.crc32(zeroed).toLong() and 0xffffffffL)
        }
    }

    @Test
    fun `packets go out ten to a page, granules count from the pre-skip, the last page ends the stream`() {
        val pages = mutableListOf<ByteArray>()
        val writer = OggOpusWriter(Reference.head, pages::add, serial = Reference.SERIAL)
        val packets = (0 until 25).map { i -> ByteArray(150) { (i * 7 + it * 3).toByte() } }
        packets.forEach(writer::packet)
        writer.finish()

        assertEquals(5, pages.size, "head, tags, three pages of audio")
        assertEquals(listOf(0, 1, 2, 3, 4), pages.map(::sequence))
        assertEquals(listOf(0x02, 0x00, 0x00, 0x00, 0x04), pages.map(::type), "BOS on the first, EOS on the last only")
        assertEquals(listOf(0L, 0L, 312L + 9_600, 312L + 19_200, 312L + 24_000), pages.map(::granule), "48 kHz samples: pre-skip and 960 a packet")
        // After the 27-byte header and the one lacing value.
        assertContentEquals("OpusTags".encodeToByteArray(), pages[1].copyOfRange(28, 36))
        assertEquals(packets.map { it.toList() }, pages.drop(2).flatMap(::packets).map { it.toList() })
    }

    @Test
    fun `a long packet is laced over several segments, an exact multiple gets a zero`() {
        assertContentEquals(intArrayOf(151), OggOpusWriter.lacing(151))
        assertContentEquals(intArrayOf(255, 255, 90), OggOpusWriter.lacing(600))
        assertContentEquals(intArrayOf(255, 255, 0), OggOpusWriter.lacing(510))
        assertContentEquals(intArrayOf(0), OggOpusWriter.lacing(0))
        // Through a page: a packet longer than a segment comes out whole.
        val long = ByteArray(1_275) { (it * 11).toByte() }
        val page = OggOpusWriter.buildPage(listOf(long, long), granule = 2_232, bos = false, eos = true, serial = 1, sequence = 2)
        assertEquals(12, page[26].toInt(), "five full segments and the closing zero, each")
        assertEquals(listOf(long.toList(), long.toList()), packets(page).map { it.toList() })
    }

    @Test
    fun `a page never gets more than 255 segments`() {
        val pages = mutableListOf<ByteArray>()
        // Every packet two segments: a page takes 127 of them, the 128th would be the 256th segment.
        val writer = OggOpusWriter(Reference.head, pages::add, packetsPerPage = 1_000, serial = 1)
        val packets = (0 until 200).map { i -> ByteArray(255) { (i + it).toByte() } }
        packets.forEach(writer::packet)
        writer.finish()
        assertEquals(listOf(127, 73), pages.drop(2).map { (it[26].toInt() and 0xff) / 2 }, "127 packets, then the other 73")
        assertEquals(packets.map { it.toList() }, pages.drop(2).flatMap(::packets).map { it.toList() })
        assertEquals(312L + 200 * 960, granule(pages.last()))
    }

    @Test
    fun `no packet at all still ends the stream`() {
        val pages = mutableListOf<ByteArray>()
        OggOpusWriter(Reference.head, pages::add, serial = 1).finish()
        assertEquals(3, pages.size)
        assertEquals(0x04, type(pages.last()))
        assertEquals(0, pages.last()[26].toInt(), "an empty last page")
        assertEquals(312L, granule(pages.last()), "the pre-skip alone")
        // A second finish writes nothing more.
        OggOpusWriter(Reference.head, pages::add, serial = 1).also { it.finish(); it.finish(); it.packet(ByteArray(10)) }
        assertEquals(6, pages.size)
    }

    @Test
    fun `a header without the signature is refused`() {
        assertFailsWith<IllegalArgumentException> { OggOpusWriter("OpusTags".encodeToByteArray(), {}) }
        assertFailsWith<IllegalArgumentException> { OggOpusWriter("OpusHead".encodeToByteArray(), {}) }
        assertTrue(OggOpusWriter.preskipOf(Reference.head) == 312)
        assertEquals(0, OggOpusWriter.preskipOf(ByteArray(11)))
    }

    // --- reading a page back ---

    private class Page(val page: ByteArray) {
        val segments = page[26].toInt() and 0xff
        val lacing = IntArray(segments) { page[27 + it].toInt() and 0xff }
        val body = 27 + segments
    }

    private fun packets(page: ByteArray): List<ByteArray> {
        val p = Page(page)
        val out = ArrayList<ByteArray>()
        var at = p.body
        var bytes = 0
        for (value in p.lacing) {
            if (value < 255) {
                out += page.copyOfRange(at, at + bytes + value)
                at += bytes + value
                bytes = 0
            } else {
                bytes += value
            }
        }
        return out
    }

    private fun granule(page: ByteArray): Long =
        (page[6].toLong() and 0xff) or ((page[7].toLong() and 0xff) shl 8) or ((page[8].toLong() and 0xff) shl 16) or ((page[9].toLong() and 0xff) shl 24) or
            ((page[10].toLong() and 0xff) shl 32) or ((page[11].toLong() and 0xff) shl 40) or ((page[12].toLong() and 0xff) shl 48) or ((page[13].toLong() and 0xff) shl 56)

    private fun sequence(page: ByteArray): Int =
        (page[18].toInt() and 0xff) or ((page[19].toInt() and 0xff) shl 8) or ((page[20].toInt() and 0xff) shl 16) or ((page[21].toInt() and 0xff) shl 24)

    private fun type(page: ByteArray): Int = page[5].toInt() and 0xff
}
