package com.flashdrop.api.error;

import java.util.Map;

public class ForbiddenException extends RuntimeException {

    private final String code;
    private final Object details;

    public ForbiddenException(String message) {
        this("FORBIDDEN", message, Map.of());
    }

    public ForbiddenException(String code, String message, Object details) {
        super(message);
        this.code = code != null ? code : "FORBIDDEN";
        this.details = details != null ? details : Map.of();
    }

    public String getCode() {
        return code;
    }

    public Object getDetails() {
        return details;
    }
}
