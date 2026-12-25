"""Linux-only optional check of the packaged JAR defaults and HTTP errors."""
import ipaddress
from pathlib import Path
import sys
import socket
import subprocess
import tempfile

from scripts.demo import check, isolated_env, ready, request, stock


def exercise(base):
    path = "/api/reservations"
    good = dict(sku="notebook", quantity=1, ttlSeconds=60)

    def expect(label, status, code, endpoint=path, **kwargs):
        actual, data = request(base, endpoint, **kwargs)
        check((actual, data) == (status, {"code": code}), "unexpected response: " + label)
        print(label, status, code)

    expect("missing-key", 400, "INVALID_REQUEST", body=good)
    expect("bad-key", 400, "INVALID_KEY", body=good, key="bad!")
    expect("long-key", 400, "INVALID_KEY", body=good, key="x"*65)
    expect("sku-number", 400, "INVALID_RESERVATION", body=dict(good, sku=123), key="bad")
    expect("sku-boolean", 400, "INVALID_RESERVATION", body=dict(good, sku=True), key="bad")
    expect("fractional", 400, "INVALID_REQUEST", body=dict(good, quantity=1.5), key="bad")
    expect("zero", 400, "INVALID_RESERVATION", body=dict(good, quantity=0), key="bad")
    expect("ttl-over", 400, "INVALID_RESERVATION", body=dict(good, ttlSeconds=3601), key="bad")
    expect("bad-sku", 400, "INVALID_SKU", "/api/stock/bad!")
    expect("unknown-sku", 404, "SKU_NOT_FOUND", "/api/stock/unknown")
    expect("short-uuid", 400, "INVALID_REQUEST", path+"/1-2-3-4-5")
    expect("missing-id", 404, "RESERVATION_NOT_FOUND", path+"/00000000-0000-0000-0000-000000000001")
    expect("no-stock", 409, "INSUFFICIENT_STOCK", body=dict(good, quantity=6), key="retry")
    check(stock(base) == 5, "rejected requests changed stock")
    status, created = request(base, path, body=good, key="retry")
    check(status == 201 and created["state"] == "HELD" and stock(base) == 4, "create")
    check(request(base, path, body=good, key="retry") == (200, created), "replay")
    expect("key-reused", 409, "IDEMPOTENCY_KEY_REUSED", body=dict(good, quantity=2), key="retry")
    job = path + "/" + created["id"]
    for _ in range(2):
        status, result = request(base, job+"/cancel", method="POST")
        check(status == 200 and result["state"] == "CANCELLED" and stock(base) == 5, "cancel")
    expect("late-confirm", 409, "RESERVATION_CANCELLED", job+"/confirm", method="POST")
    check(stock(base) == 5, "wrong final stock")
    print("create/replay/cancel/cancel: 201/200/200/200; available 5 -> 4 -> 5")


def listeners(pid):
    # /proc/<pid>/net covers the network namespace. Only keep this JVM's sockets.
    proc = Path("/proc") / str(pid)
    owned = set()
    for fd in (proc / "fd").iterdir():
        try:
            owned.add(str(fd.readlink()))
        except FileNotFoundError:
            pass
    endpoints = []
    for name in ("tcp", "tcp6"):
        table = proc / "net" / name
        if not table.exists():
            continue
        for line in table.read_text().splitlines()[1:]:
            fields = line.split()
            if fields[3] != "0A" or "socket:[" + fields[9] + "]" not in owned:
                continue
            host, port = fields[1].split(":")
            raw = b"".join(int(host[i:i+8], 16).to_bytes(4, sys.byteorder)
                           for i in range(0, len(host), 8))
            ip = ipaddress.ip_address(raw)
            endpoints.append((str(getattr(ip, "ipv4_mapped", None) or ip), int(port, 16)))
    return endpoints


def main():
    jar = Path("target/inventory-reservation-2.0.0.jar").resolve(strict=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 8081))  # Fail if the default demo port is busy.
    with tempfile.TemporaryDirectory(prefix="inv-local-") as work:
        proc = subprocess.Popen(["java", "-jar", str(jar)], cwd=work, env=isolated_env(),
                                stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
        try:
            base = "http://127.0.0.1:8081"
            ready(base, proc)
            endpoints = listeners(proc.pid)
            check(endpoints == [("127.0.0.1", 8081)], "check JAR listener and /proc permissions")
            print("JAR default TCP LISTEN 127.0.0.1:8081 (one socket)")
            exercise(base)
        finally:
            if proc.poll() is None:
                proc.terminate()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=8)


if __name__ == "__main__":
    main()

