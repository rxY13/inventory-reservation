package dev.portfolio.inventory;

import java.time.Clock;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.dao.TransientDataAccessException;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class InventoryService {
    private static final String VIEW = "SELECT * FROM reservation";
    private static final ReentrantLock[] STRIPES = java.util.stream.Stream.generate(ReentrantLock::new)
            .limit(256).toArray(ReentrantLock[]::new);
    private record Snapshot(Reservation value, boolean due) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final boolean postgres;

    InventoryService(JdbcTemplate db, TransactionTemplate tx, Clock clock, Environment environment) {
        this.db = db;
        this.tx = tx;
        this.clock = clock;
        this.postgres = environment.matchesProfiles("postgres");
    }

    enum State { HELD, CONFIRMED, CANCELLED, EXPIRED }
    record Stock(String sku, int available) {}
    record Reservation(UUID id, String sku, int quantity, int ttlSeconds, State state, Instant expiresAt) {}
    record Creation(Reservation reservation, boolean created) {}

    Stock stock(String sku) {
        return db.query("SELECT sku, available FROM stock WHERE sku=?",
                (rs, row) -> new Stock(rs.getString("sku"), rs.getInt("available")), sku)
                .stream().findFirst().orElseThrow(() -> Failure.missing("SKU_NOT_FOUND"));
    }

    Creation reserve(String key, String sku, int quantity, int ttlSeconds) {
        var known = byKey(key);
        if (known.isPresent()) return replay(known.get(), sku, quantity, ttlSeconds);
        if (postgres) return create(key, sku, quantity, ttlSeconds);
        var stripe = STRIPES[key.hashCode() & (STRIPES.length - 1)];
        stripe.lock();
        try {
            return create(key, sku, quantity, ttlSeconds);
        } finally {
            stripe.unlock();
        }
    }

    private Creation create(String key, String sku, int quantity, int ttlSeconds) {
        try {
            return tx.execute(status -> {
                if (postgres) {
                    db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", key);
                }
                var existing = byKey(key);
                if (existing.isPresent()) return replay(existing.get(), sku, quantity, ttlSeconds);
                boolean exists = !db.queryForList("SELECT sku FROM stock WHERE sku=? FOR UPDATE", String.class, sku).isEmpty();
                if (!exists) throw Failure.missing("SKU_NOT_FOUND");
                int changed = db.update("UPDATE stock SET available=available-? WHERE sku=? AND available>=?", quantity, sku, quantity);
                if (changed == 0) throw Failure.conflict("INSUFFICIENT_STOCK");
                UUID id = UUID.randomUUID();
                String insert = """
                        INSERT INTO reservation (id, request_key, sku, quantity, ttl_seconds, state, expires_at)
                        VALUES (?, ?, ?, ?, ?, 'HELD',
                        """;
                Instant due;
                if (postgres) {
                    due = db.queryForObject(insert + "clock_timestamp() + make_interval(secs => ?)) RETURNING expires_at",
                            OffsetDateTime.class, id, key, sku, quantity, ttlSeconds, ttlSeconds).toInstant();
                } else {
                    due = clock.instant().truncatedTo(ChronoUnit.MICROS).plusSeconds(ttlSeconds);
                    db.update(insert + "?)", id, key, sku, quantity, ttlSeconds, atUtc(due));
                }
                return new Creation(new Reservation(id, sku, quantity, ttlSeconds, State.HELD, due), true);
            });
        } catch (DuplicateKeyException ex) {
            // The unique constraint remains a backstop. The deduction has rolled back.
            return replay(byKey(key).orElseThrow(() -> ex), sku, quantity, ttlSeconds);
        }
    }

    Reservation read(UUID id) {
        return resolve(snapshot("id", id, false).orElseThrow(() -> Failure.missing("RESERVATION_NOT_FOUND")));
    }

    private Reservation resolve(Snapshot row) {
        return row.due() ? tx.execute(status -> expireIfDue(locked(row.value().id()))) : row.value();
    }

    Reservation act(UUID id, State target) {
        Reservation result = tx.execute(status -> {
            Reservation current = expireIfDue(locked(id));
            return current.state() == State.HELD ? move(current, target) : current;
        });
        // Report conflict after commit, so a late request cannot undo expiry.
        if (result.state() != target) throw Failure.conflict("RESERVATION_" + result.state());
        return result;
    }

    // Claim reservations first, then lock only available stock rows in stable order.
    // Busy SKUs stay HELD, so the next sweep can retry them without blocking peers.
    private static final String BATCH = """
            WITH due AS MATERIALIZED (
                SELECT id, sku FROM reservation
                WHERE state='HELD' AND expires_at <= statement_timestamp()
                ORDER BY expires_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
            ), ready AS MATERIALIZED (
                SELECT sku FROM stock WHERE sku IN (SELECT sku FROM due)
                ORDER BY sku FOR NO KEY UPDATE SKIP LOCKED
            ), released AS (
                UPDATE reservation r SET state='EXPIRED' FROM due JOIN ready USING (sku)
                WHERE r.id=due.id RETURNING r.sku, r.quantity
            )
            UPDATE stock s SET available=s.available+totals.qty
            FROM (SELECT sku, sum(quantity) qty FROM released GROUP BY sku) totals
            WHERE s.sku=totals.sku
            """;

    void expireBatch() {
        if (postgres) {
            try {
                tx.executeWithoutResult(status -> db.update(BATCH));
                return;
            } catch (TransientDataAccessException ex) {
                LoggerFactory.getLogger(getClass()).warn("Retrying expiry individually", ex);
            }
        }
        String candidates = "SELECT id FROM reservation WHERE state='HELD' AND expires_at<=";
        String order = " ORDER BY expires_at, id LIMIT 100";
        var due = postgres
                ? db.queryForList(candidates + "statement_timestamp()" + order, UUID.class)
                : db.queryForList(candidates + "?" + order, UUID.class, atUtc(clock.instant()));
        for (UUID id : due) {
            try {
                read(id);
            } catch (TransientDataAccessException ex) {
                LoggerFactory.getLogger(getClass()).warn("Deferred expiry of {}", id, ex);
            }
        }
    }

    private Reservation expireIfDue(Snapshot row) {
        return row.due() ? move(row.value(), State.EXPIRED) : row.value();
    }

    private Reservation move(Reservation current, State target) {
        db.update("UPDATE reservation SET state=? WHERE id=?", target.name(), current.id());
        if (target == State.CANCELLED || target == State.EXPIRED) {
            int returned = db.update("UPDATE stock SET available=available+? WHERE sku=?", current.quantity(), current.sku());
            if (returned != 1) throw new IllegalStateException("Expected one stock row for release");
        }
        return new Reservation(current.id(), current.sku(), current.quantity(), current.ttlSeconds(), target, current.expiresAt());
    }

    private Snapshot locked(UUID id) {
        return snapshot("id", id, true).orElseThrow(() -> Failure.missing("RESERVATION_NOT_FOUND"));
    }

    private Optional<Snapshot> byKey(String key) {
        return snapshot("request_key", key, false);
    }

    private Optional<Snapshot> snapshot(String column, Object argument, boolean lock) {
        String sql = VIEW + " WHERE " + column + "=?" + (lock ? " FOR UPDATE" : "");
        // Project outside the locking subquery: a lock wait may cross the deadline.
        if (postgres) sql = "SELECT r.*, expires_at <= clock_timestamp() AS due FROM (" + sql + ") r";
        return db.query(sql, (rs, row) -> {
            var value = new Reservation(rs.getObject("id", UUID.class), rs.getString("sku"),
                    rs.getInt("quantity"), rs.getInt("ttl_seconds"), State.valueOf(rs.getString("state")),
                    rs.getObject("expires_at", OffsetDateTime.class).toInstant());
            boolean due = value.state() == State.HELD && (postgres ? rs.getBoolean("due")
                    : !clock.instant().isBefore(value.expiresAt()));
            return new Snapshot(value, due);
        }, argument).stream().findFirst();
    }

    private Creation replay(Snapshot row, String sku, int quantity, int ttlSeconds) {
        Reservation old = row.value();
        if (!old.sku().equals(sku) || old.quantity() != quantity || old.ttlSeconds() != ttlSeconds) {
            throw Failure.conflict("IDEMPOTENCY_KEY_REUSED");
        }
        return new Creation(resolve(row), false);
    }

    private static OffsetDateTime atUtc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
