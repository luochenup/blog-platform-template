package com.example.blogplatform.content;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes the YAML front matter + Markdown body format used by the
 * Nuxt Content blog.
 */
@Service
public class FrontmatterService {

    private final ObjectMapper yaml;

    public FrontmatterService() {
        YAMLFactory factory = YAMLFactory.builder()
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .enable(YAMLGenerator.Feature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
                .disable(YAMLGenerator.Feature.SPLIT_LINES)
                .build();
        this.yaml = new ObjectMapper(factory);
        this.yaml.configure(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN, true);
    }

    public record Parsed(Map<String, Object> data, String body) {
    }

    /**
     * Parses a Markdown document. Tolerates leading blank lines and both the
     * "---" and "---\r\n" delimiters. A document without front matter is returned
     * with an empty metadata map and the whole text as body.
     */
    @SuppressWarnings("unchecked")
    public Parsed parse(String raw) {
        if (raw == null) {
            return new Parsed(new LinkedHashMap<>(), "");
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        // Strip a UTF-8 BOM if present and any blank lines before the opening fence.
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        int start = 0;
        while (start < text.length() && (text.charAt(start) == '\n' || text.charAt(start) == ' ' || text.charAt(start) == '\t')) {
            start++;
        }
        if (!text.startsWith("---", start)) {
            return new Parsed(new LinkedHashMap<>(), text);
        }
        int openingEnd = text.indexOf('\n', start);
        if (openingEnd < 0 || !text.substring(start + 3, openingEnd).trim().isEmpty()) {
            return new Parsed(new LinkedHashMap<>(), text);
        }
        int close = findClosingFence(text, openingEnd + 1);
        if (close < 0) {
            return new Parsed(new LinkedHashMap<>(), text);
        }
        String yamlBlock = text.substring(openingEnd + 1, close).stripTrailing();
        String body = text.substring(Math.min(close + 4, text.length()));
        while (body.startsWith("\n")) {
            body = body.substring(1);
        }
        // The composer always ends a document with a single newline. Strip it on
        // read so a save → read round trip returns exactly the body the editor sent.
        if (body.endsWith("\n")) {
            body = body.substring(0, body.length() - 1);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        if (!yamlBlock.isBlank()) {
            try {
                Object parsed = yaml.readValue(yamlBlock, Object.class);
                if (parsed instanceof Map<?, ?> map) {
                    // Convert nested maps to string-keyed maps and normalize values.
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (entry.getKey() != null) {
                            data.put(String.valueOf(entry.getKey()), normalizeValue(entry.getValue()));
                        }
                    }
                }
            } catch (IOException e) {
                throw new IllegalArgumentException("文章 front matter 不是合法的 YAML：" + e.getMessage());
            }
        }
        return new Parsed(data, body);
    }

    private static int findClosingFence(String text, int from) {
        int cursor = from;
        while (cursor <= text.length()) {
            int lineEnd = text.indexOf('\n', cursor);
            int end = lineEnd < 0 ? text.length() : lineEnd;
            if (text.substring(cursor, end).trim().equals("---")) {
                return cursor;
            }
            if (lineEnd < 0) {
                break;
            }
            cursor = lineEnd + 1;
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static Object normalizeValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), normalizeValue(entry.getValue()));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(FrontmatterService::normalizeValue).toList();
        }
        return value;
    }

    /**
     * Composes a normalized Markdown document. Known fields are written in a
     * stable, human-friendly order, followed by any unknown fields that were
     * preserved from the original article.
     */
    public String compose(Map<String, Object> data, String body) {
        Map<String, Object> ordered = new LinkedHashMap<>();
        List<String> knownOrder = List.of(
                "title", "description", "date", "updated", "image", "cover",
                "type", "categories", "tags", "recommend", "draft", "references", "readingTime"
        );
        for (String key : knownOrder) {
            Object value = data.get(key);
            if (value != null && !(value instanceof String s && s.isBlank())) {
                ordered.put(key, value);
            }
        }
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            if (ordered.containsKey(entry.getKey()) || entry.getValue() == null) {
                continue;
            }
            if (List.of("title", "description", "date", "updated", "image", "cover", "type", "categories",
                    "tags", "recommend", "draft", "references", "readingTime").contains(entry.getKey())) {
                continue;
            }
            ordered.put(entry.getKey(), entry.getValue());
        }
        String yamlText;
        try {
            yamlText = yaml.writeValueAsString(ordered).replace("\r\n", "\n").stripTrailing();
        } catch (IOException e) {
            throw new IllegalStateException("无法生成 front matter", e);
        }
        String safeBody = body == null ? "" : body.replace("\r\n", "\n").replace("\r", "\n").stripTrailing();
        return "---\n" + yamlText + "\n---\n\n" + safeBody + "\n";
    }
}
