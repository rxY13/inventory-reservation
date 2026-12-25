"""Build the inventory service and run its H2 or PostgreSQL demo."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
DEMOS = {
    "inventory": ("scripts/demo.py", "--jar", "target/inventory-reservation-2.0.0.jar"),
    "postgres": ("scripts/postgres_demo.py",),
}


def run(command, cwd, env):
    subprocess.run([str(argument) for argument in command], cwd=cwd, env=env, check=True)


def main():
    parser = argparse.ArgumentParser(
        description="运行库存服务测试与本机演示。inventory 使用临时 H2，postgres 使用临时 PostgreSQL。")
    parser.add_argument("demo", nargs="?", choices=tuple(DEMOS), default="inventory")
    parser.add_argument("--java-home", type=Path, help="可选：现有 JDK 的安装目录")
    parser.add_argument("--maven", type=Path, help="可选：现有 mvn 或 mvn.cmd 的完整路径")
    parser.add_argument("--pg-bin", type=Path, help="postgres 演示可选，指定 PostgreSQL 的 bin 目录")
    parser.add_argument("--interactive", action="store_true", help="保持一台临时 PostgreSQL 服务供手工操作")
    args = parser.parse_args()
    if args.demo != "postgres" and (args.pg_bin or args.interactive):
        parser.error("--pg-bin 和 --interactive 仅适用于 postgres")

    # Never inherit database URLs, credentials or Spring profile overrides.
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(("SPRING_", "INVENTORY_", "SERVER_", "FLYWAY_", "PG",
                                        "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"))}
    if args.java_home:
        jdk = args.java_home.expanduser().resolve()
        env["JAVA_HOME"] = str(jdk)
        env["PATH"] = str(jdk / "bin") + os.pathsep + env.get("PATH", "")

    java = shutil.which("java", path=env.get("PATH"))
    javac = shutil.which("javac", path=env.get("PATH"))
    if not java or not javac:
        parser.exit(2, "没找到完整的 JDK。请先设置 Java 17+，或用 --java-home 指向已有 JDK。\n")
    if args.maven:
        maven = args.maven.expanduser().resolve()
        if not maven.is_file():
            parser.exit(2, "没找到 --maven 指定的文件。请给出 mvn 或 mvn.cmd 的完整路径。\n")
    else:
        maven = shutil.which("mvn", path=env.get("PATH"))
        if not maven:
            parser.exit(2, "没找到 Maven。请把 Maven 加到 PATH，或用 --maven 指向已有的 mvn 文件。\n")

    directory = "inventory-reservation"
    demo_command = DEMOS[args.demo]
    if args.demo == "postgres":
        if args.pg_bin:
            demo_command += ("--pg-bin", str(args.pg_bin.expanduser().resolve()))
        if args.interactive:
            demo_command += ("--interactive",)
    project = ROOT
    if not (project / "pom.xml").is_file():
        parser.exit(2, "找不到项目源码。请完整解压 ZIP，再运行这份脚本。\n")
    print(f"\n=== {directory}：构建、运行自动测试 ===", flush=True)
    try:
        run([maven, "-B", "clean", "verify"], project, env)
        print(f"\n=== {directory}：启动真实 HTTP 服务并演示 ===", flush=True)
        run([sys.executable, "-X", "utf8", *demo_command], project, env)
    except subprocess.CalledProcessError as error:
        print(f"\n{directory} 没有跑完。请保留上面的报错，从第一条 ERROR 看起。",
              file=sys.stderr)
        return error.returncode if error.returncode > 0 else 1
    label = "手动服务已退出" if args.interactive else "通过"
    print(f"=== {directory}：{label} ===", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
