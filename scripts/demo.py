"""Run with a local instance, or launch the built jar in a temporary directory."""
import argparse
from contextlib import contextmanager
import http.client
import os
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from urllib.parse import urlsplit
import uuid


def local_endpoint(base):
    url = urlsplit(base)
    if (url.scheme != "http" or url.hostname != "127.0.0.1" or not url.port
            or url.username or url.password or url.query or url.fragment or url.path):
        raise ValueError("只允许 http://127.0.0.1:端口 的本机演示服务。")
    return url


def request(base, path, *, body=None, key=None, method=None):
    url = local_endpoint(base)
    headers = {"Content-Type": "application/json"} if body is not None else {}
    if key:
        headers["Idempotency-Key"] = key
    # No proxies or redirects outside the loopback demo.
    conn = http.client.HTTPConnection(url.hostname, url.port, timeout=18)
    try:
        conn.request(method or ("POST" if body is not None else "GET"), path,
                     json.dumps(body) if body is not None else None, headers)
        with conn.getresponse() as response:
            return response.status, json.load(response)
    finally:
        conn.close()


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def stock(base):
    status, data = request(base, "/api/stock/notebook")
    check(status == 200, f"stock: {status} {data}")
    return data["available"]


def exercise(base):
    original = stock(base)
    check(original >= 1, "需要至少一件 notebook 库存。")
    payload = {"sku": "notebook", "quantity": 1, "ttlSeconds": 6}
    key = "demo-" + uuid.uuid4().hex
    # Simulate the uncertain outcome of a lost response: send once, then close
    # the socket without reading the status or body. This is not a network fault injector.
    url = local_endpoint(base)
    conn = http.client.HTTPConnection(url.hostname, url.port, timeout=3)
    try:
        conn.request("POST", url.path + "/api/reservations", json.dumps(payload), {
            "Content-Type": "application/json", "Idempotency-Key": key,
        })
    finally:
        conn.close()
    deadline = time.monotonic() + 4
    while stock(base) == original:
        check(time.monotonic() < deadline, "未观察到首次提交扣库存。")
        time.sleep(0.1)
    check(stock(base) == original - 1, "首次应该只扣一件库存。")
    print(f"首次发请求后模拟丢失回复：客户端没拿到 ID，库存 {original} → {original - 1}。")

    status, recovered = request(base, "/api/reservations", body=payload, key=key)
    check(status == 200 and recovered["state"] == "HELD" and stock(base) == original - 1,
          f"replay: {status} {recovered}")
    print(f"相同内容、相同提交键重试：找回预占 ID {recovered['id']}，没有二次扣减。")
    # Poll only the stock endpoint, which does not itself cause expiry.
    deadline = time.monotonic() + 12
    while stock(base) != original:
        check(time.monotonic() < deadline, "等待定时释放超时。")
        time.sleep(0.2)
    status, state = request(base, "/api/reservations/" + recovered["id"])
    check(status == 200 and state["state"] == "EXPIRED", f"expire: {status} {state}")
    print(f"定时释放：状态 EXPIRED，库存恢复到 {original}。")
    return recovered["id"]


def ready(base, proc):
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        check(proc.poll() is None, "Java 提前退出。")
        try:
            stock(base)
            return
        except (OSError, RuntimeError):
            time.sleep(0.2)
    raise RuntimeError("等待服务启动超时。")


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def isolated_env():
    ignored = ("SPRING_", "INVENTORY_", "SERVER_", "FLYWAY_", "PG", "JDK_JAVA_OPTIONS",
               "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "LOGGING_", "MANAGEMENT_")
    return {k: v for k, v in os.environ.items() if not k.upper().startswith(ignored)}


@contextmanager
def server(jar, work, name="h2", db_env=None):
    port = free_port()
    base = f"http://127.0.0.1:{port}"
    env = isolated_env()
    profile = "postgres" if db_env else "h2"
    command = ["java", "-jar", str(jar), "--inventory.demo.stdin=true", "--server.address=127.0.0.1", f"--server.port={port}",
               f"--spring.profiles.active={profile}", "--spring.config.location=classpath:/"]
    if db_env:
        env.update(db_env)
        command.append("--inventory.sweep.ms=250")
    logfile = work / (name + ".log")
    with logfile.open("wb") as log:
        proc = subprocess.Popen(command, cwd=work, env=env, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT)
        try:
            try:
                ready(base, proc)
            except Exception:
                tail = logfile.read_text(encoding="utf-8", errors="replace")[-4000:]
                if db_env:
                    tail = tail.replace(db_env["INVENTORY_DB_PASSWORD"], "***")
                print(tail)
                raise
            yield base
            check(proc.poll() is None, "Java 提前退出。")
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=12)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=8)


def with_server(jar, work, callback):
    with server(jar, work) as base:
        return callback(base)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8081")
    parser.add_argument("--jar", type=Path, help="在临时目录启动打包好的 JAR，不修改原库存")
    args = parser.parse_args()
    if args.jar is None:
        exercise(args.url.rstrip("/"))
        return
    jar = args.jar.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="inventory-demo-") as temp:
        work = Path(temp)
        job_id = with_server(jar, work, exercise)

        def verify_restart(base):
            code, result = request(base, "/api/reservations/" + job_id)
            check(code == 200 and result["state"] == "EXPIRED" and stock(base) == 5,
                  f"restart: {code} {result}")
            print("真实 JAR 重启后：原预占记录和库存仍在磁盘上。")

        with_server(jar, work, verify_restart)


if __name__ == "__main__":
    main()
