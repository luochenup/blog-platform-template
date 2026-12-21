package com.example.blogplatform.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** Supplies a private credential only to prompts for the exact GitHub HTTPS host. */
public final class GitCredentials {
    private GitCredentials() {}
    public static Path tokenFile(WorkspaceService workspace) { return workspace.dataDir().resolve("credentials/github-token"); }
    public static void configure(ProcessBuilder builder, WorkspaceService workspace) throws IOException {
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        if (!Files.isRegularFile(tokenFile(workspace))) return;
        Path helper = workspace.dataDir().resolve("credentials/git-askpass.sh");
        String script = """
                #!/bin/sh
                case "$1" in
                  *"https://github.com':"*|*"https://x-access-token@github.com':"*) ;;
                  *) exit 1 ;;
                esac
                case "$1" in
                  *sername*) printf '%s' 'x-access-token' ;;
                  *assword*) printf '%s' "$BLOG_PLATFORM_GIT_TOKEN" ;;
                  *) exit 1 ;;
                esac
                """;
        LocalSettingsStore.writePrivate(helper, script.getBytes(StandardCharsets.UTF_8));
        if (!helper.toFile().setExecutable(true, true)) throw new IOException("无法启用 Git 登录助手");
        builder.environment().put("GIT_ASKPASS", helper.toAbsolutePath().toString());
        builder.environment().put("GIT_CONFIG_COUNT", "1");
        builder.environment().put("GIT_CONFIG_KEY_0", "credential.helper");
        builder.environment().put("GIT_CONFIG_VALUE_0", "");
        builder.environment().put("BLOG_PLATFORM_GIT_TOKEN", Files.readString(tokenFile(workspace)).strip());
    }
}
