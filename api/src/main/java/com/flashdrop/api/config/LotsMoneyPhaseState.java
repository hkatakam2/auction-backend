package com.flashdrop.api.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe runtime holder for the active {@link LotsMoneyPhase}, initialized
 * from configuration and switchable without restarting the application.
 */
@Component
public class LotsMoneyPhaseState {

    private final AtomicReference<LotsMoneyPhase> phase;

    public LotsMoneyPhaseState(@Value("${app.migration.lots-money-phase:NEW_ONLY}") String initialPhase) {
        this.phase = new AtomicReference<>(LotsMoneyPhase.fromString(initialPhase));
    }

    public LotsMoneyPhase current() {
        return phase.get();
    }

    public LotsMoneyPhase setPhase(LotsMoneyPhase next) {
        Objects.requireNonNull(next, "next phase must not be null");
        return phase.getAndSet(next);
    }
}
