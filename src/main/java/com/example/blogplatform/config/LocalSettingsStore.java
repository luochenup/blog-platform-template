package com.example.blogplatform.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Instance configuration stays in the ignored runtime data directory. */
public final class LocalSettingsStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private LocalSettingsStore() {}

    public static void load(PlatformProperties props, Path dataDir) {
        Path file = dataDir.resolve("instance.json");
        if (!Files.isRegularFile(file)) return;
        try {
            var node = JSON.readTree(file.toFile());
            if (node.hasNonNull("workspaceRoot")) props.setWorkspaceRoot(node.get("workspaceRoot").asText());
            if (node.hasNonNull("siteUrl")) props.setSiteUrl(node.get("siteUrl").asText());
            if (node.hasNonNull("imageBaseUrl")) props.setImageBaseUrl(node.get("imageBaseUrl").asText());
            if (node.has("git")) props.setGit(JSON.treeToValue(node.get("git"), PlatformProperties.Git.class));
            if (node.has("deploy")) props.setDeploy(JSON.treeToValue(node.get("deploy"), PlatformProperties.Deploy.class));
        } catch (IOException e) {
            throw new IllegalStateException("无法读取已保存的网页配置：" + file, e);
        }
    }

    public static void save(PlatformProperties props, Path root, Path dataDir) throws IOException {
        Map<String,Object> state = new LinkedHashMap<>();
        state.put("workspaceRoot", root.toString());
        state.put("siteUrl", props.getSiteUrl());
        state.put("imageBaseUrl", props.getImageBaseUrl());
        state.put("git", props.getGit());
        state.put("deploy", props.getDeploy());
        writePrivate(dataDir.resolve("instance.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(state));
    }

    public static void writePrivate(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), ".config-", ".tmp");
        try {
            try { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) {}
            Files.write(temp, bytes);
            try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
