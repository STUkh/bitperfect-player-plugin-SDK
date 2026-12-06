package com.bitperfect.player.sdk.plugin.dto

import android.os.BadParcelableException
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

@RunWith(AndroidJUnit4::class)
class PageDescriptorDtoPipeTest {
    @Test
    fun realParcelRoundTripsAllTransportTiers() {
        val random = Random(912)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val randomJson = "{\"padding\":\"" + buildString { repeat(1024 * 1024) { append(alphabet[random.nextInt(alphabet.length)]) } } + "\"}"
        for (value in listOf("{\"title\":\"Inline\"}", "{\"padding\":\"" + "x".repeat(4 * 1024 * 1024 - 14) + "\"}", randomJson)) {
            PageDescriptorDto.pack(value).use { outbound ->
                val parcel = Parcel.obtain()
                try {
                    outbound.writeToParcel(parcel, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                    assertTrue(parcel.dataSize() <= PageDescriptorDto.COMPRESSION_THRESHOLD_BYTES + 16)
                    parcel.setDataPosition(0)
                    PageDescriptorDto.CREATOR.createFromParcel(parcel).use { inbound ->
                        assertEquals(value, inbound.json)
                        assertNull(inbound.decodeFailure)
                    }
                } finally {
                    parcel.recycle()
                }
            }
        }
    }

    @Test
    fun rawPipeAcceptsExactLimitAndRejectsOneByteOver() {
        for (extra in listOf(0, 1)) {
            withPipe(ByteArray(PageDescriptorDto.MAX_STREAM_BYTES + extra) { 65 }) { dto ->
                if (extra == 0) {
                    assertEquals(PageDescriptorDto.MAX_JSON_BYTES, dto.json.length)
                    assertNull(dto.decodeFailure)
                } else {
                    assertEquals("", dto.json)
                    assertEquals("stream-size", dto.decodeFailure)
                }
            }
        }
    }

    @Test
    fun compressedPipeRejectsBombAndTruncatedTrailer() {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            val chunk = ByteArray(8192) { 65 }
            repeat(PageDescriptorDto.MAX_JSON_BYTES / chunk.size + 1) { gzip.write(chunk) }
        }
        val bomb = output.toByteArray()
        withPipe(bomb, PageDescriptorDto.FLAG_COMPRESSED_GZIP) { dto ->
            assertEquals("", dto.json)
            assertEquals("decoded-size", dto.decodeFailure)
        }
        val valid = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write("{}".toByteArray()) }
        }.toByteArray()
        withPipe(valid.copyOf(valid.size - 4), PageDescriptorDto.FLAG_COMPRESSED_GZIP) { dto ->
            assertEquals("", dto.json)
            assertEquals("corrupt-or-io", dto.decodeFailure)
        }
    }

    @Test
    fun stalledPipeHasAbsoluteDeadline() {
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, pfd = pipe[0]).use { dto ->
                val start = System.nanoTime()
                assertEquals("", dto.json)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                assertEquals("timeout", dto.decodeFailure)
                assertTrue(elapsedMs < PageDescriptorDto.STREAM_TIMEOUT_MS + 3000)
            }
        } finally {
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun closeInterruptsARealBlockedPipeRead() {
        val pipe = ParcelFileDescriptor.createPipe()
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val dto = PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM, streamSupplier = {
            object : ParcelFileDescriptor.AutoCloseInputStream(pipe[0]) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    entered.countDown()
                    return super.read(bytes, offset, length)
                }
            }
        })
        try {
            val result = executor.submit<String> { dto.json }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            dto.close()
            assertEquals("", result.get(2, TimeUnit.SECONDS))
            assertNotNull(dto.decodeFailure)
        } finally {
            dto.close()
            pipe.forEach { it.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun parcelRejectsOversizeLengthsConflictingFlagsAndForeignParcelableClass() {
        for (write in listOf<(Parcel) -> Unit>(
            { it.writeInt(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP); it.writeInt(Int.MAX_VALUE) },
            { it.writeInt(1); it.writeInt(Int.MAX_VALUE) },
            { it.writeInt(1 or PageDescriptorDto.FLAG_COMPRESSED_GZIP or PageDescriptorDto.FLAG_COMPRESSED_DEFLATE) },
            { it.writeInt(1 or PageDescriptorDto.FLAG_PFD_STREAM); it.writeString("android.os.Bundle") },
        )) {
            val parcel = Parcel.obtain()
            try {
                write(parcel)
                parcel.setDataPosition(0)
                try {
                    PageDescriptorDto.CREATOR.createFromParcel(parcel).close()
                    fail("Malformed parcel accepted")
                } catch (_: BadParcelableException) {
                }
            } finally {
                parcel.recycle()
            }
        }
    }

    private fun withPipe(bytes: ByteArray, codec: Int = 0, block: (PageDescriptorDto) -> Unit) {
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val writer = Thread {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
            } catch (_: IOException) {
            }
        }.apply { isDaemon = true; start() }
        try {
            PageDescriptorDto(1 or PageDescriptorDto.FLAG_PFD_STREAM or codec, pfd = pipe[0]).use(block)
        } finally {
            pipe.forEach { it.close() }
            writer.join(2000)
            assertFalse(writer.isAlive)
        }
    }
}
