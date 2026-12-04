package com.flashdrop.api.error;

import com.flashdrop.api.config.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Component
public class ProblemDetailFactory {

    public ProblemDetail build(
            HttpStatus status,
            String code,
            String title,
            String message,
            Object details,
            HttpServletRequest request
    ) {
        String requestId = resolveRequestId(request);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, message);
        problem.setType(URI.create("urn:flashdrop:error:" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setTitle(title);
        if (request != null && request.getRequestURI() != null) {
            problem.setInstance(URI.create(request.getRequestURI()));
        }
        problem.setProperty("code", code);
        problem.setProperty("message", message);
        problem.setProperty("details", details != null ? details : Map.of());
        problem.setProperty("request_id", requestId);
        return problem;
    }

    public String resolveRequestId(HttpServletRequest request) {
        if (request != null) {
            Object attr = request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
            if (attr instanceof String id && !id.isBlank()) {
                return id;
            }
        }
        return UUID.randomUUID().toString();
    }
}
