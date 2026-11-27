package `is`.xyz.mpv.browser.upnp

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

class UpnpClient {
    data class BoundedBrowseResult(
        val items: List<BrowseItem>,
        val truncated: Boolean,
    )

    suspend fun browse(location: BrowseLocation.UpnpFolder): List<BrowseItem> =
        browseBounded(location).items

    suspend fun browseBounded(
        location: BrowseLocation.UpnpFolder,
        deadlineMs: Long? = null,
        clockMs: () -> Long = { System.currentTimeMillis() },
    ): BoundedBrowseResult = withContext(Dispatchers.IO) {
        val controlUrl = location.server.controlUrl
            ?: throw IOException("Missing UPnP control URL for ${location.server.name}")
        val serviceType = location.server.serviceType ?: DEFAULT_CONTENT_DIR_SERVICE

        val allItems = mutableListOf<BrowseItem>()
        var startingIndex = 0
        var totalMatches = Int.MAX_VALUE
        var truncated = false

        while (startingIndex < totalMatches) {
            currentCoroutineContext().ensureActive()
            if (deadlineMs != null && startingIndex > 0 && clockMs() >= deadlineMs) {
                truncated = true
                break
            }
            val page = browsePage(controlUrl, serviceType, location.objectId, startingIndex, PAGE_SIZE)
            val parsed = DidlLiteParser.parse(page.resultXml, location)
            allItems += parsed
            if (page.numberReturned <= 0) break
            startingIndex += page.numberReturned
            totalMatches = page.totalMatches
            if (page.totalMatches <= 0) break
            if (deadlineMs != null && startingIndex < totalMatches && clockMs() >= deadlineMs) {
                truncated = true
                break
            }
        }
        BoundedBrowseResult(allItems, truncated)
    }

    private data class SoapBrowsePage(
        val resultXml: String,
        val numberReturned: Int,
        val totalMatches: Int,
    )

    private fun browsePage(
        controlUrl: String,
        serviceType: String,
        objectId: String,
        startingIndex: Int,
        requestedCount: Int,
    ): SoapBrowsePage {
        val soapBody = buildBrowseEnvelope(serviceType, objectId, startingIndex, requestedCount)
        val conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 10000
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"$serviceType#Browse\"")
        }

        val respBytes = try {
            conn.outputStream.use { it.write(soapBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) }.getOrNull()
                throw IOException("UPnP Browse HTTP $code: ${err.orEmpty()}")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }

        return parseSoapBrowseResponse(respBytes)
    }

    private fun parseSoapBrowseResponse(xmlBytes: ByteArray): SoapBrowsePage {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val result = findElementText(doc.documentElement, "Result").orEmpty()
        val returned = findElementText(doc.documentElement, "NumberReturned")?.toIntOrNull() ?: 0
        val total = findElementText(doc.documentElement, "TotalMatches")?.toIntOrNull() ?: returned
        return SoapBrowsePage(result, returned, total)
    }

    private fun findElementText(root: Element, localName: String): String? {
        val stack = ArrayDeque<Element>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeFirst()
            val name = cur.localName ?: cur.tagName.substringAfter(':')
            if (name == localName) return cur.textContent
            val children = cur.childNodes
            for (i in 0 until children.length) {
                val n = children.item(i)
                if (n.nodeType == Node.ELEMENT_NODE) {
                    stack.addLast(n as Element)
                }
            }
        }
        return null
    }

    private fun buildBrowseEnvelope(
        serviceType: String,
        objectId: String,
        startingIndex: Int,
        requestedCount: Int,
    ): String {
        val escapedId = escapeXml(objectId)
        val escapedSvc = escapeXml(serviceType)
        return """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body>""" +
            """<u:Browse xmlns:u="$escapedSvc">""" +
            """<ObjectID>$escapedId</ObjectID>""" +
            """<BrowseFlag>BrowseDirectChildren</BrowseFlag>""" +
            """<Filter>*</Filter>""" +
            """<StartingIndex>$startingIndex</StartingIndex>""" +
            """<RequestedCount>$requestedCount</RequestedCount>""" +
            """<SortCriteria></SortCriteria>""" +
            """</u:Browse>""" +
            """</s:Body>""" +
            """</s:Envelope>"""
    }

    private fun escapeXml(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    companion object {
        private const val DEFAULT_CONTENT_DIR_SERVICE = "urn:schemas-upnp-org:service:ContentDirectory:1"
        private const val PAGE_SIZE = 200
    }
}
