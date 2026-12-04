package com.flashdrop.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Test-only {@link Clock} implementation backed by an {@link AtomicReference}
 * so integration tests can pin and advance time deterministically without sleeps.
 */
public final class MutableClock extends Clock {

    private final AtomicReference<Instant> currentInstant;
    private final ZoneId zone;

    public MutableClock(Instant initialInstant) {
        this(initialInstant, ZoneOffset.UTC);
    }

    public MutableClock(Instant initialInstant, ZoneId zone) {
        this(new AtomicReference<>(Objects.requireNonNull(initialInstant, "initialInstant must not be null")),
                Objects.requireNonNull(zone, "zone must not be null"));
    }

    private MutableClock(AtomicReference<Instant> currentInstant, ZoneId zone) {
        this.currentInstant = currentInstant;
        this.zone = zone;
    }

    public void set(Instant instant) {
        currentInstant.set(Objects.requireNonNull(instant, "instant must not be null"));
    }

    public void advance(Duration duration) {
        Objects.requireNonNull(duration, "duration must not be null");
        currentInstant.updateAndGet(now -> now.plus(duration));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        Objects.requireNonNull(zone, "zone must not be null");
        if (this.zone.equals(zone)) {
            return this;
        }
        return new MutableClock(currentInstant, zone);
    }

    @Override
    public Instant instant() {
        return currentInstant.get();
    }
}
