package dev.portfolio.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"spring.profiles.active=h2", "spring.datasource.url=jdbc:h2:mem:integration;DB_CLOSE_DELAY=-1","inventory.sweep.enabled=false"})
class InventoryIntegrationTest {
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate db;
    @Autowired InventoryService service;
    @Autowired MutableClock clock;

    @BeforeEach void reset() throws java.sql.SQLException {
        // Fixtures must never clear anything except the dedicated in-memory database.
        try (var connection = db.getDataSource().getConnection()) {
            assertThat(connection.getMetaData().getURL()).isEqualTo("jdbc:h2:mem:integration");
        }
        db.update("DELETE FROM reservation");
        db.update("DELETE FROM stock WHERE sku <> 'notebook'");
        db.update("UPDATE stock SET available=5 WHERE sku='notebook'");
        clock.now.set(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test void confirmsAndDoesNotReturnStock() {
        var created = hold("first", "notebook", 2, 10);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String id = id(created);
        assertThat(created.getHeaders().getLocation()).hasToString("/api/reservations/" + id);
        assertThat(stock()).isEqualTo(3);
        assertThat(post(id, "confirm").getBody()).containsEntry("state", "CONFIRMED");
        assertThat(post(id, "confirm").getStatusCode().value()).isEqualTo(200);
        assertThat(post(id, "cancel").getBody()).containsEntry("code", "RESERVATION_CONFIRMED");
        clock.advance(11);
        service.expireBatch();
        assertThat(stock()).isEqualTo(3);
    }

    @Test void repeatKeyReturnsSameJobAndRejectsChangedInput() {
        var created = hold("repeat", "notebook", 2, 10);
        var replayed = hold("repeat", "notebook", 2, 10);
        assertThat(replayed.getStatusCode().value()).isEqualTo(200);
        assertThat(id(replayed)).isEqualTo(id(created));
        assertThat(hold("repeat", "notebook", 2, 11).getStatusCode().value()).isEqualTo(409);
        assertThat(hold("repeat", "notebook", 3, 10).getBody()).containsEntry("code", "IDEMPOTENCY_KEY_REUSED");
        assertThat(stock()).isEqualTo(3);
    }

    @Test void twelveConcurrentRequestsCannotOversellFiveItems() throws Exception {
        var results = race(12, n -> hold("order-" + n, "notebook", 1, 60));
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 201).count()).isEqualTo(5);
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 409).count()).isEqualTo(7);
        assertThat(stock()).isZero();
        assertThat(db.queryForObject("SELECT SUM(quantity) FROM reservation", Integer.class)).isEqualTo(5);
    }

    @Test void concurrentReplayConsumesOneHold() throws Exception {
        var results = race(8, n -> hold("same", "notebook", 5, 60));
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 201).count()).isEqualTo(1);
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 200).count()).isEqualTo(7);
        assertThat(results.stream().map(this::id).distinct().count()).isEqualTo(1);
        assertThat(stock()).isZero();
    }

    @Test void sameKeyAcrossSkusDeductsOnlyFromWinner() throws Exception {
        db.update("INSERT INTO stock (sku,available) VALUES ('pen',5)");
        var results = race(2, n -> hold("global", n == 0 ? "notebook" : "pen", 2, 60));
        assertThat(results.stream().map(r -> r.getStatusCode().value())).containsExactlyInAnyOrder(201, 409);
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 409).findFirst().orElseThrow()
                .getBody()).containsOnlyKeys("code").containsEntry("code", "IDEMPOTENCY_KEY_REUSED");
        conserved();
        assertThat(db.queryForObject("SELECT SUM(available) FROM stock", Integer.class)).isEqualTo(8);
    }

    @Test void expiryAtDeadlineWinsAgainstLateConfirmAndCommits() {
        String id = id(hold("due", "notebook", 5, 2));
        clock.advance(2);
        assertThat(post(id, "confirm").getBody()).containsEntry("code", "RESERVATION_EXPIRED");
        assertThat(http.getForEntity("/api/reservations/" + id, Map.class).getBody()).containsEntry("state", "EXPIRED");
        assertThat(stock()).isEqualTo(5);
        assertThat(hold("due", "notebook", 5, 2).getBody()).containsEntry("state", "EXPIRED");
    }

    @Test void overlappingSweepsReleaseOnlyOnce() throws Exception {
        String id = id(hold("batch", "notebook", 5, 2));
        clock.advance(2);
        race(4, n -> { service.expireBatch(); return n; });
        assertThat(stock()).isEqualTo(5);
        assertThat(db.queryForObject("SELECT state FROM reservation WHERE id=?", String.class, UUID.fromString(id)))
                .isEqualTo("EXPIRED");
    }

    @Test void repeatedCancellationReturnsStockOnlyOnce() throws Exception {
        String id = id(hold("cancel", "notebook", 3, 2));
        assertThat(race(4, n -> post(id, "cancel")).stream().map(r -> r.getStatusCode().value()))
                .containsOnly(200);
        assertThat(stock()).isEqualTo(5);
        clock.advance(3);
        service.expireBatch();
        assertThat(stock()).isEqualTo(5);
        assertThat(post(id, "confirm").getBody()).containsEntry("code", "RESERVATION_CANCELLED");
    }

    @Test void confirmAndCancelRaceHasExactlyOneTerminalWinner() throws Exception {
        // Exercise fresh reservations repeatedly without assuming which action will win.
        db.update("UPDATE stock SET available=12 WHERE sku='notebook'");
        for (int i = 0; i < 6; i++) {
            int before = stock();
            String id = id(hold("terminal-race-" + i, "notebook", 1, 60));
            var results = race(2, n -> post(id, n == 0 ? "confirm" : "cancel"));
            assertThat(results.stream().map(r -> r.getStatusCode().value())).containsExactlyInAnyOrder(200, 409);
            var winner = results.stream().filter(r -> r.getStatusCode().value() == 200).findFirst().orElseThrow();
            var loser = results.stream().filter(r -> r.getStatusCode().value() == 409).findFirst().orElseThrow();
            String finalState = (String) winner.getBody().get("state");
            assertThat(finalState).isIn("CONFIRMED", "CANCELLED");
            assertThat(loser.getBody()).containsEntry("code", "RESERVATION_" + finalState);
            assertThat(http.getForEntity("/api/reservations/" + id, Map.class).getBody()).containsEntry("state", finalState);
            assertThat(stock()).isEqualTo("CONFIRMED".equals(finalState) ? before - 1 : before);
        }
    }

    @Test void malformedAndMissingInputsHaveStableErrors() {
        assertThat(hold("valid", "notebook", 0, 10).getBody()).containsEntry("code", "INVALID_RESERVATION");
        assertThat(hold("bad key", "notebook", 1, 10).getStatusCode().value()).isEqualTo(400);
        assertThat(hold("valid", "missing", 1, 10).getStatusCode().value()).isEqualTo(404);
        assertThat(hold("valid", "notebook", 6, 10).getBody()).containsEntry("code", "INSUFFICIENT_STOCK");
        assertThat(post(UUID.randomUUID().toString(), "cancel").getStatusCode().value()).isEqualTo(404);
        assertThat(post("not-a-uuid", "cancel").getStatusCode().value()).isEqualTo(400);
        assertThat(stock()).isEqualTo(5);
    }

    @Test void strictJsonRejectsAmbiguousRequests() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "json");
        for (String fields : List.of(
                "\"quantity\":\"1\"", "\"quantity\":1.9", "\"quantity\":1,\"qty\":6",
                "\"quantity\":1,\"quantity\":2", "\"quantity\":1} {")) {
            String body = "{\"sku\":\"notebook\",\"ttlSeconds\":60," + fields + "}";
            var result = http.postForEntity("/api/reservations", new HttpEntity<>(body, headers), Map.class);
            assertThat(result.getStatusCode().value()).as(body).isEqualTo(400);
            assertThat(result.getBody()).containsEntry("code", "INVALID_REQUEST");
        }
        assertThat(stock()).isEqualTo(5);
    }

    @Test void firstResponseAndReplayShareMicrosecondDeadline() {
        clock.now.set(Instant.parse("2026-01-01T00:00:00.123456789Z"));
        var first = hold("precision", "notebook", 1, 2);
        var replay = hold("precision", "notebook", 1, 2);
        assertThat(first.getBody()).containsEntry("expiresAt", "2026-01-01T00:00:02.123456Z");
        assertThat(replay.getBody()).isEqualTo(first.getBody());
    }

    @Test void failedCreateDoesNotBindKeyAndCancellationDoesNotReopenIt() {
        assertThat(hold("retry", "notebook", 6, 30).getStatusCode().value()).isEqualTo(409);
        var first = hold("retry", "notebook", 2, 30);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        post(id(first), "cancel");
        var replay = hold("retry", "notebook", 2, 30);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody()).containsEntry("id", id(first)).containsEntry("state", "CANCELLED");
        assertThat(stock()).isEqualTo(5);
    }

    @Test void failedStockReturnRollsBackStateToo() {
        UUID id = UUID.fromString(id(hold("rollback", "notebook", 2, 30)));
        db.execute("ALTER TABLE stock ADD CONSTRAINT test_return CHECK (available <= 3)");
        try {
            assertThatThrownBy(() -> service.act(id, InventoryService.State.CANCELLED))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(service.read(id).state()).isEqualTo(InventoryService.State.HELD);
            assertThat(stock()).isEqualTo(3);
        } finally {
            db.execute("ALTER TABLE stock DROP CONSTRAINT test_return");
        }
        assertThat(post(id.toString(), "cancel").getStatusCode().value()).isEqualTo(200);
        assertThat(stock()).isEqualTo(5);
    }

    @Test void sweepHasBoundedBatchAndDrainsRemainder() {
        db.update("UPDATE stock SET available=101 WHERE sku='notebook'");
        for (int i = 0; i < 101; i++) service.reserve("many-" + i, "notebook", 1, 5);
        clock.advance(5);
        service.expireBatch();
        assertThat(stock()).isEqualTo(100);
        service.expireBatch();
        assertThat(stock()).isEqualTo(101);
    }

    @Test void postgresSettingsFailClosed() {
        var config = new PostgresConfig();
        assertThatThrownBy(() -> config.postgresDataSource("127.0.0.1", "inventory_demo", "inventory_app", 55432, " "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("INVENTORY_DB_PASSWORD");
        for (int port : List.of(0, 65536)) {
            assertThatThrownBy(() -> config.postgresDataSource("127.0.0.1", "inventory_demo", "inventory_app", port, "unused"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("INVENTORY_DB_PORT");
        }
    }

    @Test void nonTextSkuCannotReserveANumericOrBooleanNamedProduct() {
        db.update("INSERT INTO stock (sku, available) VALUES ('123', 2), ('true', 2), ('1.5', 2)");
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", "sku-type");
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (Object sku : List.of(123, true, 1.5)) {
            var body = Map.of("sku", sku, "quantity", 1, "ttlSeconds", 30);
            var result = http.postForEntity("/api/reservations", new HttpEntity<>(body, headers), Map.class);
            assertThat(result.getStatusCode().value()).as("sku=%s", sku).isEqualTo(400);
            assertThat(result.getBody()).containsEntry("code", "INVALID_RESERVATION");
        }
        assertThat(db.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT sum(available) FROM stock", Integer.class)).isEqualTo(11);
        assertThat(hold("sku-type", "123", 1, 30).getStatusCode().value()).isEqualTo(201);
    }

    @Test void stockLookupDistinguishesInvalidFromUnknownSku() {
        for (String sku : List.of("bad!", "a".repeat(65))) {
            var response = http.getForEntity("/api/stock/" + sku, Map.class);
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody()).containsEntry("code", "INVALID_SKU");
        }
        var unknown = http.getForEntity("/api/stock/" + "a".repeat(64), Map.class);
        assertThat(unknown.getStatusCode().value()).isEqualTo(404);
        assertThat(unknown.getBody()).containsEntry("code", "SKU_NOT_FOUND");
    }

    @Test void shortenedUuidCannotReadOrChangeAnExistingReservation() {
        var held = hold("uuid", "notebook", 1, 60);
        var canonical = UUID.fromString("00000001-0002-0003-0004-000000000005");
        db.update("UPDATE reservation SET id=? WHERE id=?", canonical, UUID.fromString(id(held)));
        String shortId = "1-2-3-4-5";
        var read = http.getForEntity("/api/reservations/" + shortId, Map.class);
        var confirm = post(shortId, "confirm");
        var cancel = post(shortId, "cancel");
        assertThat(List.of(read, confirm, cancel)).allSatisfy(r -> {
            assertThat(r.getStatusCode().value()).isEqualTo(400);
            assertThat(r.getBody()).containsEntry("code", "INVALID_REQUEST");
        });
        assertThat(service.read(canonical).state()).isEqualTo(InventoryService.State.HELD);
        assertThat(stock()).isEqualTo(4);
        assertThat(post(canonical.toString(), "cancel").getStatusCode().value()).isEqualTo(200);
        assertThat(stock()).isEqualTo(5);
    }

    @Test void failedReservationInsertRestoresStockAndLeavesTheKeyFree() {
        // Force a database error after the conditional deduction has succeeded.
        db.execute("ALTER TABLE reservation ADD CONSTRAINT test_insert CHECK (quantity <> 2)");
        try {
            assertThatThrownBy(() -> service.reserve("insert-rollback", "notebook", 2, 30))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(stock()).isEqualTo(5);
            assertThat(db.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isZero();
        } finally {
            db.execute("ALTER TABLE reservation DROP CONSTRAINT test_insert");
        }
        assertThat(hold("insert-rollback", "notebook", 2, 30).getStatusCode().value()).isEqualTo(201);
        assertThat(stock()).isEqualTo(3);
    }


    private void conserved() {
        assertThat(db.queryForList("""
                SELECT s.sku FROM stock s LEFT JOIN reservation r
                ON s.sku=r.sku AND r.state IN ('HELD','CONFIRMED')
                GROUP BY s.sku,s.available HAVING s.available+coalesce(sum(r.quantity),0)<>5
                """, String.class)).isEmpty();
    }

    @Test void winnerOwnsKeyBeforeOtherSkuValidation() throws Exception {
        db.update("INSERT INTO stock VALUES ('pen',5)");
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (String sku : List.of("pen", "missing")) {
                String key = "held-" + sku;
                var gate = new CyclicBarrier(2);
                // The creation clock is sampled after deduction, before insertion.
                clock.gate.set(gate);
                var first = pool.submit(() -> hold(key, "notebook", 2, 60));
                gate.await(5, TimeUnit.SECONDS);
                var second = pool.submit(() -> hold(key, sku, 6, 60));
                var field = InventoryService.class.getDeclaredField("STRIPES");
                field.setAccessible(true);
                var locks = (java.util.concurrent.locks.ReentrantLock[]) field.get(null);
                var lock = locks[key.hashCode() & (locks.length - 1)];
                try {
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!lock.hasQueuedThreads() && !second.isDone() && System.nanoTime() < end) Thread.sleep(2);
                    assertThat(lock.hasQueuedThreads()).isTrue();
                } finally {
                    gate.await(5, TimeUnit.SECONDS);
                }
                assertThat(first.get(5, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(201);
                var conflict = second.get(5, TimeUnit.SECONDS);
                assertThat(conflict.getStatusCode().value()).isEqualTo(409);
                assertThat(conflict.getBody()).containsEntry("code", "IDEMPOTENCY_KEY_REUSED");
                conserved();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void competingInsertOutsideKeyLockRollsBackDeduction() throws Exception {
        db.update("INSERT INTO stock VALUES ('pen',5)");
        var gate = new CyclicBarrier(2);
        clock.gate.set(gate);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var loser = pool.submit(() -> hold("external", "notebook", 2, 60));
            gate.await(5, TimeUnit.SECONDS);
            // Simulate a writer that ignores the application lock after our deduction.
            try {
                db.update("UPDATE stock SET available=4 WHERE sku='pen'");
                db.update("INSERT INTO reservation VALUES (?, 'external', 'pen', 1, 60, 'HELD', ?)",
                        UUID.randomUUID(), clock.instant().plusSeconds(60).atOffset(ZoneOffset.UTC));
            } finally {
                gate.await(5, TimeUnit.SECONDS);
            }
            var response = loser.get(5, TimeUnit.SECONDS);
            assertThat(response.getStatusCode().value()).isEqualTo(409);
            assertThat(response.getBody()).containsEntry("code", "IDEMPOTENCY_KEY_REUSED");
            assertThat(stock()).isEqualTo(5);
            conserved();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void fiveWayDeadlineRace() throws Exception {
        for (int i = 0; i < 50; i++) {
            String key = "deadline-" + i;
            String id = id(hold(key, "notebook", 1, 1));
            clock.advance(1);
            var results = race(5, n -> switch (n) {
                case 0 -> { service.expireBatch(); yield service.read(UUID.fromString(id)).state().name(); }
                case 1, 2 -> {
                    var response = post(id, n == 1 ? "confirm" : "cancel");
                    assertThat(response.getStatusCode().value()).isEqualTo(409);
                    assertThat(response.getBody()).containsEntry("code", "RESERVATION_EXPIRED");
                    yield "EXPIRED";
                }
                default -> {
                    var response = n == 3 ? http.getForEntity("/api/reservations/" + id, Map.class)
                            : hold(key, "notebook", 1, 1);
                    assertThat(response.getStatusCode().value()).isEqualTo(200);
                    assertThat(id(response)).isEqualTo(id);
                    yield response.getBody().get("state");
                }
            });
            assertThat(results).containsOnly("EXPIRED");
            assertThat(stock()).isEqualTo(5);
            conserved();
        }
    }

    @Test void lockedSnapshotsRemainReadable() throws Exception {
        String id = id(hold("snapshot", "notebook", 1, 60));
        for (String state : List.of("HELD", "CONFIRMED")) {
            if (state.equals("CONFIRMED")) post(id, "confirm");
            try (var connection = db.getDataSource().getConnection()) {
                connection.setAutoCommit(false);
                try (var statement = connection.createStatement()) {
                    statement.executeQuery("SELECT * FROM reservation FOR UPDATE").close();
                    var read = http.getForEntity("/api/reservations/" + id, Map.class);
                    var retry = hold("snapshot", "notebook", 1, 60);
                    for (var response : List.of(read, retry)) {
                        assertThat(response.getStatusCode().value()).isEqualTo(200);
                        assertThat(response.getBody()).containsEntry("state", state);
                    }
                } finally {
                    connection.rollback();
                }
            }
        }
    }

    @Test void lockedStockDoesNotAbortSweep() throws Exception {
        db.update("INSERT INTO stock VALUES ('pen',5)");
        hold("blocked", "notebook", 1, 1);
        hold("free", "pen", 1, 2);
        clock.advance(2);
        try (var connection = db.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.executeQuery("SELECT * FROM stock WHERE sku='notebook' FOR UPDATE").close();
                service.expireBatch();
                assertThat(service.stock("pen").available()).isEqualTo(5);
                assertThat(stock()).isEqualTo(4);
                conserved();
            } finally {
                connection.rollback();
            }
        }
        service.expireBatch();
        assertThat(stock()).isEqualTo(5);
    }

    @Test void protocolErrorsUseSingleCode() {
        for (String sku : List.of(".", "..")) {
            var response = hold("bad", sku, 1, 5);
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody()).containsEntry("code", "INVALID_RESERVATION");
        }
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", "unsupported");
        headers.setContentType(MediaType.TEXT_PLAIN);
        var invalid = http.postForEntity("/api/reservations", new HttpEntity<>("{}", headers), Map.class);
        var delete = http.exchange("/api/reservations", HttpMethod.DELETE, HttpEntity.EMPTY, Map.class);
        var missing = http.getForEntity("/api/missing", Map.class);
        assertThat(invalid.getStatusCode().value()).isEqualTo(415);
        assertThat(delete.getStatusCode().value()).isEqualTo(405);
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        for (var response : List.of(invalid, delete, missing)) assertThat(response.getBody()).containsOnlyKeys("code");
    }

    private int stock() { return (int) http.getForObject("/api/stock/notebook", Map.class).get("available"); }
    private String id(ResponseEntity<Map> r) { return (String) r.getBody().get("id"); }

    private ResponseEntity<Map> hold(String key, String sku, int quantity, int ttl) {
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/reservations",
                new HttpEntity<>(Map.of("sku",sku,"quantity",quantity,"ttlSeconds",ttl), headers), Map.class);
    }

    private ResponseEntity<Map> post(String id, String action) {
        return http.postForEntity("/api/reservations/" + id + "/" + action, HttpEntity.EMPTY, Map.class);
    }

    private <T> List<T> race(int count, ThrowingFunction<T> action) throws Exception {
        var pool = Executors.newFixedThreadPool(count);
        try {
            var ready = new CountDownLatch(count);
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<T>>();
            for (int i = 0; i < count; i++) {
                int n = i;
                futures.add(pool.submit(() -> { ready.countDown(); start.await(); return action.apply(n); }));
            }
            if (!ready.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Race workers did not start");
            start.countDown();
            var results = new ArrayList<T>();
            for (var future : futures) results.add(future.get(15, TimeUnit.SECONDS));
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @FunctionalInterface interface ThrowingFunction<T> { T apply(int n) throws Exception; }

    @TestConfiguration
    static class TestClockConfig {
        @Bean @Primary MutableClock testClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
        void advance(long seconds) { now.updateAndGet(t -> t.plusSeconds(seconds)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        final AtomicReference<CyclicBarrier> gate = new AtomicReference<>();
        @Override public Instant instant() {
            var barrier = gate.getAndSet(null);
            if (barrier != null) {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    barrier.await(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
            return now.get();
        }
    }
}
