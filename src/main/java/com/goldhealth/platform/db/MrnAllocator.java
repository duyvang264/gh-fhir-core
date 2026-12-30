package com.goldhealth.platform.db;

import java.util.Locale;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class MrnAllocator {
    private final DataSource source;

    public MrnAllocator(DataSource source) {
        this.source = source;
    }

    /** The partition must come from the verified tenant binding of the enclosing write. */
    public String allocate(int partitionId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(source)) {
            throw new IllegalStateException("MRN allocation requires the storage transaction");
        }
        long value = new JdbcTemplate(source).queryForObject(
                "select platform.next_mrn(?)", Long.class, partitionId);
        return String.format(Locale.ROOT, "MRN-%08d", value);
    }
}
