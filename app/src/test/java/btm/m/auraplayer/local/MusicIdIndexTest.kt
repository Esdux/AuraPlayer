package btm.m.auraplayer.local

import btm.m.auraplayer.download.Ncm163Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class MusicIdIndexTest {
    private val aesKey = "#14ljk_!\\]&0U<'(".toByteArray(Charsets.UTF_8)

    private fun token(musicId: Long, prefix: String = "music:", name: String = "test"): String {
        val json = prefix + "{\"musicId\":" + musicId + ",\"musicName\":\"" + name + "\"}"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(json.toByteArray(Charsets.UTF_8)))
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun read(bytes: ByteArray): Long? = MusicIdIndex.readEmbeddedMusicId(ByteArrayInputStream(bytes))

    @Test
    fun readsAsciiTag() {
        val tag = "163 key(Don't modify):"
        val bytes = concat(ByteArray(300) { 0 }, tag.toByteArray(Charsets.ISO_8859_1), token(642723).toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        assertEquals(642723L, read(bytes))
    }

    @Test
    fun readsUtf16LeTag() {
        val tag = "163 key(Don't modify):"
        val text = tag + token(2138100973L)
        val bytes = concat(ByteArray(69) { 0x11 }, text.toByteArray(Charsets.UTF_16LE), byteArrayOf(0, 0))
        assertEquals(2138100973L, read(bytes))
    }

    @Test
    fun readsUtf16BeTag() {
        val tag = "163 key(Don't modify):"
        val text = tag + token(123456L)
        val bytes = concat(ByteArray(17) { 0x22 }, text.toByteArray(Charsets.UTF_16BE), byteArrayOf(0, 0))
        assertEquals(123456L, read(bytes))
    }

    @Test
    fun readsTagBeyond512Kb() {
        val tag = "163 key(Don't modify):"
        val bytes = concat(ByteArray(600 * 1024) { 0x33 }, tag.toByteArray(Charsets.ISO_8859_1), token(998877L).toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        assertEquals(998877L, read(bytes))
    }

    @Test
    fun readsTagSplitAcrossChunkBoundary() {
        val tag = "163 key(Don't modify):"
        val bytes = concat(ByteArray(64 * 1024 - 10) { 0x44 }, tag.toByteArray(Charsets.ISO_8859_1), token(7654321L).toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        assertEquals(7654321L, read(bytes))
    }

    @Test
    fun readsLegacyJsonWithoutPrefix() {
        val tag = "163 key(Don't modify):"
        val bytes = concat(tag.toByteArray(Charsets.ISO_8859_1), token(314159L, prefix = "").toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        assertEquals(314159L, read(bytes))
    }

    @Test
    fun readsTokenGeneratedByNcm163Key() {
        val generated = Ncm163Key.encode(555666L, "title", "artist", "album")
        val tag = "163 key(Don't modify):"
        val bytes = concat(tag.toByteArray(Charsets.ISO_8859_1), generated.toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        assertEquals(555666L, read(bytes))
    }

    @Test
    fun stopsAtPaddingBeforeNextFrameName() {
        val tag = "163 key(Don't modify):"
        val padded = token(424244L, name = "x".repeat(400))
        assertTrue(padded.endsWith("=="))
        val bytes = concat(tag.toByteArray(Charsets.ISO_8859_1), padded.toByteArray(Charsets.ISO_8859_1), "TALB".toByteArray(Charsets.ISO_8859_1))
        assertEquals(424244L, read(bytes))
    }

    @Test
    fun stopsAtPaddingWhenNextFrameFollowsImmediately() {
        val tag = "163 key(Don't modify):"
        val bytes = concat(tag.toByteArray(Charsets.ISO_8859_1), token(424242L).toByteArray(Charsets.ISO_8859_1), "TALB".toByteArray(Charsets.ISO_8859_1))
        assertEquals(424242L, read(bytes))
    }

    @Test
    fun stopsAtUtf16PaddingWhenNextFrameFollowsImmediately() {
        val tag = "163 key(Don't modify):"
        val text = tag + token(424243L) + "TALB"
        val bytes = text.toByteArray(Charsets.UTF_16LE)
        assertEquals(424243L, read(bytes))
    }

    @Test
    fun skipsTruncatedTagAndUsesLaterValidTag() {
        val tag = "163 key(Don't modify):"
        val truncated = concat(tag.toByteArray(Charsets.ISO_8859_1), "cEgtqH".toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        val valid = concat(tag.toByteArray(Charsets.UTF_16LE), token(777888L).toByteArray(Charsets.UTF_16LE), byteArrayOf(0, 0))
        assertEquals(777888L, read(concat(truncated, ByteArray(120) { 0x66 }, valid)))
    }

    @Test
    fun returnsNullWithoutTag() {
        assertNull(read(ByteArray(1024 * 1024) { 0x55 }))
    }

    @Test
    fun returnsNullForInvalidToken() {
        val tag = "163 key(Don't modify):"
        val bytes = concat(tag.toByteArray(Charsets.ISO_8859_1), "not-base64".toByteArray(Charsets.ISO_8859_1), byteArrayOf(0))
        assertNull(read(bytes))
    }
}