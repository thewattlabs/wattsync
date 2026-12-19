package wattsync.core.webdav

import java.io.StringReader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

actual object DavParser {
    actual fun parseMultistatus(xml: String): List<DavEntry> {
        val reader = XMLInputFactory.newInstance().createXMLStreamReader(StringReader(xml))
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
                            val h = href
                            if (inResponse && h != null) {
                                results.add(DavEntry(h, isCollection, etag, contentLength, lastModified))
                            }
                            inResponse = false
                        }
                    }
                }
            }
        }
        reader.close()
        return results
    }
}
