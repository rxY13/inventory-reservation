# 库存预占服务 · Inventory Reservation

[![GitHub Actions](https://github.com/rxY13/inventory-reservation/actions/workflows/verify.yml/badge.svg?branch=fix%2Fgemini-audit-20261227&event=push)](https://github.com/rxY13/inventory-reservation/actions/workflows/verify.yml?query=branch%3Afix%2Fgemini-audit-20261227)

下单预占后，客户端可能丢失响应，用户可能取消，后台也可能同时回收库存。服务把这些请求收敛到同一笔预占，让重试找回原结果，让库存只归还一次。

Java 17 · Spring Boot 3.5 · JDBC · Flyway · H2 / PostgreSQL 17

[快速运行](#快速运行) · [API 示例](#手动调用-api) · [双实例验证](evidence/POSTGRES.md) · [压测报告](docs/BENCHMARK.md)

## 一笔预占的生命周期

```mermaid
stateDiagram-v2
    [*] --> HELD : 条件扣减并写入预占
    HELD --> CONFIRMED : 到期前确认
    HELD --> CANCELLED : 主动取消并归还
    HELD --> EXPIRED : 到期复查并归还
```

- **创建时先锁提交键，再锁商品行。** PostgreSQL 的事务级咨询锁让跨实例、跨商品的同键请求先复查参数。相同参数返回原 ID，参数冲突返回 409。
- **结束时先锁预占行，再处理库存。** 只有 `HELD` 可以转入终态。批量回收按商品排序加锁，用 `SKIP LOCKED` 跳过忙行，状态与归还量一起提交。

## 本机实测

Windows 11 · i7-12650H · JDK 21 · 单 JVM · PostgreSQL 17.12

| 场景 | 观测结果 | 一致性核对 |
|---|---|---|
| 64 线程争抢 128 件 | 472.75 请求/秒，P95 224.22 ms | 128 成功、128 拒绝，超卖和负库存均为 0 |
| 两种商品共用一个提交键 | 64 次请求，1 次创建 | 31 次重放、32 次冲突，仅扣 1 件 |
| 5,000 笔到期预占 | 13.73 秒，含写入和轮询 | 全部过期，归还 5,000 件 |

吞吐包含业务拒绝。以上为同机短测，双实例竞争另见[验证记录](evidence/POSTGRES.md)。项目使用 AI 辅助实现和验证。

构建后将 PostgreSQL 17 的服务端与客户端工具加入 PATH，执行 `python -X utf8 scripts/benchmark.py`。[查看采样方法与完整命令](docs/BENCHMARK.md)。

**仅限可信本机演示。** 默认监听 `127.0.0.1:8081`，请使用合成数据，禁止将服务暴露到公网或转发端口。这里没有登录、预占归属校验或限流。能连接服务的客户端只要知道预占 ID，就可以查询并尝试确认或取消。提交键也不用于证明身份。反复创建预占会占用库存并积累记录。外部配置可以覆盖监听地址和数据源，优先使用下方隔离脚本。手动运行前先检查 Spring 配置，避免连接业务库。

生产部署前必须补齐身份认证和针对每笔预占的访问授权，按调用方划分提交键，设置限流及记录保留策略。本项目未实现这些控制。请勿提交凭据或把密码写进示例文件。

## 快速运行

完整解压，进入 **`inventory-reservation`**，确认当前目录能看到 `pom.xml`、`run_demo.py` 和 `scripts/`。接下来的命令都在这里运行。

需要完整 JDK 17、Maven 3.9 和 Python 3.9+。Python 脚本只使用标准库。第一次构建需要下载 Maven 依赖。两种模式都无需 Docker 或云服务。

### 最快上手 · H2

Linux 使用下面的命令。

```sh
python3 -X utf8 run_demo.py inventory
```

Windows PowerShell 示例（只有 `py` 时用 `py -3` 替换 `python`）。

```powershell
python -X utf8 .\run_demo.py inventory
```

总脚本执行 `mvn -B clean verify`，随后启动真实 JAR，先发送请求再主动断开连接。脚本用同一个提交键重试，等定时器释放，然后重启 JAR。看到 **26 项测试通过、库存 5 → 4 → 5、重启后仍能读到 EXPIRED** 即完成。临时目录随后清理。

### 复现双实例竞争 · PostgreSQL

安装 PostgreSQL 17 的服务端和客户端工具。确保同一套安装目录里有 `initdb`、`postgres`、`pg_ctl`、`psql`。用普通用户执行。脚本会创建自己的临时数据库，使用随机端口和临时凭据，退出时停止应用并清理数据库。

```sh
# 四个程序已经在 PATH
python3 -X utf8 run_demo.py postgres

# 或指定本机实际的 bin 目录
python3 -X utf8 run_demo.py postgres --pg-bin /usr/lib/postgresql/17/bin
```

```powershell
python -X utf8 .\run_demo.py postgres --pg-bin "C:\Program Files\PostgreSQL\17\bin"
```

这条路径先跑同一组 JUnit 测试，再启动两个 JVM，共用一个临时 PostgreSQL 库。自动实验依次检查同键重试、最后一件库存、终态冲突、超时扫描和应用重启。输出的 A/B 胜负顺序可以变化。

想用 PostgreSQL 手动练习，在命令末尾加 `--interactive`。只会启动一个应用实例，终端打印本次回环地址。保留窗口，另开窗口发送请求。回到启动窗口按回车退出。

[配置模板](config/local.env.example) 列出了端口和密码的变量名，脚本会自动生成它们。无需填写真实账户。Spring Boot 不自动加载这个示例文件。应用使用 `inventory_app` 连接回环地址上的 `inventory_demo`，该角色拥有演示库以便执行迁移，没有超级用户权限。请勿对业务数据库运行实验。

## 手动调用 API

若已完成快速演示，JAR 已在 `target/` 中。也可单独运行 `mvn -B clean verify` 构建。用下面的命令启动一个保留数据的本机 H2 服务。

```sh
java -jar target/inventory-reservation-2.0.0.jar
```

浏览器打开 [示例库存](http://127.0.0.1:8081/api/stock/notebook)。新库返回 `{"sku":"notebook","available":5}`。手动模式的数据保存在当前目录的 `data/` 下，Ctrl+C 停止应用，重启会沿用原库存。

在第二个 PowerShell 窗口执行下面几行。若使用 PostgreSQL 交互模式，把第一行换成启动窗口打印的 `$base` 赋值。

```powershell
$base = 'http://127.0.0.1:8081'
$url = "$base/api/reservations"
$headers = @{ 'Idempotency-Key' = [Guid]::NewGuid().ToString('N') }
$body = '{"sku":"notebook","quantity":1,"ttlSeconds":120}'
$a = Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType 'application/json' -Body $body
$b = Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType 'application/json' -Body $body
$a.id -eq $b.id
Invoke-RestMethod "$base/api/stock/notebook"
Invoke-RestMethod -Method Post -Uri "$url/$($a.id)/cancel"
Invoke-RestMethod "$base/api/stock/notebook"
```

在新库上，依次应看到 `True`、可售 4、`CANCELLED`、可售 5。重新执行整段会生成新提交键。把 `cancel` 换成 `confirm` 可观察到可售量停在 4。每轮请在 120 秒内完成。

Linux 也可以用 curl。连续执行同一条命令两次，查看 HTTP 响应头和返回的 `id`。

```sh
curl -i http://127.0.0.1:8081/api/reservations \
  -H 'Idempotency-Key: trial-001' \
  -H 'Content-Type: application/json' \
  -d '{"sku":"notebook","quantity":1,"ttlSeconds":120}'
```

| 方法与路径 | 成功时 | 冲突或错误 |
| --- | --- | --- |
| `GET /api/stock/{sku}` | 当前可售量，不触发过期处理 | 编码非法为 400，合法但不存在为 404 |
| `POST /api/reservations` | 新建返回 201 和 Location，同键同参数重试返回 200 与当前状态 | 409 可由库存不足或同键改参数引起 |
| `GET /api/reservations/{id}` | 返回当前预占，到期时会先释放 | 404 表示预占不存在 |
| `POST /api/reservations/{id}/confirm` | 首次及重复确认返回 200，库存不再扣减 | 已取消或过期返回 409 |
| `POST /api/reservations/{id}/cancel` | 首次及重复取消返回 200，只归还一次 | 已确认或过期返回 409 |

路径中的预占 ID 使用完整的 8-4-4-4-12 位十六进制 UUID，拒绝缩写。创建时 `sku` 必须是 JSON 字符串。`Idempotency-Key` 和 `sku` 限 1–64 位英文字母、数字或 `._-`，其中商品编码禁止单独使用一个或两个点。`quantity` 为 1–10000 的整数，`ttlSeconds` 为 1–3600 秒的整数。进入控制器的非法商品编码返回 400，格式正确但找不到的商品返回 404。库存不足的响应体为 `{"code":"INSUFFICIENT_STOCK"}`，对已成功创建的键更改商品、数量或时长为 `{"code":"IDEMPOTENCY_KEY_REUSED"}`。

## 库存为什么不会多扣或多还

`HELD` 表示库存已被占用。它只能转入 `CONFIRMED`、`CANCELLED` 或 `EXPIRED`，三个终态之间不能互转。本实验没有入库和补货，每种商品都满足以下关系。

```text
初始数量 = 当前可售量 + HELD 的数量之和 + CONFIRMED 的数量之和
```

1. **并发扣减。** [InventoryService.reserve](src/main/java/dev/portfolio/inventory/InventoryService.java) 先按提交键读快照。未命中时先按键加锁并复查，仍未命中才锁定商品。条件扣减影响 0 行时返回库存不足。扣减和插入预占在同一事务内。
2. **跨商品同键。** H2 在单 JVM 内用分段锁覆盖事务提交，PostgreSQL 用事务级咨询锁协调多个进程。等待者先比对已提交的参数，再决定是否需要检查库存。唯一约束兜底，重复插入回滚后再读取胜者。创建失败不占用键，取消或过期也不会删除成功的键。
3. **确认、取消和过期。** 先锁预占记录再判断状态和到期时间。只有 `HELD` 能转入终态，归还库存和修改状态一起提交。迟到确认会在归还提交后才返回 409，避免异常把已完成的归还一起回滚。

```sql
UPDATE stock
SET available = available - ?
WHERE sku = ? AND available >= ?;
```

## H2 与 PostgreSQL 的差别

PostgreSQL 连接可用 `inventory.pg.host`、`inventory.pg.database`、`inventory.pg.user` 配置。锁等待上限 3 秒，语句上限 5 秒，套接字读取上限 12 秒。锁争用超时返回 `503 DATABASE_BUSY`，可保留原键和参数重试。

| 机制 | H2 | PostgreSQL |
| --- | --- | --- |
| 初始化 | [建表及种子 SQL](src/main/resources/db/h2) | [Flyway V1 建表和示例数据，V2 为 HELD 建部分索引](src/main/resources/db/migration)，历史表记录版本与校验值 |
| 时间 | Java UTC 时钟，测试可手动推进 | 查询顺带比较 `clock_timestamp()`，仅到期的 HELD 读请求加锁复查。确认与取消在拿锁后判定截止时间 |
| 超时任务 | 逐条复查，单笔锁超时后继续 | 批量锁定到期预占，按商品排序加锁，两处都用 `SKIP LOCKED`。按商品汇总后在同一事务归还，瞬时失败时逐条重试 |
| 本次证据 | 单实例、可控时钟和真实 JAR 重启 | 两个 JVM、同一数据库、真实 HTTP 及 SQL 核对 |

[定时任务](src/main/java/dev/portfolio/inventory/ExpiryWorker.java) 每轮最多处理 100 笔。默认间隔 1 秒，PostgreSQL 演示中为 250 毫秒。库存接口只查可售量，截止时间到实际归还之间可能有短暂延迟。跳过行锁能减少等待，热点商品写入仍会串行，长时间被锁的记录也可能延后处理。

## 如何核对与排障

- [基线版本 20 项测试明细](evidence/H2.md) · [JUnit XML](evidence/junit.xml) · [双实例复现与 SQL 断言](evidence/POSTGRES.md)
- [默认端口和错误响应检查](evidence/RELEASE.md) · [依赖与许可核对](evidence/DEPENDENCIES.md) · [第一轮修复记录](evidence/AUDIT-1.md)
- [接口代码](src/main/java/dev/portfolio/inventory/InventoryController.java) · [集成测试](src/test/java/dev/portfolio/inventory/InventoryIntegrationTest.java) · [双实例脚本](scripts/postgres_demo.py)
- 启动失败时，先检查 `javac -version` 与 `mvn -v` 使用的 JDK。可给总脚本加 `--java-home` 和 `--maven`，分别指向 JDK 目录和 Maven 可执行文件。PostgreSQL 缺工具时用 `--pg-bin` 指定完整安装目录下的 `bin`。
- 手动服务的 8081 端口被占用时，在 JAR 命令末尾加 `--server.port=18081`，并同步修改请求地址。自动脚本会另选端口。

**适用范围**　只用于本机练习，没有鉴权、支付、跨服务订单事务、死锁自动重试或生产监控。请勿对外开放。历史记录覆盖 Linux，本次在 Windows 上验证应用重启。未验证数据库崩溃恢复、故障切换、跨主机部署或生产负载。[面试说明](INTERVIEW.md) 解释如何从测试结果谈到这些限制。

本仓库暂未指定项目源码许可证。第三方依赖的许可见[核对记录](evidence/DEPENDENCIES.md)。
