# 合同到期续签跟踪（contract-renewal）

把"合同到期前 90 天开始盯、跨月多轮跟进、最后走审批续签"这件持续数月的事，做成一条可恢复、幂等的长任务：分级预警自动提醒、跟进轮次有据可查、续签不会被重复生成。

后端 Spring Boot 3.2.5 + Java 17，前端原生 HTML/CSS/JS（零 CDN，离线可跑）。

---

## 一、这个项目想解决什么

合同续签的真实难点不是"算一个到期日"，而是：

- 到期前 90 天就要开始盯，但**不能每天都提醒一次**，客户会烦；
- 跟进是跨月的：第 1 轮电话，3 天后邮件，月底上门，每轮的渠道和结果都要留痕；
- 客户态度会变（犹豫 → 明确续签 / 明确不续），流程要跟着变；
- 续签要谈条款、要审批，审批通过后**只能生成一份新合同**；
- 定时任务可能一天跑很多次，同一档位不能重复提醒；
- 服务重启后，"这周该跟进谁、已经跟到第几轮"不能丢。

## 二、核心工程点

### 1. 到期分级：90/60/30/7 天 + 过期

`RenewalTier.of(expiryDate, today)` 用 `ChronoUnit.DAYS.between` 算剩余天数，落在哪个区间就是哪一档：

| 剩余天数 | 档位 | 颜色 |
|---|---|---|
| > 90 | NONE 无预警 | 灰 |
| 61-90 | T90 | 蓝 |
| 31-60 | T60 | 蓝 |
| 8-30 | T30 | 橙 |
| 0-7 | T7 | 红 |
| < 0 | OVERDUE 已过期 | 红 |

档位不是展示用的颜色，而是提醒节奏的输入。单测覆盖了 90/61/60/31/30/8/7/0/-1/91 十个边界。

### 2. 每轮只提醒一次

这是本项目最关键的一条。做法分两层：

- **档位比较**：只有当新档位比"上次提醒过的档位"更紧急时，才开新一轮。每天跑一次 sweep，同一档位不会再提醒；
- **幂等键**：`round:合同号:轮次 + 档位` 作为幂等键写入账本，崩溃后重放也不会多一条提醒。

`remind()` 手动补发前会先检查 `hasSystemReminderInRound(round)`，同一轮已经有系统提醒就直接返回 `sent=false`，并在审计里留一条 `duplicate_remind`。

### 3. 跟进轮次：渠道 + 结果 + 意向

`recordFollowUp` 把渠道（电话/邮件/企微/上门）、结果、客户意向写进当前轮。幂等键 = 合同 + 轮次 + 渠道 + 结果摘要：

- 同一个人连点两次保存 → 第二条返回 `duplicate=true`，跟进条数不变；
- 换渠道或换结果 → 是新记录，如实入库。

`nextRound()` 要求当前轮至少有一条记录（系统提醒也算），防止"空轮"。

### 4. 意向驱动状态，审批拦住续签

```
REMINDING --客户明确续签--> NEGOTIATING --提交--> PENDING_APPROVAL --通过--> RENEWED
```

- 客户未明确续签（`intent != POSITIVE`）时提交审批会被拒绝，连审批单都不产生；
- 审批驳回回到 `NEGOTIATING`，可以重新谈；
- 审批队列落 `data/approvals/approvals.json`，重启后仍可处理。

### 5. 幂等续签：一份原合同只生成一份新合同

审批通过时，新合同号通过幂等执行器生成：

```
key = SHA-256("renew:" + 原合同号 + "|" + 原到期日)
```

第一次执行生成 `HT-<到期年+1>-<hash>`，之后命中 DONE 直接返回历史值。重复审批本身会被 `ApprovalGate` 拒绝（`该审批已处理`），双重保护。

### 6. 检查点 + 重启恢复

每步 append 一条 JSONL（seq / step / state / 完整上下文），读取时跳过崩溃留下的半行。`simulateRestart` 真的把内存对象丢掉，`resume` 从最后一条检查点重建：轮次、意向、跟进记录都在。单测断言恢复后 `currentRound`、`intent`、跟进条数与恢复前一致。

## 三、架构

```
浏览器（原生 JS + 甘特日历）
   │ fetch
   ▼
RenewalController (/api)
   │
   ▼
RenewalEngine ──┬── RenewalTier          90/60/30/7 分级计算
   │            ├── CheckpointStore      JSONL 检查点
   │            ├── IdempotencyService   RUNNING/DONE 幂等账本
   │            ├── ApprovalGate         持久化审批队列
   │            └── AuditService         审计日志
   ▼
RenewalContract 聚合根（到期日 / 档位 / 轮次 / 意向 / 跟进 / 审批）
```

状态流转：

```
TRACKING ──进入90天窗口──> REMINDING ──客户明确续签──> NEGOTIATING ──提交──> PENDING_APPROVAL
    │                        │                          ▲   │                      │
    │                        └──客户不再续约──> TERMINATED   │   └──驳回────────────┘
    │                                                   └──────────────────────────┘
    └──超期未处理──> EXPIRED ──客户回心转意──> NEGOTIATING        PENDING_APPROVAL ──通过──> RENEWED
```

## 四、目录结构

```
contract-renewal/
├── pom.xml
├── README.md
├── screenshots/{01-workbench.png,02-approval.png}
└── src/
    ├── main/java/com/myzhgjb/renewal/
    │   ├── ContractRenewalApplication.java
    │   ├── api/RenewalController.java
    │   ├── approval/{ApprovalGate,PendingApproval}.java
    │   ├── audit/AuditService.java
    │   ├── checkpoint/{Checkpoint,CheckpointStore,RenewalCodec}.java
    │   ├── domain/{RenewalContract,FollowUp}.java
    │   ├── engine/RenewalEngine.java
    │   ├── idempotency/IdempotencyService.java
    │   └── statemachine/{RenewalState,RenewalTier}.java
    ├── main/resources/
    │   ├── application.yml
    │   └── static/{index.html,style.css,app.js}
    └── test/java/com/myzhgjb/renewal/{Fixture,RenewalFlowTest}.java
```

## 五、运行

### 1. 环境要求

JDK 17、Maven 3.9+，无需数据库。

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

实际输出（节选）：

```
[INFO] Building contract-renewal 1.0.0
[INFO] --- spring-boot-maven-plugin:3.2.5:repackage (repackage) @ contract-renewal ---
[INFO] BUILD SUCCESS
[INFO] Total time:  18.514 s
```

### 3. 启动

```bash
java -jar target/contract-renewal-1.0.0.jar --server.port=8132
```

实际启动日志：

```
Tomcat started on port 8132 (http) with context path ''
Started ContractRenewalApplication in 8.744 seconds (process running for 9.584)
```

### 4. 打开工作台 / 调接口示例

浏览器打开 <http://127.0.0.1:8132/>，点「一键演示」。

```bash
curl -X POST http://127.0.0.1:8132/api/demo

# 每日扫描（可反复点，同一档位不会重复提醒）
curl -X POST http://127.0.0.1:8132/api/sweep

# 记录一次跟进
curl -X POST http://127.0.0.1:8132/api/contracts/RN-109367-633/follow-up \
  -H "Content-Type: application/json" \
  -d '{"channel":"电话","result":"行政确认在走内部流程","intent":"UNDECIDED","operator":"李珂"}'

# 提交续签审批
curl -X POST http://127.0.0.1:8132/api/contracts/RN-109419-891/submit \
  -H "Content-Type: application/json" \
  -d '{"terms":"续签一年，金额下调 3%","operator":"李珂"}'
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

实际输出：

```
[INFO] Tests run: 18, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 2.007 s -- in com.myzhgjb.renewal.RenewalFlowTest
[INFO] Tests run: 18, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

从图里能看到：

- 顶部 KPI：90 天内到期 2 份、跟进中 1 份、续签率 33.3%、待审批 1 份、已续签 1 份；
- 到期日历用甘特条把 6 份合同按剩余天数排开，7 天档红色、30 天档橙色、90 天外灰色，过期合同整条标红；
- 左侧列表每个合同都带「预警档位 + 第几轮 + 意向」；
- 详情里 7 天预警合同的三色状态流、三张说明卡、跟进时间线（系统提醒 + 电话两条）与检查点/审计日志。

### 02-approval.png

![](screenshots/02-approval.png)

从图里能看到：

- 华泰电气处于「续签审批」节点，30 天预警、客户意向「明确续签」；
- 审批卡片显示审批号 `AP-122083dd`、续签条款「金额下调 3% 至 1,435,600 元」、检查点 #6；
- 检查点时间线完整覆盖 create → enter_reminding → round_reminder → follow_up → enter_negotiating → submit_renewal → approval_pending；
- 审计日志里能看到谁在什么时候提交了审批。

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI、续签率、档位分布、审计事件 |
| GET | `/api/contracts` | 合同列表（含剩余天数、档位、轮次） |
| GET | `/api/contracts/{id}` | 合同详情 + 检查点 |
| POST | `/api/contracts` | 登记待续签合同 |
| POST | `/api/sweep` | 每日扫描（刷新档位、自动提醒、超期置到期） |
| POST | `/api/contracts/{id}/remind` | 补发本轮提醒（每轮一次） |
| POST | `/api/contracts/{id}/follow-up` | 记录跟进（幂等） |
| POST | `/api/contracts/{id}/next-round` | 开启下一轮 |
| POST | `/api/contracts/{id}/intent` | 登记客户意向 |
| POST | `/api/contracts/{id}/submit` | 提交续签审批（意向门禁） |
| POST | `/api/contracts/{id}/terminate` | 客户不再续约 |
| POST | `/api/contracts/{id}/restart` | 模拟进程重启（丢弃内存） |
| POST | `/api/contracts/{id}/resume` | 从检查点恢复 |
| GET | `/api/approvals` | 待审批队列 |
| POST | `/api/approvals/{id}/approve` | 审批通过 → 幂等生成新合同 |
| POST | `/api/approvals/{id}/reject` | 驳回 → 回到洽谈 |
| POST | `/api/demo` | 生成 6 份演示合同并跑一轮扫描 |
| POST | `/api/reset` | 清空演示数据 |

## 八、实测数据

| 指标 | 实测值 |
|---|---|
| 演示合同 | 6 份（7 天 / 30 天 / 60 天 / 90 天外 / 已过期 / 已续签） |
| 90 天内到期 | 2 份 |
| 首轮扫描新提醒 | 4 条（档位从 NONE 升级） |
| 续签率 | 33.3%（1 已续签 / 1 到期 / 1 终止） |
| 平均跟进轮次 | 0.7 轮/合同 |
| 单测数量 | 18，全部通过（2.01 s） |
| 启动耗时 | 8.744 s |

## 九、与原版/理想方案的差距

- 提醒只发到本地（模拟邮件/企微），没有真正对接 SMTP 与企业微信机器人；
- 到期日按天计算，没有处理"节假日顺延""自动续约条款优先"；
- 续签条款只记录一段文字，没有做条款级结构化与审批金额分级；
- 没有实现"续签后自动接回 contract-drafting 起草新合同"的跨项目编排；
- 甘特日历只支持 90 天视窗，没有做月历视图与导出；
- 客户意向是人工登记，没有接 CRM 的商机阶段。

## 十、许可

MIT
