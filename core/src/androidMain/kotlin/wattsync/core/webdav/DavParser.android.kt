package wattsync.core.webdav

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader

actual object DavParser {
    actual fun parseMultistatus(xml: String): List<DavEntry> {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        val parser = factory.newPullParser()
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
                            val h = href
                            if (inResponse && h != null) {
                                results.add(DavEntry(h, isCollection, etag, contentLength, lastModified))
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
