# JudgeX 题目统计与 Redis 缓存设计方案

## 1. 目标

本方案包含两个独立但相关的改造：

1. 新增 MySQL `problem_stats` 预聚合表，避免每次查询题库列表时聚合整张
   `submissions` 表。
2. 新增 Redis Cache-Aside：
   - 缓存题库列表响应快照，TTL 3～10 秒，允许统计短暂延迟。
   - 缓存内部判题包，TTL 10～60 分钟，管理端修改后主动失效。

核心原则：

- MySQL 是任务、提交、判题结果和统计的唯一事实来源。
- Redis 只保存可重建数据，任何 Redis 故障都必须回退 MySQL。
- 提交统计不能依赖 RocketMQ；发件箱可能被关闭，因此统计要在 MySQL 事务内维护。
- 缓存失效失败不能影响管理端写事务，只能造成不超过 TTL 的陈旧数据。
- 不缓存用户源码、认证信息、判题结果和实时任务状态。

## 2. 当前代码基线

- `ProblemMapper.summarySelect` 当前通过
  `LEFT JOIN submissions`、`COUNT` 和 `SUM` 实时计算提交数、AC 数和通过率。
- `JudgeEngine` 每次判题都直接调用 `ProblemMapper.judgeCases(problemId)`。
- `AdminController` 的题目新增、修改、删除、替换测试用例目前没有统一事务边界。
- `replaceCases` 和 `delete` 都是多条 SQL，必须放在事务中。
- 当前工作区已有未提交的 V3 fencing 改造。实现本方案时：
  - 不得修改 V1、V2、V3。
  - 新增 `V4__problem_stats.sql`。
  - 保留工作区已有改动，不要执行 reset/checkout 丢弃它们。

## 3. 总体结构

```text
题库列表请求
  -> ProblemCacheService
     -> Redis: jx:problem:list:public|admin
     -> miss: MySQL problems LEFT JOIN problem_stats
     -> 回填 Redis，TTL + 随机抖动

管理员修改题目或测试用例
  -> ProblemAdminService @Transactional
     -> 修改 problems/test_cases/problem_stats
     -> afterCommit 删除 list 与 package 缓存

Worker 判题
  -> ProblemCacheService.judgeCases(problemId)
     -> Redis: jx:problem:pkg:{problemId}
     -> miss: MySQL problems JOIN test_cases
     -> 回填 Redis

提交创建
  -> 同一 MySQL 事务:
     INSERT submissions
     UPSERT problem_stats.submissions + 1
     INSERT judge_tasks

判题首次进入 AC 终态
  -> 同一 MySQL 事务:
     UPDATE submissions ... run_attempt fencing
     UPSERT problem_stats.accepted + 1
     INSERT outbox（MQ 开启时）
```

## 4. MySQL 数据模型

### 4.1 新增 Flyway V4

新增：

```text
backend/src/main/resources/db/migration/V4__problem_stats.sql
```

建议 SQL：

```sql
CREATE TABLE problem_stats (
    problem_id  BIGINT   NOT NULL,
    submissions BIGINT   NOT NULL DEFAULT 0,
    accepted    BIGINT   NOT NULL DEFAULT 0,
    updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                         ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (problem_id),
    CONSTRAINT fk_stats_problem
        FOREIGN KEY (problem_id) REFERENCES problems (id)
        ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

INSERT INTO problem_stats (problem_id, submissions, accepted)
SELECT p.id,
       COUNT(s.id),
       COALESCE(SUM(CASE WHEN s.verdict = 'AC' THEN 1 ELSE 0 END), 0)
FROM problems p
LEFT JOIN submissions s ON s.problem_id = p.id
GROUP BY p.id;
```

语义：

- `submissions`：该题累计提交记录数，包括 WA/TLE/CE/SYSTEM_ERROR。
- `accepted`：终态 verdict 恰好为 `AC` 的提交数。
- 迁移时从现有 `submissions` 一次性回填。
- 题目删除时统计行由外键级联删除。

### 4.2 统计更新规则

创建提交时增加 `submissions`：

- 位置：`SubmissionService.create`
- 时机：`submissions.insert(...)` 成功后、同一事务提交前。
- 幂等重放在插入前已经返回，不得重复增加。

```xml
<insert id="incrementSubmissions">
    INSERT INTO problem_stats (problem_id, submissions, accepted)
    VALUES (#{problemId}, 1, 0)
    ON DUPLICATE KEY UPDATE
        submissions = submissions + 1,
        updated_at = CURRENT_TIMESTAMP
</insert>
```

首次进入 AC 时增加 `accepted`：

- 位置：`ResultService.finishAndPublish`
- 时机：`submissions.finish(...)` 返回 1 后、outbox 写入前。
- 只有 `"AC".equals(verdict)` 才增加。
- `finish` 返回 0 代表旧 attempt 或已终态，不得增加。
- outbox 写失败导致事务回滚时，`accepted` 增加也必须一起回滚。

```xml
<insert id="incrementAccepted">
    INSERT INTO problem_stats (problem_id, submissions, accepted)
    VALUES (#{problemId}, 0, 1)
    ON DUPLICATE KEY UPDATE
        accepted = accepted + 1,
        updated_at = CURRENT_TIMESTAMP
</insert>
```

可增加 `ensure(problemId)`，用于管理员创建题目时初始化零值行：

```xml
<insert id="ensure">
    INSERT IGNORE INTO problem_stats (problem_id, submissions, accepted)
    VALUES (#{problemId}, 0, 0)
</insert>
```

即使没有统计行，题库列表也必须通过 `COALESCE` 显示 0，不能隐藏题目。

## 5. Mapper 改造

### 5.1 新增 `ProblemStatsMapper`

建议新增：

```text
backend/src/main/java/com/judgex/repo/ProblemStatsMapper.java
backend/src/main/resources/mapper/ProblemStatsMapper.xml
```

接口至少包含：

```java
@Mapper
public interface ProblemStatsMapper {
    int ensure(@Param("problemId") long problemId);
    int incrementSubmissions(@Param("problemId") long problemId);
    int incrementAccepted(@Param("problemId") long problemId);
}
```

### 5.2 修改题库摘要 SQL

`ProblemMapper.xml` 的 `summarySelect` 改为：

```xml
SELECT p.id, p.slug, p.title, p.difficulty, p.tags,
       p.time_limit_ms, p.memory_limit_mb, p.published,
       p.judge_mode, p.signature,
       COALESCE(ps.submissions, 0) AS submissions,
       COALESCE(ps.accepted, 0) AS accepted,
       CASE
           WHEN COALESCE(ps.submissions, 0) = 0 THEN 0.0
           ELSE ROUND(
               COALESCE(ps.accepted, 0) * 1000.0
               / ps.submissions
           ) / 10.0
       END AS accept_rate
FROM problems p
LEFT JOIN problem_stats ps ON ps.problem_id = p.id
```

删除原来的 `LEFT JOIN submissions` 和 `summaryGroupBy`。

改造后：

- 列表查询只扫描 `problems` 和主键关联的 `problem_stats`。
- 不再对整个 `submissions` 表按题目聚合。
- `selectById`、`selectBySlug`、`summaries` 保持原有返回字段。

## 6. Redis Key 与 TTL

统一使用现有 `judgex.redis.key-prefix`，默认 `jx:`。

| 数据 | Key | 建议 TTL | 失效策略 |
| --- | --- | --- | --- |
| 公开题库列表 | `jx:problem:list:public` | 5 秒 + 0～1 秒抖动 | 管理员变更后删除；统计变化靠 TTL |
| 管理员题库列表 | `jx:problem:list:admin` | 5 秒 + 0～1 秒抖动 | 管理员变更后删除 |
| 内部判题包 | `jx:problem:pkg:{problemId}` | 60 分钟 + 0～5 分钟抖动 | 题目或测试用例变更后删除 |

公开列表和后台列表必须使用不同 Key，因为管理员可以看到未发布题目。

提交数和通过率变化时不主动删除列表 Key。列表最多陈旧 5～6 秒，避免每次提交都让缓存失效。

## 7. 配置

在 `JudgexProps` 中增加嵌套配置：

```java
public record Cache(
        long problemListTtlMs,
        long problemListJitterMs,
        long judgePackageTtlMs,
        long judgePackageJitterMs
) {
}
```

增加到顶层 `JudgexProps`：

```java
Cache cache
```

`application.yml` 增加：

```yaml
judgex:
  cache:
    problem-list-ttl-ms: ${JUDGEX_PROBLEM_LIST_TTL_MS:5000}
    problem-list-jitter-ms: ${JUDGEX_PROBLEM_LIST_JITTER_MS:1000}
    judge-package-ttl-ms: ${JUDGEX_JUDGE_PACKAGE_TTL_MS:3600000}
    judge-package-jitter-ms: ${JUDGEX_JUDGE_PACKAGE_JITTER_MS:300000}
```

更新所有直接构造 `JudgexProps` 的测试。

缓存服务构造时校验：

- TTL 至少 1 秒。
- jitter 不得为负数。
- 无效配置记录 WARN 并回退默认值。

## 8. 新增 `ProblemCacheService`

建议文件：

```text
backend/src/main/java/com/judgex/redis/ProblemCacheService.java
```

职责：

- 题库列表 Cache-Aside。
- 内部判题包 Cache-Aside。
- JSON 序列化/反序列化。
- TTL 随机抖动。
- 同 Key single-flight，防止击穿。
- Redis 故障时回退 MySQL。
- 管理端变更后的 Key 删除。

建议公开方法：

```java
List<Dto.ProblemSummary> problemList(
        boolean includeUnpublished,
        Supplier<List<Dto.ProblemSummary>> dbLoader);

List<ProblemMapper.JudgeCase> judgeCases(
        long problemId,
        Supplier<List<ProblemMapper.JudgeCase>> dbLoader);

void invalidateProblem(long problemId);

void invalidateLists();
```

### 8.1 列表缓存流程

```text
key = includeUnpublished ? admin : public
if redis disabled/down:
    return dbLoader.get()

try GET key
if JSON parse ok:
    return cached list
if parse failed:
    DEL key

进入该 key 的 single-flight
  recheck Redis
  load MySQL
  SETEX key (ttl + jitter) json
  publish result to waiters
```

不要对每个请求执行 `DEL`。管理端主动失效和 TTL 已经足够。

### 8.2 判题包缓存流程

```text
key = jx:problem:pkg:{problemId}
if redis disabled/down:
    return dbLoader.get()

GET + JSON parse
miss:
  single-flight
  dbLoader.get()  // 当前为 problems.judgeCases(problemId)
  SETEX key
  return
```

空测试用例列表也可以缓存，因为管理端修改后会主动失效。若担心未完成配置长期缓存空值，可对空列表使用更短的 30～60 秒 TTL。

### 8.3 Single-flight

每个 JVM 内使用：

```java
ConcurrentHashMap<String, CompletableFuture<List<T>>>
```

要求：

- 只有第一个请求执行 MySQL 查询。
- 等待者使用同一个 Future 的结果。
- Future 完成或异常后从 Map 删除。
- 不允许 Future 永久留在 Map 中。
- Redis 不可用时直接执行 DB loader，不要让等待线程永久阻塞。

多实例之间不要求全局 single-flight。每个实例最多重建一次可以接受，避免引入额外的分布式锁和续期问题。

### 8.4 JSON 与失败策略

- 使用现有 `ObjectMapper` 和 `StringRedisTemplate`。
- 列表使用 `TypeReference<List<Dto.ProblemSummary>>`。
- 判题包使用 `TypeReference<List<ProblemMapper.JudgeCase>>`。
- Redis 读、写、删除、序列化异常都记录 WARN/DEBUG 后回退 DB。
- 缓存失败绝不能改变接口成功状态。
- 不要缓存源码、编译输出、提交详情和认证数据。

### 8.5 随机 TTL

```java
long ttl = baseTtlMs + ThreadLocalRandom.current().nextLong(jitterMs + 1);
```

目的：

- 避免同类 Key 同时过期。
- 降低 Redis 中大量 Key 同一时刻重建造成的雪崩。

## 9. 接入题库列表

`ProblemController.list` 改为：

```java
return cache.problemList(
        user.isAdmin(),
        () -> problems.summaries(user.isAdmin()));
```

公开列表和后台列表缓存分开。

不缓存以下详情接口：

- `GET /api/problems/{id}`
- `GET /api/problems/slug/{slug}`

原因：

- 当前需求优先缓存高频列表和 Worker 判题包。
- 详情包含权限差异化可见测试用例，缓存收益与安全成本暂不匹配。

## 10. 接入判题包

`JudgeEngine` 保留 `ProblemMapper`，但把：

```java
problems.judgeCases(row.problemId())
```

改为：

```java
cache.judgeCases(
        row.problemId(),
        () -> problems.judgeCases(row.problemId()));
```

判题包包含隐藏测试用例，因此：

- 只能在后端内部使用。
- 不允许新增公开调试接口读取判题包 Redis Key。
- 日志中不得打印完整判题包。

## 11. 管理端事务与主动失效

当前 `AdminController` 直接调用 Mapper，多语句操作缺少事务。

新增：

```text
backend/src/main/java/com/judgex/service/ProblemAdminService.java
```

方法：

```java
@Transactional
public long create(Dto.ProblemUpsertRequest req);

@Transactional
public void update(long id, Dto.ProblemUpsertRequest req);

@Transactional
public void delete(long id);

@Transactional
public void replaceCases(long id, List<Dto.TestCaseUpsertRequest> cases);

@Transactional
public void addCase(long id, Dto.TestCaseUpsertRequest c);
```

要求：

- `create`：插入题目并 `problemStats.ensure(id)`。
- `update`：更新题目，使列表和判题包失效。
- `delete`：删除测试用例、提交、题目，依赖级联清理统计。
- `replaceCases`：删除旧用例和插入新用例在同一事务。
- `addCase`：插入用例后使判题包失效。
- 所有缓存删除使用 afterCommit。
- 事务回滚时不得删除缓存，因为此时数据库仍是旧值。

afterCommit 实现：

```java
if (TransactionSynchronizationManager.isSynchronizationActive()) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                invalidateCacheSafely(problemId);
            }
        });
} else {
    invalidateCacheSafely(problemId);
}
```

`invalidateCacheSafely`：

- 删除 `problem:list:public`
- 删除 `problem:list:admin`
- 删除 `problem:pkg:{id}`
- 删除失败只记录日志，不回滚管理端事务
- 最长陈旧时间由 TTL 保底

将 `AdminController` 的题目写操作改为调用 `ProblemAdminService`。详情读取可继续使用 Mapper。

## 12. 统计更新接入

### 12.1 `SubmissionService`

增加 `ProblemStatsMapper stats` 构造依赖。

在：

```java
long id = submissions.insert(...);
```

之后增加：

```java
stats.incrementSubmissions(problem.id());
```

位置必须在 `tasks.enqueue(id)` 前。只要任一步失败，整个事务回滚。

幂等重放路径已经提前 return，因此不会重复增加。

### 12.2 `ResultService`

增加 `ProblemStatsMapper stats` 构造依赖。

在终态写入成功：

```java
if (written == 0) return false;
```

之后、outbox 写入前增加：

```java
if ("AC".equals(verdict)) {
    stats.incrementAccepted(row.problemId());
}
```

这保证：

- 旧 attempt 不会加 AC。
- 重复终态不会加 AC。
- 非 AC 不加 AC。
- outbox 失败回滚时 AC 统计同步回滚。

## 13. 测试设计

### 13.1 单元测试

新增或修改：

```text
SubmissionServiceTest
ResultServiceTest
ProblemCacheServiceTest
ProblemAdminServiceTest
```

覆盖：

1. 新提交插入后调用 `incrementSubmissions` 一次。
2. 幂等重放不插入、不入队、不增加统计。
3. `finish` 成功且 verdict=AC 时调用 `incrementAccepted` 一次。
4. `finish` 返回 0 时不增加 accepted。
5. WA/TLE/CE/SYSTEM_ERROR 不增加 accepted。
6. 题库公开缓存和管理员缓存使用不同 Key。
7. 列表缓存命中时不调用 DB loader。
8. 判题包缓存命中时不调用 DB loader。
9. Redis GET 异常时回退 DB loader。
10. 非法 JSON 时删除 Key 并回退 DB。
11. 管理端事务回滚时不删除缓存。
12. 管理端事务提交后删除列表和判题包缓存。
13. 并发同一 Key 的缓存重建只执行一次 DB loader。

### 13.2 真实 MySQL 集成测试

扩展现有 `TaskClaimMySqlIT` 或新增 `ProblemStatsMySqlIT`。

完整迁移顺序：

```text
V1__init.sql
V2__function_mode.sql
V3__judge_attempt_fencing.sql
V4__problem_stats.sql
```

覆盖：

1. V4 能从已有 submissions 正确回填 submissions/accepted。
2. 创建提交使 `problem_stats.submissions + 1`。
3. 同一幂等键重放不增加。
4. AC 终态使 accepted +1。
5. 重复 finish 不增加 accepted。
6. 非 AC 不增加 accepted。
7. `summaries` 的 submissions/accepted/acceptRate 与统计表一致。
8. 没有 submissions 的题目返回 0 和 0.0。
9. 删除题目后 problem_stats 级联删除。

### 13.3 Redis 测试

如果测试环境有 Redis，增加独立集成测试：

1. 首次请求 miss，DB loader 调用 1 次。
2. 第二次请求 hit，DB loader 不再调用。
3. TTL 到期后重新加载。
4. 管理端变更后 Key 被删除。
5. Redis 关闭时接口照常返回 DB 结果。

没有 Redis 时，单元测试使用 mock `RedisGate` 和 `StringRedisTemplate`；不要把 Redis 设成默认单元测试硬依赖。

## 14. 验收标准

功能：

- 题库列表内容和原接口一致。
- 提交后最多 5～6 秒看到新统计。
- 管理端修改题目后，列表与判题包立即失效。
- 测试用例替换后，下一次判题读取新测试用例。
- Redis 关闭时题库列表和判题功能均正常。

数据一致性：

- `problem_stats` 与 `submissions` 在事务内同步更新。
- 重试和旧 Worker 不产生重复统计。
- V4 回填结果与迁移前 SQL 实时聚合结果一致。

验收命令：

```powershell
mvn -q test
mvn -q -Dtest=TaskClaimMySqlIT test
mvn -q -DskipTests package
```

数据库验证：

```sql
SELECT p.id, p.slug, ps.submissions, ps.accepted
FROM problems p
LEFT JOIN problem_stats ps ON ps.problem_id = p.id
ORDER BY p.id;

SELECT s.problem_id,
       COUNT(*) AS submissions,
       SUM(s.verdict = 'AC') AS accepted
FROM submissions s
GROUP BY s.problem_id;
```

两组结果必须一致。

推荐使用 `EXPLAIN ANALYZE` 对比改造前后的题库列表 SQL，保存实际查询计划；没有实测数据时不要在 README 或简历写性能提升百分比。

## 15. 上线与回滚

上线前：

- 备份数据库。
- 确认当前最高 Flyway 版本是 V3。
- 部署后确认 Flyway 执行 V4。
- 验证统计回填。
- 清理旧开发环境中的测试缓存 Key。

Redis 不可用时：

- 不使用 Redis 作为任何统计真相。
- 题库列表直接查 MySQL。
- 判题直接查测试用例。

回滚：

- 应用可以回滚到旧代码。
- V4 表可暂时保留，不回滚迁移会更安全。
- 旧代码不依赖 problem_stats，因此可以兼容保留表。
- 不要直接删除生产统计表，除非确认后续不回滚到新版本。

## 16. 明确不做

- 不把任务队列搬到 Redis。
- 不用 Redis 做任务分布式锁。
- 不用 Redis 计数器承担提交统计真相。
- 不缓存用户源码、提交详情和认证数据。
- 不为判题包引入跨实例分布式锁。
- 不通过缓存主动影响判题终态或任务状态。

## 17. 推荐实现顺序

1. 新增 V4 和 `ProblemStatsMapper`。
2. 修改 `ProblemMapper` 摘要 SQL，移除 submissions 聚合。
3. 接入提交数、AC 数事务内更新。
4. 增加缓存配置与 `ProblemCacheService`。
5. 题库列表接入 Cache-Aside。
6. 判题包接入 Cache-Aside。
7. 新增 `ProblemAdminService`，补齐事务和 afterCommit 失效。
8. 更新现有测试并新增缓存、统计和迁移测试。
9. 运行完整测试和打包。
10. 更新 README、ARCHITECTURE 和面试稿，写清统计表与缓存边界。
