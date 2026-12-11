# JudgeX 架构说明

这份文档只讲**为什么这么写**，不复述代码。

---

## 1. 数据模型

10 张表（8 张核心表 + 事务发件箱与通知），SQL 全部写在 MyBatis 的 Mapper XML 里（没有 JPA——这个场景里查询形态固定，SQL 比 ORM 更好读也更好调）；表结构由 Flyway 的版本化脚本演进，启动时自动执行。

| 表 | 职责 | 关键约束 |
| --- | --- | --- |
| `users` | 账号、角色、PBKDF2 密码摘要 | `username` 唯一 |
| `problems` | 题面、时限、内存限制、难度、标签、发布状态 | `slug` 唯一 |
| `test_cases` | 测试点：输入、期望输出、分值、是否可见 | 索引 `(problem_id, ordinal)` |
| `submissions` | 一次提交：源码、语言、总判定、得分、耗时 | **唯一索引 `(user_id, idem_key)`** |
| `test_results` | 每个测试点的结果：判定、耗时、内存、实际输出 | 索引 `(submission_id, ordinal)` |
| `judge_tasks` | 判题任务：状态、持有者、租约、重试次数、最后一次错误 | 索引 `(status, id)` |
| `workers` | 节点心跳：最后心跳时间、并发上限、当前负载 | 主键 `worker_id` |
| `audit_log` | 管理端变更留痕 | — |

**为什么 `submissions` 和 `judge_tasks` 分开**：提交是"用户产生的事实"，任务"谁来跑、跑了几次"是调度内部状态。混在一张表里，一次重试就会污染用户的提交记录；分开之后，重试只动 `judge_tasks`，`submissions` 只在最终判定时写一次。

---

## 2. 状态机

```
                 enqueue                claim (CAS)
  PENDING ──────────────► QUEUED ──────────────────► ASSIGNED
                             ▲                          │
                             │  lease expired           │ start
                             │  (attempts < 3)          ▼
                             └──────────────────────  RUNNING
                                                        │
                        ┌───────────────────────────────┼──────────────────┐
                        ▼               ▼               ▼                  ▼
                   SUCCESS(AC)     WA/TLE/MLE/OLE    RE/CE        SYSTEM_ERROR
                        └───────────────┴───────────────┴──────────────────┘
                                   submission 终态，不再流转
```

- **状态流转用条件更新而不是读-改-写**：认领是 `UPDATE ... WHERE id = ? AND status = 'QUEUED'`，影响 0 行就说明被别人抢走了。每次认领同时把 `attempts + 1`，这个新值就是本次运行的 fencing token。
- **`SUCCESS` 与 `AC` 的区别**：`SUCCESS` 是"任务跑完了"，`AC` 是"全部用例通过"。任务成功但答案错误，提交判定是 `WA`。
- 终态不可逆：一旦 `submissions.status` 落终态，后续任何事件都只做幂等忽略。

判定含义：`AC` 通过 · `WA` 答案错 · `TLE` 超时 · `MLE` 超内存 · `OLE` 输出超限 · `RE` 运行错误 · `CE` 编译错误 · `SYSTEM_ERROR` 平台自身故障。

---

## 3. 调度：拉模式 + 租约

```
Worker 循环（事件驱动，2s 兜底）:
  1. 等信号：MQ 说"有活了"，或空闲 2s 超时——醒来就扫一遍队列
  2. 有空闲槽位 → 捞一条 QUEUED → CAS 认领
  3. 认领成功 → 提交到判题线程池，同时给这条任务定一个 30s 的"租约闹钟"
  4. 每 3s 上报心跳到 workers，顺带续租 45s
```

**为什么是拉不是推**：推模式下，调度器必须知道每个 Worker 的实时负载，一旦网络抖动就会"以为对方闲、其实对方满了"。拉模式下 Worker 自己知道有没有空槽，**负载信息天然准确**，调度器只需要提供"谁能抢到"的原子性。

**MQ 只负责提醒，不负责分配**：新提交入队后发一条"有活了"的消息，但它只是一个闹钟——Worker 醒来还是要用 `UPDATE ... WHERE status='QUEUED'` 去抢。所以消息丢了只是晚一个兜底周期（2s），消息重复了只是多扫一遍空队列，broker 整个挂掉判题也照常跑，只是从"毫秒级唤醒"退化成"2 秒一次轮询"。

**租约闹钟会自己续期**：认领时发一条延时 30s 的消息（租约是 45s，所以闹钟一定先到）。闹钟回来时如果租约还活着，就按剩余时间再定一个更长的闹钟；只有租约真的过期了，才走回收流程。这样不依赖"扫描全表"也能在秒级发现死掉的 Worker。

**认领为什么用 CAS 而不是 `SELECT ... FOR UPDATE`**：CAS 只有一条 UPDATE，不需要长事务持锁；抢不到就是 0 行，语义天然幂等。多实例部署时也不需要额外的分布式锁。

**租约为什么比心跳长**：心跳 3s、租约 45s，比例 15:1。这样即使网络抖 10 秒、GC 停顿几秒，也不会误判 Worker 死亡——**误杀比晚杀代价大得多**（误杀会重复执行，晚杀只是晚几秒出结果）。

看门狗降级成 60s 一次的"安全扫描"：正常情况下过期的租约早被闹钟回收掉了，它扫到东西说明闹钟丢了，日志里会打一条 warn 提醒。回收时 `attempts < 3` 就重新入队（并补一条"有活了"的消息），否则 `deadLetter` 成 `SYSTEM_ERROR`。上限 3 次是为了让"必然失败"的任务尽快收敛，而不是在队列里无限循环。

**旧 attempt 不能写新结果**：提交表的 `run_attempt`、用例写入、任务完成和死信都携带认领轮次。任务回收后新 Worker 拿到更大的 `attempts`，旧 Worker 即使只是网络分区、实际仍在运行，其后续写入也会影响 0 行。

---

## 4. 判题执行

```
取源码 → 校验大小/语言 → 建临时目录 → 写文件
   → 编译（Java/Python 编译期检查；C++ 调 g++）
   → 失败则 CE，直接结束
   → 逐用例：
        起子进程（stdin 喂输入）
        双线程读 stdout / stderr，超 64KB 截断
        waitFor(timeLimit + 启动宽限) → 超时强杀（保险丝，不作判定依据）
        比对输出（忽略行尾空白）
        写 test_results（重复执行由终态守卫拦在前面）
        推 SSE `case` 事件
   → 汇总：全过 AC，否则取第一个失败用例的判定；得分为通过用例分值之和
   → 清理临时目录
```

**函数题多一层包装**：`judge_mode = 'FUNCTION'` 的题目在写文件前先被 `FunctionHarness` 包成完整程序——把 `problems.signature` 解析成返回类型、方法名、参数表，再套进 `resources/harness/Main.java`（Java）或 `main.py`（Python）的外壳：读一行参数、按类型转换、调用方法、把返回值按统一格式打印。类型限定在 `int` / `long` / `String` / `boolean` 与它们的数组，签名不支持时判 `SYSTEM_ERROR` 而不是把外壳的编译错误甩给用户。判题内核（进程、沙箱、时限、比对）完全不变。

**编译与运行分开计时**：编译时间不计入单用例时限，否则 Java 这种要起 JVM 的语言会被系统性歧视。

**时限只算程序自己的运行时间**：每个用例执行前从 `problems.time_limit_ms` / `memory_limit_mb` 取数。容器模式用只读挂载的 `clock.sh` 在程序起止各写一次 `date +%s%N`，宿主从 `/work`（bind mount）读这两个时间戳算出 `runMs`；`local` 模式进程直连，`runMs` 就是墙钟。TLE 判定为 `runMs > time_limit_ms + 100 ms`（抖动容差），写进 `test_results.time_ms` / `submissions.total_time_ms` 的也是 `runMs`。外层 `waitFor(time_limit_ms + 启动宽限)` 只是**保险丝**（docker 默认 3000 ms、local 500 ms，见 `judgex.sandbox.startup-allowance-ms` / `local-startup-allowance-ms`）：被它掐断（拿不到结束时间戳）仍判 TLE，展示为时限本身；容器启动那 0.6～1.2 s 不再进入判定与计时。编译同理：30 s + 3000 ms 宽限，展示用编译进程自身耗时。`MLE` 由运行时自己报的 OOM（`OutOfMemoryError`、`JavaScript heap out of memory` 等）识别——`local` 模式拿不到准确的内存峰值，就只报确定的事。

**重放不会覆盖已出的结果**：开始判题与写入判定都是条件更新（`WHERE id = ? AND status <> 'DONE'`）。回收租约、重复投递、人工重跑带来的迟到结果影响 0 行，直接被丢弃：用户已经看到的判定不会被第二次执行改掉，测试点也不会追加成两份。

**逐用例推送**：`ProgressHub` 为每个 submission 维护一组 `SseEmitter`。判题线程 push 事件时，**先存一份事件快照**，新连进来的客户端立刻收到 `snapshot` 再收增量——避免"打开页面时前面几个用例已经跑完，界面永远缺一块"。

**源码只给作者看**：`GET /api/submissions/{id}` 与它的 `/events` 除了要求登录，还校验提交的 `user_id` 是否等于调用者（管理员除外），否则 403。id 是自增的，能猜到编号不代表有权看别人的代码。

---

## 5. 沙箱：七层里真正落地了几层

威胁模型与对策（两档都已实测，数据见 [`SANDBOX-TESTS.md`](SANDBOX-TESTS.md)）：

| 威胁 | `local` 模式 | `docker` 模式 |
| --- | --- | --- |
| 死循环 / 睡死 | `waitFor(timeout)` + 杀整个进程树（执行期间采样 `descendants()`） | 每次执行一个容器名，超时 `docker kill -s KILL` 杀容器本身（保险丝 = 时限 + 3 s；被掐断的真 TLE 记为时限 2000 ms） |
| 内存炸弹 | Java/Node 的堆上限取自题目配置；Python/C++ 无法在 Windows 上限制 | `--memory` + `--memory-swap`，Python 撑爆被 OOM kill，退出码 137 判 `MLE` |
| fork bomb | 无法在 Windows 上限制（Linux 可 `ulimit -u`） | `--pids-limit 64`，实测 fork 失败 |
| 读宿主文件 | 工作目录隔离，但**不阻止**读绝对路径 | 只读根 + 仅挂载工作目录，实测读 `win.ini` 报 `FileNotFoundError` |
| 写宿主文件 | 只写自己的临时目录 | `--read-only`，实测写 `/` 报 `Read-only file system`；`/tmp` 是 tmpfs |
| 联网 | **不阻止** | `--network none`，实测连本机 3306 被拒 |
| 提权 / 逃逸 | 不阻止（同用户态） | 容器内非 root（`--user 65534:65534`）+ `--cap-drop ALL` + `no-new-privileges:true`；挂载、命名空间、模块加载类调用被 seccomp 拒绝 |
| 容器内提权 / 危险系统调用 | 不阻止 | seccomp 拒绝清单 19 条（`mount`/`unshare`/`setns`/`clone` 的 8 个命名空间标志/`clone3`/`ptrace`/`keyctl`/`bpf`/`perf_event_open`/`io_uring_*` 等）。实测 `unshare(CLONE_NEWUSER)`、`mount`、`ptrace(ATTACH)`、`keyctl(GET_KEYRING_ID)`、`clone(CLONE_NEWUSER)` 全部返回 `EPERM(1)`；`clone3` 返 `ENOSYS(38)` 让 glibc 回落，`pthread`/fork 不受影响 |
| 输出洪水 | 读取线程 64KB 截断，标记 `OLE` | 同左（管道在宿主侧截断），实测 360～504 ms 判 `OLE` |

**这是一份诚实的边界表**：`local` 模式适合"自己的学生写自己的作业"，不适合公网；`docker` 模式把文件系统、网络、内存、pid 四块补齐了，容器内以非 root 运行并套 seccomp 拒绝清单，"容器内 root + 无 seccomp"这一层已经补上。仍缺 userns-remap、镜像 digest 固定、`/work` 配额与 blkio 限制，清单见本章末尾「残余风险」。

表里的每一行都有实测对应：`local` 模式下提交的代码读到了 `C:\Windows\win.ini`、连上了本机 3306；同样的代码在 `docker` 模式下分别报 `FileNotFoundError` 与连接失败。完整数据（7 种判定、边界值、隔离性反向测试、容器模式 16 个用例、并发与清理）见 [`SANDBOX-TESTS.md`](SANDBOX-TESTS.md)。

容器模式落地时踩到的四个坑也记录在案：`SandboxRouter` 没有转发 `container()`，导致容器里执行宿主机绝对路径（所有提交 CE）；超时只杀 `docker run` 客户端、容器与管道还活着，一个 `while(true)` 能把提交永久挂在 RUNNING；输出超限被判成 TLE 而不是 OLE；容器 OOM（退出码 137）被判成 RE。

代码里的取舍：**先做"一定会发生"的防护（超时、内存、输出），再做"可能发生"的防护（文件、网络、提权）**。前者不做，平台五分钟就被一个 `while(true)` 打死；后者不做，是安全债，要在部署前还。

### 残余风险（2026-11-18 加固后）

非 root + seccomp 补上了"容器内提权"这一层，但没有把容器变成强隔离。按上线影响排序：

1. **内核共享**：所有容器共享 Docker Desktop 的 WSL2 内核（6.18.58.1-microsoft-standard-WSL2），内核 0day 仍可逃逸；没有 Kata/gVisor 这类强隔离运行时。
2. **无 userns-remap**：容器没有独立用户命名空间映射，daemon 也未启用 userns-remap；宿主机上的 uid 映射仍是默认的。
3. **镜像风险**：`judgex-runner:latest`（本地 `sha256:d407152bfc01`，2026-11-12 构建，约 772 MB）基础镜像未固定 digest，未做 CVE 扫描与最小化，含完整 JDK/Node/Python 工具链。
4. **工作目录无配额**：`/work` 是宿主 bind mount，单文件被 `ulimit fsize=64MB` 限制，但总磁盘与 inode 没有配额；宿主上该目录是 0777，本机其他进程可读写。
5. **seccomp 是拒绝清单而非白名单**：默认放行，`execve`、`fork`、`memfd_create`、`socketpair`、`chmod` 等仍然可用，AF_UNIX 与共享内存替代路径未封。
6. **资源限制不完整**：没有 blkio 与总磁盘配额；CPU/内存/pids/单文件已限。
7. **`/proc` 与 daemon**：容器内仍可读自身 `/proc`；Docker daemon 未挂 `docker.sock` 给容器，但 daemon 本身以高权限运行在宿主，属平台风险。
8. **工作目录生命周期**：异常崩溃可能残留 `sub-<id>-<attempt>-<uuid>` 目录（本轮验证未出现，正常结束会删除）。
9. **保险丝比时限宽**：真 TLE 用例最多多等 3 s/用例（`while True` 5 个用例从 12 s 变 26 s）；换来的是不再把容器启动算进判定。时钟脚本物化失败时退回墙钟判定，会重新出现启动计入时限的抖动（日志有 `could not prepare the sandbox clock script`）。
10. **性能复测受环境限制**：本轮宿主有游戏占 486% CPU 且内存吃紧，未取得安静状态样本；加固本身开销 ≈0，容器启动 0.6～1.2 s 是环境开销，已不计入判定。

---

## 6. 幂等：三个不同的"重复"

| 重复来源 | 防护 | 失败后的表现 |
| --- | --- | --- |
| 用户连点两次提交 | `Idempotency-Key` 头 + `(user_id, idem_key)` 唯一索引 | 第二次返回第一次的记录，不重复判题 |
| 调度器重复派发 | `UPDATE ... WHERE status='QUEUED'`，成功后 `attempts + 1` | 只有一个 Worker 抢到 |
| Worker 超时被回收后原任务又跑完 | `run_attempt = attempts` fencing + `(submission_id, ordinal)` 唯一索引 | 旧轮次的用例和终态写入影响 0 行 |

---

## 7. 可观测性

- **traceId**：`TraceFilter` 给每个请求生成/透传 `X-Trace-Id`，写进 MDC，日志前缀直接可见；响应头带回，前端报错时能对上。
- **队列深度**：`MetricsService` 每 5s 采样一次 `QUEUED/RUNNING` 数量，Dashboard 画最近 2 分钟的曲线——**排队的形状比排队的数字有用**：尖峰说明突发流量，持续高位说明容量不足。
- **Worker 心跳**：`workers.last_heartbeat`，Dashboard 显示"在线节点 / 并发容量 / 当前占用"。
- **判题耗时 P50**：端到端（提交 → 出结果），不是单用例耗时——用户感知的是前者。

---

## 8. 并发与限流

- 单用户同时最多 1 个活跃提交（`limits.max-active-per-user`），防止一个人刷满队列。
- 每分钟 20 次提交（`limits.submit-rate-per-minute`），**Redis 令牌桶**（Lua 原子执行）；Redis 不可用时回退进程内滑动窗口。
- Worker 并发 4（`JUDGEX_WORKER_CONCURRENCY`），等于同时最多 4 个沙箱进程。

**为什么限并发而不是限 QPS**：这个系统的瓶颈是"CPU 秒"，不是"请求数"。100 个 1ms 的请求不构成压力，4 个 2s 的判题就把机器吃满了。限流应该贴着资源走。

提交创建还会先对当前用户行执行 `SELECT ... FOR UPDATE`。这样"查幂等键、查活跃提交数、插入提交"在同一用户的并发请求之间串行，避免两个请求都看到旧状态后同时插入。

**为什么令牌桶而不是固定窗口**：固定窗口在边界处会放过 2 倍流量（59s 与 61s 各放满一次）。令牌桶按 `perMinute/60` 匀速补充，桶容量设成每分钟上限，突发最多一次满桶，之后必须等补充。

---

## 9. Redis：三个落点与降级策略

| 落点 | 结构 | 为什么用它 | Redis 不可用时 |
| --- | --- | --- | --- |
| 提交限流 | Hash `jx:rl:submit:{userId}` + Lua | "读令牌 → 补令牌 → 写回"必须原子，Lua 一次 RTT 完成；多实例天然共享配额 | 进程内 60s 滑窗（单机语义一致） |
| Worker 存活 | String `jx:worker:{id}` + TTL 10s | `SET EX` 把"存活"变成过期语义，不用写清理任务；每 3s 覆盖 | 回退 `workers.last_heartbeat` 时间戳 |
| 排行榜 | ZSET `jx:lb` + Hash `jx:lb:meta` | 排名与 Top-N 是 ZSET 原生能力，SQL 要窗口函数 + 全表排序 | 返回空列表，页面显示空态 |

**分数公式**：`score = 通过题数 * 1_000_000 + max(0, 999_999 - 总耗时ms)`。ZSET 只能按一个 score 排序，把"通过数优先、其次比谁快"编码进一个整数，就不用在应用层做二级排序。

**三条纪律**：

1. Redis 里只放**可重建的派生状态**。限流桶丢了只是少限一会儿；心跳丢了 3s 后补上；排行榜丢了在下一次 AC 时用 `bestAccepted`（每人每题取最快 AC）重算。
2. **Redis 不在写路径上**。任务状态、判题结果只写数据库；Redis 写失败不允许影响判题，`JudgeEngine` 里刷新排行榜是 `try/catch` 包住的旁路。
3. **统一降级窗口**。`RedisGate` 探测失败后 5s 内直接走兜底，避免每个请求都吃一次 800ms 连接超时。

**没做的事**：没有用 Redis 当队列——`judge_tasks` 的 CAS 认领已经能保证多 Worker 互斥，队列搬走只会把"一个真相"拆成两个。

### 9.1 题库统计与读缓存（2026-11-30）

题库列表原来每次请求都 `LEFT JOIN submissions` 现算 `COUNT` 与 `SUM(CASE ...)`，题量一大就是全表聚合；Redis 里也没有任何题库数据（只有限流、存活、排行榜）。现在补了两块，但边界很清楚：**MySQL 是唯一真相，Redis 只是可重建的抄本**。

**统计表**：`problem_stats(problem_id PK, submissions, accepted, updated_at)`，外键 `ON DELETE CASCADE`。计数只走两条路径，且都在原有事务里：

- 创建提交：`submissions.insert` 之后、`tasks.enqueue` 之前 `incrementSubmissions(problemId)`。幂等重放在更早的地方就 `return` 了，走不到这一步。
- 落终态：`ResultService.finishAndPublish` 里 `finish` 影响 1 行之后，若 `verdict = AC` 再 `incrementAccepted`。`finish` 影响 0 行（重复终态、迟到结果）直接返回 0，不碰统计；发件箱写失败抛异常，整个事务连同 AC 计数一起回滚。
- 统计行缺失用 `INSERT IGNORE` 的 `ensure` 补零行，读的时候再用 `COALESCE(ps.submissions,0)`，所以"题存在但没人交过"显示 0 而不是消失。
- V4 迁移用 `INSERT ... SELECT ... GROUP BY p.id` 从历史 `submissions` 一次性回填，回填结果与实时聚合逐项对得上（`ProblemStatsMySqlIT` 校验）。

**读缓存**：`ProblemCacheService` 两个 key 空间——`jx:problem:list:public|admin`（5s + 0～1s 抖动）和 `jx:problem:pkg:{id}`（60min + 0～5min 抖动）。三条约束：

1. **单飞**：同一个 key 同时只允许一个请求回源，其余请求等它的结果（`ConcurrentHashMap<String, CompletableFuture>`，2s 超时后退化为自己查库），避免缓存击穿时把数据库打穿。
2. **缓存不承载正确性**：Redis 不可用、反序列化失败、写超时，统统回退到数据库，并把坏 key 删掉；TTL 有 1 秒下限，抖动为负时回落到默认值。
3. **写后失效在 afterCommit**：`ProblemAdminService` 的建/改/删/换测试点都用 `TransactionSynchronization.afterCommit` 删 key——事务回滚就不删，提交后才让旧值失效；删缓存本身失败只记 WARN，绝不回滚写事务。

**为什么不给提交做失效**：提交只让计数变化，列表最多陈旧 5～6 秒就自然过期；为了一个 +1 去删整页缓存，反而会把读放大成写风暴。

---

## 10. 消息队列：三种用途，一条纪律

判题平台里 MQ 不该只有一个用途。这里用了三个 topic，语义完全不同：

| topic | 用途 | 能不能丢 | 靠什么兜底 |
| --- | --- | --- | --- |
| `judgex-result` | 判题结果通知（站内信、统计、审计） | **不能丢** | 事务性发件箱 + 消费端唯一索引 |
| `judgex-task` | "有活了"，把空闲 Worker 叫醒 | 能丢 | 2s 空闲轮询 |
| `judgex-lease` | 租约闹钟，30s 后回来看看任务还活着没 | 能丢 | 60s 安全扫描 |

一条纪律：**MQ 只提醒，不决策**。三种消息都不携带命令，只带一句"你该去看看了"，最后做什么由数据库的当前状态决定。这正是重复投递、乱序、丢消息都无害的原因——每条消息的处理都是"读当前状态，再做条件更新"。

### 10.1 结果通知：事务性发件箱

判题结果除了给提交者看，还要被下游消费（站内通知、统计、审计）。这里有个经典的"双写"问题：**写库和发消息不是一个事务**。

| 方案 | 故障时的表现 |
| --- | --- |
| 判完直接发消息 | 消息发了但事务回滚 → 下游收到幽灵结果；消息没发出去 → 结果永远没人知道 |
| 先写库，再发消息 | 写完库进程挂了 → 事件永久丢失，只能靠人肉对账 |
| **事务性发件箱** | 结果和事件同一个本地事务；投递是异步的、可重试的、可对账的 |

**实现**：

- `finish` 在 `@Transactional` 里做两件事：更新 `submissions`，`INSERT INTO outbox`（`event_key = verdict:{submissionId}`，唯一索引兜底幂等）。
- `OutboxRelay` 每 400ms 扫 `status='PENDING' AND next_attempt_at <= now`（最多 20 条），先 CAS 到 `SENDING` 并打 30s 租约——**relay 自己崩了，30s 后别人能接手**。
- 投递成功 → `SENT`；失败 → `attempts+1`，`next_attempt_at = now + min(30s, 1s << attempts)`；达到 6 次 → `DEAD`，等人工重放。
- 消费端 `judgex-notify` 写 `notifications`，`submission_id` 唯一索引让重复投递变成无害操作（at-least-once + 幂等 = 效果上的 exactly-once）。写库失败时返回 `RECONSUME_LATER`，由 broker 重投；只有**反序列化不了**的消息才记日志后丢弃——重投一百次也还是坏消息，不能让它堵住队列。

**验证过的故障场景**：停掉 broker → 提交 → 判题照常 AC、`pending=1`、`lastError="No route info of this topic"` → 重启 broker → 27s 后 `pending=0, sent+1`，通知生成。整个过程判题链路一次都没有等 MQ。

**边界**：relay 是单实例扫表，扫的是索引 `(status, next_attempt_at)`，单机几万条/天没压力；再大就该换 CDC（Debezium 读 binlog）或按 `id % N` 分片。`DEAD` 目前只有查询接口，没有自动重放——这是刻意的，死信必须有人看一眼。

### 10.2 派活与闹钟：可以丢的那两种

这两种消息走的是"尽力而为"的路子，和发件箱完全相反：

- **发送时机**：提交事务跑完（`afterCommit`）才发"有活了"。事务还没提交就喊人，Worker 醒来也捞不到东西。
- **发送方式**：单线程 daemon 执行器异步发，broker 连不上就只累加一个 `droppedPings` 计数、打一行 debug，**绝不阻塞提交请求**。用户点"提交"等的是数据库，不是 MQ。
- **消费方式**：派活消息的处理只有一句话——`wakeUp()`。一个信号量，最多攒一个许可，十条消息不会触发十次扫描。闹钟消息的处理是"查一下这条任务还在不在、租约到没到期"，到期才回收，没到期就重新定闹钟。

**为什么闹钟能替代扫表**：原来每 5s 扫一遍 `status='ASSIGNED' AND lease_expires_at < now`，任务多的时候是在白白扫索引。现在到期这件事由 broker 记着——消息在 broker 里等着，跟本进程死活无关，进程重启后闹钟照样回来。

**实测（本机 broker 全程关闭）**：提交到 AC 从 0.6s 退化到 2.5s（正好一个兜底周期）；手工造一条过期租约，60s 安全扫描在 8ms 内回收并重判成功；`POST /api/admin/judge/wake` 手动催一次，777ms 后出结果——证明唤醒信号本身是通的。**真实 broker 的毫秒级唤醒与延时投递没有在本机验证过**（这台机器没有 RocketMQ），代码路径与兜底路径共用同一套 `drain()` 与 `expire()`。

运维口子：`POST /api/admin/judge/wake` 不需要等 MQ，直接把调度线程叫醒一次，broker 维护期间也能靠它手动催单。

**补测（本机 RocketMQ 4.9.7，JDK 17）**：接上 broker 后，`pending` 归零、`SENT` 增加 1 且重试次数为 0，站内信落库。给派活消息加上发送时间戳后逐段量了几个点：producer 发送 3～4 毫秒、broker 到消费端 5～8 毫秒、叫醒到抢到任务 5～7 毫秒，**合计约 10 毫秒**；空闲 45 秒后（消费端一直挂在 broker 的长轮询上）第一条也是 5 毫秒，说明长轮询是消息到达即唤醒，不是等下一次拉取。此前说的"投递吃掉 0.7 秒"是我量错了：那 0.7 秒是 5 个用例各起一次进程的判题时间，消息延迟只占十几毫秒。冷启动另说：客户端首次建连约 8 秒，这期间派活消息会丢，由 2 秒兜底轮询接住（首次提交约 2.7 秒出结果）；现在消费端改成后台线程启动、producer 启动也不再阻塞调用方，主流程不会被它拖住。延时闹钟：把一条正在执行的任务强制改成"别的节点持有 + 租约已过期"，5 秒延时级别回来后 4 秒内完成回收、重新入队、重判成功（`attempts=2`），期间安全扫描被调到 600 秒且没有触发。

---

## 11. 如果要做大，下一步是什么

1. **队列外置**：`judge_tasks` 换成 Redis Stream / RabbitMQ，数据库只存结果。现在是"数据库当队列"，单机几千 QPS 没问题，但会跟业务查询抢连接池。
2. **容器池预热**：冷启动 200–800ms，占单次判题时间的 10–40%。预热池 + 复用能把这段抹掉，代价是常驻内存。
3. **多节点**：`JUDGEX_WORKER_ID` 已经预留；把租约表换成 Redis TTL，看门狗改成分布式扫描即可。
4. **测试点分片**：一个提交的 20 个用例拆到多台机器并行跑，取最慢的那个作为总耗时。
5. **重判**：题目测试点变更后，把历史提交重新入队——`judge_tasks` 加一个 `reason` 字段就够。
