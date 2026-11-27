package `is`.xyz.mpv.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import `is`.xyz.mpv.browser.discovery.NetBiosProtocol
import java.io.ByteArrayOutputStream

class NetBiosProtocolTest {
    @Test
    fun parsesNameQueryAndNodeStatusResponses() {
        val wildcard = NetBiosProtocol.buildWildcardNameQuery(0x4242)
        assertEquals(50, wildcard.size)

        val encodedStar = NetBiosProtocol.encodeNetBiosName("*".padEnd(16, '\u0000').toByteArray(Charsets.US_ASCII))
        val nbResp = ByteArrayOutputStream().apply {
            // Header: txId=0x4242, flags=0x8580, qd=0, an=1, ns=0, ar=0
            write(byteArrayOf(0x42, 0x42, 0x85.toByte(), 0x80.toByte(), 0, 0, 0, 1, 0, 0, 0, 0))
            write(encodedStar)
            // type=0x0020, class=0x0001, ttl=300, rdlength=6, flags=0, ip=192.168.1.10
            write(byteArrayOf(0, 0x20, 0, 1, 0, 0, 1, 0x2C, 0, 6, 0, 0, 192.toByte(), 168.toByte(), 1, 10))
        }.toByteArray()

        val resolvedIp = NetBiosProtocol.parseNameQueryResponse(nbResp, nbResp.size)
        assertEquals("192.168.1.10", resolvedIp?.hostAddress)

        // Matches NAS NBSTAT layout: WORKGROUP<0x00> group + NAS<0x20> file server + NAS<0x00>.
        val records = ByteArrayOutputStream().apply {
            write(3) // 3 records
            write("WORKGROUP      ".toByteArray(Charsets.US_ASCII))
            write(0x00)
            write(byteArrayOf(0x84.toByte(), 0x00)) // group flag
            write("NAS            ".toByteArray(Charsets.US_ASCII))
            write(0x00)
            write(byteArrayOf(0x04, 0x00))
            write("NAS            ".toByteArray(Charsets.US_ASCII))
            write(0x20)
            write(byteArrayOf(0x04, 0x00))
            write(ByteArray(46)) // statistics tail
        }.toByteArray()

        val nbstatResp = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x13, 0x37, 0x84.toByte(), 0x00, 0, 0, 0, 1, 0, 0, 0, 0))
            write(encodedStar)
            write(byteArrayOf(0, 0x21, 0, 1, 0, 0, 0, 0))
            write(byteArrayOf(((records.size ushr 8) and 0xFF).toByte(), (records.size and 0xFF).toByte()))
            write(records)
        }.toByteArray()

        val info = NetBiosProtocol.parseNodeStatusResponse(nbstatResp, nbstatResp.size)
        assertNotNull(info)
        assertEquals("NAS", info!!.serverName)
        assertEquals("WORKGROUP", info.workgroup)
    }
}
