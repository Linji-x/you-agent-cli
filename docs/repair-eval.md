# 一次通过 15 条测试的错误修复

执行 `java -jar target/you-agent-cli.jar --studio`，访问 [本机工作台](http://127.0.0.1:8765)，使用默认的分页任务和种子 101，点击「运行任务」。Java 重新编译历史候选，不启动模型。若未打包，先执行 `mvn clean verify`。

原方法检查区间 `[start, start + count)` 是否位于长度为 `size` 的数组内，三个参数都必须非负。模型提交的 [候选表达式](../eval/results/guard-grammar-deepseek-r1-7b.json) 通过了 5 个公开样例和 10 个留出样例。独立参考实现随后在 3,375 组输入中发现 41 个反例。

```java
// 参考实现先提升为 long，负 size 也不可能通过
return start >= 0 && count >= 0 && (long) start + count <= size;
```

例如 `size = Integer.MIN_VALUE, start = 1, count = Integer.MAX_VALUE`。候选中的 `size - start` 溢出为最大正数，`start + count` 溢出为最小负数，两个比较都被绕过。工作台将这次运行记为 `REJECTED`。在同一界面选择「最大公约数的零值分支」和种子 101，可以重验通过的候选。

## 观察到的结果

2026-12-17 在单台机器上运行 DeepSeek R1 Distill Qwen 7B Q4_K_M。12 个任务各用相同的 5 个种子，每个配置 60 个任务与种子的组合。每次只替换一个 Java 布尔表达式。相同题目的 5 次采样相互关联，不能把 60 组当成 60 个独立缺陷，也不能外推到仓库级修复。

| 输出约束 | 首轮可编译 | 首轮通过固定验收 | 仅返回失败，最多 3 轮 | 返回首个反例，最多 3 轮 |
| --- | ---: | ---: | ---: | ---: |
| [JSON Schema](../eval/results/guard-deepseek-r1-7b.json) | 10/60 | 3/60 | 7/60 | 5/60 |
| [JSON + 表达式语法](../eval/results/guard-grammar-deepseek-r1-7b.json) | 55/60 | 10/60 | 15/60 | 12/60 |

- 语法约束让模型少输出 `return`、分号、语句块和未声明的名字。语法正确仍可能有类型错误、非法常量、整数溢出或业务逻辑错误。模型的空输出和达到生成上限的输出保留在分母中。
- 语法约束组的首轮固定验收有 7 组从失败变成通过，0 组反向变化。详细反馈与二值反馈相比，单独通过的组数为 0 对 3。在这组样本上没有证据证明给具体反例能提高通过率。
- 详细反馈组 17 组通过公开用例，其中 5 组被留出样例拒绝。其余 12 组中，事后新增的边界检查又拦下 5 组。两次拦截使用不同用例，不应混记。
- [JSON 边界审计](../eval/results/audit-json.json) 后，首轮、二值反馈、详细反馈分别剩余 0、3、2 组通过。[语法约束边界审计](../eval/results/audit-grammar.json) 后分别剩余 6、8、7 组通过。每项分母仍为 60。审计是看过失败后增加的诊断，不能作为新的盲测集。
- 单看 15/60 或 12/60 会高估对业务规则的掌握。审计用有限输入和单独编写的参考程序比较，也无法证明所有输入都正确。

## 对照如何实施

1. [题集](../src/main/resources/repair/tasks.json) 在首轮抽样前固定，含 50 个公开样例、93 个留出样例。公开指工具可以返回反馈。模型第一次只收到方法签名、错误表达式与契约。留出样例存在仓库中，推理进程的请求中不含这些样例。
2. [工作进程](../scripts/guard_model.py) 通过标准输入输出交换 JSON。Java 把模型表达式转换为一次 `propose_guard` 工具调用。[ReAct 循环](../src/main/java/dev/youagent/repair/RepairRunner.java) 受三次生成上限约束，公开用例通过就停止。模型没有自由选择其他工具或读取目录的能力。
3. [配对逻辑](../src/main/java/dev/youagent/repair/RepairCampaign.java) 在每个配置内复用同一条首轮输出，交替执行二值和详细反馈两组。重试种子为基础种子加历史轮数。两组使用相同上限，可能提前结束。报告中的调用和 Token 分臂统计，共享首轮在每臂各计一次。去重后两轮实验分别生成 276 和 233 次。耗时包含缓存命中，不能用来推断推理加速。
4. [解析与编译](../src/main/java/dev/youagent/repair/GuardCompiler.java) 用 JavaParser 解析，对纯运算节点逐项放行并重建源代码。只将重建后的表达式编入固定类，禁用注解处理，在内存运行。语法约束只依赖参数名和通用运算符，类型和行为仍由 Java 验证。
5. 固定验收在生成结束后重新编译首轮和末轮表达式。另用 [边界参考实现](../src/main/java/dev/youagent/repair/BoundaryOracle.java) 检查已经通过的候选。原始 `guard-v1` 的判分保持不变，工作台在此基础上要求边界审计也通过。

## 复现与来源

```bash
# JDK 17+，无需 Python、模型、密钥或联网推理
mvn clean verify
java -jar target/you-agent-cli.jar --repair-replay eval/results/guard-deepseek-r1-7b.json
java -jar target/you-agent-cli.jar --repair-replay eval/results/guard-grammar-deepseek-r1-7b.json
java -jar target/you-agent-cli.jar --repair-audit eval/results/guard-grammar-deepseek-r1-7b.json
```

重放会逐条验证任务、种子、工具结果、退出原因与判分。原始耗时、生成 Token 和模型身份是运行时元数据，重放不能独立证明其来源。CI 会对两个报告运行边界审计并比对整个结果。若想重新采样，请在可信环境准备自己的 GGUF 权重、Python 3.11+ 和 [llama-cpp-python 0.3.38](https://github.com/abetlen/llama-cpp-python/releases/tag/v0.3.38-vulkan)。使用与硬件匹配的构建。默认使用 GPU，可设置 `YOU_AGENT_GPU_LAYERS=0` 改用 CPU。`YOU_AGENT_PYTHON` 可指定 Python 解释器。输出文件必须是新路径。

```bash
# 在仓库根目录运行，替换模型路径
YOU_AGENT_DECODING=json java -jar target/you-agent-cli.jar --repair-eval /path/to/model.gguf .you-agent/json.json
YOU_AGENT_DECODING=grammar java -jar target/you-agent-cli.jar --repair-eval /path/to/model.gguf .you-agent/grammar.json
java -jar target/you-agent-cli.jar --studio 8765 /path/to/model.gguf
```

两次实际采样均用 [cfaa9cc](https://github.com/Linji-x/you-agent-cli/commit/cfaa9cc90c05111f4fd27bf7ec922951c1f71909) 的 Java 评测包。第二轮仅更换 [6f7443b](https://github.com/Linji-x/you-agent-cli/commit/6f7443b0bd91738da0bb76207de813deeb3223b8) 的解码脚本。第一份元数据没有 `decoding` 字段，使用 JSON Schema。记录中含脚本、模型和数据集 SHA-256。实际使用 Windows、JDK 17.0.16、Vulkan、RTX 4060 Laptop、4,096 上下文、144 输出上限、温度 0.6、top-p 0.95，种子为 101、211、307、401、503。不同硬件与推理版本的重采样可能变化。模型权重和依赖包不随仓库发布。

### 任务映射

前八题根据 [Defects4J](https://github.com/rjust/defects4j) 固定提交的缺陷模式自行缩写，重新编写契约和测试。这里没有运行完整 Defects4J 项目。符号、宽度、字段等已约化为整数，且上游补丁通常按正确版本到缺陷版本的方向存储。

| 任务 | 上游补丁 | 约化范围 |
| --- | --- | --- |
| gcd-zero | [Math-94](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Math/patches/94.src.patch) | 最大公约数的零值分支 |
| zip-size | [Compress-19](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Compress/patches/19.src.patch) | ZIP 扩展字段长度 |
| base64-wrap | [Codec-2](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Codec/patches/2.src.patch) | Base64 空行分隔符 |
| short-year | [Lang-18](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Lang/patches/18.src.patch) | 日期格式中的两位年份 |
| hex-width | [Lang-1](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Lang/patches/1.src.patch) | 十六进制数值范围 |
| root-sign | [Math-85](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Math/patches/85.src.patch) | 求根区间与端点 |
| zone-offset | [Time-8](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Time/patches/8.src.patch) | 时区偏移量校验 |
| link-mode | [Compress-42](https://github.com/rjust/defects4j/blob/8c16da8230843cdc918eaf4ddb449637f02b83c6/framework/projects/Compress/patches/42.src.patch) | 归档文件类型判断 |

其余四题为自建的分页区间、预约重叠、退款额度和重试规则。评测设计参考 [Anthropic 对过程与最终结果的区分](https://www.anthropic.com/engineering/demystifying-evals-for-ai-agents) 和 [llama.cpp 的 GBNF 语法说明](https://github.com/ggml-org/llama.cpp/blob/master/grammars/README.md)。
