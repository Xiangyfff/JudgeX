# 在本地复跑 JudgeX

脚本只请求 127.0.0.1。在仓库根目录运行，使用一套独立、可丢弃的 MySQL 8 实例和一个空库。需要 Java 17、Maven、Python 3、Node 22+、mysql 客户端和 redis-server。脚本会启动和停止自己的进程，模拟 Redis 中断和 Worker 退出。它不删除数据库。

## 准备

1. 为独立 MySQL 选择非 3306 的回环端口。在该实例创建名为 jx_bench 的空库，授予本机测试账号 lab 对该库的建表、迁移和读写权限。每次复跑可以另外创建名称符合 `jx_bench_[a-z0-9]+` 的空库，用 `JX_BENCH_DB` 指定。脚本拒绝使用已含表的库。
2. 确认本机 19361～19364 和 36393 端口空闲。前四个端口用于 API 和判题节点，最后一个用于本轮 Redis。使用隔离环境，脚本会提交固定 Python 样例并在 local 模式执行。
3. 在 PowerShell 中执行以下命令。将示例端口改成实际测试端口。若缺少项目依赖，先按主 README 完成构建。

```powershell
$env:JX_IT_PORT = '34329'
$env:JX_BENCH_PASS = Read-Host -MaskInput '临时库 lab 用户密码'
mvn -f backend/pom.xml -B package
node scripts/performance/benchmark.mjs
```

脚本生成临时登录口令、JWT 密钥和独立 Redis 前缀。工作目录和进程日志保留在 `tmp/bench-<UUID>/`。任何状态断言失败都会中止本轮。重新运行前使用新空库。若工作目录中已有其它数据，保留原有目录。

## 结果口径

- 题库查询每组预热 30 次，8 个并发客户端各执行 100 次，核对返回题数。
- 判题负载由三个用户各提交八次。单 Worker、双 Worker 各一轮，每个 Worker 一个槽位。每个用户等到上一题完成后才提交下一题。
- 计时使用 Node 的单调时钟。HTTP 从调用到响应体解析完成。排队从 POST 返回到首次查见 RUNNING。端到端从发出 POST 到首次查见 DONE。详情请求之间等待 50 ms，短任务可能漏采，脚本会核对采样数。
- Worker 忙碌比例按观测到的 RUNNING 区间总时长除以该轮耗时估计。该值受轮询误差影响，不能代表 CPU 使用率。
- 测试还核对幂等重放、排队改题、隐藏输出、SSE 断开重连、Redis 中断和宕机接管。接管耗时从发出终止信号到 MySQL 首次查到第二轮认领，每次查询间隔 100 ms，含 mysql 客户端进程启动开销。

## MySQL 集成测试

这组测试使用显式设置的本机 MySQL 端口与临时实例的 root 口令，各自在随机命名的测试库中执行，结束后清理该库。仅运行普通单元测试时无需设置这些变量。

```powershell
$env:JX_IT_PORT = '34329'
$env:JX_IT_PASS = Read-Host -MaskInput '临时实例 root 密码'
mvn -f backend/pom.xml -B test '-Dtest=*Test,*MySqlIT'
```
