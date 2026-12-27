"""Reproduce cross-process inventory races on a fresh, local PostgreSQL cluster."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import tempfile
import time

from demo import check, request, server, stock
from local_postgres import temporary_database


def until(read, condition, label, seconds=10):
    deadline = time.monotonic() + seconds
    while True:
        value = read()
        if condition(value):
            return value
        check(time.monotonic() < deadline, f"{label} 超时，最后观察值 {value}")
        time.sleep(0.08)


def expect(result, expected, **fields):
    status, body = result
    check(status == expected and all(body.get(k) == v for k, v in fields.items()),
          f"预期 HTTP {expected} {fields}，实际 {status} {body}")
    return body


def create(base, key, qty, ttl=180):
    return request(base, "/api/reservations", key=key,
                   body={"sku": "notebook", "quantity": qty, "ttlSeconds": ttl})


def act(base, reservation_id, action):
    return request(base, f"/api/reservations/{reservation_id}/{action}", method="POST")


def history(db):
    rows = db.sql("SELECT version, success, checksum FROM flyway_schema_history ORDER BY installed_rank")
    check([line.split("|")[:2] for line in rows.splitlines()] == [["1", "t"], ["2", "t"]],
          f"迁移记录异常 {rows}")
    return rows


def verify(db, bases, available, expected):
    # Compare every persisted row with its HTTP ID. Never GET a reservation to trigger expiry.
    rows = db.sql("SELECT request_key, id, quantity, state FROM reservation "
                  "WHERE sku='notebook' ORDER BY request_key")
    wanted = [f"{key}|{rid}|{qty}|{state}" for key, (rid, qty, state) in sorted(expected.items())]
    check(rows.splitlines() == wanted, f"数据库预占记录不符 {rows}")
    counts = [stock(base) for base in bases]
    sql = db.sql("SELECT available FROM stock WHERE sku='notebook'")
    check(counts == [available] * len(bases) and sql == str(available),
          f"库存不符 HTTP={counts}, SQL={sql}, expected={available}")
    check(available + sum(q for _, q, s in expected.values() if s in ("HELD", "CONFIRMED")) == 5,
          "可售 + 预占中 + 已确认 应为 5")


def sessions(db, where):
    # Only fixed SQL fragments from this file are used here. Exclude the observer itself.
    result = db.sql("SELECT pid FROM pg_stat_activity WHERE datname=current_database() "
                    "AND usename=current_user AND pid <> pg_backend_pid() AND " + where)
    return {int(pid) for pid in result.splitlines()}


def waiters(db, fragment, count, first_pool=None):
    where = f"state='active' AND wait_event_type='Lock' AND query ILIKE '%{fragment}%'"
    pids = until(lambda: sessions(db, where), lambda ids: len(ids) == count, fragment)
    if first_pool is not None:
        check(len(pids & first_pool) == 1 and len(pids - first_pool) == 1,
              "没有观察到两个应用连接池各一个等待会话")
    return pids


LOCK_STOCK = "SELECT sku FROM stock WHERE sku='notebook' FOR UPDATE"


def compete(db, bases, first_pool, keys, qty):
    # Hold the SKU row until both applications are actually waiting in PostgreSQL.
    with ThreadPoolExecutor(max_workers=2) as pool:
        with db.locked(LOCK_STOCK):
            jobs = [pool.submit(create, base, key, qty) for base, key in zip(bases, keys)]
            if keys[0] == keys[1]:
                stock_wait = waiters(db, "SELECT sku FROM stock WHERE sku=", 1)
                key_wait = waiters(db, "pg_advisory_xact_lock", 1)
                check(len((stock_wait | key_wait) & first_pool) == 1, "expected two pools")
            else:
                waiters(db, "SELECT sku FROM stock WHERE sku=", 2, first_pool)
        return [job.result() for job in jobs]


def observe_scans(db, first_pool):
    # SKIP LOCKED skips row locks, not a table lock. Only this disposable test uses one.
    # Wait for both real scheduled queries, release the table and verify both txs finish.
    with db.locked("LOCK TABLE reservation IN ACCESS EXCLUSIVE MODE"):
        ids = waiters(db, "FOR UPDATE SKIP LOCKED", 2, first_pool)
    until(lambda: sessions(db, "state='idle' AND xact_start IS NULL"),
          lambda idle: ids <= idle, "等待两个扫描事务结束")


def extra_checks(db, a, b):
    def other(key, sku, qty):
        return request(b, "/api/reservations", key=key,
                       body={"sku": sku, "quantity": qty, "ttlSeconds": 180})

    # This fixture runs only inside temporary_database, before the original scenarios.
    with ThreadPoolExecutor(max_workers=2) as pool:
        for sku in ("pen", "missing"):
            key = "cross-" + sku
            with db.locked(LOCK_STOCK):
                first = pool.submit(create, a, key, 1)
                waiters(db, "SELECT sku FROM stock WHERE sku=", 1)
                second = pool.submit(other, key, sku, 6)
                waiters(db, "pg_advisory_xact_lock", 1)
            rid = expect(first.result(), 201)["id"]
            expect(second.result(), 409, code="IDEMPOTENCY_KEY_REUSED")
            expect(act(a, rid, "cancel"), 200)
        with db.locked(LOCK_STOCK):
            blocked = pool.submit(create, a, "busy", 1)
            waiters(db, "SELECT sku FROM stock WHERE sku=", 1)
            expect(request(b, "/api/stock/pen"), 200, available=5)
            rid = expect(other("free", "pen", 1), 201)["id"]
            expect(act(b, rid, "cancel"), 200)
            expect(blocked.result(), 503, code="DATABASE_BUSY")
    check(stock(a) == 5, "cross-SKU stock mismatch")
    db.sql("DELETE FROM reservation WHERE request_key IN ('cross-pen','cross-missing','free')")
    db.sql("""BEGIN;
        UPDATE stock SET available=0 WHERE sku='pen';
        INSERT INTO reservation SELECT gen_random_uuid(), 'batch-'||i, 'pen', 1, 1, 'HELD',
        clock_timestamp()-interval '1 second' FROM generate_series(1,100) i;
        COMMIT;""")
    until(lambda: db.sql("SELECT available FROM stock WHERE sku='pen'"), lambda n: n == "100", "batch")
    check(db.sql("SELECT count(*) FROM reservation WHERE state='EXPIRED'") == "100", "batch count")
    db.sql("DELETE FROM reservation WHERE request_key LIKE 'batch-%'; UPDATE stock SET available=5 WHERE sku='pen'")


def snapshot_checks(db, base, rid, state):
    with db.locked("SELECT id FROM reservation WHERE request_key='repeat' FOR UPDATE"):
        for read in (lambda: request(base, "/api/reservations/" + rid), lambda: create(base, "repeat", 4)):
            start = time.monotonic()
            expect(read(), 200, id=rid, state=state)
            elapsed = time.monotonic() - start
            check(elapsed < 0.1, f"locked {state} snapshot took {elapsed}s")


def deadline_races(db, a, b):
    # Commit the deadline only once all four HTTP calls and a real sweep are waiting.
    with ThreadPoolExecutor(max_workers=4) as pool:
        for i in range(50):
            key = f"race-{i}"
            rid = expect(create(a, key, 1), 201)["id"]
            with db.locked("LOCK TABLE reservation IN ACCESS EXCLUSIVE MODE; "
                           f"UPDATE reservation SET expires_at=clock_timestamp() WHERE id='{rid}'", commit=True):
                confirm = pool.submit(act, a, rid, "confirm")
                cancel = pool.submit(act, b, rid, "cancel")
                read = pool.submit(request, a, "/api/reservations/" + rid)
                replay = pool.submit(create, b, key, 1)
                waiters(db, "SELECT r.*", 4)
                until(lambda: sessions(db, "wait_event_type='Lock' AND query ILIKE '%FOR UPDATE SKIP LOCKED%'"),
                      bool, "scheduled expiry")
            for action in (confirm, cancel):
                expect(action.result(), 409, code="RESERVATION_EXPIRED")
            for lookup in (read, replay):
                expect(lookup.result(), 200, id=rid, state="EXPIRED")
            check(stock(b) == 5 and db.sql("SELECT count(*) FROM reservation WHERE state='EXPIRED'") == str(i+1),
                  f"deadline race {i}: inconsistent state or stock")
    db.sql("DELETE FROM reservation WHERE request_key LIKE 'race-%'")
    print("50 rounds of concurrent expiry, confirm, cancel, read and replay passed.", flush=True)


def scenarios(db, bases, first_pool):
    a, b = bases
    extra_checks(db, a, b)
    deadline_races(db, a, b)
    rows = {}
    verify(db, bases, 5, rows)
    same = compete(db, bases, first_pool, ("repeat", "repeat"), 4)
    codes = [status for status, _ in same]
    check(sorted(codes) == [200, 201] and same[0][1] == same[1][1], f"同键异常 {same}")
    held = expect(next(r for r in same if r[0] == 201), 201, state="HELD", quantity=4)
    rid = held["id"]
    rows["repeat"] = (rid, 4, "HELD")
    snapshot_checks(db, b, rid, "HELD")
    for base in bases:
        expect(create(base, "repeat", 4), 200, id=rid, state="HELD")
    expect(create(b, "repeat", 3), 409, code="IDEMPOTENCY_KEY_REUSED")
    verify(db, bases, 1, rows)
    print(f"1. 同键 A/B {codes}，再次重试 200/200，改数量 409 IDEMPOTENCY_KEY_REUSED。"
          "两池各 1 个锁等待，SQL 仅 1 笔 HELD、同一 ID、数量 4，可售 5 → 1。", flush=True)

    keys = ("last-a", "last-b")
    last = compete(db, bases, first_pool, keys, 1)
    codes = [status for status, _ in last]
    check(sorted(codes) == [201, 409], f"抢最后一件异常 {last}")
    idx = codes.index(201)
    winner = expect(last[idx], 201, state="HELD", quantity=1)["id"]
    expect(last[1 - idx], 409, code="INSUFFICIENT_STOCK")
    rows[keys[idx]] = (winner, 1, "HELD")
    verify(db, bases, 0, rows)
    print(f"2. 最后一件 A/B {codes}，失败方 INSUFFICIENT_STOCK。两池各 1 个锁等待，"
          f"SQL 新增 1 笔 {keys[idx]}，另一键无记录，可售 1 → 0。", flush=True)

    for base in bases:
        expect(act(base, rid, "confirm"), 200, state="CONFIRMED")
        expect(act(base, winner, "cancel"), 200, state="CANCELLED")
    expect(act(b, rid, "cancel"), 409, code="RESERVATION_CONFIRMED")
    rows["repeat"] = (rid, 4, "CONFIRMED")
    snapshot_checks(db, b, rid, "CONFIRMED")
    rows[keys[idx]] = (winner, 1, "CANCELLED")
    verify(db, bases, 1, rows)
    print("3. A/B 重复确认和取消各 200/200，已确认再取消 409。SQL 已确认 4 件、取消 1 件，可售 0 → 1。", flush=True)

    timed = expect(create(a, "timeout", 1, 3), 201, state="HELD")["id"]
    rows["timeout"] = (timed, 1, "HELD")
    verify(db, bases, 0, rows)
    with db.locked(LOCK_STOCK):
        db.sql("""BEGIN;
            UPDATE stock SET available=4 WHERE sku='pen';
            INSERT INTO reservation SELECT gen_random_uuid(), 'peer', 'pen', 1, 1, 'HELD',
                expires_at+interval '1 millisecond' FROM reservation WHERE request_key='timeout';
            COMMIT;""")
        until(lambda: db.sql("SELECT state FROM reservation WHERE request_key='peer'"),
              lambda state: state == "EXPIRED", "independent SKU expiry")
        expect(request(b, "/api/stock/pen"), 200, available=5)
        verify(db, bases, 0, rows)
    until(lambda: stock(b), lambda n: n == 1, "定时归还")
    rows["timeout"] = (timed, 1, "EXPIRED")
    verify(db, bases, 1, rows)
    for _ in range(2):
        observe_scans(db, first_pool)
        verify(db, bases, 1, rows)
    expect(act(a, timed, "confirm"), 409, code="RESERVATION_EXPIRED")
    expect(act(b, timed, "cancel"), 409, code="RESERVATION_EXPIRED")
    verify(db, bases, 1, rows)
    print("4. TTL 3 秒，跳过锁定商品时可售 0。放行后 SQL 仅 1 笔 EXPIRED，可售 1。"
          "再观察 2 轮 × 2 个扫描事务，库存仍为 1。迟到确认和取消均 409。", flush=True)
    return rows


def exercise(jar, work, db):
    with server(jar, work, "app-a", db.app_env) as a:
        migrations = history(db)
        # Sample the first Hikari pool before the second JVM is launched.
        first_pool = sessions(db, "backend_type='client backend'")
        check(first_pool, "未找到应用 A 的数据库连接")
        with server(jar, work, "app-b", db.app_env) as b:
            check(a != b and history(db) == migrations, "进程端口或迁移记录不符")
            print("两个独立 JAR、不同回环端口、同一临时库，Flyway V1/V2 成功。", flush=True)
            rows = scenarios(db, (a, b), first_pool)
    with server(jar, work, "restart", db.app_env) as c:
        check(history(db) == migrations, "重启时迁移历史或校验值发生变化")
        verify(db, (c,), 1, rows)
        expect(create(c, "repeat", 4), 200, id=rows["repeat"][0], state="CONFIRMED")
        verify(db, (c,), 1, rows)
        print("5. 两个 JAR 停止后重启一个，同键 200 且 ID 不变。SQL 三笔终态、可售 1、迁移校验值均保留。", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=Path("target/inventory-reservation-2.0.0.jar"))
    parser.add_argument("--pg-bin", type=Path, help="PostgreSQL 服务端及客户端所在的 bin 目录")
    parser.add_argument("--interactive", action="store_true", help="只开一台临时服务供手动练习")
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="inventory-pg-") as temp:
        work = Path(temp)
        with temporary_database(work, args.pg_bin) as db:
            if args.interactive:
                with server(jar, work, "manual", db.app_env) as base:
                    history(db)
                    print(f"在第二个 PowerShell 窗口设置 $base = '{base}'", flush=True)
                    input("按回车结束并清理临时库。")
            else:
                exercise(jar, work, db)
    print("应用和临时 PostgreSQL 已关闭，临时目录已清理。")


if __name__ == "__main__":
    main()

