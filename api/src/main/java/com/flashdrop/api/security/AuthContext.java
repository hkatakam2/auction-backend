package com.flashdrop.api.security;

import com.flashdrop.api.error.UnauthorizedException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Optional;

public final class AuthContext {

    public static final String PRINCIPAL_ATTRIBUTE = "flashdrop.authenticated_principal";
    private static final ThreadLocal<AuthenticatedPrincipal> CURRENT_PRINCIPAL = new ThreadLocal<>();

    private AuthContext() {
    }

    public static void setPrincipal(HttpServletRequest request, AuthenticatedPrincipal principal) {
        request.setAttribute(PRINCIPAL_ATTRIBUTE, principal);
        setCurrentPrincipal(principal);
    }

    public static void setCurrentPrincipal(AuthenticatedPrincipal principal) {
        if (principal == null) {
            CURRENT_PRINCIPAL.remove();
        } else {
            CURRENT_PRINCIPAL.set(principal);
        }
    }

    public static void clearCurrentPrincipal() {
        CURRENT_PRINCIPAL.remove();
    }

    public static Optional<AuthenticatedPrincipal> getPrincipal(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        Object attr = request.getAttribute(PRINCIPAL_ATTRIBUTE);
        if (attr instanceof AuthenticatedPrincipal principal) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }

    public static AuthenticatedPrincipal requirePrincipal(HttpServletRequest request) {
        return getPrincipal(request)
                .orElseThrow(() -> new UnauthorizedException("UNAUTHORIZED", "Authentication required"));
    }

    public static Optional<AuthenticatedPrincipal> getCurrentPrincipal() {
        AuthenticatedPrincipal threadLocalPrincipal = CURRENT_PRINCIPAL.get();
        if (threadLocalPrincipal != null) {
            return Optional.of(threadLocalPrincipal);
        }
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            return getPrincipal(servletAttributes.getRequest());
        }
        return Optional.empty();
    }

    public static AuthenticatedPrincipal requireCurrentPrincipal() {
        return getCurrentPrincipal()
                .orElseThrow(() -> new UnauthorizedException("UNAUTHORIZED", "Authentication required"));
    }
}
