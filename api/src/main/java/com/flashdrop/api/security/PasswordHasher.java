package com.flashdrop.api.security;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class PasswordHasher {

    private static final String DUMMY_RAW_PASSWORD = "flashdrop-dummy-password";

    private final BCryptPasswordEncoder encoder;
    private final String dummyHash;

    public PasswordHasher() {
        this.encoder = new BCryptPasswordEncoder(10);
        this.dummyHash = this.encoder.encode(DUMMY_RAW_PASSWORD);
    }

    public String hash(String rawPassword) {
        if (rawPassword == null || rawPassword.isBlank()) {
            throw new IllegalArgumentException("Password must not be null or blank");
        }
        return encoder.encode(rawPassword);
    }

    public boolean verify(String rawPassword, String encodedHash) {
        if (rawPassword == null || rawPassword.isBlank() || encodedHash == null || encodedHash.isBlank()) {
            dummyVerify();
            return false;
        }
        try {
            return encoder.matches(rawPassword, encodedHash);
        } catch (IllegalArgumentException ex) {
            dummyVerify();
            return false;
        }
    }

    public void dummyVerify() {
        encoder.matches(DUMMY_RAW_PASSWORD, dummyHash);
    }
}
