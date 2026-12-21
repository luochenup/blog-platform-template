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
import java.nio.file.Files;
import java.time.Instant;

/** Initializes a persisted administrator; new installations must replace the default password. */
@Service
public class AdminAccountService {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountService.class);

    private final AdminCredentialRepository repository;
    private final PasswordEncoder encoder;
    private final PlatformProperties properties;
    private final WorkspaceService workspace;

    public AdminAccountService(AdminCredentialRepository repository, PasswordEncoder encoder,
                               PlatformProperties properties, WorkspaceService workspace) {
        this.repository = repository;
        this.encoder = encoder;
        this.properties = properties;
        this.workspace = workspace;
    }

    public static final String DEFAULT_PASSWORD = "BlogAdmin123!";

    @PostConstruct
    void bootstrap() {
        if (repository.findById(1L).isPresent()) return;
        AdminCredential account = new AdminCredential();
        account.setId(1L);
        account.setUsername(properties.getAdmin().getUsername());
        account.setDisplayName(properties.getAdmin().getDisplayName());
        String configured = properties.getAdmin().getPassword();
        boolean useDefault = configured == null || configured.isBlank();
        String password = useDefault ? DEFAULT_PASSWORD : configured;
        account.setPasswordHash(encoder.encode(password));
        account.setPasswordSource(useDefault ? "default" : "environment");
        account.setPasswordChangeRequired(useDefault || DEFAULT_PASSWORD.equals(password));
        account.setUpdatedAt(Instant.now());
        repository.save(account);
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
        if (newPassword.length() > 128 || newPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw ApiException.badRequest("WEAK_PASSWORD", "新密码不能超过 72 个 UTF-8 字节");
        }
        if (newPassword.equals(DEFAULT_PASSWORD)) {
            throw ApiException.badRequest("WEAK_PASSWORD", "不能使用系统默认密码");
        }
        if (newPassword.equals(currentPassword)) {
            throw ApiException.badRequest("WEAK_PASSWORD", "新密码不能与当前密码相同");
        }
        account.setPasswordHash(encoder.encode(newPassword));
        account.setPasswordSource("saved");
        account.setPasswordChangeRequired(false);
        account.setUpdatedAt(Instant.now());
        repository.save(account);
        try {
            Files.deleteIfExists(workspace.initialPasswordFile());
        } catch (IOException ignored) {
        }
    }
}
