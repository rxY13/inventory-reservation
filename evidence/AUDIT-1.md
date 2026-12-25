# 库存预占 v2 · 发布前第一轮检查

**修复了 3 处 HTTP 输入问题。** 原版 16 项基线通过。新增 4 项用例在原代码上有 3 项失败，修复后合计 20 项全部通过。这是第一轮的历史记录。[第二轮复验](RELEASE.md) 已完成。

## 本轮证据

- 从独立 v2 ZIP 解压到新目录，核对私有文件身份、ZIP 摘要和包内清单。原 ZIP 的 SHA-256 为 `21cb9c31f2a89566f7e0bd21d368aeab73ea8761cd56089b6d9adf3fb5560c84`。
- Linux x86-64，Corretto JDK 17.0.21.1，Maven 3.9.9，Python 3.12，H2。使用本机 Maven 缓存离线构建。只有合成商品和本机回环连接。
- 基线入口执行时间为 2026-12-25T02:59:21Z 至 2026-12-25T03:00:08Z。修复后为 2026-12-25T03:02:14Z 至 2026-12-25T03:03:00Z（云电脑 UTC）。
- 从解压后的 `inventory-reservation` 目录运行 `python3 -X utf8 run_demo.py inventory`。它先执行 `mvn -B clean verify`，再运行临时文件库上的 JAR。原版和修复版均通过丢失回复后重试、定时释放与应用重启演示。测试明细在 ZIP 内的 `evidence/audit1-junit.xml`。

| 检查项 | 原版观察 | 当前结果 |
| --- | --- | --- |
| JSON 商品编码 | 测试库内存在文本商品 `"123"` 时，提交数字 `123` 返回 201，意外创建预占 | 已修复。仅接受 JSON 字符串。数字、布尔和小数返回 400，不扣库存、不占键。合法字符串仍可创建 |
| UUID 路径 | 缩写组可解析到同一完整 UUID，模拟记录可被读取和确认 | 已修复。查询、确认、取消统一要求 8-4-4-4-12 位十六进制 UUID，缩写返回 400，记录仍为 HELD |
| 库存查询 | 不合法的 SKU 和合法但不存在的 SKU 都得到 404 | 已修复。非法字符和超过 64 位的编码返回 400 INVALID_SKU。合法但不存在仍返回 404 |
| 插入失败的原子性 | 用临时 H2 约束让扣减后的 INSERT 失败，库存回到 5，没有残留预占，同键可重试 | 原逻辑已通过。新增回归保护，未改事务实现 |

缩写 UUID 问题属于输入格式和同一资源的别名问题。严格格式校验不会提供访问授权。以上重现依赖专门放入测试库的商品或记录，不代表使用普通演示种子也会直接命中这些记录。

## 实际输出

```text
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 18.61 s -- in dev.portfolio.inventory.InventoryIntegrationTest
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
首次发请求后模拟丢失回复：客户端没拿到 ID，库存 5 → 4。
定时释放：状态 EXPIRED，库存恢复到 5。
真实 JAR 重启后：原预占记录和库存仍在磁盘上。
=== inventory-reservation：通过 ===
```

另外对修复后的真实 JAR 发起 HTTP 边界检查。下方是脱敏记录，最后两行依次是合法的 64 位键和 3600 秒时长创建成功、随后取消成功，末列为可售库存。

```text
long-sku 400 INVALID_SKU
bad-sku 400 INVALID_SKU
unknown 404 SKU_NOT_FOUND
short-id 400 INVALID_REQUEST
unknown-id 404 RESERVATION_NOT_FOUND
json SKU 123 400 INVALID_RESERVATION
json SKU True 400 INVALID_RESERVATION
json SKU 1.5 400 INVALID_RESERVATION
json SKU None 400 INVALID_RESERVATION
json SKU 'unknown' 404 SKU_NOT_FOUND
quantity 10001 400 INVALID_RESERVATION
ttlSeconds 3601 400 INVALID_RESERVATION
quantity 1.5 400 INVALID_REQUEST
ttlSeconds '60' 400 INVALID_REQUEST
valid-max-key-and-ttl 201 HELD 4
cancel 200 CANCELLED 5
```

## 复查范围与保留项

- **并发与过期**　核对商品行锁、锁后再查键、条件扣减、唯一约束、预占行锁以及过期归还提交后再返回冲突。现有 H2 用例覆盖 12 个请求争 5 件、8 次同键请求、确认与取消竞争、到期边界、重叠扫描及 101 条分批释放。本轮未发现需改动的业务事务。
- **SQL 与错误**　应用层将请求值作为 JDBC 参数绑定。测试中的动态 SQL 只用于临时库的固定观测条件和随机演示角色。业务错误沿用 400、404、409。数据库不可用、锁等待超时及连接耗尽没有做故障注入，不承诺统一的可重试响应。
- **配置与凭据**　复核回环监听、临时凭据、空白模板和打包文件清单。未见明文实际凭据或数据库文件。手动启动 JAR 时需注意 Spring 外部配置可覆盖默认值。未进行依赖漏洞库扫描。
- **客户端边界**　项目按单用户本地演示设计，无法识别资源归属。知道完整 ID 的客户端仍可操作记录，提交键全局共享，服务没有限流或键回收。已在 README 提前明确这些风险。没有加入多用户认证授权，不要公网部署、转发端口或连接业务库。
- **后续进展**　修复后的 [H2](H2.md) 与 [PostgreSQL 双实例](POSTGRES.md) 均已复验。Windows 未实测。
