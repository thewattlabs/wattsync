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
