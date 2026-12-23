package btm.m.auraplayer.data

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class NeteaseNcblClientTest {
    @Test
    fun emitsStandardZstdFramesWithRawBlocks() {
        val expected = "28b52ffda003000000190000616263"
        assertEquals(expected, NeteaseNcblClient.zstdFrame("abc".toByteArray()).toHex())

        val large = ByteArray(300_000) { (it * 31).toByte() }
        assertEquals(large.toList(), decodeRawZstd(NeteaseNcblClient.zstdFrame(large)).toList())
        assertEquals(0, decodeRawZstd(NeteaseNcblClient.zstdFrame(ByteArray(0))).size)
    }

    @Test
    fun deterministicChaCha20BlockMatchesRfc7539Vector() {
        // RFC 7539 section 2.3.2 block-function vector (counter 1, nonce 000000090000004a00000000).
        val key = byteArrayOf(
            0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,
            16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,
        )
        val nonce = byteArrayOf(0,0,0,9,0,0,0,0x4a,0,0,0,0)
        val plain = ByteArray(64)
        val actual = NeteaseNcblClient.chacha20(key, 1, nonce, plain).toHex()
        assertEquals(
            "10f1e7e4d13b5915500fdd1fa32071c4c7d1f4c733c068030422aa9ac3d46c4e" +
                "d2826446079faa0914c2d705d98b02a2b5129cd1de164eb9cbd083e8a2503c4e",
            actual,
        )
    }

    private fun decodeRawZstd(frame: ByteArray): ByteArray {
        assertArrayEquals(byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()), frame.copyOfRange(0, 4))
        assertEquals(0xA0, frame[4].toInt() and 0xff)
        val contentSize = (frame[5].toInt() and 0xff) or
            ((frame[6].toInt() and 0xff) shl 8) or
            ((frame[7].toInt() and 0xff) shl 16) or
            ((frame[8].toInt() and 0xff) shl 24)
        val out = ByteArrayOutputStream(contentSize)
        var offset = 9
        var last = false
        while (!last) {
            val header = (frame[offset].toInt() and 0xff) or
                ((frame[offset + 1].toInt() and 0xff) shl 8) or
                ((frame[offset + 2].toInt() and 0xff) shl 16)
            offset += 3
            last = header and 1 == 1
            assertEquals("raw block", 0, header ushr 1 and 3)
            val size = header ushr 3
            assertTrue(size <= 128 * 1024)
            out.write(frame, offset, size)
            offset += size
        }
        assertEquals(frame.size, offset)
        assertEquals(contentSize, out.size())
        return out.toByteArray()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
