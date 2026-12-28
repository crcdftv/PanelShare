package com.panelshare

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

object StreamProtocol {

    const val DEFAULT_PORT = 5555
    const val MAGIC = 0x50534831

    const val TYPE_CODEC_CONFIG = 0
    const val TYPE_KEYFRAME = 1
    const val TYPE_DELTA = 2
    const val TYPE_RESOLUTION = 3
    const val TYPE_KEEPALIVE = 4

    const val FRAME_HEADER_SIZE = 16
    const val STREAM_HEADER_SIZE = 16

    data class StreamInfo(
        val width: Int,
        val height: Int,
        val profile: Int,
        val level: Int
    )

    data class Frame(
        val type: Int,
        val ptsMs: Long,
        val payload: ByteArray
    )

    fun writeStreamHeader(
        out: DataOutputStream,
        width: Int,
        height: Int,
        profile: Int,
        level: Int
    ) {
        out.writeInt(MAGIC)
        out.writeInt(width)
        out.writeInt(height)
        out.writeShort(profile)
        out.writeShort(level)
        out.flush()
    }

    fun readStreamHeader(input: DataInputStream): StreamInfo? {
        val magic = input.readInt()
        if (magic != MAGIC) return null
        val width = input.readInt()
        val height = input.readInt()
        val profile = input.readShort().toInt() and 0xFFFF
        val level = input.readShort().toInt() and 0xFFFF
        return StreamInfo(width, height, profile, level)
    }

    fun writeFrame(out: DataOutputStream, type: Int, ptsMs: Long, payload: ByteArray) {
        out.writeByte(type)
        out.writeByte(0)
        out.writeShort(0)
        out.writeLong(ptsMs)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }

    fun readFrame(input: DataInputStream): Frame? {
        val type = input.readUnsignedByte()
        input.readUnsignedByte()
        input.readShort()
        val ptsMs = input.readLong()
        val length = input.readInt()
        if (length < 0 || length > MAX_PAYLOAD) return null
        val payload = ByteArray(length)
        input.readFully(payload)
        return Frame(type, ptsMs, payload)
    }

    fun writeResolution(out: DataOutputStream, width: Int, height: Int) {
        writeFrame(out, TYPE_RESOLUTION, 0L, buildResolutionPayload(width, height))
    }

    fun buildResolutionPayload(width: Int, height: Int): ByteArray {
        val payload = ByteArray(8)
        putInt(payload, 0, width)
        putInt(payload, 4, height)
        return payload
    }

    fun readResolution(payload: ByteArray): Pair<Int, Int> {
        if (payload.size < 8) return 0 to 0
        return getInt(payload, 0) to getInt(payload, 4)
    }

    fun writeCodecConfig(out: DataOutputStream, sps: ByteArray?, pps: ByteArray?) {
        val payload = buildCodecConfig(sps, pps)
        if (payload.isEmpty()) return
        writeFrame(out, TYPE_CODEC_CONFIG, 0L, payload)
    }

    fun buildCodecConfig(sps: ByteArray?, pps: ByteArray?): ByteArray {
        val blobs = ArrayList<ByteArray>()
        if (sps != null && sps.isNotEmpty()) blobs.add(sps)
        if (pps != null && pps.isNotEmpty()) blobs.add(pps)
        if (blobs.isEmpty()) return ByteArray(0)
        val payload = ByteArray(1 + blobs.sumOf { 2 + it.size })
        payload[0] = blobs.size.toByte()
        var offset = 1
        for (blob in blobs) {
            payload[offset] = (blob.size shr 8).toByte()
            payload[offset + 1] = (blob.size and 0xFF).toByte()
            System.arraycopy(blob, 0, payload, offset + 2, blob.size)
            offset += 2 + blob.size
        }
        return payload
    }

    fun readCodecConfig(payload: ByteArray): List<ByteArray> {
        val blobs = ArrayList<ByteArray>()
        if (payload.isEmpty()) return blobs
        val count = payload[0].toInt() and 0xFF
        var offset = 1
        repeat(count) {
            if (offset + 2 > payload.size) return blobs
            val size = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
            offset += 2
            if (size <= 0 || offset + size > payload.size) return blobs
            blobs.add(payload.copyOfRange(offset, offset + size))
            offset += size
        }
        return blobs
    }

    fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>()
        var start = -1
        var i = 0
        while (i + 2 < data.size) {
            val isThree = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            val isFour = data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && i + 3 < data.size && data[i + 3] == 1.toByte()
            if (isThree || isFour) {
                if (start >= 0 && i > start) nals.add(data.copyOfRange(start, i))
                start = i
                i += if (isFour) 4 else 3
            } else {
                i++
            }
        }
        if (start >= 0 && start < data.size) nals.add(data.copyOfRange(start, data.size))
        return nals
    }

    fun extractParameterSets(data: ByteArray): Pair<ByteArray?, ByteArray?> {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in splitAnnexB(data)) {
            if (nal.isEmpty()) continue
            val header = nalHeaderOffset(nal)
            if (header >= nal.size) continue
            val type = nal[header].toInt() and 0x1F
            when (type) {
                7 -> sps = nal
                8 -> pps = nal
            }
        }
        return sps to pps
    }

    private fun nalHeaderOffset(nal: ByteArray): Int {
        var i = 0
        while (i + 2 < nal.size) {
            if (nal[i] == 0.toByte() && nal[i + 1] == 0.toByte()) {
                if (nal[i + 2] == 1.toByte()) return i + 3
                if (nal[i + 2] == 0.toByte() && i + 3 < nal.size && nal[i + 3] == 1.toByte()) return i + 4
            }
            i++
        }
        return 0
    }

    fun hasStartCode(data: ByteArray): Boolean {
        if (data.size < 4) return false
        return data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte()))
    }

    private fun putInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value shr 24).toByte()
        target[offset + 1] = (value shr 16).toByte()
        target[offset + 2] = (value shr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun getInt(source: ByteArray, offset: Int): Int {
        return ((source[offset].toInt() and 0xFF) shl 24) or
            ((source[offset + 1].toInt() and 0xFF) shl 16) or
            ((source[offset + 2].toInt() and 0xFF) shl 8) or
            (source[offset + 3].toInt() and 0xFF)
    }

    private const val MAX_PAYLOAD = 32 * 1024 * 1024
}

fun Throwable.ignoreIo(): String {
    return message ?: javaClass.simpleName
}

class StreamClosedException(message: String) : IOException(message)
