package com.idea2realSoft.NPUAgent

import java.util.regex.Pattern

/**
 * Shared glob-to-regex conversion used by both the Kotlin `glob`/`grep` tools and the
 * Python workspace bridge, so both channels resolve patterns identically.
 */
internal fun globRegex(glob: String): Pattern {
    val out = StringBuilder("^")
    var i = 0
    while (i < glob.length) {
        when (glob[i]) {
            '*' -> if (i + 1 < glob.length && glob[i + 1] == '*') {
                // "**/" means zero or more directory levels (standard glob semantics).
                // A plain ".*/" would wrongly require at least one leading slash,
                // so patterns like "**/GPSTrack/**" miss files at the tree root.
                if (i + 2 < glob.length && glob[i + 2] == '/') {
                    out.append("(?:.*/)?")
                    i += 2 // consume the trailing '/' of "**/" as well
                } else {
                    out.append(".*")
                    i++
                }
            } else out.append("[^/]*")
            '?' -> out.append("[^/]")
            else -> {
                val c = glob[i]
                if (c in ".\\+(){}[]^$|") out.append('\\')
                out.append(c)
            }
        }
        i++
    }
    out.append('$')
    return Pattern.compile(out.toString())
}
