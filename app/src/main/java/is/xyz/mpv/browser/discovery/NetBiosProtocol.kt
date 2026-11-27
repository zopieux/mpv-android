package `is`.xyz.mpv.browser.discovery

import java.net.Inet4Address
import java.net.InetAddress

data class NetBiosNameRecord(
    val name: String,
    val suffix: Int,
    val isGroup: Boolean,
)

data class NetBiosNodeInfo(
    val serverName: String,
    val workgroup: String?,
    val records: List<NetBiosNameRecord>,
)

object NetBiosProtocol {
    private val WILDCARD_ENCODED = "*".padEnd(16, '\u0000')
        .toByteArray(Charsets.US_ASCII)
        .let { encodeNetBiosName(it) }

    fun encodeNetBiosName(raw16: ByteArray): ByteArray {
        val out = ByteArray(34)
        out[0] = 32
        for (i in 0 until 16) {
            val b = if (i < raw16.size) raw16[i].toInt() and 0xFF else 0
            out[1 + i * 2] = ('A'.code + ((b ushr 4) and 0x0F)).toByte()
            out[2 + i * 2] = ('A'.code + (b and 0x0F)).toByte()
        }
        out[33] = 0
        return out
    }

    fun buildWildcardNameQuery(txId: Int): ByteArray =
        buildQuery(txId, flags = 0x0110, qtype = 0x0020)

    fun buildNodeStatusQuery(txId: Int): ByteArray =
        buildQuery(txId, flags = 0x0000, qtype = 0x0021)

    private fun buildQuery(txId: Int, flags: Int, qtype: Int): ByteArray {
        val out = ByteArray(12 + WILDCARD_ENCODED.size + 4)
        putU16(out, 0, txId)
        putU16(out, 2, flags)
        putU16(out, 4, 1)
        System.arraycopy(WILDCARD_ENCODED, 0, out, 12, WILDCARD_ENCODED.size)
        val tail = 12 + WILDCARD_ENCODED.size
        putU16(out, tail, qtype)
        putU16(out, tail + 2, 0x0001)
        return out
    }

    fun parseNameQueryResponse(data: ByteArray, length: Int): Inet4Address? {
        if (length < 12) return null
        val flags = u16(data, 2)
        if ((flags and 0x8000) == 0) return null
        val qdCount = u16(data, 4)
        val anCount = u16(data, 6)
        if (anCount <= 0) return null

        var pos = skipQuestions(data, length, 12, qdCount) ?: return null
        for (i in 0 until anCount) {
            pos = skipName(data, length, pos) ?: return null
            if (pos + 10 > length) return null
            val type = u16(data, pos)
            val rdLength = u16(data, pos + 8)
            pos += 10
            if (pos + rdLength > length) return null
            if (type == 0x0020 && rdLength >= 6) {
                val ipBytes = data.copyOfRange(pos + rdLength - 4, pos + rdLength)
                return InetAddress.getByAddress(ipBytes) as? Inet4Address
            }
            pos += rdLength
        }
        return null
    }

    fun parseNodeStatusResponse(data: ByteArray, length: Int): NetBiosNodeInfo? {
        if (length < 12) return null
        val flags = u16(data, 2)
        if ((flags and 0x8000) == 0) return null
        val qdCount = u16(data, 4)
        val anCount = u16(data, 6)
        if (anCount <= 0) return null

        var pos = skipQuestions(data, length, 12, qdCount) ?: return null
        for (i in 0 until anCount) {
            pos = skipName(data, length, pos) ?: return null
            if (pos + 10 > length) return null
            val type = u16(data, pos)
            val rdLength = u16(data, pos + 8)
            pos += 10
            if (pos + rdLength > length) return null
            if (type == 0x0021 && rdLength >= 1) {
                val numNames = data[pos].toInt() and 0xFF
                val recordsStart = pos + 1
                if (recordsStart + numNames * 18 > pos + rdLength) return null
                val records = ArrayList<NetBiosNameRecord>(numNames)
                for (n in 0 until numNames) {
                    val off = recordsStart + n * 18
                    val name = String(data, off, 15, Charsets.US_ASCII).trim()
                    val suffix = data[off + 15].toInt() and 0xFF
                    val nameFlags = u16(data, off + 16)
                    val isGroup = (nameFlags and 0x8000) != 0
                    if (name.isNotEmpty()) {
                        records += NetBiosNameRecord(name, suffix, isGroup)
                    }
                }
                val fileServer = records.firstOrNull { !it.isGroup && it.suffix == 0x20 }?.name
                    ?: records.firstOrNull { !it.isGroup && it.suffix == 0x00 }?.name
                    ?: return null
                val workgroup = records.firstOrNull { it.isGroup && it.suffix == 0x00 }?.name
                return NetBiosNodeInfo(fileServer, workgroup, records)
            }
            pos += rdLength
        }
        return null
    }

    private fun skipQuestions(data: ByteArray, length: Int, start: Int, count: Int): Int? {
        var pos = start
        for (i in 0 until count) {
            pos = skipName(data, length, pos) ?: return null
            if (pos + 4 > length) return null
            pos += 4
        }
        return pos
    }

    private fun skipName(data: ByteArray, length: Int, start: Int): Int? {
        var pos = start
        var guard = 0
        while (pos < length && guard++ < 64) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) {
                return if (pos + 2 <= length) pos + 2 else null
            }
            pos += 1 + len
        }
        return null
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun putU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }
}
