package com.bitperfect.player.sdk.plugin.dto

import android.os.BadParcelableException
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

class PageDescriptorDto internal constructor(
    val contractVersion: Int,
    val rawJson: String? = null,
    internal val compressedBytes: ByteArray? = null,
    pfd: ParcelFileDescriptor? = null,
    internal val streamSupplier: (() -> InputStream)? = null,
) : Parcelable, Closeable {
    private val resourceLock = Any()
    @Volatile private var closed = false
    private var activeStream: InputStream? = null
    @Volatile var pfd: ParcelFileDescriptor? = pfd
        private set
    @Volatile var decodeFailure: String? = null
        private set

    val baseVersion: Int
        get() = contractVersion and VERSION_MASK

    val json: String by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        var acquired = false
        try {
            check(!closed) { "closed" }
            validateVersion(contractVersion)
            acquired = decodePermits.tryAcquire()
            if (!acquired) throw PageReadException("busy")
            when {
                contractVersion and FLAG_PFD_STREAM != 0 -> {
                    val stream = streamSupplier?.invoke()
                        ?: pfd?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
                        ?: throw PageReadException("missing-stream")
                    readStream(stream, MAX_STREAM_BYTES)
                }
                contractVersion and CODEC_MASK != 0 -> {
                    val bytes = compressedBytes ?: throw PageReadException("missing-compressed-payload")
                    if (bytes.size > COMPRESSION_THRESHOLD_BYTES) throw PageReadException("compressed-size")
                    readStream(ByteArrayInputStream(bytes), COMPRESSION_THRESHOLD_BYTES)
                }
                else -> (rawJson ?: throw PageReadException("missing-json")).also(::requirePageSize)
            }
        } catch (e: Exception) {
            decodeFailure = when (e) {
                is PageReadException -> e.reason
                is InterruptedIOException -> "cancelled"
                is IOException -> "corrupt-or-io"
                else -> "invalid-descriptor"
            }
            ""
        } finally {
            if (acquired) decodePermits.release()
            closeQuietly(pfd)
        }
    }

    private fun readStream(stream: InputStream, maxWireBytes: Int): String {
        synchronized(resourceLock) {
            if (closed) {
                closeQuietly(stream)
                throw PageReadException("closed")
            }
            activeStream = stream
        }
        val expired = AtomicBoolean(false)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STREAM_TIMEOUT_MS)
        val timeout = streamTimer.schedule({
            expired.set(true)
            closeQuietly(stream)
        }, STREAM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            return stream.use {
                val wire = PageBoundedInputStream(it, maxWireBytes, deadline)
                val decoded = when {
                    contractVersion and FLAG_COMPRESSED_GZIP != 0 ->
                        GZIPInputStream(wire, CHUNK_BYTES)
                    contractVersion and FLAG_COMPRESSED_DEFLATE != 0 -> null
                    else -> wire
                }
                val result = if (decoded != null) {
                    decoded.use { input -> input.readBoundedUtf8(MAX_JSON_BYTES, deadline) }
                } else {
                    val inflater = Inflater(false)
                    try {
                        InflaterInputStream(wire, inflater, CHUNK_BYTES).use { input ->
                            input.readBoundedUtf8(MAX_JSON_BYTES, deadline)
                        }
                    } finally {
                        inflater.end()
                    }
                }
                checkDeadline(deadline)
                result
            }
        } catch (e: IOException) {
            if (expired.get()) throw PageReadException("timeout")
            throw e
        } finally {
            timeout.cancel(false)
            synchronized(resourceLock) { activeStream = null }
        }
    }

    fun toLegacy(): PageDescriptorDto {
        val value = json
        check(decodeFailure == null) { "Page descriptor rejected: $decodeFailure" }
        require(fitsInline(value)) { "Legacy host requires pagination within the inline Binder budget" }
        return if (contractVersion == baseVersion && rawJson != null) this else raw(value, baseVersion)
    }

    override fun close() {
        val stream = synchronized(resourceLock) {
            closed = true
            activeStream
        }
        closeQuietly(stream)
        closeQuietly(pfd)
    }

    override fun describeContents(): Int =
        if (contractVersion and FLAG_PFD_STREAM != 0) Parcelable.CONTENTS_FILE_DESCRIPTOR else 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        check(!closed) { "Page descriptor is closed" }
        validateVersion(contractVersion)
        when {
            contractVersion and FLAG_PFD_STREAM != 0 -> {
                val descriptor = try {
                    ensurePipe()
                } catch (e: IOException) {
                    throw IllegalStateException("Unable to create page pipe", e)
                }
                dest.writeInt(contractVersion)
                try {
                    dest.writeParcelable(descriptor, flags)
                } catch (e: Exception) {
                    close()
                    throw e
                }
            }
            contractVersion and CODEC_MASK != 0 -> {
                val bytes = requireNotNull(compressedBytes)
                require(bytes.size <= COMPRESSION_THRESHOLD_BYTES) { "Compressed Binder payload exceeds limit" }
                dest.writeInt(contractVersion)
                dest.writeByteArray(bytes)
            }
            else -> {
                val value = requireNotNull(rawJson)
                require(fitsInline(value)) { "Raw Binder payload exceeds limit; use tiered transport or paginate" }
                dest.writeInt(contractVersion)
                dest.writeString(value)
            }
        }
    }

    private fun ensurePipe(): ParcelFileDescriptor = synchronized(resourceLock) {
        check(!closed) { "Page descriptor is closed" }
        pfd?.let { return@synchronized it }
        val supplier = requireNotNull(streamSupplier) { "Missing page stream" }
        if (!writerPermits.tryAcquire()) throw IOException("Too many active page streams")
        var pipe: Array<ParcelFileDescriptor>? = null
        var started = false
        try {
            val descriptors = ParcelFileDescriptor.createReliablePipe()
            pipe = descriptors
            val writer = Thread({
                val output = ParcelFileDescriptor.AutoCloseOutputStream(descriptors[1])
                val timeout = streamTimer.schedule({
                    closeQuietly(descriptors[1])
                    closeQuietly(descriptors[0])
                }, STREAM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                try {
                    supplier().use { input ->
                        val chunk = ByteArray(CHUNK_BYTES)
                        var total = 0
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                            val count = input.read(chunk, 0, minOf(chunk.size, MAX_STREAM_BYTES - total + 1))
                            if (count == -1) break
                            if (count <= 0) throw IOException("Page stream made no progress")
                            if (count > MAX_STREAM_BYTES - total) throw IOException("Page stream exceeds limit")
                            output.write(chunk, 0, count)
                            total += count
                        }
                    }
                } catch (e: IOException) {
                    try {
                        descriptors[1].closeWithError("Page stream failed")
                    } catch (_: IOException) {
                    }
                } finally {
                    timeout.cancel(false)
                    closeQuietly(output)
                    writerPermits.release()
                }
            }, "PageDescriptorDto-PipeWriter").apply { isDaemon = true }
            writer.start()
            started = true
            pfd = descriptors[0]
            descriptors[0]
        } finally {
            if (!started) {
                pipe?.forEach(::closeQuietly)
                writerPermits.release()
            }
        }
    }

    operator fun component1(): Int = contractVersion
    operator fun component2(): String = json

    override fun equals(other: Any?): Boolean =
        this === other || other is PageDescriptorDto && contractVersion == other.contractVersion && json == other.json

    override fun hashCode(): Int = 31 * contractVersion + json.hashCode()

    override fun toString(): String =
        "PageDescriptorDto(contractVersion=$contractVersion, decodeFailure=$decodeFailure)"

    companion object {
        const val FLAG_PFD_STREAM = 1 shl 13
        const val FLAG_COMPRESSED_DEFLATE = 1 shl 14
        const val FLAG_COMPRESSED_GZIP = 1 shl 15
        const val VERSION_MASK = 0x00FF
        const val INLINE_THRESHOLD_BYTES = 64 * 1024
        const val COMPRESSION_THRESHOLD_BYTES = 128 * 1024
        const val MAX_JSON_BYTES = 4 * 1024 * 1024
        const val MAX_STREAM_BYTES = MAX_JSON_BYTES
        const val STREAM_TIMEOUT_MS = 10_000L
        const val PARAM_HOST_TRANSPORT = "_bp_host_transport"
        const val PARAM_REQUEST_ID = "_bp_request_id"
        const val TRANSPORT_TIERED = "tiered"
        private const val CODEC_MASK = FLAG_COMPRESSED_GZIP or FLAG_COMPRESSED_DEFLATE
        private val decodePermits = Semaphore(2)
        private val writerPermits = Semaphore(2)
        private val streamTimer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "PageDescriptorDto-Timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        @JvmStatic
        fun fitsInline(json: String): Boolean = inlineParcelSize(json.length) <= INLINE_THRESHOLD_BYTES

        private fun inlineParcelSize(chars: Int): Long = 8L + ((2L * (chars + 1L) + 3L) and -4L)

        @JvmStatic
        fun raw(json: String, baseVersion: Int = 1): PageDescriptorDto {
            requirePageSize(json)
            return PageDescriptorDto(contractVersion = baseVersion and VERSION_MASK, rawJson = json)
        }

        @JvmStatic
        fun pack(json: String, baseVersion: Int = 1): PageDescriptorDto {
            requirePageSize(json)
            val version = baseVersion and VERSION_MASK
            if (fitsInline(json)) return PageDescriptorDto(contractVersion = version, rawJson = json)
            val rawBytes = json.toByteArray(StandardCharsets.UTF_8)
            val compressed = try {
                val output = PageByteBuffer(COMPRESSION_THRESHOLD_BYTES)
                GZIPOutputStream(output).use { it.write(rawBytes) }
                output.toByteArray()
            } catch (_: PageReadException) {
                null
            }
            return if (compressed != null) {
                PageDescriptorDto(contractVersion = version or FLAG_COMPRESSED_GZIP, compressedBytes = compressed)
            } else {
                PageDescriptorDto(
                    contractVersion = version or FLAG_PFD_STREAM,
                    streamSupplier = { ByteArrayInputStream(rawBytes) },
                )
            }
        }

        private fun requirePageSize(json: String) {
            require(json.length <= MAX_JSON_BYTES) { "Page descriptor exceeds decoded size limit" }
            var bytes = 0
            var index = 0
            while (index < json.length) {
                val c = json[index++]
                bytes += when {
                    c < '\u0080' -> 1
                    c < '\u0800' -> 2
                    c.isHighSurrogate() && index < json.length && json[index].isLowSurrogate() -> {
                        index++
                        4
                    }
                    c.isSurrogate() -> 1
                    else -> 3
                }
                require(bytes <= MAX_JSON_BYTES) { "Page descriptor exceeds decoded size limit" }
            }
        }

        private fun validateVersion(version: Int) {
            require(version and (VERSION_MASK or FLAG_PFD_STREAM or CODEC_MASK).inv() == 0) { "Unknown transport flags" }
            require(version and CODEC_MASK != CODEC_MASK) { "Conflicting compression flags" }
        }

        private fun checkParcelLength(parcel: Parcel, maxLength: Int, string: Boolean): Int {
            val position = parcel.dataPosition()
            val length = parcel.readInt()
            val required = if (string) (length.toLong() + 1L) * 2L else length.toLong()
            if (length < 0 || length > maxLength || required > parcel.dataAvail().toLong()) {
                throw BadParcelableException("Invalid page payload length")
            }
            parcel.setDataPosition(position)
            return length
        }

        @JvmField
        val CREATOR = object : Parcelable.Creator<PageDescriptorDto> {
            override fun createFromParcel(parcel: Parcel): PageDescriptorDto {
                val version = parcel.readInt()
                try {
                    validateVersion(version)
                } catch (_: IllegalArgumentException) {
                    throw BadParcelableException("Invalid page transport flags")
                }
                return when {
                    version and FLAG_PFD_STREAM != 0 -> {
                        checkParcelLength(parcel, 64, string = true)
                        if (parcel.readString() != ParcelFileDescriptor::class.java.name) {
                            throw BadParcelableException("Expected page file descriptor")
                        }
                        val descriptor = ParcelFileDescriptor.CREATOR.createFromParcel(parcel)
                        PageDescriptorDto(contractVersion = version, pfd = descriptor)
                    }
                    version and CODEC_MASK != 0 -> {
                        checkParcelLength(parcel, COMPRESSION_THRESHOLD_BYTES, string = false)
                        val bytes = parcel.createByteArray() ?: throw BadParcelableException("Missing page bytes")
                        PageDescriptorDto(contractVersion = version, compressedBytes = bytes)
                    }
                    else -> {
                        val length = checkParcelLength(parcel, INLINE_THRESHOLD_BYTES / 2, string = true)
                        if (inlineParcelSize(length) > INLINE_THRESHOLD_BYTES) {
                            throw BadParcelableException("Raw page exceeds Binder budget")
                        }
                        val value = parcel.readString() ?: throw BadParcelableException("Missing page JSON")
                        PageDescriptorDto(contractVersion = version, rawJson = value)
                    }
                }
            }

            override fun newArray(size: Int): Array<PageDescriptorDto?> = arrayOfNulls(size)
        }
    }
}

fun String.toPageDescriptorDto(baseVersion: Int = 1): PageDescriptorDto =
    PageDescriptorDto.pack(this, baseVersion)

private const val CHUNK_BYTES = 8192

private class PageReadException(val reason: String) : IOException(reason)

private fun closeQuietly(closeable: Closeable?) {
    try {
        closeable?.close()
    } catch (_: IOException) {
    }
}

private fun checkDeadline(deadline: Long) {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    if (System.nanoTime() - deadline >= 0) throw PageReadException("timeout")
}

private class PageBoundedInputStream(
    private val source: InputStream,
    private val limit: Int,
    private val deadline: Long,
) : InputStream() {
    private var total = 0
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single, 0, 1) == -1) -1 else single[0].toInt() and 0xff

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        checkDeadline(deadline)
        val count = source.read(bytes, offset, minOf(length, limit - total + 1))
        checkDeadline(deadline)
        if (count == -1) return -1
        if (count <= 0) throw PageReadException("no-progress")
        if (count > limit - total) throw PageReadException("stream-size")
        total += count
        return count
    }

    override fun available(): Int = minOf(source.available(), limit - total)
    override fun close() = source.close()
}

private class PageByteBuffer(private val limit: Int) : ByteArrayOutputStream(CHUNK_BYTES) {
    override fun write(value: Int) {
        if (count == limit) throw PageReadException("decoded-size")
        super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > limit - count) throw PageReadException("decoded-size")
        super.write(bytes, offset, length)
    }

    fun utf8(): String {
        val input = ByteBuffer.wrap(buf, 0, count)
        val chars = CharBuffer.allocate(CHUNK_BYTES)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        while (true) {
            val result = decoder.decode(input, chars, true)
            if (result.isError) result.throwException()
            if (result.isUnderflow) break
            chars.clear()
        }
        return String(buf, 0, count, StandardCharsets.UTF_8)
    }
}

private fun InputStream.readBoundedUtf8(limit: Int, deadline: Long): String {
    val output = PageByteBuffer(limit)
    val chunk = ByteArray(CHUNK_BYTES)
    var total = 0
    while (true) {
        checkDeadline(deadline)
        val count = read(chunk, 0, minOf(chunk.size, limit - total + 1))
        checkDeadline(deadline)
        if (count == -1) break
        if (count <= 0) throw PageReadException("no-progress")
        output.write(chunk, 0, count)
        total += count
    }
    return output.utf8().also { checkDeadline(deadline) }
}
