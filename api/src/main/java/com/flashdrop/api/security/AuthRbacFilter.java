package com.flashdrop.api.security;

import com.flashdrop.api.error.ProblemDetailFactory;
import com.flashdrop.api.error.UnauthorizedException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthRbacFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final Set<String> SUPPORT_READONLY_PREFIXES = Set.of(
            "/dealers",
            "/lots",
            "/inventory",
            "/reservations"
    );

    private final JwtService jwtService;
    private final ProblemDetailFactory problemDetailFactory;
    private final JsonMapper jsonMapper;

    public AuthRbacFilter(
            JwtService jwtService,
            ProblemDetailFactory problemDetailFactory,
            JsonMapper jsonMapper
    ) {
        this.jwtService = jwtService;
        this.problemDetailFactory = problemDetailFactory;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String method = request.getMethod();
        String path = normalizePath(request);

        if (isPublicEndpoint(method, path)) {
            filterChain.doFilter(request, response);
            return;
        }

        if (hasUnsafePathSyntax(path)) {
            writeProblem(
                    request,
                    response,
                    HttpStatus.UNAUTHORIZED,
                    "UNAUTHORIZED",
                    "Unauthorized",
                    "Authentication required",
                    Map.of()
            );
            return;
        }

        AuthenticatedPrincipal principal;
        try {
            String token = extractBearerToken(request);
            principal = jwtService.verifyAccessToken(token);
        } catch (UnauthorizedException ex) {
            writeProblem(
                    request,
                    response,
                    HttpStatus.UNAUTHORIZED,
                    ex.getCode(),
                    "Unauthorized",
                    ex.getMessage(),
                    ex.getDetails()
            );
            return;
        }

        AuthContext.setPrincipal(request, principal);
        try {
            if (!isAuthorized(principal, method, path)) {
                writeProblem(
                        request,
                        response,
                        HttpStatus.FORBIDDEN,
                        "FORBIDDEN",
                        "Forbidden",
                        "Insufficient permissions to access this resource",
                        Map.of("role", principal.role().name(), "method", method, "path", path)
                );
                return;
            }

            filterChain.doFilter(request, response);
        } finally {
            AuthContext.clearCurrentPrincipal();
        }
    }

    private static String normalizePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        if (uri.length() > 1 && uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        return uri;
    }

    private static boolean hasUnsafePathSyntax(String path) {
        return path == null || path.isEmpty() || path.contains("..") || path.contains("//");
    }

    private static boolean isPublicEndpoint(String method, String path) {
        if ("POST".equals(method)) {
            return "/auth/login".equals(path)
                    || "/auth/refresh".equals(path)
                    || "/auth/logout".equals(path);
        }
        if ("GET".equals(method)) {
            return "/health/live".equals(path) || "/health/ready".equals(path);
        }
        return false;
    }

    private static String extractBearerToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            throw new UnauthorizedException("UNAUTHORIZED", "Missing or invalid Authorization header");
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        if (token.isEmpty()) {
            throw new UnauthorizedException("UNAUTHORIZED", "Missing bearer token");
        }
        return token;
    }

    private static boolean isAuthorized(AuthenticatedPrincipal principal, String method, String path) {
        if (hasUnsafePathSyntax(path)) {
            return false;
        }
        return switch (principal.role()) {
            case ADMIN -> true;
            case SUPPORT_READONLY -> isSupportReadOnlyAuthorized(method, path);
            case DEALER -> isDealerAuthorized(principal, method, path);
        };
    }

    private static boolean isSupportReadOnlyAuthorized(String method, String path) {
        if ("POST".equals(method)) {
            return "/availability".equals(path);
        }
        if (!"GET".equals(method)) {
            return false;
        }
        if (isLotBidsPath(path)) {
            return true;
        }
        for (String prefix : SUPPORT_READONLY_PREFIXES) {
            if (prefix.equals(path) || isSingleSegmentChild(path, prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDealerAuthorized(AuthenticatedPrincipal principal, String method, String path) {
        if ("GET".equals(method)) {
            if ("/lots".equals(path) || isSingleSegmentChild(path, "/lots/") || isLotBidsPath(path)) {
                return true;
            }
            if (isSingleSegmentChild(path, "/inventory/")) {
                return true;
            }
            if (isSingleSegmentChild(path, "/dealers/")) {
                String requestedDealerId = path.substring("/dealers/".length());
                return principal.dealerId().toString().equals(requestedDealerId);
            }
            if (isSingleSegmentChild(path, "/reservations/")) {
                return true;
            }
            return false;
        }
        if ("POST".equals(method)) {
            return "/lots".equals(path) || "/reservations".equals(path) || "/availability".equals(path);
        }
        return false;
    }

    private static boolean isLotBidsPath(String path) {
        if (!path.startsWith("/lots/") || !path.endsWith("/bids")) {
            return false;
        }
        String lotIdSegment = path.substring("/lots/".length(), path.length() - "/bids".length());
        return !lotIdSegment.isEmpty() && !lotIdSegment.contains("/");
    }

    private static boolean isSingleSegmentChild(String path, String prefixWithSlash) {
        if (!path.startsWith(prefixWithSlash)) {
            return false;
        }
        String rest = path.substring(prefixWithSlash.length());
        return !rest.isEmpty() && !rest.contains("/");
    }

    private void writeProblem(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            String code,
            String title,
            String message,
            Object details
    ) throws IOException {
        ProblemDetail problem = problemDetailFactory.build(status, code, title, message, details, request);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        jsonMapper.writeValue(response.getOutputStream(), problem);
    }
}
