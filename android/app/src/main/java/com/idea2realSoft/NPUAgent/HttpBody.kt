package com.idea2realSoft.NPUAgent

import fi.iki.elonen.NanoHTTPD

/**
 * Reads the request body as UTF-8. NanoHTTPD's parseBody() decodes with the charset of the Content-Type header and
 * falls back to US-ASCII when it is absent (browsers send plain "application/json"), which turns every non-ASCII
 * character (e.g. Chinese) into "?" before the model ever sees it.
 */
internal fun readUtf8Body(session: NanoHTTPD.IHTTPSession): String {
    val length = session.headers["content-length"]?.trim()?.toIntOrNull() ?: return ""
    if (length <= 0) return ""
    val buffer = ByteArray(length)
    val input = session.inputStream
    var offset = 0
    while (offset < length) {
        val n = input.read(buffer, offset, length - offset)
        if (n < 0) break
        offset += n
    }
    return String(buffer, 0, offset, Charsets.UTF_8)
}
