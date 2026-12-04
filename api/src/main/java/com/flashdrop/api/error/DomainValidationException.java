package com.flashdrop.api.error;

import java.util.Map;

public class DomainValidationException extends RuntimeException {

    private final String code;
    private final Object details;

    public DomainValidationException(String code, String message, Object details) {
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
