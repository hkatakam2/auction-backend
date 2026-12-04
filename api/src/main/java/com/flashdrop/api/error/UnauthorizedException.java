package com.flashdrop.api.error;

import java.util.Map;

public class UnauthorizedException extends RuntimeException {

    private final String code;
    private final Object details;

    public UnauthorizedException(String code, String message) {
        this(code, message, Map.of());
    }

    public UnauthorizedException(String code, String message, Object details) {
        super(message);
        this.code = code;
        this.details = details != null ? details : Map.of();
    }

    public String getCode() {
        return code;
    }

    public Object getDetails() {
        return details;
    }
}
