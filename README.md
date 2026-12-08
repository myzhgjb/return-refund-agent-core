# return-refund-agent · 退货退款审批流

把退货退款做成"金额分级审批 + 退款幂等 + 失败重试 + 超时升级"的长任务：审批没走完绝不能打款，重复点退款也只出一笔。

## 一、这个项目想解决什么

退款是资金反向流出的动作，出事成本比发货高得多，真实场景里有三个坑：

1. **一级审批不够**：退 30 块和退 3000 块风险完全不同，用小额流程处理大额退款等于裸奔。
2. **重复退款**：客服在网关超时后连点三次"退款"，财务就出三笔账。
3. **单据卡死**：审批人休假，单子挂在"审批中"三天没人管，最后买家投诉。

## 二、核心工程点

### 1. 金额分级审批

`RefundState.levelsFor()`：`< ¥200` 一级（客服主管）、`< ¥2000` 两级（+财务专员）、`≥ ¥2000` 三级（+财务经理）。级数在申请时冻结进快照，`currentLevel` 逐级推进；级数未满时状态停在 `REVIEWING`，`approve()` 不会直接放行。

实测：¥2599 的单连续三次 `approve` 才从 `REVIEWING` 变 `APPROVED`；中途 `refund` 被拒："尚未审批通过，不能退款。当前状态: REVIEWING"。

### 2. 审批门禁 + 决策流水持久化

每一级决策写两处：退款单快照（检查点）与独立的 `data/approvals/decisions.json`。后者是"审批门禁"的独立证据链，重启后仍在（测试 `journalPersists` 用第二个实例读回 2 条）。

重复审批被拒：状态已 `APPROVED` 再批，抛"当前状态不允许审批: APPROVED（已审批通过，等待退款）"。

### 3. 退款幂等：退货单号 + 金额

`refund()` 走幂等账本，键 = `RTNxxx:REFUND`，内容摘要带金额。第二次调用直接返回原流水并标记 `duplicated: true`。测试断言：两次退款 `refundNo` 相同、`refunded` 检查点只有 1 条、幂等账本里该业务键只有 1 条。

### 4. 退款失败重试与对账

失败路径记录 `refundAttempts` 与 `lastRefundError`，状态保持 `APPROVED`（可重试），写 `refund-fail` 检查点；重试成功后清空错误、记录第二次尝试。幂等账本在失败时仍是 RUNNING，重试会先对账再执行，不会重复打款。

### 5. 审批超时自动升级

`escalateStale()` 扫描 `REVIEWING` 且 `sinceLastDecisionMs > 阈值` 的单，级数 +1（上限 3），写 `escalate` 检查点并审计。**只升级不放行**：升级后仍需第 2 级审批（测试 `escalationAddsLevel` 断言状态仍是 REVIEWING）。

## 三、架构

```
浏览器工作台 ──► RefundController (/api/refunds/*)
                        │
                  RefundEngine
     ┌──────────────┬──────────────┬──────────────┐
  apply/review    approve       refund        escalate
   状态机推进     分级审批       幂等打款       超时加级
     │              │              │              │
CheckpointStore  ApprovalJournal  Idempotency   AuditService
  JSONL           decisions.json   ledger.json   events.jsonl
```

状态流转：

```
APPLIED ──review──► REVIEWING ──全部级别通过──► APPROVED ──refund──► REFUNDING ──► REFUNDED
   │                   │                          │  ▲                    │
   └──reject──► REJECTED └──reject──► REJECTED     │  └──退款失败──────────┘
                                                   └──超时升级：级数 +1，状态不变
```

## 四、目录结构

```
return-refund-agent
├── pom.xml
├── src/main/java/com/myzhgjb/refund
│   ├── RefundAgentApplication.java
│   ├── api/RefundController.java
│   ├── approval/ApprovalJournal.java    每级决策独立落盘
│   ├── audit/AuditService.java
│   ├── checkpoint/{Checkpoint,CheckpointStore}.java
│   ├── domain/RefundOrder.java          退款单 + 审批链
│   ├── engine/RefundEngine.java         分级审批 / 幂等退款 / 超时升级
│   ├── idempotency/IdempotencyService.java
│   └── statemachine/RefundState.java
├── src/main/resources
│   ├── application.yml
│   └── static/{index.html,style.css,app.js}
├── src/test/java/com/myzhgjb/refund/RefundFlowTest.java
└── screenshots/
```

## 五、运行

### 1. 环境要求

JDK 17、Maven 3.9+，无数据库、无 npm、无 CDN。

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

真实输出：

```
[INFO] BUILD SUCCESS
[INFO] Total time:  27.372 s
```

### 3. 启动

```bash
java -jar target/return-refund-agent-1.0.0.jar --server.port=8123
```

真实启动日志：

```
Tomcat started on port 8123 (http) with context path ''
Started RefundAgentApplication in 4.19 seconds (process running for 4.837)
```

### 4. 打开工作台 / 调接口

浏览器打开 `http://127.0.0.1:8123/`，先点「一键造演示单」。

```bash
# 4 张单：一级待审 / 三级批了一级 / 已退款 / 退款失败待重试
curl -X POST http://127.0.0.1:8123/api/seed

# 三级审批
curl -X POST http://127.0.0.1:8123/api/refunds/RTN2113217/approve \
  -H "Content-Type: application/json" -d '{"operator":"财务专员-吴","comment":"金额核对无误"}'
curl -X POST http://127.0.0.1:8123/api/refunds/RTN2113217/approve \
  -H "Content-Type: application/json" -d '{"operator":"财务经理-郑","comment":"同意大额退款"}'

# 退款两次：第二次 duplicated=true，流水号相同
curl -X POST http://127.0.0.1:8123/api/refunds/RTN2113217/refund
curl -X POST http://127.0.0.1:8123/api/refunds/RTN2113217/refund
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

- KPI：退货单 4、审批中 2、待退款 1、已退款 1（累计 ¥129.00）、已升级/驳回 0/0
- 左侧列表 4 张单，状态分别是待退款 / 已退款 / 审批中（¥2599，3 级）/ 审批中（¥79，1 级）
- 审批链 L1 已通过（绿点 + 审批人"客服主管 · 03:55:13"）、L2 当前待批（蓝点）、L3 待上一级
- 金额分级表高亮命中行：本单 ¥2599 → L3 财务经理（金额 ≥ ¥2000）
- 退款进度停在"待退款"，退款流水"未退款"，幂等键区显示"尚未调用退款通道"
- 检查点 3 条（apply / review-start / approve-L1）

### 02-refund-idempotent.png

![](screenshots/02-refund-idempotent.png)

- 三级全部通过后状态变"已退款"，KPI 已退款升为 2（累计 ¥2728.00）
- 审批链三个节点都是绿色已通过，审批历史 3 条（L1/L2/L3 各自审批人与时间）
- 退款信息显示流水 `RF18787694`、尝试次数 1、最近错误"无"
- 幂等键区块只有一条 `RTN2113217:REFUND DONE`——证明点了两次退款只打了一笔
- 检查点 7 条，末尾 `#7 refunded / REFUNDED`

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI（审批中/待退款/已退款/升级） |
| GET | `/api/refunds` | 退货单列表 |
| GET | `/api/refunds/{returnNo}` | 详情 + 审批链 + 决策流水 + 检查点 + 幂等键 |
| POST | `/api/refunds` | 创建退货申请（自动计算审批级数） |
| POST | `/api/refunds/{returnNo}/review` | 进入审批链 |
| POST | `/api/refunds/{returnNo}/approve` | 当前级通过（未满级停在 REVIEWING） |
| POST | `/api/refunds/{returnNo}/reject` | 驳回 |
| POST | `/api/refunds/{returnNo}/refund?fail=` | 退款（幂等；`fail=true` 模拟通道超时） |
| POST | `/api/escalate` | 审批超时扫描（升级级数） |
| POST | `/api/refunds/{returnNo}/crash` | 模拟强杀 |
| POST | `/api/refunds/{returnNo}/resume` | 从检查点恢复 |
| POST | `/api/seed` | 造 4 张演示单 |
| POST | `/api/reset` | 清空演示数据 |

## 八、实测数据

| 指标 | 实测值 | 来源 |
|---|---|---|
| 单元测试 | 13 项全绿（1.3s） | `Tests run: 13, Failures: 0, Errors: 0` |
| 启动耗时 | 4.19 秒 | 启动日志 |
| 三级审批 | 3 次 approve 才进入 APPROVED | 接口实测 `REVIEWING 3 False → APPROVED True` |
| 退款幂等 | 2 次调用 → 1 笔流水 `RF18787694` | 第二次 `duplicated=true` |
| 幂等账本条目 | 1 条 `RETN...:REFUND DONE` | 前端"幂等键"区块 |
| 退款失败重试 | 首次失败 attempts=1，重试成功后 attempts=2 | 测试 `refundFailureThenRetry` |
| 超时升级 | 阈值内自动 +1 级，状态仍 REVIEWING | 测试 `escalationAddsLevel` |
| 审批流水 | 4 张单累计 4 条决策 | KPI 徽章"审批流水 4" |

## 九、与原版/理想方案的差距

- 审批人权限是字符串模拟，没有真正的 RBAC 与组织架构，也没有"同一人不得连批两级"的约束（该约束在 payment-approval 项目里实现）。
- 退款通道是本地模拟，真实接入需要签名、异步回执与对账文件。
- 超时升级只加级数，没有通知（企微/邮件）与升级历史统计。
- 幂等账本全量重写 JSON，条数多时性能差，生产应换 Redis。

## 十、许可

MIT
