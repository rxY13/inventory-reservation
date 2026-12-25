package dev.portfolio.inventory;

import java.time.Clock;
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
    private static final String VIEW = "SELECT id, sku, quantity, ttl_seconds, state, expires_at FROM reservation";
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
        Creation result;
        try {
            result = tx.execute(status -> {
                Optional<Reservation> existing = byKey(key);
                if (existing.isPresent()) return replay(existing.get(), sku, quantity, ttlSeconds);
                // Serializes work against this SKU; a waiter can now see a committed replay.
                boolean exists = !db.queryForList("SELECT sku FROM stock WHERE sku=? FOR UPDATE", String.class, sku).isEmpty();
                if (!exists) throw Failure.missing("SKU_NOT_FOUND");
                existing = byKey(key);
                if (existing.isPresent()) return replay(existing.get(), sku, quantity, ttlSeconds);
                int changed = db.update("UPDATE stock SET available=available-? WHERE sku=? AND available>=?", quantity, sku, quantity);
                if (changed == 0) throw Failure.conflict("INSUFFICIENT_STOCK");
                UUID id = UUID.randomUUID();
                Instant due = currentTime().plusSeconds(ttlSeconds);
                db.update("""
                        INSERT INTO reservation (id, request_key, sku, quantity, ttl_seconds, state, expires_at)
                        VALUES (?, ?, ?, ?, ?, 'HELD', ?)
                        """, id, key, sku, quantity, ttlSeconds, atUtc(due));
                return new Creation(new Reservation(id, sku, quantity, ttlSeconds, State.HELD, due), true);
            });
        } catch (DuplicateKeyException ex) {
            // Distinct SKUs may still race on the unique request key. TransactionTemplate
            // has rolled back the losing deduction before we read the winner.
            Reservation winner = byKey(key).orElseThrow(() -> ex);
            result = replay(winner, sku, quantity, ttlSeconds);
        }
        return result.created() ? result : new Creation(read(result.reservation().id()), false);
    }

    Reservation read(UUID id) {
        return tx.execute(status -> expireIfDue(locked(id)));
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

    // Check the deadline after locking. PostgreSQL now() is the transaction start,
    // which may predate a long lock wait. In H2, keep the injectable test clock.
    private Instant currentTime() {
        if (postgres) {
            return db.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        }
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private boolean expireOnePostgres() {
        // Claim, state change and return share one short transaction.
        return tx.execute(status -> {
            var next = find(VIEW + """
                     WHERE state='HELD' AND expires_at <= statement_timestamp()
                     ORDER BY expires_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """);
            if (next.isEmpty()) return false;
            move(next.get(), State.EXPIRED);
            return true;
        });
    }

    void expireBatch() {
        if (postgres) {
            for (int i = 0; i < 100; i++) {
                if (!expireOnePostgres()) break;
            }
            return;
        }
        // Single-server H2 demo: recheck each candidate under its row lock.
        var due = db.queryForList("""
                SELECT id FROM reservation WHERE state='HELD' AND expires_at<=?
                ORDER BY expires_at, id LIMIT 100
                """, UUID.class, atUtc(currentTime()));
        for (UUID id : due) {
            read(id);
        }
    }

    private Reservation expireIfDue(Reservation current) {
        if (current.state() == State.HELD && !currentTime().isBefore(current.expiresAt())) {
            return move(current, State.EXPIRED);
        }
        return current;
    }

    private Reservation move(Reservation current, State target) {
        db.update("UPDATE reservation SET state=? WHERE id=?", target.name(), current.id());
        if (target == State.CANCELLED || target == State.EXPIRED) {
            int returned = db.update("UPDATE stock SET available=available+? WHERE sku=?", current.quantity(), current.sku());
            if (returned != 1) throw new IllegalStateException("Expected one stock row for release");
        }
        return new Reservation(current.id(), current.sku(), current.quantity(), current.ttlSeconds(), target, current.expiresAt());
    }

    private Reservation locked(UUID id) {
        return find(VIEW + " WHERE id=? FOR UPDATE", id).orElseThrow(() -> Failure.missing("RESERVATION_NOT_FOUND"));
    }

    private Optional<Reservation> byKey(String key) {
        return find(VIEW + " WHERE request_key=?", key);
    }

    private Optional<Reservation> find(String sql, Object... arguments) {
        return db.query(sql, (rs, row) -> new Reservation(rs.getObject("id", UUID.class), rs.getString("sku"),
                rs.getInt("quantity"), rs.getInt("ttl_seconds"), State.valueOf(rs.getString("state")),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant()), arguments).stream().findFirst();
    }

    private static Creation replay(Reservation old, String sku, int quantity, int ttlSeconds) {
        if (!old.sku().equals(sku) || old.quantity() != quantity || old.ttlSeconds() != ttlSeconds) {
            throw Failure.conflict("IDEMPOTENCY_KEY_REUSED");
        }
        return new Creation(old, false);
    }

    private static OffsetDateTime atUtc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
