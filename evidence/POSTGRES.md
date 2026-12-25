# 库存预占 v2 · PostgreSQL 双实例验证

**通过。** 两个独立 Spring Boot 进程共享一个临时 PostgreSQL 数据库。对同一提交键，两端只创建一笔预占。对不同键竞争最后一件的请求，只有一个成功。过期归还后再次观察两轮双实例扫描，库存没有增加。

## 运行方式与范围

从校验过的第一轮检查点解压，重新运行修复后的版本。Java 代码、SQL、构建文件和演示脚本与这次提交的源码包一致。

- 云电脑 UTC 时间为 2026-12-25T03:06:18Z 至 2026-12-25T03:07:09Z。进程退出码为 0。
- Linux x86-64、JDK 17.0.21.1、Maven 3.9.9、Python 3.12.16、Spring Boot 3.5.16、PostgreSQL 17.12。Maven 使用已有的本机依赖缓存离线构建。
- `java`、`javac`、`mvn` 和同一 PostgreSQL 安装目录下的 `initdb`、`pg_ctl`、`postgres`、`psql` 均在 PATH。使用普通用户。首次在新环境中构建需允许 Maven 下载依赖。
- `scripts/postgres_demo.py` 的 SHA-256 为 `0dc7db8420dd2028602b30174569e5071c040b883c3aade5b599de65c0bf9dd2`。

在含 `pom.xml` 的项目目录可复用实测命令。

```sh
python3 -X utf8 run_demo.py postgres
```

如 PostgreSQL 未加入 PATH，在命令末尾加 `--pg-bin /usr/lib/postgresql/17/bin` 并替换为实际路径。脚本会创建隔离的临时目录和随机凭据，校验数据库目录，应用仅连接本机回环地址。无需输入现有数据库账户。请勿添加 `--interactive`，它会切换到单实例手动演示。

## 实际输出摘录

```text
[INFO] --- clean:3.4.1:clean (default-clean) @ inventory-reservation ---
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 17.74 s -- in dev.portfolio.inventory.InventoryIntegrationTest
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  25.880 s
本机临时 PostgreSQL 17.12 (Debian 17.12-0+deb13u1)
两个独立 JAR、不同回环端口、同一临时库，Flyway V1/V2 成功。
1. 同键 A/B [200, 201]，再次重试 200/200，改数量 409 IDEMPOTENCY_KEY_REUSED。两池各 1 个锁等待，SQL 仅 1 笔 HELD、同一 ID、数量 4，可售 5 → 1。
2. 最后一件 A/B [201, 409]，失败方 INSUFFICIENT_STOCK。两池各 1 个锁等待，SQL 新增 1 笔 last-a，另一键无记录，可售 1 → 0。
3. A/B 重复确认和取消各 200/200，已确认再取消 409。SQL 已确认 4 件、取消 1 件，可售 0 → 1。
4. TTL 3 秒，归还等锁时可售 0。放行后 SQL 仅 1 笔 EXPIRED，可售 1。再观察 2 轮 × 2 个扫描事务，库存仍为 1。迟到确认和取消均 409。
5. 两个 JAR 停止后重启一个，同键 200 且 ID 不变。SQL 三笔终态、可售 1、迁移校验值均保留。
应用和临时 PostgreSQL 已关闭，临时目录已清理。
=== inventory-reservation：通过 ===
```

前 20 项是 Maven 执行的同一套 H2 环境测试，耗时 17.736 秒，见[本次 Surefire 记录](junit-before-postgres.xml)。编号 1–5 来自随后独立运行的 PostgreSQL 双实例实验，未计入 JUnit 数量。A/B 的状态码顺序和获胜的键可能改变。

## HTTP 与数据库如何相互核对

业务写入均经 HTTP。`POST /api/reservations` 的提交键放在 `Idempotency-Key` 请求头。测试商品 `notebook` 初始可售 5。A、B 是同一 JAR 的两个进程，使用不同的本机端口。启动 B 之前采集 A 的 PostgreSQL 会话。测试进程短暂锁住商品行，直到观察到两个连接池各有一个实际请求在等待才放行。

| 场景 | HTTP 断言 | 数据库与库存断言 |
| --- | --- | --- |
| 同键 | 双端用 `repeat` 申请 4 件、180 秒，201 与 200 的 JSON 响应体一致。两端各再发一次均 200。改成 3 件返回 409 | 只有一条 HELD，ID 与两端相同，数量为 4，可售 1 |
| 最后一件 | A、B 分别以 `last-a`、`last-b` 申请 1 件，只有一个 201，另一端收到 409 INSUFFICIENT_STOCK | 只多出获胜键对应的一条记录，失败键无记录，可售 0 |
| 确认与取消 | 两端分别重复确认第 1 笔、取消第 2 笔。对已确认记录再取消返回 409 | 4 件 CONFIRMED、1 件 CANCELLED，可售恢复到 1 |
| 超时 | 用 `timeout` 预占 1 件、3 秒。只轮询库存，迟到确认与取消均为 409 RESERVATION_EXPIRED | 归还语句等锁时可售 0，放行后为 1。唯一一条 EXPIRED 记录的 ID 和数量与原请求一致。额外两轮双实例扫描后均为 1 |
| 应用重启 | 停止 A、B 后启动新进程。同键再次提交收到 200，ID 和已确认状态保留 | 全部三笔预占的键、ID、数量与终态保持一致，可售 1，Flyway V1/V2 成功记录与校验值不变 |

每次核对库存时，脚本将所有运行中实例的 `GET /api/stock/notebook` 和下列查询逐项比对，并核对 `可售 + HELD 数量 + CONFIRMED 数量 = 5`。其中 ID 由程序比较，未在报告中保存随机值。

```sql
SELECT available FROM stock WHERE sku='notebook';
SELECT request_key, id, quantity, state
FROM reservation WHERE sku='notebook' ORDER BY request_key;
SELECT version, success, checksum
FROM flyway_schema_history ORDER BY installed_rank;
```

**为什么能确认又扫过两轮？** 归还成功后，测试临时给预占表加表锁。`SKIP LOCKED` 只跳过行锁，真实的定时扫描会在这里等待。脚本从 `pg_stat_activity` 观察到两个连接池各有一个 `FOR UPDATE SKIP LOCKED` 查询等待，随后释放表锁，等待这两个会话都恢复空闲且事务结束，再查询库存和记录。重复两轮。过期实验不调用会触发过期处理的预占详情接口。这些测试锁仅用于专用临时库。

## 证据边界

本次为 AI 辅助执行的本机合成数据实验。验证了应用重启期间的持久化，数据库进程在此期间保持运行。未测试数据库宕机与故障切换、跨主机部署、Windows 或吞吐量。此实验观察到库存只归还一次，不能推导出所有故障条件下的恰好一次执行保证。
