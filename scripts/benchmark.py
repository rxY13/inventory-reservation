"""Run against a new disposable PostgreSQL cluster only."""
from demo import request, server, check
from local_postgres import temporary_database
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from time import perf_counter, sleep
from math import ceil
from pathlib import Path
import tempfile


def wave(n, fn):
    gate = Barrier(n, timeout=15)

    def invoke(index):
        gate.wait()
        start = perf_counter()
        value = fn(index)
        return start, perf_counter(), value

    with ThreadPoolExecutor(n) as pool:
        rows = list(pool.map(invoke, range(n)))
    return rows


def report(label, rows, seconds):
    ms = sorted((end-start)*1000 for start, end, _ in rows)
    print(label, len(ms), 'seconds', round(seconds, 4), 'req/s', round(len(ms)/seconds, 2),
          'P50/P95/P99 ms', *(round(ms[ceil(len(ms)*p/100)-1], 3) for p in (50, 95, 99)))


def duration(rows):
    return max(r[1] for r in rows) - min(r[0] for r in rows)


def measure(db, base):
    def hold(key, sku):
        return request(base, '/api/reservations', key=key,
                       body=dict(sku=sku, quantity=1, ttlSeconds=3600))

    db.sql("UPDATE stock SET available=128 WHERE sku='notebook'")
    rows = []
    seconds = 0
    for j in range(4):
        batch = wave(64, lambda k: hold(f'hot-{j}-{k}', 'notebook'))
        seconds += duration(batch)
        rows.extend(batch)
    ids = [body['id'] for _, _, (code, body) in rows if code == 201]
    check(len(ids) == len(set(ids)) == 128 and sum(
        code == 409 and body['code'] == 'INSUFFICIENT_STOCK'
        for _, _, (code, body) in rows) == 128, 'hot responses')
    check(db.sql("""SELECT available,(SELECT sum(quantity) FROM reservation WHERE state='HELD')
                    FROM stock WHERE sku='notebook'""") == '0|128', 'stock conservation')
    report('hot 128 created / 128 rejected', rows, seconds)

    db.sql("INSERT INTO stock VALUES ('left',5),('right',5)")
    rows = wave(64, lambda k: hold('shared', ['left','right'][k % 2]))
    results = [r[2] for r in rows]
    winner, = [v for c,v in results if c == 201]
    for k,(code,body) in enumerate(results):
        if ['left','right'][k % 2] == winner['sku']:
            check(code in (200,201) and body['id'] == winner['id'], 'replay')
        else:
            check(code == 409 and body['code'] == 'IDEMPOTENCY_KEY_REUSED', 'conflict')
    check(db.sql("SELECT sum(available) FROM stock WHERE sku IN ('left','right')") == '9'
          and db.sql("SELECT count(*) FROM reservation WHERE request_key='shared'") == '1', 'key')
    report('shared 1 created / 31 replay / 32 conflicts', rows, duration(rows))

    db.sql("INSERT INTO stock VALUES ('bulk',0)")
    start = perf_counter()
    db.sql("""INSERT INTO reservation(id,request_key,sku,quantity,ttl_seconds,state,expires_at)
              SELECT gen_random_uuid(),'bulk-'||n,'bulk',1,1,'HELD',now()-interval '1 minute'
              FROM generate_series(1,5000) n""")
    while db.sql("SELECT available FROM stock WHERE sku='bulk'") != '5000':
        check(perf_counter()-start < 90, 'expiry timeout')
        sleep(.05)
    elapsed = perf_counter()-start
    check(db.sql("SELECT count(*) FROM reservation WHERE sku='bulk' AND state='EXPIRED'") == '5000',
          'expiry state')
    print('expired 5000 seconds', round(elapsed, 4))


if __name__ == '__main__':
    jar, = (Path(__file__).resolve().parents[1]/'target').glob('inventory-reservation-*.jar')
    with tempfile.TemporaryDirectory() as tmp:
        with temporary_database(Path(tmp)) as database:
            with server(jar, Path(tmp), 'bench', database.app_env) as url:
                measure(database, url)
