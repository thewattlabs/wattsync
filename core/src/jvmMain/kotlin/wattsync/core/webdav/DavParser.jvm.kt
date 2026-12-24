package wattsync.core.webdav

import java.io.StringReader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

actual object DavParser {

    private fun hardenedFactory(): XMLInputFactory {
        val factory = XMLInputFactory.newInstance()
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false)
        factory.setProperty(XMLInputFactory.IS_COALESCING, false)
        return factory
    }

    actual fun parseMultistatus(xml: String): List<DavEntry> {
        val reader = hardenedFactory().createXMLStreamReader(StringReader(xml))
        try {
            return read(reader)
        } finally {
            reader.close()
        }
    }

    /**
     * A `sync-collection` report, read with the same hardened factory.
     *
     * Two things make this more than a multistatus read: a member's own `<status>` says whether it is gone (RFC 6578
     * removes a member by answering `404 Not Found` for it, with no properties at all), and a `<sync-token>` carries the
     * cursor for next time. Both live at different depths, so the reader tracks whether it is inside a `propstat` — a
     * `status` there is the property group's, not the member's.
     */
    actual fun parseSyncReport(xml: String): DavSyncReport {
        val reader = hardenedFactory().createXMLStreamReader(StringReader(xml))
        try {
            return readSyncReport(reader)
        } finally {
            reader.close()
        }
    }

    private fun readSyncReport(reader: javax.xml.stream.XMLStreamReader): DavSyncReport {
        val members = mutableListOf<DavSyncMember>()
        var token: String? = null
        var truncated = false
        var inResponse = false
        var inPropstat = false
        var href: String? = null
        var etag: String? = null
        var contentLength: Long? = null
        var lastModified: String? = null
        var isCollection = false
        var status: String? = null
        var currentText: StringBuilder? = null
        while (reader.hasNext()) {
            when (reader.next()) {
                XMLStreamConstants.START_ELEMENT -> {
                    when (reader.localName) {
                        "response" -> {
                            inResponse = true
                            href = null
                            etag = null
                            contentLength = null
                            lastModified = null
                            isCollection = false
                            status = null
                        }
                        "propstat" -> inPropstat = true
                        "href", "getetag", "getcontentlength", "getlastmodified",
                        "sync-token", "status",
                        -> currentText = StringBuilder()
                        "collection" -> if (inResponse) isCollection = true
                    }
                }
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA ->
                    currentText?.append(reader.text)
                XMLStreamConstants.END_ELEMENT -> {
                    when (reader.localName) {
                        "propstat" -> inPropstat = false
                        "href", "getetag", "getcontentlength", "getlastmodified", "sync-token", "status" -> {
                            val text = currentText?.toString()?.trim()
                            if (!text.isNullOrEmpty()) {
                                when (reader.localName) {
                                    "href" -> if (inResponse) href = text
                                    "getetag" -> etag = text
                                    "getcontentlength" -> contentLength = text.toLongOrNull()
                                    "getlastmodified" -> lastModified = text
                                    "sync-token" -> if (!inResponse) token = text
                                    "status" -> {
                                        if (!inResponse) {
                                            if (text.contains(" 507")) truncated = true
                                        } else if (!inPropstat) {
                                            status = text
                                        }
                                    }
                                }
                            }
                            currentText = null
                        }
                        "response" -> {
                            val collectedHref = href
                            if (inResponse && collectedHref != null) {
                                val entryStatus = status
                                if (entryStatus != null && entryStatus.contains(" 404")) {
                                    members.add(DavSyncMember(collectedHref, entry = null, notFound = true))
                                } else if (entryStatus != null && entryStatus.contains(" 507")) {
                                    truncated = true
                                } else {
                                    members.add(
                                        DavSyncMember(
                                            collectedHref,
                                            DavEntry(collectedHref, isCollection, etag, contentLength, lastModified),
                                            notFound = false,
                                        ),
                                    )
                                }
                            }
                            inResponse = false
                        }
                    }
                }
            }
        }
        return DavSyncReport(token, members, truncated)
    }

    private fun read(reader: javax.xml.stream.XMLStreamReader): List<DavEntry> {
        val results = mutableListOf<DavEntry>()
        var inResponse = false
        var href: String? = null
        var etag: String? = null
        var contentLength: Long? = null
        var lastModified: String? = null
        var isCollection = false
        var currentText: StringBuilder? = null
        while (reader.hasNext()) {
            when (reader.next()) {
                XMLStreamConstants.START_ELEMENT -> {
                    when (reader.localName) {
                        "response" -> {
                            inResponse = true
                            href = null
                            etag = null
                            contentLength = null
                            lastModified = null
                            isCollection = false
                        }
                        "href", "getetag", "getcontentlength", "getlastmodified" -> {
                            currentText = StringBuilder()
                        }
                        "collection" -> if (inResponse) isCollection = true
                    }
                }
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA ->
                    currentText?.append(reader.text)
                XMLStreamConstants.END_ELEMENT -> {
                    when (reader.localName) {
                        "href", "getetag", "getcontentlength", "getlastmodified" -> {
                            val text = currentText?.toString()?.trim()
                            if (inResponse && !text.isNullOrEmpty()) {
                                when (reader.localName) {
                                    "href" -> href = text
                                    "getetag" -> etag = text
                                    "getcontentlength" -> contentLength = text.toLongOrNull()
                                    "getlastmodified" -> lastModified = text
                                }
                            }
                            currentText = null
                        }
                        "response" -> {
                            val collectedHref = href
                            if (inResponse && collectedHref != null) {
                                results.add(
                                    DavEntry(collectedHref, isCollection, etag, contentLength, lastModified),
                                )
                            }
                            inResponse = false
                        }
                    }
                }
            }
        }
        return results
    }
}
