# 库存预占服务 v2 · 第二轮发布前复验

**通过本轮本机验收，可作为 Java 实习作品展示源码。** 第一轮修复后的 20 个测试全部通过，另有 PostgreSQL 双实例、默认 JAR 监听和错误响应的实际记录。没有发现需要再改业务代码的错误。服务没有认证、预占归属校验或限流，禁止公网部署。

## 复现

解压后进入 `inventory-reservation`，在 `pom.xml` 所在目录执行。Linux x86-64 实测使用 Corretto JDK 17.0.21.1、Maven 3.9.9、Python 3.12.16、PostgreSQL 17.12。Maven 本次使用本机离线缓存，首次运行需要下载依赖。将 `initdb`、`pg_ctl`、`postgres`、`psql` 放入 PATH，以普通用户运行。仅使用合成数据、临时库和回环地址。

```sh
sha256sum --check --quiet evidence/SHA256SUMS
python3 -X utf8 run_demo.py inventory
python3 -X utf8 run_demo.py postgres
python3 -X utf8 -m evidence.check_default
```

最后一项是可选的 Linux 检查，要求端口 8081 空闲、可读取自己启动的 JVM 的 `/proc` 信息，使用前一步构建的 JAR。两种数据库入口都先执行 `mvn -B clean verify`，然后运行各自的 HTTP 实验。三个 Python 命令实测均退出 0。时间来自云电脑 UTC 时钟。

| 入口 | 时段 | 实际结果 |
| --- | --- | --- |
| H2 | 2026-12-25T03:05:26Z 至 2026-12-25T03:06:18Z | 20 项通过，0 失败、错误或跳过。12 个请求争 5 件得到 5 个 201 和 7 个 409。文件库 JAR 丢失回复后重试不再扣减，库存 5 → 4 → 5，重启后能查到 EXPIRED |
| PostgreSQL | 2026-12-25T03:06:18Z 至 2026-12-25T03:07:09Z | 同一组 20 项再次通过。随后两个 JVM 访问一个临时库，以下 5 组 HTTP 与 SQL 断言全部通过 |
| 默认 JAR | 2026-12-25T03:09:43Z 至 2026-12-25T03:09:49Z | 未传地址和端口参数，只有 127.0.0.1:8081 一个 TCP 监听。15 个错误响应均符合预期 |

## 双实例实测

```text
1. 同键 A/B [200, 201]，再次重试 200/200，改数量 409 IDEMPOTENCY_KEY_REUSED。两池各 1 个锁等待，SQL 仅 1 笔 HELD、同一 ID、数量 4，可售 5 → 1。
2. 最后一件 A/B [201, 409]，失败方 INSUFFICIENT_STOCK。两池各 1 个锁等待，SQL 新增 1 笔 last-a，另一键无记录，可售 1 → 0。
3. A/B 重复确认和取消各 200/200，已确认再取消 409。SQL 已确认 4 件、取消 1 件，可售 0 → 1。
4. TTL 3 秒，归还等锁时可售 0。放行后 SQL 仅 1 笔 EXPIRED，可售 1。再观察 2 轮 × 2 个扫描事务，库存仍为 1。迟到确认和取消均 409。
5. 两个 JAR 停止后重启一个，同键 200 且 ID 不变。SQL 三笔终态、可售 1、迁移校验值均保留。
```

同键竞争和争最后一件时，测试先锁商品行，确认数据库里两个连接池各有一个请求在等待，再放行。脚本同时核对 HTTP 可售量、SQL 库存和预占明细。到期实验只轮询库存，避免查预占详情触发归还。重启对象是应用，数据库一直运行。

## 事务与错误映射

- 同一商品取行锁后再查键，条件扣减与写入预占在一个事务内。不同商品共用键时有唯一约束兜底。H2 用临时约束制造插入和归还失败，分别验证扣减、状态变更会随失败一起回滚。
- 取得预占行锁后再比较截止时间。只有从 HELD 转到取消或过期才补库存。迟到确认在归还提交后才报告 409。PostgreSQL 扫描用 `FOR UPDATE SKIP LOCKED`，长时间被锁的任务可能延后处理。
- 应用 SQL 中的请求值使用 JDBC 参数。默认配置下，以下 15 次错误响应的 JSON 均恰好为一个 `code` 字段，未回显异常、SQL 或栈信息。只验证了列出的请求，不承诺所有框架错误和数据库故障都使用相同格式。

```text
JAR default TCP LISTEN 127.0.0.1:8081 (one socket)
missing-key 400 INVALID_REQUEST
bad-key 400 INVALID_KEY
long-key 400 INVALID_KEY
sku-number 400 INVALID_RESERVATION
sku-boolean 400 INVALID_RESERVATION
fractional 400 INVALID_REQUEST
zero 400 INVALID_RESERVATION
ttl-over 400 INVALID_RESERVATION
bad-sku 400 INVALID_SKU
unknown-sku 404 SKU_NOT_FOUND
short-uuid 400 INVALID_REQUEST
missing-id 404 RESERVATION_NOT_FOUND
no-stock 409 INSUFFICIENT_STOCK
key-reused 409 IDEMPOTENCY_KEY_REUSED
late-confirm 409 RESERVATION_CANCELLED
create/replay/cancel/cancel: 201/200/200/200; available 5 -> 4 -> 5
```

## 本轮改动与发布边界

1. 从第一轮 ZIP 解压并核对摘要，输入 SHA-256 为 `9c6c729c7f04a9633d95b4b7c11735433e272eea29871a4c3d4ee1ad5dcf3634`。两次入口执行前后均核对原始清单。本轮保留 Java、SQL、配置、构建和演示脚本，补充了可复跑的 Linux 检查、文档与脱敏证据。原始 XML 含环境路径和启动日志，包内 XML 只保留测试名称、计数和耗时。
2. 在临时空仓库复现 `config/local.env` 和默认数据目录之外的 H2 文件未被忽略。修订 `.gitignore` 后核对 9 条路径，模板仍可跟踪。可在新建的本地仓库执行 `git check-ignore -v --no-index config/local.env extra/local.mv.db config/local.env.example`，预期只匹配前两个文件。忽略规则不会保护已经被提交的文件。
3. 数据库密码由脚本临时生成，配置模板留空。仅可信本机可运行，勿转发端口。手动启动时外部配置可能覆盖默认值。生产部署需要身份认证、逐笔资源授权和滥用防护。提交键及 UUID 不提供身份验证。
4. 检查了依赖许可声明和工作流引用，没有替作者选择项目开源许可证。未运行完整漏洞库扫描或远端 GitHub Actions。未验证 Windows、跨主机、故障切换、数据库崩溃恢复、连接耗尽、锁超时处理或吞吐量。实验由 AI 辅助执行，个人复验以本人亲手操作为准。

## 原始证据摘录与脚本

[H2 方法明细](H2.md) · [双实例断言](POSTGRES.md) · [默认 JAR 检查](check_default.py) · [许可核对](DEPENDENCIES.md) · [第一轮修复](AUDIT-1.md) · [面试练习](../INTERVIEW.md)
