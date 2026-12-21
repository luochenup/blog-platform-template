package com.example.blogplatform.auth;

import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.domain.AdminCredential;
import com.example.blogplatform.domain.AdminCredentialRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

/**
 * Bootstraps the single admin account. Priority for the initial password:
 * PLATFORM_ADMIN_PASSWORD env > existing saved credential > generated password
 * written to <platform-data>/initial-admin-password.txt (owner-readable only).
 */
@Service
public class AdminAccountService {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountService.class);
    private static final String GENERATED_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";

    private final AdminCredentialRepository repository;
    private final PasswordEncoder encoder;
    private final PlatformProperties properties;
    private final WorkspaceService workspace;
    private final SecureRandom random = new SecureRandom();

    public AdminAccountService(AdminCredentialRepository repository, PasswordEncoder encoder,
                               PlatformProperties properties, WorkspaceService workspace) {
        this.repository = repository;
        this.encoder = encoder;
        this.properties = properties;
        this.workspace = workspace;
    }

    @PostConstruct
    void bootstrap() {
        AdminCredential account = repository.findById(1L).orElse(null);
        String configured = properties.getAdmin().getPassword();
        if (account == null) {
            account = new AdminCredential();
            account.setId(1L);
            account.setUsername(properties.getAdmin().getUsername());
            account.setDisplayName(properties.getAdmin().getDisplayName());
            String password;
            if (configured != null && !configured.isBlank()) {
                password = configured;
                account.setPasswordSource("environment");
                log.info("Admin account '{}' created from PLATFORM_ADMIN_PASSWORD.", account.getUsername());
            } else {
                password = generatePassword(16);
                account.setPasswordSource("generated");
                writeInitialPassword(password);
                log.warn("""

                        ============================================================
                        首次启动已生成管理员账号
                          用户名：{}
                          初始密码：{}
                        密码同时保存在：{}（仅本机可读）
                        登录后请在「系统」页修改密码。
                        ============================================================
                        """, account.getUsername(), password, workspace.initialPasswordFile());
            }
            account.setPasswordHash(encoder.encode(password));
            account.setUpdatedAt(Instant.now());
            repository.save(account);
        } else if (configured != null && !configured.isBlank()
                && !encoder.matches(configured, account.getPasswordHash())) {
            // Environment override: keeps deployments and tests deterministic.
            account.setPasswordHash(encoder.encode(configured));
            account.setPasswordSource("environment");
            account.setUpdatedAt(Instant.now());
            repository.save(account);
            log.info("Admin password applied from PLATFORM_ADMIN_PASSWORD.");
        }
    }

    private void writeInitialPassword(String password) {
        Path file = workspace.initialPasswordFile();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, password + "\n", StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
            }
        } catch (IOException e) {
            log.warn("Could not write initial password file: {}", e.getMessage());
        }
    }

    private String generatePassword(int length) {
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(GENERATED_ALPHABET.charAt(random.nextInt(GENERATED_ALPHABET.length())));
        }
        return builder.toString();
    }

    public AdminCredential get() {
        return repository.findById(1L).orElseThrow(() -> ApiException.internal("管理员账号尚未初始化"));
    }

    public boolean matches(String rawPassword) {
        return rawPassword != null && encoder.matches(rawPassword, get().getPasswordHash());
    }

    public void changePassword(String currentPassword, String newPassword) {
        AdminCredential account = get();
        if (!matches(currentPassword)) {
            throw ApiException.badRequest("INVALID_CURRENT_PASSWORD", "当前密码不正确");
        }
        if (newPassword == null || newPassword.length() < 8) {
            throw ApiException.badRequest("WEAK_PASSWORD", "新密码至少需要 8 位");
        }
        if (newPassword.length() > 128) {
            throw ApiException.badRequest("WEAK_PASSWORD", "新密码不能超过 128 位");
        }
        if (newPassword.equals(currentPassword)) {
            throw ApiException.badRequest("WEAK_PASSWORD", "新密码不能与当前密码相同");
        }
        account.setPasswordHash(encoder.encode(newPassword));
        account.setPasswordSource("saved");
        account.setUpdatedAt(Instant.now());
        repository.save(account);
        try {
            Files.deleteIfExists(workspace.initialPasswordFile());
        } catch (IOException ignored) {
        }
    }
}
