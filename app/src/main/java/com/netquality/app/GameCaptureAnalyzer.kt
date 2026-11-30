package com.netquality.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.max

/**
 * Offline PCAP / PCAPNG endpoint analyzer.
 * Parses packet metadata only; payload bytes are never retained.
 */
object GameCaptureAnalyzer {
    data class Candidate(
        val ip: String,
        val port: Int,
        val protocol: String,
        val sentPackets: Int,
        val receivedPackets: Int,
        val sentBytes: Long,
        val receivedBytes: Long,
        val firstMillis: Long,
        val lastMillis: Long,
        val confidence: String,
        val score: Double
    ) {
        val totalPackets: Int get() = sentPackets + receivedPackets
        val totalBytes: Long get() = sentBytes + receivedBytes
        val durationSeconds: Double get() = max(0L, lastMillis - firstMillis) / 1000.0
    }

    data class Result(
        val format: String,
        val packetsRead: Int,
        val packetsParsed: Int,
        val candidates: List<Candidate>,
        val note: String
    )

    private data class FlowKey(val ip: String, val port: Int, val protocol: String)
    private data class MutableFlow(
        var sentPackets: Int = 0,
        var receivedPackets: Int = 0,
        var sentBytes: Long = 0,
        var receivedBytes: Long = 0,
        var firstMillis: Long = Long.MAX_VALUE,
        var lastMillis: Long = 0
    )

    fun analyze(data: ByteArray): Result {
        require(data.size >= 24) { "فایل ضبط‌شده ناقص یا خالی است." }
        val flows = LinkedHashMap<FlowKey, MutableFlow>()
        var packetsRead = 0
        var packetsParsed = 0
        val format: String
        if (isPcapNg(data)) {
            format = "PCAPNG"
            packetsRead = parsePcapNg(data, flows) { parsed -> packetsParsed += parsed }
        } else {
            format = "PCAP"
            val parsed = parseClassicPcap(data, flows)
            packetsRead = parsed.first
            packetsParsed = parsed.second
        }
        val candidates = flows.entries.map { (key, value) ->
            val udpWeight = if (key.protocol == "UDP") 1.35 else 1.0
            val bidirectional = if (value.sentPackets > 0 && value.receivedPackets > 0) 1.7 else 0.72
            val score = (value.sentPackets + value.receivedPackets * 1.0 +
                (value.sentBytes + value.receivedBytes).toDouble() / 1200.0) * udpWeight * bidirectional
            val confidence = when {
                key.protocol == "UDP" && value.sentPackets >= 20 && value.receivedPackets >= 20 &&
                    value.lastMillis - value.firstMillis >= 15000 -> "زیاد"
                key.protocol == "UDP" && value.sentPackets >= 5 && value.receivedPackets >= 5 -> "متوسط"
                value.sentPackets + value.receivedPackets >= 10 -> "متوسط"
                else -> "کم"
            }
            Candidate(
                key.ip, key.port, key.protocol,
                value.sentPackets, value.receivedPackets,
                value.sentBytes, value.receivedBytes,
                if (value.firstMillis == Long.MAX_VALUE) 0 else value.firstMillis,
                value.lastMillis, confidence, score
            )
        }.sortedByDescending { it.score }.take(30)

        return Result(
            format, packetsRead, packetsParsed, candidates,
            "رتبه‌بندی بر اساس حجم و تعداد بسته‌ها، دوطرفه بودن و استمرار ارتباط است؛ تشخیص سرور مسابقه قطعی نیست."
        )
    }

    private fun isPcapNg(data: ByteArray): Boolean =
        data.size >= 4 && u8(data[0]) == 0x0A && u8(data[1]) == 0x0D &&
            u8(data[2]) == 0x0D && u8(data[3]) == 0x0A

    private fun parseClassicPcap(data: ByteArray, flows: MutableMap<FlowKey, MutableFlow>): Pair<Int, Int> {
        val magic = ((u8(data[0]).toLong() shl 24) or (u8(data[1]).toLong() shl 16) or
            (u8(data[2]).toLong() shl 8) or u8(data[3]).toLong())
        val order = when (magic) {
            0xA1B2C3D4L, 0xA1B23C4DL -> ByteOrder.BIG_ENDIAN
            0xD4C3B2A1L, 0x4D3CB2A1L -> ByteOrder.LITTLE_ENDIAN
            else -> throw IllegalArgumentException("فرمت فایل PCAP/PCAPNG شناخته نشد.")
        }
        val nanoPrecision = magic == 0xA1B23C4DL || magic == 0x4D3CB2A1L
        val b = ByteBuffer.wrap(data).order(order)
        val linkType = b.getInt(20)
        var offset = 24
        var read = 0
        var parsed = 0
        while (offset + 16 <= data.size) {
            val sec = b.getInt(offset).toLong() and 0xffffffffL
            val fraction = b.getInt(offset + 4).toLong() and 0xffffffffL
            val captured = b.getInt(offset + 8)
            if (captured < 0 || captured > data.size - offset - 16) break
            val packetOffset = offset + 16
            read++
            val fractionMillis = if (nanoPrecision) fraction / 1_000_000L else fraction / 1_000L
            if (parseFrame(data, packetOffset, captured, linkType, sec * 1000L + fractionMillis, flows)) parsed++
            offset = packetOffset + captured
        }
        return read to parsed
    }

    private fun parsePcapNg(
        data: ByteArray,
        flows: MutableMap<FlowKey, MutableFlow>,
        onParsed: (Int) -> Unit
    ): Int {
        var offset = 0
        var order = ByteOrder.LITTLE_ENDIAN
        val linkTypes = ArrayList<Int>()
        var read = 0
        var parsed = 0
        while (offset + 12 <= data.size) {
            val isSection = u8(data[offset]) == 0x0A && u8(data[offset + 1]) == 0x0D &&
                u8(data[offset + 2]) == 0x0D && u8(data[offset + 3]) == 0x0A
            if (isSection) {
                val bom = ((u8(data[offset + 8]) shl 24) or (u8(data[offset + 9]) shl 16) or
                    (u8(data[offset + 10]) shl 8) or u8(data[offset + 11]))
                order = when (bom) {
                    0x1A2B3C4D -> ByteOrder.BIG_ENDIAN
                    0x4D3C2B1A -> ByteOrder.LITTLE_ENDIAN
                    else -> throw IllegalArgumentException("ترتیب بایت PCAPNG معتبر نیست.")
                }
                linkTypes.clear()
            }
            val b = ByteBuffer.wrap(data).order(order)
            val blockType = b.getInt(offset)
            val blockLength = b.getInt(offset + 4)
            if (blockLength < 12 || blockLength > data.size - offset || blockLength % 4 != 0) break
            when (blockType) {
                1 -> { // Interface Description Block
                    if (blockLength >= 20) linkTypes.add(b.getShort(offset + 8).toInt() and 0xffff)
                }
                6 -> { // Enhanced Packet Block
                    if (blockLength >= 32) {
                        val iface = b.getInt(offset + 8)
                        val high = b.getInt(offset + 12).toLong() and 0xffffffffL
                        val low = b.getInt(offset + 16).toLong() and 0xffffffffL
                        val captured = b.getInt(offset + 20)
                        if (captured >= 0 && captured <= blockLength - 32 && iface in linkTypes.indices) {
                            val timestampMicros = ((high shl 32) or low) / 1000L
                            read++
                            if (parseFrame(data, offset + 28, captured, linkTypes[iface],
                                    timestampMicros / 1000L, flows)) parsed++
                        }
                    }
                }
            }
            offset += blockLength
        }
        onParsed(parsed)
        return read
    }

    private fun parseFrame(
        data: ByteArray, start: Int, length: Int, linkType: Int, timeMillis: Long,
        flows: MutableMap<FlowKey, MutableFlow>
    ): Boolean {
        if (length <= 0 || start < 0 || start + length > data.size) return false
        var pos = start
        var remaining = length
        var etherType = -1
        when (linkType) {
            1 -> {
                if (remaining < 14) return false
                etherType = u16(data, pos + 12)
                pos += 14; remaining -= 14
                while (etherType == 0x8100 || etherType == 0x88A8 || etherType == 0x9100) {
                    if (remaining < 4) return false
                    etherType = u16(data, pos + 2)
                    pos += 4; remaining -= 4
                }
            }
            101, 12 -> {
                val version = (u8(data[pos]) ushr 4)
                etherType = if (version == 4) 0x0800 else if (version == 6) 0x86DD else -1
            }
            113 -> {
                if (remaining < 16) return false
                etherType = u16(data, pos + 14)
                pos += 16; remaining -= 16
            }
            276 -> {
                if (remaining < 20) return false
                etherType = u16(data, pos)
                pos += 20; remaining -= 20
            }
            else -> return false
        }

        var srcIp: String
        var dstIp: String
        var protocolNumber: Int
        var ipHeaderLength: Int
        var ipPacketBytes: Int
        if (etherType == 0x0800) {
            if (remaining < 20 || (u8(data[pos]) ushr 4) != 4) return false
            ipHeaderLength = (u8(data[pos]) and 0x0f) * 4
            if (ipHeaderLength < 20 || remaining < ipHeaderLength) return false
            val fragment = u16(data, pos + 6)
            if ((fragment and 0x1fff) != 0) return false
            protocolNumber = u8(data[pos + 9])
            srcIp = ipv4(data, pos + 12)
            dstIp = ipv4(data, pos + 16)
            val totalLength = u16(data, pos + 2)
            ipPacketBytes = minOf(remaining, totalLength)
            remaining = ipPacketBytes
            pos += ipHeaderLength
            remaining -= ipHeaderLength
        } else if (etherType == 0x86DD) {
            if (remaining < 40 || (u8(data[pos]) ushr 4) != 6) return false
            protocolNumber = u8(data[pos + 6])
            srcIp = ipv6(data, pos + 8)
            dstIp = ipv6(data, pos + 24)
            ipPacketBytes = minOf(remaining, 40 + u16(data, pos + 4))
            remaining = ipPacketBytes
            pos += 40
            remaining -= 40
            // Extension headers are intentionally not followed in this first parser version.
            if (protocolNumber != 6 && protocolNumber != 17) return false
        } else return false

        if (protocolNumber != 6 && protocolNumber != 17) return false
        val headerNeeded = if (protocolNumber == 6) 20 else 8
        if (remaining < headerNeeded) return false
        val srcPort = u16(data, pos)
        val dstPort = u16(data, pos + 2)
        val protocol = if (protocolNumber == 17) "UDP" else "TCP"
        val srcLocal = isLocalAddress(srcIp)
        val dstLocal = isLocalAddress(dstIp)
        val outgoing = when {
            srcLocal && !dstLocal -> true
            dstLocal && !srcLocal -> false
            else -> true
        }
        val remoteIp = if (outgoing) dstIp else srcIp
        val remotePort = if (outgoing) dstPort else srcPort
        if (remotePort == 0 || remoteIp == "0.0.0.0" || remoteIp == "::") return false
        val key = FlowKey(remoteIp, remotePort, protocol)
        val flow = flows.getOrPut(key) { MutableFlow() }
        if (outgoing) {
            flow.sentPackets++
            flow.sentBytes += ipPacketBytes.toLong()
        } else {
            flow.receivedPackets++
            flow.receivedBytes += ipPacketBytes.toLong()
        }
        flow.firstMillis = minOf(flow.firstMillis, timeMillis)
        flow.lastMillis = max(flow.lastMillis, timeMillis)
        return true
    }

    private fun isLocalAddress(ip: String): Boolean {
        if (ip.contains(":")) {
            val v = ip.lowercase(Locale.US)
            return v.startsWith("fc") || v.startsWith("fd") || v.startsWith("fe80:")
        }
        val p = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 ||
            (p[0] == 172 && p[1] in 16..31) ||
            (p[0] == 192 && p[1] == 168) ||
            (p[0] == 100 && p[1] in 64..127) ||
            p[0] == 127
    }

    private fun ipv4(data: ByteArray, offset: Int): String =
        (0..3).joinToString(".") { (u8(data[offset + it]).toString()) }

    private fun ipv6(data: ByteArray, offset: Int): String =
        (0..7).joinToString(":") { Integer.toHexString(u16(data, offset + it * 2)) }

    private fun u8(v: Byte): Int = v.toInt() and 0xff
    private fun u16(data: ByteArray, offset: Int): Int =
        (u8(data[offset]) shl 8) or u8(data[offset + 1])
}
