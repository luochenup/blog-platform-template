package com.example.blogplatform.config;

import com.example.blogplatform.auth.AdminAccountService;
import com.example.blogplatform.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/** Enforces onboarding on the server, including direct API requests. */
@Component
public class OnboardingGuard implements HandlerInterceptor {
    private final AdminAccountService accounts;
    private final WorkspaceService workspace;
    public OnboardingGuard(AdminAccountService accounts, WorkspaceService workspace) {
        this.accounts = accounts; this.workspace = workspace;
    }
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/") || path.startsWith("/api/auth/") || path.equals("/api/health")) return true;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getAuthorities().stream().noneMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) return true;
        if (accounts.get().isPasswordChangeRequired()) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "PASSWORD_CHANGE_REQUIRED", "请先修改系统初始密码", null);
        }
        if (!workspace.isConfigured() && !path.startsWith("/api/instance")) {
            throw ApiException.conflict("SETUP_REQUIRED", "请先在网页向导中连接博客");
        }
        if (!path.startsWith("/api/instance")) {
            workspace.settingsLock().readLock().lock();
            request.setAttribute("workspaceReadLock", true);
        }
        return true;
    }
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (Boolean.TRUE.equals(request.getAttribute("workspaceReadLock"))) workspace.settingsLock().readLock().unlock();
    }
}
