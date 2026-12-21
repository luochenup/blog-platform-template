package com.example.blogplatform.images;

import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds which Markdown / config files reference each image in images/.
 * Public URLs, root-relative paths and bare image paths are all supported.
 * The cache keeps raw tokens and offsets so renames can preserve each style.
 */
@Service
public class ImageReferenceIndex {

    private static final List<String> EXTRA_FILES = List.of(
            "blog.config.ts", "app/friends.ts", "shared/post-images.ts", "image-host.config.json",
            "app/app.config.ts", "content.config.ts"
    );
    private static final long MAX_SCAN_BYTES = 2_000_000;
    private static final Pattern CANDIDATE = Pattern.compile(
            "[^\\s\"'<>()\\[\\]{}\\\\`?#&,;]+?\\.(?:png|jpe?g|gif|webp|avif|svg|ico)(?![A-Za-z0-9])",
            Pattern.CASE_INSENSITIVE);

    private final WorkspaceService workspace;
    private final PlatformProperties properties;
    private final Object cacheLock = new Object();
    private volatile Map<Path, FileScan> cache = Map.of();

    public ImageReferenceIndex(WorkspaceService workspace, PlatformProperties properties) {
        this.workspace = workspace;
        this.properties = properties;
    }

    public record Index(Map<String, Set<String>> references, Set<String> scannedFiles) {
        public Set<String> forImage(String imagePath) {
            return references.getOrDefault(imagePath, Collections.emptySet());
        }
    }

    public record Change(int start, int end, String original, String replacement) {
    }

    public record Replacement(Path file, String label, String originalContent, String updatedContent,
                              List<Change> changes) {
    }

    public record RenamePlan(List<Replacement> replacements) {
        public int updatedReferences() {
            return replacements.stream().mapToInt(replacement -> replacement.changes().size()).sum();
        }

        public Set<String> files() {
            Set<String> labels = new LinkedHashSet<>();
            for (Replacement replacement : replacements) {
                labels.add(replacement.label());
            }
            return labels;
        }
    }

    private record Candidate(String raw, int start, int end, String imagePath) {
    }

    private record FileScan(long modified, long size, List<Candidate> candidates) {
    }

    private record ScannedFile(Path file, String label, FileScan scan) {
    }

    private record TokenParts(String prefix, String relativePath) {
    }

    /** Clears cached file scans after a write, delete or rename. */
    public void invalidate() {
        synchronized (cacheLock) {
            cache = Map.of();
        }
    }

    /**
     * Resolves cached raw tokens against the current image set. Changing only
     * the image inventory never causes unchanged text files to be read again.
     */
    public Index build(List<String> imagePaths) {
        Set<String> imageSet = new LinkedHashSet<>(imagePaths);
        Map<String, Set<String>> refs = new LinkedHashMap<>();
        for (String path : imageSet) {
            refs.put(path, new LinkedHashSet<>());
        }
        Set<String> scannedFiles = new LinkedHashSet<>();
        for (ScannedFile scanned : scanCandidates()) {
            scannedFiles.add(scanned.label());
            for (Candidate candidate : scanned.scan().candidates()) {
                if (imageSet.contains(candidate.imagePath())) {
                    refs.get(candidate.imagePath()).add(scanned.label());
                }
            }
        }
        return new Index(refs, scannedFiles);
    }

    /**
     * Builds a rewrite plan for one image. Only references to {@code oldPath}
     * change and every original URL/path prefix is preserved.
     */
    public RenamePlan planRename(String oldPath, String newPath) {
        String oldNormalized = normalizeImagePath(oldPath);
        String newNormalized = normalizeImagePath(newPath);
        if (oldNormalized == null || newNormalized == null || oldNormalized.equals(newNormalized)) {
            return new RenamePlan(List.of());
        }
        List<Replacement> replacements = new ArrayList<>();
        for (ScannedFile scanned : scanCandidates()) {
            if (scanned.scan().size() > MAX_SCAN_BYTES) {
                continue;
            }
            String content;
            try {
                content = Files.readString(scanned.file(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                continue;
            }
            List<Change> changes = new ArrayList<>();
            for (Candidate candidate : scanned.scan().candidates()) {
                if (!oldNormalized.equals(candidate.imagePath())) {
                    continue;
                }
                boolean encoded = tokenParts(candidate.raw()).relativePath().contains("%");
                String replacement = rewriteToken(candidate.raw(), newNormalized, encoded);
                if (!replacement.equals(candidate.raw())) {
                    changes.add(new Change(candidate.start(), candidate.end(), candidate.raw(), replacement));
                }
            }
            if (changes.isEmpty()) {
                continue;
            }
            changes.sort(Comparator.comparingInt(Change::start).reversed());
            StringBuilder updated = new StringBuilder(content);
            for (Change change : changes) {
                updated.replace(change.start(), change.end(), change.replacement());
            }
            replacements.add(new Replacement(scanned.file(), scanned.label(), content, updated.toString(),
                    List.copyOf(changes)));
        }
        return new RenamePlan(List.copyOf(replacements));
    }

    /** Convenience for health checks: image path -> referencing files. */
    public Map<String, Set<String>> referencesFor(List<String> imagePaths) {
        return build(imagePaths).references();
    }

    private List<ScannedFile> scanCandidates() {
        List<ScannedFile> scans = new ArrayList<>();
        Map<Path, FileScan> current = cache;
        Set<Path> present = new LinkedHashSet<>();
        Map<Path, FileScan> updated = new LinkedHashMap<>();
        for (Path file : candidateFiles()) {
            Path absolute = file.toAbsolutePath().normalize();
            long modified;
            long size;
            try {
                modified = Files.getLastModifiedTime(absolute).toMillis();
                size = Files.size(absolute);
            } catch (IOException e) {
                continue;
            }
            present.add(absolute);
            FileScan scan = current.get(absolute);
            if (scan == null || scan.modified() != modified || scan.size() != size) {
                scan = scanFile(absolute, modified, size);
            }
            updated.put(absolute, scan);
            scans.add(new ScannedFile(absolute, referenceLabel(absolute), scan));
        }
        synchronized (cacheLock) {
            Map<Path, FileScan> retained = new LinkedHashMap<>(cache);
            retained.keySet().removeIf(path -> !present.contains(path));
            retained.putAll(updated);
            cache = Map.copyOf(retained);
        }
        return scans;
    }

    private String referenceLabel(Path file) {
        Path root = workspace.root();
        if (file.startsWith(root)) {
            return root.relativize(file).toString().replace('\\', '/');
        }
        Path drafts = workspace.draftsDir();
        if (file.startsWith(drafts)) {
            return "drafts/" + drafts.relativize(file).toString().replace('\\', '/');
        }
        return file.getFileName().toString();
    }

    private FileScan scanFile(Path file, long modified, long size) {
        List<Candidate> candidates = new ArrayList<>();
        if (size > MAX_SCAN_BYTES) {
            return new FileScan(modified, size, candidates);
        }
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new FileScan(modified, size, candidates);
        }
        Matcher matcher = CANDIDATE.matcher(text);
        while (matcher.find()) {
            String raw = matcher.group();
            TokenParts parts = tokenParts(raw);
            String imagePath = normalizeCandidate(parts.relativePath());
            if (imagePath != null) {
                candidates.add(new Candidate(raw, matcher.start(), matcher.end(), imagePath));
            }
        }
        return new FileScan(modified, size, List.copyOf(candidates));
    }

    /**
     * Turns "https://images.example.com/images/a.png", "/images/a.png" or
     * "a.png" into "a.png". Only a candidate token is decoded, never the whole
     * file, so offsets remain exact for rewriting.
     */
    private static String normalizeCandidate(String relativeToken) {
        String value = relativeToken;
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.contains("%")) {
            try {
                value = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // Keep the raw path when a token contains a malformed escape.
            }
        }
        return normalizeImagePath(value);
    }

    private static String normalizeImagePath(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.startsWith("images/")) {
            normalized = normalized.substring("images/".length());
        }
        return normalized.isBlank() ? null : normalized;
    }

    private TokenParts tokenParts(String token) {
        String configured = trimSlash(properties.getImageBaseUrl());
        if (configured.endsWith("/images")) {
            configured = configured.substring(0, configured.length() - "/images".length());
        }
        String[] prefixCandidates = {
                configured + "/images/",
                configured + "/"
        };
        for (String prefix : prefixCandidates) {
            if (!prefix.equals("/") && token.regionMatches(true, 0, prefix, 0, prefix.length())) {
                String relative = token.substring(prefix.length());
                // A custom host without /images/ may still mount the image directory explicitly.
                if (prefix.equals(configured + "/") && relative.startsWith("images/")) {
                    return new TokenParts(prefix + "images/", relative.substring("images/".length()));
                }
                return new TokenParts(token.substring(0, prefix.length()), relative);
            }
        }
        int imagesIndex = token.lastIndexOf("/images/");
        if (imagesIndex >= 0) {
            return new TokenParts(token.substring(0, imagesIndex + "/images/".length()),
                    token.substring(imagesIndex + "/images/".length()));
        }
        if (token.startsWith("images/")) {
            return new TokenParts("images/", token.substring("images/".length()));
        }
        if (token.startsWith("/")) {
            return new TokenParts("/", token.substring(1));
        }
        return new TokenParts("", token);
    }

    private String rewriteToken(String raw, String newPath, boolean encode) {
        TokenParts parts = tokenParts(raw);
        String path = encode ? UriUtils.encodePath(newPath, StandardCharsets.UTF_8) : newPath;
        return parts.prefix() + path;
    }

    private static String trimSlash(String value) {
        if (value == null) {
            return "";
        }
        String result = value.strip();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private List<Path> candidateFiles() {
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(workspace.root().resolve("content"))) {
            try (Stream<Path> stream = Files.walk(workspace.root().resolve("content"))) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                        .forEach(files::add);
            } catch (IOException ignored) {
            }
        }
        if (Files.isDirectory(workspace.draftsDir())) {
            try (Stream<Path> stream = Files.walk(workspace.draftsDir())) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                        .forEach(files::add);
            } catch (IOException ignored) {
            }
        }
        for (String relative : EXTRA_FILES) {
            Path path = workspace.root().resolve(relative).normalize();
            if (path.startsWith(workspace.root()) && Files.isRegularFile(path)) {
                files.add(path);
            }
        }
        return files;
    }
}
