package wattsync.core.webdav

data class DavEntry(
    val href: String,
    val isCollection: Boolean,
    val etag: String?,
    val contentLength: Long?,
    val lastModified: String?,
)

expect object DavParser {
    fun parseMultistatus(xml: String): List<DavEntry>
}
