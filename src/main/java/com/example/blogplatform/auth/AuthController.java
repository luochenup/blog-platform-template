package com.example.blogplatform.auth;

import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AdminAccountService accounts;
    private final LoginAttemptService attempts;
    private final AuditService audit;
    private final com.example.blogplatform.config.WorkspaceService workspace;

    public AuthController(AdminAccountService accounts, LoginAttemptService attempts, AuditService audit, com.example.blogplatform.config.WorkspaceService workspace) {
        this.accounts = accounts;
        this.attempts = attempts;
        this.audit = audit;
        this.workspace = workspace;
    }

    public record LoginRequest(@NotBlank(message = "请输入用户名") String username,
                               @NotBlank(message = "请输入密码") String password) {
    }

    public record PasswordRequest(@NotBlank(message = "请输入当前密码") String currentPassword,
                                  @NotBlank(message = "请输入新密码") @Size(min = 8, max = 128, message = "新密码至少需要 8 位") String newPassword) {
    }

    @GetMapping("/me")
    public Map<String, Object> me(Authentication authentication, HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (token == null) {
            token = (CsrfToken) request.getAttribute("_csrf");
        }
        String csrf = token == null ? "" : token.getToken();
        boolean authenticated = authentication != null && authentication.isAuthenticated()
                && authentication.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (!authenticated) {
            return Map.of("authenticated", false, "csrfToken", csrf);
        }
        return Map.of(
                "authenticated", true,
                "username", authentication.getName(),
                "displayName", accounts.get().getDisplayName(),
                "passwordChangeRequired", accounts.get().isPasswordChangeRequired(),
                "setupRequired", !workspace.isConfigured(),
                "csrfToken", csrf
        );
    }

    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request,
                                     HttpServletResponse response) {
        String username = body.username().strip();
        if (attempts.isBlocked(username)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS",
                    "尝试次数过多，请 10 分钟后再试", null);
        }
        var account = accounts.get();
        if (!account.getUsername().equals(username) || !accounts.matches(body.password())) {
            attempts.recordFailure(username);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "用户名或密码不正确", null);
        }
        attempts.reset(username);
        // Rotate the session id to prevent session fixation.
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        HttpSession session = request.getSession(true);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                account.getUsername(), null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        audit.record(account.getUsername(), "LOGIN", account.getUsername(), "登录发布台");
        return Map.of("authenticated", true, "username", account.getUsername(), "displayName", account.getDisplayName());
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request, Authentication authentication) {
        if (authentication != null) {
            audit.record(authentication.getName(), "LOGOUT", authentication.getName(), "退出登录");
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    @PostMapping("/password")
    public ResponseEntity<Map<String, Object>> changePassword(@Valid @RequestBody PasswordRequest body,
                                                               Authentication authentication,
                                                               HttpServletRequest request) {
        accounts.changePassword(body.currentPassword(), body.newPassword());
        audit.record(authentication.getName(), "PASSWORD_CHANGE", authentication.getName(), "修改管理员密码");
        // Keep the current session valid but rotate it for safety.
        request.getSession(false).invalidate();
        request.getSession(true);
        return ResponseEntity.ok(Map.of("ok", true, "message", "密码已更新，请使用新密码重新登录"));
    }
}
