package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.SchemoraException;
import dev.liberio.schemora.internal.sql.SqlSyntax;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * H2, intended for tests (decision V16). H2 has no cross-process lock function, so the lock only protects against
 * other threads in the <b>same JVM</b>, which is what a test needs. H2 commits DDL immediately, so it behaves like
 * a database without transactional DDL.
 */
public final class H2Dialect implements Dialect {

    private static final ConcurrentMap<String, Semaphore> LOCKS = new ConcurrentHashMap<String, Semaphore>();

    @Override
    public String name() {
        return "H2";
    }

    @Override
    public SqlSyntax syntax() {
        return SqlSyntax.H2;
    }

    @Override
    public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    @Override
    public boolean schemaIsCatalog() {
        return false;
    }

    @Override
    public boolean supportsTransactionalDdl() {
        return false;
    }

    @Override
    public boolean requiresNoTransaction(String statement) {
        return false;
    }

    @Override
    public String createHistoryTableSql(String qualifiedTable, String constraintPrefix) {
        return HistoryDdl.standard(qualifiedTable, constraintPrefix);
    }

    @Override
    public DatabaseLock acquireLock(Connection connection, String lockName, Duration timeout) throws SQLException {
        String key = connection.getMetaData().getURL() + "|" + lockName;
        Semaphore semaphore = LOCKS.get(key);
        if (semaphore == null) {
            LOCKS.putIfAbsent(key, new Semaphore(1));
            semaphore = LOCKS.get(key);
        }
        try {
            if (!semaphore.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new SchemoraException("Timed out after " + timeout.getSeconds()
                        + "s waiting for the migration lock (H2, same JVM).");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SchemoraException("Interrupted while waiting for the migration lock", e);
        }
        final Semaphore held = semaphore;
        return new DatabaseLock() {
            private boolean released;

            @Override
            public synchronized void release() {
                if (!released) {
                    released = true;
                    held.release();
                }
            }
        };
    }
}
