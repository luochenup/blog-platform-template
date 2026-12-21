package com.example.blogplatform.content;

import com.vladsch.flexmark.ext.autolink.AutolinkExtension;
import com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughExtension;
import com.vladsch.flexmark.ext.gfm.tasklist.TaskListExtension;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.safety.Safelist;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class MarkdownService {

    private static final Pattern CODE_FENCE = Pattern.compile("(?ms)^```.*?^```\\s*$");
    private static final Pattern INLINE_CODE = Pattern.compile("`[^`\\n]*`");
    private static final Pattern IMAGE_OR_LINK_URL = Pattern.compile("!?\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern LATIN_WORD = Pattern.compile("[A-Za-z0-9_]+");
    private static final Pattern CJK_CHAR = Pattern.compile("[\\u3400-\\u9FFF\\uF900-\\uFAFF]");
    /** Only used as a parse base so relative URLs survive Jsoup's protocol check; links stay relative. */
    private static final String RELATIVE_URL_BASE = "http://localhost/";

    private final Parser parser;
    private final HtmlRenderer renderer;
    private final Safelist safelist;

    public MarkdownService() {
        MutableDataSet options = new MutableDataSet();
        options.set(Parser.EXTENSIONS, List.of(
                TablesExtension.create(),
                StrikethroughExtension.create(),
                TaskListExtension.create(),
                AutolinkExtension.create()
        ));
        options.set(HtmlRenderer.SOFT_BREAK, "\n");
        options.set(HtmlRenderer.GENERATE_HEADER_ID, true);
        options.set(HtmlRenderer.ESCAPE_HTML, true);
        this.parser = Parser.builder(options).build();
        this.renderer = HtmlRenderer.builder(options).build();
        this.safelist = Safelist.relaxed()
                .addTags("del", "s", "input", "details", "summary", "figure", "figcaption")
                .addAttributes(":all", "class", "id")
                .addAttributes("input", "type", "checked", "disabled")
                .addAttributes("code", "class")
                .addAttributes("a", "href", "title", "target", "rel")
                .addAttributes("img", "src", "alt", "title", "width", "height")
                .addProtocols("img", "src", "http", "https", "data")
                .addProtocols("a", "href", "http", "https", "mailto", "#", "/")
                // Needed for the import center's staging preview: /api/imports/staging/... is a
                // root-relative path, which Jsoup otherwise drops before the protocol check.
                .addProtocols("img", "src", "/")
                .preserveRelativeLinks(true);
    }

    public String renderSafe(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        String html = renderer.render(parser.parse(markdown));
        Document.OutputSettings outputSettings = new Document.OutputSettings().prettyPrint(false);
        // Jsoup resolves protocol-relative/root-relative URLs against the base URI before checking
        // the protocol whitelist; with an empty base URI it would strip src="/images/a.png" and
        // the import preview's staged images. A fixed local base keeps relative URLs untouched
        // (preserveRelativeLinks) while external links are still validated and hardened below.
        String cleaned = Jsoup.clean(html, RELATIVE_URL_BASE, safelist, outputSettings);
        // Force external links to open safely in a new tab.
        Document doc = Jsoup.parseBodyFragment(cleaned);
        doc.select("a[href^=http]").forEach(link -> {
            link.attr("target", "_blank");
            link.attr("rel", "noopener noreferrer nofollow");
        });
        doc.select("img").forEach(img -> img.attr("loading", "lazy"));
        doc.outputSettings().prettyPrint(false);
        return doc.body().html();
    }

    /** Counts Chinese characters individually and runs of Latin/digits as words. */
    public int wordCount(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return 0;
        }
        String text = CODE_FENCE.matcher(markdown).replaceAll(" ");
        text = INLINE_CODE.matcher(text).replaceAll(" ");
        text = IMAGE_OR_LINK_URL.matcher(text).replaceAll(" ");
        text = HTML_TAG.matcher(text).replaceAll(" ");
        int count = 0;
        Matcher cjk = CJK_CHAR.matcher(text);
        while (cjk.find()) {
            count++;
        }
        Matcher word = LATIN_WORD.matcher(CJK_CHAR.matcher(text).replaceAll(" "));
        while (word.find()) {
            count++;
        }
        return count;
    }

    public int readingMinutes(int wordCount) {
        return Math.max(1, (int) Math.ceil(wordCount / 350.0));
    }

    public ArticleModels.PreviewResponse preview(String markdown) {
        int words = wordCount(markdown);
        return new ArticleModels.PreviewResponse(renderSafe(markdown), words, readingMinutes(words));
    }
}
