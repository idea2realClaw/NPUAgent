// Traditional -> Simplified Chinese conversion for ASR transcripts.
// Whisper's "zh" output frequently mixes Traditional characters (it was trained on
// Taiwanese subtitles); the UI/LLM/db should always receive Simplified Chinese.
// Header-only so it can be unit-tested on the host (see logs/_t2s_test.cpp).
#pragma once
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "t2s_table.h"

namespace t2s_detail {

static inline uint32_t lookup_char(uint32_t cp) {
    int lo = 0, hi = t2s_data::kCharCount - 1;
    while (lo <= hi) {
        int mid = (lo + hi) >> 1;
        const auto &e = t2s_data::kChars[mid];
        if (e.from == cp) return e.to;
        if (e.from < cp) lo = mid + 1;
        else hi = mid - 1;
    }
    return cp;
}

static inline void append_utf8(std::string &out, uint32_t cp) {
    if (cp < 0x80) {
        out.push_back((char)cp);
    } else if (cp < 0x800) {
        out.push_back((char)(0xC0 | (cp >> 6)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        out.push_back((char)(0xE0 | (cp >> 12)));
        out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    } else {
        out.push_back((char)(0xF0 | (cp >> 18)));
        out.push_back((char)(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    }
}

// Longest-match phrase table first (fixed 2..10-char words/phrases), then single chars.
// Sequences that are neither (ASCII, digits, punctuation, rare chars) pass through.
static inline std::string to_simplified(const std::string &s) {
    const size_t n = s.size();
    std::string out;
    out.reserve(n);
    size_t i = 0;
    while (i < n) {
        unsigned char c = (unsigned char)s[i];
        if (c >= 0x80) {
            bool matched = false;
            for (int k = 0; k < t2s_data::kPhraseCount; ++k) {
                const auto &pp = t2s_data::kPhrases[k];
                if (pp.len <= n - i && memcmp(s.data() + i, pp.from, pp.len) == 0) {
                    out.append(pp.to);
                    i += pp.len;
                    matched = true;
                    break;
                }
            }
            if (matched) continue;
        }
        uint32_t cp;
        size_t len;
        if (c < 0x80) {
            cp = c;
            len = 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < n) {
            cp = (uint32_t)(c & 0x1F) << 6 | ((unsigned char)s[i + 1] & 0x3F);
            len = 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < n) {
            cp = (uint32_t)(c & 0x0F) << 12 | ((uint32_t)((unsigned char)s[i + 1] & 0x3F) << 6) |
                 ((unsigned char)s[i + 2] & 0x3F);
            len = 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < n) {
            cp = (uint32_t)(c & 0x07) << 18 | ((uint32_t)((unsigned char)s[i + 1] & 0x3F) << 12) |
                 ((uint32_t)((unsigned char)s[i + 2] & 0x3F) << 6) | ((unsigned char)s[i + 3] & 0x3F);
            len = 4;
        } else {
            // Invalid / truncated byte: keep verbatim.
            out.push_back((char)c);
            ++i;
            continue;
        }
        append_utf8(out, lookup_char(cp));
        i += len;
    }
    return out;
}

} // namespace t2s_detail

static inline std::string to_simplified_zh(const std::string &s) {
    return t2s_detail::to_simplified(s);
}
