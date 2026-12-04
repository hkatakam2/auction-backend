package com.flashdrop.api.security;

import com.flashdrop.api.error.UnauthorizedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * Wraps Spring's {@link TransactionTemplate} to bind PostgreSQL transaction-local
 * tenant context GUCs ({@code app.current_dealer_id} and {@code app.current_role})
 * at the start of every transaction using parameterized {@code set_config(..., ?, true)}.
 */
@Component
public class TenantTransactionTemplate {

    private final TransactionTemplate writeTemplate;
    private final TransactionTemplate readOnlyTemplate;
    private final JdbcTemplate jdbcTemplate;

    public TenantTransactionTemplate(
            PlatformTransactionManager transactionManager,
            JdbcTemplate jdbcTemplate
    ) {
        this.writeTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTemplate.setReadOnly(true);
        this.jdbcTemplate = jdbcTemplate;
    }

    public <T> T execute(Supplier<T> action) {
        return executeWithPrincipal(AuthContext.requireCurrentPrincipal(), false, status -> action.get());
    }

    public <T> T execute(TransactionCallback<T> action) {
        return executeWithPrincipal(AuthContext.requireCurrentPrincipal(), false, action);
    }

    public <T> T executeReadOnly(Supplier<T> action) {
        return executeWithPrincipal(AuthContext.requireCurrentPrincipal(), true, status -> action.get());
    }

    public <T> T executeReadOnly(TransactionCallback<T> action) {
        return executeWithPrincipal(AuthContext.requireCurrentPrincipal(), true, action);
    }

    public void executeWithoutResult(Runnable action) {
        execute(() -> {
            action.run();
            return null;
        });
    }

    public <T> T executeWithPrincipal(
            AuthenticatedPrincipal principal,
            boolean readOnly,
            Supplier<T> action
    ) {
        return executeWithPrincipal(principal, readOnly, status -> action.get());
    }

    public <T> T executeWithPrincipal(
            AuthenticatedPrincipal principal,
            boolean readOnly,
            TransactionCallback<T> action
    ) {
        if (principal == null || principal.role() == null) {
            throw new UnauthorizedException("UNAUTHORIZED", "Authentication required");
        }

        TransactionTemplate template = readOnly ? readOnlyTemplate : writeTemplate;
        return template.execute(status -> {
            AuthenticatedPrincipal previous = AuthContext.getCurrentPrincipal().orElse(null);
            AuthContext.setCurrentPrincipal(principal);
            try {
                String dealerIdParam = principal.dealerId() != null ? principal.dealerId().toString() : "";
                String roleParam = principal.role().name();
                jdbcTemplate.queryForObject(
                        "SELECT set_config('app.current_dealer_id', ?, true)",
                        String.class,
                        dealerIdParam
                );
                jdbcTemplate.queryForObject(
                        "SELECT set_config('app.current_role', ?, true)",
                        String.class,
                        roleParam
                );
                return action.doInTransaction(status);
            } finally {
                AuthContext.setCurrentPrincipal(previous);
            }
        });
    }
}
