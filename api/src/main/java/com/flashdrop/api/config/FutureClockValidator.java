package com.flashdrop.api.config;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.time.Clock;
import java.time.Instant;

public class FutureClockValidator implements ConstraintValidator<FutureClock, Instant> {

    private final Clock clock;

    public FutureClockValidator(Clock clock) {
        this.clock = clock;
    }

    @Override
    public boolean isValid(Instant value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        return value.isAfter(clock.instant());
    }
}
