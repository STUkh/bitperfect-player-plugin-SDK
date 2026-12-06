package com.bitperfect.player.sdk.plugin.dto

import android.os.BadParcelableException
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

class PageDescriptorDtoTest {
    @Test
    fun `small page is inline and retains legacy equality and destructuring`() {
        val value = "{\"v\":1,\"title\":\"Home\"}"
        val dto = PageDescriptorDto.pack(value, 1)
        val (version, json) = dto
        assertEquals(1, version)
        assertEquals(value, json)
        assertEquals(value, dto.rawJson)
        assertNull(dto.compressedBytes)
        assertNull(dto.pfd)
        assertEquals(0, dto.describeContents())
        assertEquals(dto, PageDescriptorDto.pack(value, 1))
        assertEquals(dto.hashCode(), PageDescriptorDto.pack(value, 1).hashCode())
        assertNotEquals(dto, PageDescriptorDto.pack(value, 2))
        assertSame(dto, dto.toLegacy())
    }

    @Test
    fun `inline budget counts UTF16 terminator length prefix and alignment`() {
        val boundary = "x".repeat((PageDescriptorDto.INLINE_THRESHOLD_BYTES - 10) / 2)
        assertTrue(PageDescriptorDto.fitsInline(boundary))
        assertFalse(PageDescriptorDto.fitsInline(boundary + "x"))
        assertEquals(1, PageDescriptorDto.pack(boundary).contractVersion)
        assertEquals(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, PageDescriptorDto.pack(boundary + "x").contractVersion)
        assertTrue(PageDescriptorDto.fitsInline("界".repeat(boundary.length)))
        assertFalse(PageDescriptorDto.fitsInline("😀".repeat(boundary.length / 2 + 1)))
    }

    @Test
    fun `600 KiB 650 KiB 1 MiB and 4 MiB pages survive compressed transport`() {
        for (size in listOf(600 * 1024, 650 * 1024, 1024 * 1024, 4 * 1024 * 1024)) {
            val value = pageOfSize(size)
            PageDescriptorDto.pack(value, 2).use { dto ->
                assertEquals(2 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, dto.contractVersion)
                assertTrue(dto.compressedBytes!!.size <= PageDescriptorDto.COMPRESSION_THRESHOLD_BYTES)
                assertEquals(value, dto.json)
                assertNull(dto.decodeFailure)
                assertEquals(value, dto.json)
            }
        }
    }

    @Test
    fun `incompressible page always selects deferred real PFD transport`() {
        val value = randomPage(1024 * 1024)
        PageDescriptorDto.pack(value).use { dto ->
            assertEquals(1 or PageDescriptorDto.FLAG_PFD_STREAM, dto.contractVersion)
            assertNull(dto.pfd)
            assertNotNull(dto.streamSupplier)
            assertEquals(Parcelable.CONTENTS_FILE_DESCRIPTOR, dto.describeContents())
            assertEquals(value, dto.json)
        }
    }

    @Test
    fun `gzip and deflate accept exact decoded limit and reject one byte over`() {
        for (codec in listOf(PageDescriptorDto.FLAG_COMPRESSED_GZIP, PageDescriptorDto.FLAG_COMPRESSED_DEFLATE)) {
            for (extra in listOf(0, 1)) {
                val bytes = compress("a".repeat(PageDescriptorDto.MAX_JSON_BYTES + extra).toByteArray(UTF_8), codec)
                assertTrue(bytes.size < PageDescriptorDto.COMPRESSION_THRESHOLD_BYTES)
                PageDescriptorDto(1 or codec, compressedBytes = bytes).use { dto ->
                    if (extra == 0) {
                        assertEquals(PageDescriptorDto.MAX_JSON_BYTES, dto.json.length)
                        assertNull(dto.decodeFailure)
                    } else {
                        assertEquals("", dto.json)
                        assertEquals("decoded-size", dto.decodeFailure)
                        assertEquals("", dto.json)
                    }
                }
            }
        }
    }

    @Test
    fun `concatenated gzip members share the same decoded budget`() {
        val member = compress(ByteArray(3 * 1024 * 1024) { 65 })
        val dto = PageDescriptorDto(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, compressedBytes = member + member)
        assertEquals("", dto.json)
        assertEquals("decoded-size", dto.decodeFailure)
    }

    @Test
    fun `large raw gzip and deflate stream sources round trip and close`() {
        val value = pageOfSize(4 * 1024 * 1024)
        for (codec in listOf(0, PageDescriptorDto.FLAG_COMPRESSED_GZIP, PageDescriptorDto.FLAG_COMPRESSED_DEFLATE)) {
            var closed = false
            val bytes = if (codec == 0) value.toByteArray(UTF_8) else compress(value.toByteArray(UTF_8), codec)
            val dto = PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM or codec, streamSupplier = {
                object : ByteArrayInputStream(bytes) {
                    override fun close() { closed = true }
                }
            })
            dto.use { assertEquals(value, it.json) }
            assertTrue(closed)
        }
    }

    @Test
    fun `raw stream rejects one byte beyond limit without reading the rest`() {
        var consumed = 0
        var closed = false
        val dto = PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, streamSupplier = {
            object : InputStream() {
                override fun read(): Int = error("bulk reads required")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    bytes.fill(65, offset, offset + length)
                    consumed += length
                    return length
                }
                override fun close() { closed = true }
            }
        })
        assertEquals("", dto.json)
        assertEquals("stream-size", dto.decodeFailure)
        assertEquals(PageDescriptorDto.MAX_STREAM_BYTES + 1, consumed)
        assertTrue(closed)
    }

    @Test
    fun `zero progress stream fails instead of spinning forever`() {
        val dto = PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, streamSupplier = {
            object : InputStream() {
                override fun read(): Int = 0
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = 0
            }
        })
        assertEquals("", dto.json)
        assertEquals("no-progress", dto.decodeFailure)
    }

    @Test
    fun `closing descriptor releases active read before EOF`() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val dto = PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, streamSupplier = {
            object : InputStream() {
                override fun read(): Int = error("bulk reads required")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    entered.countDown()
                    check(released.await(2, TimeUnit.SECONDS))
                    throw IOException("closed")
                }
                override fun close() { released.countDown() }
            }
        })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<String> { dto.json }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            dto.close()
            assertEquals("", result.get(2, TimeUnit.SECONDS))
            assertNotNull(dto.decodeFailure)
        } finally {
            dto.close()
            worker.shutdownNow()
        }
    }

    @Test
    fun `corrupt truncated CRC-invalid gzip and corrupt deflate stay crash safe and observable`() {
        val gzip = compress("{\"title\":\"Test\"}".toByteArray(UTF_8))
        val badCrc = gzip.copyOf().apply { this[size - 8] = (this[size - 8].toInt() xor 1).toByte() }
        for ((codec, bytes) in listOf(
            PageDescriptorDto.FLAG_COMPRESSED_GZIP to byteArrayOf(0x12, 0x34, 0x56),
            PageDescriptorDto.FLAG_COMPRESSED_GZIP to gzip.copyOf(gzip.size / 2),
            PageDescriptorDto.FLAG_COMPRESSED_GZIP to badCrc,
            PageDescriptorDto.FLAG_COMPRESSED_DEFLATE to byteArrayOf(0x78, 0x01, 0, 0),
        )) {
            val dto = PageDescriptorDto(1 or codec, compressedBytes = bytes)
            assertEquals("", dto.json)
            assertEquals("corrupt-or-io", dto.decodeFailure)
            assertEquals("", dto.json)
        }
    }

    @Test
    fun `invalid UTF8 and oversize compressed blobs are rejected`() {
        val invalid = PageDescriptorDto(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP,
            compressedBytes = compress(byteArrayOf(0xc3.toByte(), 0x28)))
        assertEquals("", invalid.json)
        assertEquals("corrupt-or-io", invalid.decodeFailure)
        val large = PageDescriptorDto(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP,
            compressedBytes = ByteArray(PageDescriptorDto.COMPRESSION_THRESHOLD_BYTES + 1))
        assertEquals("", large.json)
        assertEquals("compressed-size", large.decodeFailure)
    }

    @Test
    fun `missing payload conflicting flags and unknown flags are rejected`() {
        for (version in listOf(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, 1 or PageDescriptorDto.FLAG_PFD_STREAM,
            1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP or PageDescriptorDto.FLAG_COMPRESSED_DEFLATE, 1 or (1 shl 20))) {
            val dto = PageDescriptorDto(version)
            assertEquals("", dto.json)
            assertNotNull(dto.decodeFailure)
        }
    }

    @Test
    fun `raw and packed factories reject oversized UTF8 before allocating payload bytes`() {
        val oversized = "界".repeat(PageDescriptorDto.MAX_JSON_BYTES / 3 + 1)
        assertThrows(IllegalArgumentException::class.java) { PageDescriptorDto.pack(oversized) }
        assertThrows(IllegalArgumentException::class.java) { PageDescriptorDto.raw(oversized) }
        assertThrows(IllegalArgumentException::class.java) { PageDescriptorDto.pack("x".repeat(PageDescriptorDto.MAX_JSON_BYTES + 1)) }
        assertEquals(1, PageDescriptorDto.raw("{}", 0x1201).contractVersion)
        assertEquals(1, PageDescriptorDto.pack("{}", 0x1201).contractVersion)
    }

    @Test
    fun `legacy conversion strips flags for small pages and rejects oversize Binder replies`() {
        val value = "{\"title\":\"Legacy\"}"
        val packed = PageDescriptorDto(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, compressedBytes = compress(value.toByteArray(UTF_8)))
        val legacy = packed.toLegacy()
        assertEquals(1, legacy.contractVersion)
        assertEquals(value, legacy.rawJson)
        val parcel = mockk<Parcel>(relaxed = true)
        legacy.writeToParcel(parcel, 0)
        verify { parcel.writeInt(1); parcel.writeString(value) }
        verify(exactly = 0) { parcel.writeByteArray(any()) }
        assertThrows(IllegalArgumentException::class.java) { PageDescriptorDto.pack(pageOfSize(600 * 1024)).toLegacy() }
        assertThrows(IllegalArgumentException::class.java) { PageDescriptorDto.raw("x".repeat(40 * 1024)).writeToParcel(parcel, 0) }
    }

    @Test
    fun `creator checks raw and compressed lengths before reading allocated contents`() {
        val value = "{\"title\":\"Inline\"}"
        val raw = parcelFor(1, value.length).apply { every { readString() } returns value }
        assertEquals(value, PageDescriptorDto.CREATOR.createFromParcel(raw).json)
        val bytes = compress(pageOfSize(600 * 1024).toByteArray(UTF_8))
        val compressed = parcelFor(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, bytes.size).apply {
            every { createByteArray() } returns bytes
        }
        assertEquals(600 * 1024, PageDescriptorDto.CREATOR.createFromParcel(compressed).json.length)
        val oversized = parcelFor(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, Int.MAX_VALUE)
        assertThrows(BadParcelableException::class.java) { PageDescriptorDto.CREATOR.createFromParcel(oversized) }
        verify(exactly = 0) { oversized.createByteArray() }
        val negative = parcelFor(1, -1)
        assertThrows(BadParcelableException::class.java) { PageDescriptorDto.CREATOR.createFromParcel(negative) }
        verify(exactly = 0) { negative.readString() }
    }

    @Test
    fun `creator rejects arbitrary Parcelable class before invoking a creator`() {
        val parcel = parcelFor(1 or PageDescriptorDto.FLAG_PFD_STREAM, 10).apply {
            every { readString() } returns "not.a.Pfd"
        }
        assertThrows(BadParcelableException::class.java) { PageDescriptorDto.CREATOR.createFromParcel(parcel) }
        assertEquals(5, PageDescriptorDto.CREATOR.newArray(5).size)
        assertNull(PageDescriptorDto.CREATOR.newArray(1)[0])
    }

    @Test
    fun `PFD parcel write preserves return-value ownership flags`() {
        val pfd = mockk<ParcelFileDescriptor>(relaxed = true)
        PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, pfd = pfd).use { dto ->
            val parcel = mockk<Parcel>(relaxed = true)
            dto.writeToParcel(parcel, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            verify { parcel.writeParcelable(pfd, Parcelable.PARCELABLE_WRITE_RETURN_VALUE) }
        }
        verify { pfd.close() }
    }

    @Test
    fun `compressed Binder budget is enforced on both sides of its exact boundary`() {
        val parcel = mockk<Parcel>(relaxed = true)
        val bytes = ByteArray(PageDescriptorDto.COMPRESSION_THRESHOLD_BYTES)
        PageDescriptorDto(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, compressedBytes = bytes).writeToParcel(parcel, 0)
        verify { parcel.writeByteArray(bytes) }
        val oversized = PageDescriptorDto(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP, compressedBytes = bytes + byteArrayOf(0))
        assertThrows(IllegalArgumentException::class.java) { oversized.writeToParcel(parcel, 0) }
    }

    @Test
    fun `only two page decodes may allocate or wait on peers concurrently`() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val descriptors = List(2) {
            PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, streamSupplier = {
                object : InputStream() {
                    override fun read(): Int = error("bulk reads required")
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        return -1
                    }
                    override fun close() { release.countDown() }
                }
            })
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val reads = descriptors.map { dto -> executor.submit<String> { dto.json } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val rejected = PageDescriptorDto.pack("{}")
            assertEquals("", rejected.json)
            assertEquals("busy", rejected.decodeFailure)
            descriptors.forEach { it.close() }
            reads.forEach { assertEquals("", it.get(5, TimeUnit.SECONDS)) }
            assertEquals("{}", PageDescriptorDto.pack("{}").json)
        } finally {
            descriptors.forEach { it.close() }
            executor.shutdownNow()
        }
    }

    private fun parcelFor(version: Int, length: Int): Parcel = mockk<Parcel>(relaxed = true).apply {
        every { readInt() } returnsMany listOf(version, length)
        every { dataPosition() } returns 4
        every { dataAvail() } returns Int.MAX_VALUE
    }

    private fun pageOfSize(size: Int): String {
        val prefix = "{\"v\":1,\"title\":\"Page\",\"padding\":\""
        return prefix + "x".repeat(size - prefix.length - 2) + "\"}"
    }

    private fun randomPage(size: Int): String {
        val random = Random(991)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return "{\"padding\":\"" + buildString(size) { repeat(size) { append(alphabet[random.nextInt(alphabet.length)]) } } + "\"}"
    }

    private fun compress(bytes: ByteArray, codec: Int = PageDescriptorDto.FLAG_COMPRESSED_GZIP): ByteArray {
        val output = ByteArrayOutputStream()
        if (codec == PageDescriptorDto.FLAG_COMPRESSED_GZIP) GZIPOutputStream(output).use { it.write(bytes) }
        else DeflaterOutputStream(output).use { it.write(bytes) }
        return output.toByteArray()
    }
}
