package com.example.blogplatform.content;

import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Mirrors the URL generation used by Nuxt Content (npm "slugify", lower: true).
 * Latin letters and digits are kept, other characters such as CJK are dropped,
 * and whitespace or separators become single hyphens.
 */
@Service
public class SlugService {

    public String slugify(String value) {
        if (value == null) {
            return "";
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKD);
        String lower = normalized.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        boolean lastHyphen = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.append(c);
                lastHyphen = false;
            } else if (c == ' ' || c == '-' || c == '_' || c == '.' || c == '/' || c == '\\'
                    || Character.isWhitespace(c)) {
                if (out.length() > 0 && !lastHyphen) {
                    out.append('-');
                    lastHyphen = true;
                }
            }
            // Other characters (CJK, punctuation) are intentionally dropped, like slugify's charmap default.
        }
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == '-') {
            end--;
        }
        return out.substring(0, end);
    }

    /** Generates the public URL path (without host) for a post id like "2025/ruoyi". */
    public String urlPathForPostId(String id) {
        String[] parts = id.split("/");
        StringBuilder result = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            result.append('/').append(slugify(part));
        }
        return result.length() == 0 ? "/" : result.toString();
    }
}
