package `is`.xyz.mpv.browser.upnp

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.MediaFileFilter
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.ThumbnailRef
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

object DidlLiteParser {
    private val EXTRA_NAMESPACES = mapOf(
        "dc" to "http://purl.org/dc/elements/1.1/",
        "upnp" to "urn:schemas-upnp-org:metadata-1-0/upnp/",
        "dlna" to "urn:schemas-dlna-org:metadata-1-0/",
        "sec" to "http://www.sec.co.kr/",
        "pv" to "http://www.pv.com/pvns/",
    )

    fun parse(didlXml: String, parentLocation: BrowseLocation.UpnpFolder): List<BrowseItem> {
        if (didlXml.isBlank()) return emptyList()
        val doc = parseDocumentTolerantly(didlXml) ?: return emptyList()
        val root = doc.documentElement ?: return emptyList()
        val items = mutableListOf<BrowseItem>()
        val children = root.childNodes

        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val el = node as Element
            when (el.localName ?: el.tagName) {
                "container" -> parseContainer(el, parentLocation)?.let { items += it }
                "item" -> parseItem(el)?.let { items += it }
            }
        }
        return items
    }

    private fun parseContainer(el: Element, parent: BrowseLocation.UpnpFolder): BrowseItem? {
        val id = el.getAttribute("id").takeIf { it.isNotBlank() } ?: return null
        val title = firstChildText(el, "title") ?: id
        val dateMs = parseIsoDateMs(firstChildText(el, "date"))
        val artUrl = pickBestAlbumArt(el)
        return BrowseItem(
            id = "${parent.server.id}:$id",
            name = title,
            kind = ItemKind.FOLDER,
            lastModifiedMs = dateMs,
            thumbnail = artUrl?.let { ThumbnailRef.HttpUrl(it) },
            childLocation = parent.child(id, title),
        )
    }

    private fun parseItem(el: Element): BrowseItem? {
        val id = el.getAttribute("id").takeIf { it.isNotBlank() } ?: return null
        val upnpClass = firstChildText(el, "class").orEmpty().lowercase()
        if (upnpClass.startsWith("object.item.imageitem")) return null

        val resources = directChildren(el, "res")
        val playableRes = pickPlayableResource(resources) ?: return null
        val url = playableRes.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val protocolInfo = playableRes.getAttribute("protocolInfo").lowercase()
        val sizeBytes = playableRes.getAttribute("size").toLongOrNull() ?: 0L
        val rawTitle = firstChildText(el, "title")
        val fallbackName = runCatching { URI(url).path?.substringAfterLast('/') }.getOrNull().orEmpty()
        val title = rawTitle?.takeIf { it.isNotBlank() } ?: fallbackName.ifEmpty { id }

        val kind = when {
            upnpClass.startsWith("object.item.audioitem") || protocolInfo.contains(":audio/") -> ItemKind.AUDIO
            upnpClass.startsWith("object.item.playlistitem") -> ItemKind.PLAYLIST
            upnpClass.startsWith("object.item.videoitem") || protocolInfo.contains(":video/") -> ItemKind.VIDEO
            else -> MediaFileFilter.classifyPlayableKind(fallbackName) ?: ItemKind.VIDEO
        }

        val thumbUrl = pickBestAlbumArt(el) ?: pickImageResource(resources)
        val dateMs = parseIsoDateMs(firstChildText(el, "date"))
        return BrowseItem(
            id = id,
            name = title,
            kind = kind,
            sizeBytes = sizeBytes,
            lastModifiedMs = dateMs,
            thumbnail = thumbUrl?.let { ThumbnailRef.HttpUrl(it) },
            playbackTarget = PlaybackTarget.DirectUrl(url, title),
        )
    }

    private fun pickPlayableResource(resources: List<Element>): Element? {
        var fallback: Element? = null
        for (res in resources) {
            val url = res.textContent?.trim().orEmpty()
            if (url.isEmpty()) continue
            val proto = res.getAttribute("protocolInfo").lowercase()
            if (proto.contains(":image/")) continue
            if (proto.contains(":video/") || proto.contains(":audio/") || proto.contains(":application/")) {
                return res
            }
            if (fallback == null) fallback = res
        }
        return fallback
    }

    private fun pickBestAlbumArt(el: Element): String? {
        val arts = directChildren(el, "albumArtURI")
        var best: String? = null
        var bestScore = -1
        for (art in arts) {
            val url = art.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val profile = art.getAttributeNS("urn:schemas-dlna-org:metadata-1-0/", "profileID")
                .ifEmpty { art.getAttribute("dlna:profileID") }
                .uppercase()
            val score = when {
                profile.contains("JPEG_TN") || profile.contains("PNG_TN") -> 3
                profile.contains("JPEG_SM") || profile.contains("PNG_SM") -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                best = url
            }
        }
        return best
    }

    private fun pickImageResource(resources: List<Element>): String? {
        var best: String? = null
        var bestScore = -1
        for (res in resources) {
            val proto = res.getAttribute("protocolInfo").lowercase()
            if (!proto.contains(":image/")) continue
            val url = res.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val score = if (proto.contains("jpeg_tn") || proto.contains("png_tn")) 2 else 1
            if (score > bestScore) {
                bestScore = score
                best = url
            }
        }
        return best
    }

    private fun parseDocumentTolerantly(xml: String): Document? {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        runCatching {
            return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        }
        val injected = injectMissingNamespaces(xml)
        return runCatching {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8)))
        }.getOrNull()
    }

    // Some UPnP servers omit xmlns:* declarations (e.g. sec:, dlna:) inside embedded DIDL-Lite fragments.
    private fun injectMissingNamespaces(xml: String): String {
        val idx = xml.indexOf("<DIDL-Lite")
        if (idx < 0) return xml
        val close = xml.indexOf('>', idx)
        if (close < 0) return xml
        val tag = xml.substring(idx, close)
        val missing = EXTRA_NAMESPACES.entries
            .filter { (prefix, _) -> !tag.contains("xmlns:$prefix=") }
            .joinToString(" ") { (prefix, uri) -> """xmlns:$prefix="$uri"""" }
        if (missing.isEmpty()) return xml
        return xml.substring(0, close) + " " + missing + xml.substring(close)
    }

    private fun directChildren(parent: Element, localName: String): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                val el = node as Element
                val name = el.localName ?: el.tagName.substringAfter(':')
                if (name == localName) out += el
            }
        }
        return out
    }

    private fun firstChildText(parent: Element, localName: String): String? =
        directChildren(parent, localName).firstOrNull()?.textContent?.trim()

    internal fun parseIsoDateMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val trimmed = raw.trim()
        val formats = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd",
        )
        for (pattern in formats) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val parsed = runCatching { sdf.parse(trimmed)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }
}
