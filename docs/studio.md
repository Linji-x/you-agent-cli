# 本地修复工作台

[入口代码](../src/main/java/dev/youagent/server/RepairServer.java) · [事务实现](../src/main/java/dev/youagent/server/RunStore.java) · [工作线程](../src/main/java/dev/youagent/server/RunService.java) · [对照实验](repair-eval.md)

运行 `java -jar target/you-agent-cli.jar --studio` 后访问 [本机页面](http://127.0.0.1:8765)。可传端口号，默认 8765。只绑定 IPv4 回环地址。支持以下几种方式。

| 方式 | 数据来源 | 现场执行 |
| --- | --- | --- |
| REPLAY | 内置 60 组语法约束与反例反馈记录 | 根据种子取出历史补丁，运行相同 ReAct 工具和独立审计 |
| DEMO、OVERFIT、CLAIM | 脚本模拟模型回复 | 分别演示反例纠错、公开验收漏判和未提交补丁 |
| LOCAL | 指定本地 GGUF 后启用 | 通过 Python 管道调用本地模型，重新生成和编译表达式 |

重验模式展示的调用次数来自历史记录，耗时是本次重验耗时。所有情形都实际运行 Java 代码。模型没有提交候选时不执行候选编译。完整 CLI 的写文件、命令和 MCP 能力均未暴露为 HTTP 接口。

## 验证一次提交和事件重放

```bash
curl -i http://127.0.0.1:8765/api/runs \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: sample-001' \
  -d '{"task":"page-range","mode":"REPLAY","seed":101}'
# 设置为上一条响应中的 id，再读状态、事件和断线后的流
id='<run-id>'
curl "http://127.0.0.1:8765/api/runs/$id"
curl "http://127.0.0.1:8765/api/runs/$id/events?after=2"
curl -N -H 'Last-Event-ID: 2' "http://127.0.0.1:8765/api/runs/$id/stream"
```

- 重发同一请求会返回 200 和原 ID，初次提交返回 202。相同键换参数返回 409。键最多 96 字符，服务通过解析后的任务、模式和种子计算指纹，JSON 字段顺序不影响结果。每次新请求应生成新键，历史保留在 `.you-agent/repair.db` 中。
- 排队与执行中合计上限 12 个，满载时新键返回 429 和 `Retry-After`，不会预留被拒请求的键。相同键的幂等检查先于容量检查。控制台默认两个工作线程，加载本地模型时单线程串行使用 GPU。
- `GET /api/catalog` 读取可选任务与运行方式，`GET /api/runs` 读取最近 20 条。`DELETE /api/runs/{id}` 提交逻辑取消，不删除历史。正在运行的模型或编译器可能仍消耗计算时间。迟到的结果和事件无法覆盖已提交的取消终态。
- 事件序号在单次运行内递增。`Last-Event-ID` 优先于 `after`，客户端按序号去重。单个服务最多 5 条活动 SSE，额外连接返回 429。终态事件发送后连接关闭，客户端应关闭 EventSource。
- 演示服务没有账号、跨机器租户隔离、持久化清理策略或分布式租约。只在可信本机使用，详见 [安全边界](../SECURITY.md)。

## 并发设计与已知边界

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING
    QUEUED --> CANCELLED
    RUNNING --> CANCELLED
    RUNNING --> ACCEPTED
    RUNNING --> REJECTED
    RUNNING --> FAILED
    RUNNING --> INTERRUPTED
```

单个服务实例持有文件锁，单个 SQLite 连接在同步方法内执行短事务。WAL 提供持久化日志，并未使一个连接变成多写者。唯一键负责兜底，状态转移使用 `UPDATE ... WHERE state = ?`，状态与事件在同一事务中提交。模型推理、Java 编译、SSE 写入都在事务外。工作线程从数据库领取任务，信号量仅用于唤醒，重启后未领取的工作仍可执行。重启前处于 RUNNING 的任务转为 INTERRUPTED，需要人工判断后用新键重试。

CLI 的 [单任务恢复](reliable-execution.md) 独立于工作台队列。工作台不尝试恢复半次推理。相同请求只建一条任务记录，不能据此推导外部调用全局恰好执行一次。

## 回归证据

[RunStoreTest](../src/test/java/dev/youagent/server/RunStoreTest.java) 用同步起跑的 32 个线程提交同一键，再用 12 个线程争抢一条记录，分别验证只创建和领取一次。另一项测试在 SQLite 事件表安装一个仅用于测试的失败触发器，确认状态更新跟随事件插入回滚。

[RepairServerTest](../src/test/java/dev/youagent/server/RepairServerTest.java) 在临时端口发真实 HTTP 请求，用闩锁控制推理完成时间，验证容量、取消、重投、SSE 续读和补丁重验。这些是并发正确性测试，不能代替吞吐量或延迟压测。
