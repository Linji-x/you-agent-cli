# You Agent CLI

[![Java 17](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![CI](https://github.com/Linji-x/you-agent-cli/actions/workflows/ci.yml/badge.svg)](https://github.com/Linji-x/you-agent-cli/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

You Agent CLI 是一个用 Java 17 实现的代码 Agent。CLI 支持代码检索、文件修改、命令执行与 MCP。配套的本地工作台把模型输出、工具执行和独立验收放到同一次运行里，便于复现错误。

## 先复现一个漏检的分页补丁

```bash
mvn clean verify
java -jar target/you-agent-cli.jar --studio
```

打开 [127.0.0.1:8765](http://127.0.0.1:8765)，直接点击「运行任务」。默认重放 DeepSeek 7B 的真实历史输出，无需密钥或本地模型。候选补丁通过 15/15 条固定检查，但在 3,375 组边界输入中有 41 组与独立参考实现不一致，最终被拒绝。切换到「最大公约数的零值分支」并保留种子 101，可看到通过案例。

![本机重跑分页补丁，固定检查通过，边界检查拒绝](docs/studio.png)

| 想验证的能力 | 可复现的证据 |
| --- | --- |
| Agent 为什么会报错 | [受限 Java 修复评测](docs/repair-eval.md) 比较同一 7B 模型、12 道题、5 个种子。加入表达式语法约束后，首轮可编译数从 10/60 变为 55/60，通过固定验收的只有 10/60。 |
| 重试时会不会重复执行 | [任务服务与并发测试](docs/studio.md) 覆盖请求去重、容量拒绝、事务回滚、断线续读和取消竞态。 |
| 任务中断后怎么办 | [进程崩溃与恢复](docs/reliable-execution.md) 记录工具意图和回执。外部副作用无法确定时停止重放。 |

以上数字来自限定的 Java 表达式任务。完整软件仓库修复能力未在这组实验中测量。[代码与数据来源](NOTICE.md)

## CLI 能力

- ReAct + OpenAI-compatible Function Calling，支持 SSE 工具参数增量合并、递归 Schema 校验和 Observation 回灌。
- Plan-and-Execute DAG，支持依赖输出传递、失败传播、默认串行和显式受控并行。
- 冻结任务图与独立验收：模型正常结束保留 `COMPLETED_UNVERIFIED`；外部检查通过才报告 `SUCCEEDED`。
- 单个 ReAct 任务的持久化日志和有限恢复；未知命令/MCP 副作用明确停止。
- JavaParser + SQLite 代码索引，并以 `search_code` 等四个工具真实接入 Agent 主链路。
- 显式长期 Memory、上下文压缩、MCP stdio/Streamable HTTP 动态工具注册。
- JUnit、25 项 deterministic offline conformance benchmark、人工标注检索评测和真实模型在线评测入口。

## 准备环境

使用完整 JDK 17 或 21。没有 Maven 时可用下面的启动脚本，首次执行下载 Maven 3.9.11，校验 SHA-512 并缓存。Windows 可用 `.\run.ps1 --studio` 直接进入工作台，macOS / Linux 可用 `./run.sh --studio`。

```powershell
# Windows：真实离线 Demo，不需要 API Key
.\run.ps1 --demo

# 编译、JUnit、JaCoCo、打包、冻结验收与跨进程恢复案例、25 项离线一致性评测
.\run.ps1 --verify
```

```bash
./run.sh --demo
./run.sh --verify
```

Demo 会在临时目录真实执行 `ExecutionPlan → DagExecutor → ToolRegistry → write_file/read_file`：

```text
INPUT  Create a Java greeting file, then verify its content.
PLAN
  inspect <- [] : Inspect the sandbox
  create <- [inspect] : Create the requested Java source
  verify <- [create] : Read the created source as verification
TOOLS
  list_directory -> SUCCEEDED :
  write_file -> SUCCEEDED : wrote demo-output\Hello.java (78 chars)
  read_file -> SUCCEEDED : public final class Hello { public static String greet() { return "hello"; } }
RESULT SUCCESS; independent exact content check of demo-output/Hello.java
```

### 配置真实模型

```powershell
Copy-Item .env.example .env
# 只填写自己的 endpoint、model 和 Key
.\run.ps1 --once "定位订单校验逻辑并给出代码证据"
```

```dotenv
YOU_AGENT_API_KEY=replace_with_your_own_key
YOU_AGENT_BASE_URL=https://api.example.com/v1
YOU_AGENT_MODEL=replace_with_model_name
```

`.env` 已被 Git 忽略；程序不会打印 Key，HTTP 错误仅报告状态码。

### 可重跑的可靠性案例

```powershell
.\run.ps1 --verification-demo
.\run.ps1 --recovery-demo
```

前者通过生产 `PlanExecuteAgent → ReActAgent → ToolRegistry → FrozenPlanContract` 路径，证明“模型声称完成但没有产物”会失败，真正写出精确产物才通过。后者在独立 JVM 中真实中断生产 ReAct 执行，使用原任务日志恢复并重新检查产物。这些客户端是确定性夹具，证明运行时控制行为，不提供在线模型成功率。

用真实模型执行调用者提前写好的合同：

```powershell
.\run.ps1 --plan-contract examples/frozen-plan/greeting.contract.json
```

合同冻结目标、任务 ID、依赖和每个节点非空的 `file_text_equals` 检查；运行时不再让模型规划或生成验收规则。UTF-8 内容必须精确相等，合同被修改、缺失产物或内容错误都会阻止验收。依赖开始前与全部 worker 停止后会重新检查，避免旧验收掩盖后续破坏。此入口验证声明的文件条件；并不额外承诺整个工作区没有其他修改。

普通 `--once` 的退出码 0 表示循环正常结束，输出会注明 `UNVERIFIED`；普通 `--plan` 的正常节点是 `COMPLETED_UNVERIFIED`。`--plan-contract` 只有全部独立检查通过才返回 0。接收这些命令的脚本须选择对应的语义，不能把模型最终文本当作验收证据。

### 单任务恢复

`--once` 打印 session ID，并在被 Git 忽略的 `.you-agent/sessions/` 中保存原始任务、完整审计记录和工具意图/回执。每条 REPL 输入也是独立任务；它不自动继承上一个输入的对话。

```powershell
.\run.ps1 --session <id>
.\run.ps1 --resume <id>
```

恢复先核对原工作区与日志，再核对模型、工具定义和运行参数；剩余轮数沿用原预算。`write_file` 只有全工作区清单精确匹配写入前或预测写入后时才可重试或重建回执。部分写入/额外漂移返回 `RECOVERY_REQUIRED`；未取得回执的命令或 MCP 调用返回 `OUTCOME_UNKNOWN`，不自动重放。恢复仍不提供回滚、DAG 并发恢复、远程事务或 exactly-once 保证。详细边界见 [可靠执行说明](docs/reliable-execution.md)。

## 架构

```mermaid
flowchart TB
    U[Terminal / --once / --plan / --eval] --> CLI[YouAgentCli]

    subgraph Kernel[Execution kernel]
        REACT[ReActAgent<br/>reason → act → observe]
        PLAN[PlanExecuteAgent]
        DAG[ExecutionPlan + DagExecutor<br/>dependency context + bounded parallelism]
        PLAN --> DAG --> REACT
    end
    CLI --> REACT
    CLI --> PLAN

    subgraph Tooling[Audited tool boundary]
        REG[ToolRegistry<br/>recursive JSON Schema validation]
        BUILTIN[files / glob / grep / bounded command]
        CODE[search_code / index_codebase<br/>find_symbol / find_relations]
        MCP[McpManager<br/>configured dynamic tools]
        REG --> BUILTIN
        REG --> CODE
        REG --> MCP
    end
    REACT <--> REG

    subgraph Retrieval[Code intelligence]
        AST[JavaParser FILE / CLASS / METHOD chunks]
        DB[(SQLite chunks, vectors, relations)]
        RANK[lexical + Feature Hash or remote embedding]
        AST --> DB --> RANK
    end
    CODE --> Retrieval

    subgraph Context[Context state]
        COMPACT[ContextCompactor]
        MEMORY[Explicit JSONL LongTermMemory]
    end
    REACT <--> COMPACT
    CLI <--> MEMORY

    subgraph Provider[Model boundary]
        SSE[OpenAI-compatible SSE]
        MERGE[StreamingToolCallAccumulator]
        SSE --> MERGE
    end
    REACT <--> SSE
```

架构把模型建议与确定性执行分开：LLM 可以提出工具调用或任务图，但参数校验、路径约束、并发资格、状态转换、失败传播、输出上限和循环终止由 Java 代码决定。

## 核心执行流程

### ReAct + Function Calling

```mermaid
sequenceDiagram
    actor User
    participant Agent as ReActAgent
    participant Context as ContextCompactor
    participant LLM as LlmClient
    participant Registry as ToolRegistry
    participant Tool

    User->>Agent: natural-language task
    loop round <= maxRounds
        Agent->>Context: estimate + compact if needed
        Agent->>LLM: messages + registered tool schemas
        LLM-->>Agent: content / streamed tool_calls
        alt final content without tool calls
            Agent-->>User: final answer
        else tool calls
            Agent->>Registry: recursively validate arguments
            Registry->>Tool: execute
            Tool-->>Agent: observation tied to tool_call_id
            Agent->>Agent: consecutive-failure and round guards
        end
    end
```

`StreamingToolCallAccumulator` 按 `index` 合并分散在多个 SSE delta 中的 `id`、函数名和 JSON 参数；完整 JSON 形成前不会进入工具层。

重复失败熔断只统计“连续相同调用 + 相同错误码”。成功调用或不同失败会重置计数，避免历史偶发失败造成误熔断。

### Plan-and-Execute DAG

Planner 只返回 JSON 图；Java 在执行前拒绝未知依赖、自依赖和环。每个下游节点会收到其直接依赖节点的真实输出：

```text
Overall objective: ...
Current node verify: ...
Direct dependency outputs (unverified model reports; re-check before relying on them):
- implement: changed src/OrderValidator.java; tests passed
```

节点默认 `parallelSafe=false`。并行节点只获得内置的文件读取、目录列举、glob 和 grep 工具。写文件、命令、索引更新及 MCP 只能在串行节点使用。`exclusiveResources` 相交的任务串行执行。报告按计划顺序展示节点，工具事件按实际发生顺序记录。

```mermaid
stateDiagram-v2
    [*] --> WAITING
    WAITING --> RUNNING: dependencies finished without failure
    RUNNING --> COMPLETED_UNVERIFIED: model loop completed without contract
    RUNNING --> SUCCEEDED: independent frozen checks passed
    RUNNING --> FAILED: worker/tool/error/limit
    WAITING --> BLOCKED: dependency FAILED or BLOCKED
```

最大并行度由 `YOU_AGENT_PLAN_MAX_PARALLELISM` 配置，范围 1–32，默认 4。

## 工具与安全边界

内置工具：

```text
read_file / write_file / list_directory / glob_files / grep_code / execute_command
search_code / index_codebase / find_symbol / find_relations
```

- 文件工具通过规范化路径和符号链接检查限制在 workspace 内。
- ToolRegistry 递归验证 object、array、items、required、enum 和 `additionalProperties`。
- `execute_command` 接收参数数组，不拼 shell 字符串；读取时最多保留 64KB，但会继续排空管道避免子进程阻塞。
- 命令超时会终止父进程和已发现的后代进程。
- 命令的启动目录是 workspace，但它**不是容器沙箱**；进程仍拥有当前 OS 账号允许的文件和网络权限。

## 代码检索

JavaParser 产生 `FILE / CLASS / METHOD` 块，SQLite 持久化文件、符号、行号、源码证据、向量和 `CONTAINS / EXTENDS / IMPLEMENTS / CALLS / IMPORTS` 关系。

Agent 可自主调用：

- `search_code`：自然语言/符号混合检索，缺少索引时自动安全构建。
- `index_codebase`：显式重建索引。
- `find_symbol`：按类或方法名查找。
- `find_relations`：查询代码关系。

每条结果含路径、符号、行号、块类型、分数和截断后的代码证据；单次工具结果上限 12,000 字符。

默认 `FeatureHashEmbeddingModel` 是**离线、可重复的词法特征哈希基线**，不是学习得到的专业语义 Embedding。默认混合分数：

```text
score = 0.52 * vector cosine + 0.40 * lexical coverage + type boost
```

显式配置下列变量后可切换 OpenAI-compatible Embedding；缺少任一关键字段时继续使用 Feature Hash：

```dotenv
YOU_AGENT_EMBEDDING_API_KEY=replace_with_your_own_embedding_key
YOU_AGENT_EMBEDDING_BASE_URL=https://api.example.com/v1
YOU_AGENT_EMBEDDING_MODEL=replace_with_embedding_model
```

## MCP 主链路

将 [mcp.example.json](mcp.example.json) 复制为 `.you-agent/mcp.json`，启用并填写自己的 server。支持环境变量占位符 `${VAR}`，解析后的值不会写入状态或日志。

```json
{
  "servers": {
    "local": {
      "transport": "stdio",
      "command": ["my-mcp-server", "--stdio"],
      "env": {"TOKEN": "${MY_MCP_TOKEN}"},
      "timeoutSeconds": 15
    },
    "remote": {
      "transport": "streamable-http",
      "url": "https://mcp.example.com/mcp",
      "headers": {"Authorization": "Bearer ${MY_MCP_TOKEN}"}
    }
  }
}
```

启动链路为：

```text
load config → create transport → initialize → validate negotiated version
→ notifications/initialized → tools/list → register mcp__{server}__{tool}
```

```powershell
.\run.ps1 --mcp-status
```

初始化失败会关闭 Client/Transport 并记录 `FAILED`；CLI 结束按逆序关闭所有 Client。stdio 请求超时会关闭进程和 stdout reader，使阻塞读取任务可以退出。Streamable HTTP 支持 JSON、SSE 和 `Mcp-Session-Id` 复用。

当前支持 `initialize`、`tools/list`、`tools/call`、stdio 和 Streamable HTTP；暂不支持 OAuth、sampling、resources/prompts、服务端自动重启和会话恢复。

## 上下文与 Memory

- 每个任务保存 system/user/assistant/tool 消息；跨任务事实只有显式 `--save` 或 `/save` 才写入长期 Memory JSONL。
- Token 估算覆盖消息内容、Tool Call ID/名称/参数和工具结果。
- 默认达到预算 80% 时裁剪超长工具输出、保留最近两个 user turn，并摘要更早历史。单 user 长任务则保留原目标和最近两组完整 assistant/tool 交换，摘要较早工具轮次。
- 模型上下文压缩不替代恢复日志的完整审计记录；本地估算也不是 provider 收费 Token。
- 摘要提示和确定性降级摘要都会保留关键工具调用、修改文件、验证结果与失败路径。
- 长期记忆检索同时使用普通词项和可解释的中文 1–3 字 N-gram；默认只注入最相关的 5 条事实。

## 失败处理与终止

| 场景 | 确定性行为 | 状态/错误 |
|---|---|---|
| 模型返回最终文本且无工具 | 循环正常结束，任务未验收 | `COMPLETED` / `COMPLETED_UNVERIFIED` |
| 冻结图的独立检查通过 | 节点验收通过，结束时重新验证 | `SUCCEEDED` |
| 恢复时出现部分写入/工作区漂移 | 停止，不继续模型或工具 | `RECOVERY_REQUIRED` |
| 未确认的命令/MCP 副作用 | 停止，不盲目重放 | `OUTCOME_UNKNOWN` |
| 达到最大轮次 | 停止继续请求 | `MAX_ROUNDS` |
| 连续三次相同失败 | 熔断 | `REPEATED_FAILURE` |
| 空内容且无工具 | 立即停止 | `EMPTY_RESPONSE` |
| provider length finish reason | 保留已有内容并停止 | `LENGTH_LIMIT` |
| HTTP/解析异常 | 不输出 Key | `CLIENT_ERROR` |
| 工具缺失或参数错误 | 结构化回灌 | `UNKNOWN_TOOL` / `INVALID_ARGUMENTS` |
| 路径逃逸 | 拒绝 | `POLICY_DENIED` |
| 命令超时/非零退出 | 终止树或回灌输出 | `TIMEOUT` / `NON_ZERO_EXIT` |
| DAG 父节点失败 | 传递依赖阻塞，独立分支继续 | `FAILED` / `BLOCKED` |

## 验证与评测

各类测试的结果按用途分别统计。

| 类型 | 命令 | 证明什么 | 不证明什么 |
|---|---|---|---|
| JUnit + JaCoCo | `mvn clean verify` | 状态机、协议、校验、进程、持久化回归 | 在线模型质量 |
| [本地模型记录重验](docs/repair-eval.md) | `--repair-replay <json>`、`--repair-audit <json>` | 语法约束、反馈策略、固定检查漏检 | 完整仓库修复率 |
| deterministic offline conformance benchmark | `--benchmark` | 25 个固定场景的确定性工程一致性 | 模型任务完成率 |
| 代码检索评测 | `--retrieval-eval` | 人工标注数据上的 Recall@5、MRR@10、延迟 | 大规模语义搜索质量 |
| 在线 Agent 评测 | `--eval [1..10]` | 相同真实任务的 ReAct/DAG 配对结果、独立验收、耗时、调用数与可用 usage | 跨模型永久排名 |

固定 25 项定义见 [benchmarks/tasks.json](benchmarks/tasks.json)，实际运行报告见 [benchmarks/results/latest.md](benchmarks/results/latest.md)：**25/25 PASS**。

代码检索数据集见 [eval/retrieval/ground-truth.json](eval/retrieval/ground-truth.json)，实际生成报告见 [eval/results/retrieval-latest.md](eval/results/retrieval-latest.md)。当前 8 条夹具基线：

| 配置 | Recall@5 | MRR@10 |
|---|---:|---:|
| keyword-only | 1.000 | 1.000 |
| Feature Hash hybrid | 1.000 | 1.000 |

数据集很小，结果用于证明评测链路可复现，不代表真实大型仓库效果。

在线评测包含六个公开小任务，包括认证边界修复。每个任务同时运行 ReAct 与动态 DAG，使用独立工作区、相同模型调用预算和冻结的产物/Java 编译运行检查；命令任务还要求关联的真实命令轨迹，但事件不替代最终验收。可设置 1–10 次重复，报告标明策略、重复序号、运行环境和每次结果。Provider 没有返回 usage 时显示未知；部分数据报告覆盖范围，不用最终历史长度冒充总费用。详见 [评测协议](docs/evaluation-protocol.md)。

必须显式配置模型和 Key；仓库当前**没有公开在线评测结果**。离线注入客户端的回归结果始终标记 `deterministic_test`，不能发布为真实模型成绩。小型固定任务只能用于定位回归，不能据此声称 DAG 提升质量或证明 TypeSafe 值得引入。

CI 在 Java 17 执行 `clean verify`、Demo、冻结验收/恢复案例、25 项一致性评测、检索评测、密钥扫描和 JaCoCo 上传；Java 21 与 Windows Java 17 另外验证恢复兼容性。

## 常用命令

```text
.\run.ps1 --once "定位并解释认证逻辑"
.\run.ps1 --plan "定位问题、修改并运行测试"
.\run.ps1 --index
.\run.ps1 --search "token validation"
.\run.ps1 --retrieval-eval
.\run.ps1 --eval 3
.\run.ps1 --save "本项目统一使用 Java 17"
.\run.ps1 --memory
.\run.ps1 --mcp-status
```

## 技术选型

| 选择 | 用途与理由 | 主要取舍 |
|---|---|---|
| Java 17 | LTS、明确类型和成熟 IO/并发原语，适合展示协议与状态机 | 终端 UI 保持轻量 |
| Jackson | Function Calling、MCP、配置与报告 JSON | 协议 DTO 自行维护 |
| OkHttp | LLM SSE、Embedding、Streamable HTTP MCP | 不绑定厂商 SDK |
| JavaParser | 稳定的类/方法边界与行号 | 当前索引仅覆盖 Java |
| SQLite JDBC | 单文件保存块、向量和关系 | 相似度在 Java 侧计算，面向中小仓库 |
| Feature Hash | 零 Key、离线可重复基线 | 不具备专业语义 Embedding 质量 |
| Maven Shade | 单 JAR 交付 | JAR 体积包含依赖 |
| JUnit 5 + JaCoCo | 回归验证与覆盖率报告 | 覆盖率不等于模型质量 |

没有引入 LangChain/Spring AI：仓库目标是让 ReAct、DAG、工具协议、压缩和 MCP 生命周期在代码中可直接阅读与追问。

## 当前限制

- Feature Hash 仅是词法向量基线；大型或跨语言仓库需要专业 Embedding、增量索引和向量数据库优化。
- `execute_command` 不是容器/VM 沙箱；生产环境应增加容器隔离、网络策略和更强审批。
- 在线 Agent 质量、费用和稳定性取决于用户选择的模型与 provider。
- MCP 当前聚焦工具调用；OAuth、sampling、resources/prompts、自动重启和 recovery 尚未实现。
- DAG 限制本次运行的并行工具权限。多个进程同时编辑同一目录仍需调用方协调。
- `--eval` 的六个通用在线任务没有发布模型排名。已公开的两组本地 7B 模型结果仅针对 `--repair-eval` 的 12 个受限任务。

后续计划见 [ROADMAP.md](ROADMAP.md)，版本变化见 [CHANGELOG.md](CHANGELOG.md)。

## 项目结构

```text
src/main/java/dev/youagent/
├── agent/       ReAct loop, events, deterministic exit reasons
├── plan/        validated DAG, dependency context, controlled parallelism
├── tool/        recursive schemas, workspace guard, bounded process execution
├── search/      JavaParser, Feature Hash/remote embedding, SQLite, agent tools
├── mcp/         config loader, manager, client, stdio/HTTP transports
├── memory/      explicit facts, Chinese retrieval, context compaction
├── llm/         OpenAI-compatible SSE and streaming tool-call merge
├── eval/        retrieval metrics and real online-agent harness
├── benchmark/   25 deterministic offline conformance scenarios
├── demo/        offline end-to-end demo
└── cli/         command entrypoint
```

## 安全、来源与许可证

- `.env`、`.you-agent/`、`target/`、`.tools/`、Memory、索引和在线评测结果不进入 Git。
- 测试、离线评测和检索夹具均为公开合成数据；仓库不含 API Key、公司代码、公司数据或内部 URL。
- 详细安全边界见 [SECURITY.md](SECURITY.md)。
- 本项目使用 MIT License；来源声明见 [NOTICE.md](NOTICE.md)，依赖许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

本仓库由作者独立设计与实现，未引入未经授权的非开源代码、Prompt、测试、付费教程文档或图片。
