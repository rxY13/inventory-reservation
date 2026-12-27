"""Disposable PostgreSQL. Require fresh SCRAM credentials and verify the data directory."""
from contextlib import contextmanager
import os
from pathlib import Path
import secrets
import shutil
import subprocess

from demo import check, free_port, isolated_env


def binaries(directory):
    found = {}
    for name in ("initdb", "postgres", "pg_ctl", "psql"):
        path = shutil.which(name, path=str(directory) if directory else None)
        if not path:
            raise RuntimeError(f"找不到 {name}，请用 --pg-bin 指向 PostgreSQL 的 bin 目录。")
        found[name] = str(Path(path).resolve())
    check(len({Path(path).parent for path in found.values()}) == 1,
          "请用 --pg-bin 指定同一套 PostgreSQL 服务端和客户端。")
    return found


class LocalDatabase:
    def __init__(self, work, commands):
        self.work = work
        self.commands = commands
        self.port = str(free_port())
        self.admin_password = secrets.token_urlsafe(32)
        self.app_env = {"INVENTORY_DB_PORT": self.port,
                        "INVENTORY_DB_PASSWORD": secrets.token_urlsafe(32)}

    def client(self, admin=False):
        user, database = ("demo_admin", "postgres") if admin else ("inventory_app", "inventory_demo")
        password = self.admin_password if admin else self.app_env["INVENTORY_DB_PASSWORD"]
        env = dict(isolated_env(), PGPASSWORD=password, PGCONNECT_TIMEOUT="5", PGCLIENTENCODING="UTF8")
        command = [self.commands["psql"], "-X", "-Aqt", "-w", "-v", "ON_ERROR_STOP=1",
                   "-h", "127.0.0.1", "-p", self.port, "-U", user, "-d", database]
        return dict(args=command, cwd=self.work, env=env, text=True, encoding="utf-8",
                    errors="replace", stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def sql(self, sql, admin=False):
        result = subprocess.run(**self.client(admin), input=sql, timeout=15)
        if result.returncode:
            error = result.stderr.replace(self.admin_password, "***")
            raise RuntimeError(error.replace(self.app_env["INVENTORY_DB_PASSWORD"], "***"))
        return result.stdout.strip()

    @contextmanager
    def locked(self, sql, *, commit=False):
        """Hold a test lock while the caller sends HTTP requests and inspects waiters."""
        proc = subprocess.Popen(**self.client(), stdin=subprocess.PIPE)
        finish = "ROLLBACK"
        try:
            proc.stdin.write("BEGIN; SET LOCAL lock_timeout='5s'; "
                             "SET LOCAL idle_in_transaction_session_timeout='30s';\n"
                             + sql + ";\n\\echo READY\n")
            proc.stdin.flush()
            for line in proc.stdout:
                if line.strip() == "READY":
                    break
            else:
                raise RuntimeError("测试锁获取失败。" + proc.stderr.read())
            yield
            if commit:
                finish = "COMMIT"
        finally:
            try:
                _, error = proc.communicate(f"{finish};\n", timeout=8)
                check(proc.returncode == 0, "测试锁会话提前退出。" + error)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
                raise


@contextmanager
def temporary_database(work, directory=None):
    cmds = binaries(directory)
    cluster = work / "cluster"
    db = LocalDatabase(work, cmds)
    env = isolated_env()
    password_file = work / "bootstrap.tmp"
    try:
        with password_file.open("x", encoding="ascii") as stream:
            stream.write(db.admin_password + "\n")
        subprocess.run([cmds["initdb"], "-D", str(cluster), "--encoding=UTF8", "--locale=C",
                        "--username=demo_admin", "--auth=scram-sha-256", "--pwfile=" + str(password_file)],
                       cwd=work, env=env, check=True, stdout=subprocess.DEVNULL, timeout=90)
    finally:
        password_file.unlink(missing_ok=True)
    with (cluster / "postgresql.conf").open("a", encoding="ascii") as config:
        config.write(f"\nlisten_addresses = '127.0.0.1'\nport = {db.port}\ntimezone = 'UTC'\n")
        if os.name != "nt":
            config.write("unix_socket_directories = ''\n")
    ctl = [cmds["pg_ctl"], "-D", str(cluster), "-w", "-t", "60"]
    try:
        subprocess.run(ctl + ["-l", str(work / "postgres.log"), "start"],
                       cwd=work, env=env, check=True, stdout=subprocess.DEVNULL)
        actual = db.sql("SHOW data_directory", admin=True)
        check(Path(actual).samefile(cluster), "拒绝向其他 PostgreSQL 数据目录写入。")
        # token_urlsafe produces no quote characters. Pass secrets on stdin, never argv.
        db.sql("CREATE ROLE inventory_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE "
               "PASSWORD '" + db.app_env["INVENTORY_DB_PASSWORD"] + "';\n"
               "CREATE DATABASE inventory_demo OWNER inventory_app;\n", admin=True)
        print("本机临时 PostgreSQL " + db.sql("SHOW server_version"), flush=True)
        yield db
    finally:
        if (cluster / "postmaster.pid").exists():
            subprocess.run(ctl + ["-m", "fast", "stop"], cwd=work, env=env,
                           check=True, stdout=subprocess.DEVNULL)
