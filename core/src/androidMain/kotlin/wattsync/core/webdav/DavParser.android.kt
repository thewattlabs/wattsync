package wattsync.core.webdav

import java.io.StringReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

actual object DavParser {

    private fun hardenedFactory(): XmlPullParserFactory {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        runCatching { factory.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        return factory
    }

    /**
     * A `sync-collection` report (RFC 6578), read with the same hardened factory.
     *
     * A member's own `<status>` is what says "this one is gone" — the report removes a member by answering
     * `404 Not Found` for it, with no properties — so the reader tracks whether it is inside a `propstat`, where a
     * `status` belongs to the property group rather than to the member.
     */
    actual fun parseSyncReport(xml: String): DavSyncReport {
        val parser = hardenedFactory().newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        parser.setInput(StringReader(xml))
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
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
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
                XmlPullParser.TEXT -> currentText?.append(parser.text)
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "propstat" -> inPropstat = false
                        "href", "getetag", "getcontentlength", "getlastmodified", "sync-token", "status" -> {
                            val text = currentText?.toString()?.trim()
                            if (!text.isNullOrEmpty()) {
                                when (parser.name) {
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
            event = parser.next()
        }
        return DavSyncReport(token, members, truncated)
    }

    actual fun parseMultistatus(xml: String): List<DavEntry> {
        val parser = hardenedFactory().newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        parser.setInput(StringReader(xml))
        val results = mutableListOf<DavEntry>()
        var inResponse = false
        var href: String? = null
        var etag: String? = null
        var contentLength: Long? = null
        var lastModified: String? = null
        var isCollection = false
        var currentText: StringBuilder? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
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
                XmlPullParser.TEXT -> currentText?.append(parser.text)
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "href", "getetag", "getcontentlength", "getlastmodified" -> {
                            val text = currentText?.toString()?.trim()
                            if (inResponse && !text.isNullOrEmpty()) {
                                when (parser.name) {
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
            event = parser.next()
        }
        return results
    }
}
