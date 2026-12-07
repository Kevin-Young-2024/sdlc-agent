# 用 Spring AI 构建全流程开发系统 —— 调研报告

> 调研时间：2026-12-07。版本与 API 以 2026 年 11–12 月公开资料为准，落地前请复核官方 release notes。

## 0. 先说结论

一句话：**Spring AI 2.x 负责"可治理的模型/工具/记忆/观测底座"，Spring AI Alibaba Graph 负责"把六阶段研发流程变成带条件边和人工门的状态图"，MCP Server 负责"把 Jira/Git/CI/K8s 变成窄而可测的工具"，再用四道质量门把 AI 产出锁死在规格、测试和审计链上。**

两个容易踩的认知坑：

1. **Spring AI 不是 Agent 编排框架。** 官方定位是"把企业数据和 API 连接到大模型"，相当于 AI 领域的 JDBC，刻意不做多智能体编排。流程编排必须额外引入上层框架。
2. **大厂流程不是"一串步骤"，而是带门禁的产物链。** 每阶段产出物是下阶段输入，阶段之间有评审门。系统价值不在"AI 写代码"，而在**用结构化 Spec 取代口头传递、把质量门禁前移**。瓶颈在需求侧——需求模糊导致的返工会抵消编码提速的全部收益。

## 1. 版本坐标（这是前置条件，别把"接 AI"和"升框架"当成两件事）

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| Spring AI | **2.1.0 GA**（2026-11-20） | 2.0.0 GA 于 2026-06-12 发布 |
| Spring Boot | **4.2** | 2.1 基于 Boot 4.2；最低 Java 21、Spring Framework 7.0、Jackson 3 |
| Spring AI Alibaba Graph | 当前社区版 | Java 版 LangGraph，承担 L5 编排 |
| Spring AI Agent Utils | 0.14.0（孵化期） | Claude Code 13 个核心工具的 Spring AI 重写，含 Docker 沙箱后端 |
| Agent Client / ACP Harness | 0.x 孵化 | 把 Claude Code / Codex / Goose 等 CLI Agent 封装为 Spring Bean |

- 团队若仍在 Spring Boot 3.x，只能用 Spring AI 1.x，且 1.x 只有维护、新特性只进 2.x。
- 官方 Spring AI Agent 项目计划 2026 年 12 月作为 Experimental 发布、2027 年并入 3.0，**目前未 GA，不建议现在上生产**。
- 现状提醒：截至 2026 年 5 月仍有超过 45% 的生产项目停留在 Spring Boot 2.x，而 Boot 2.x 安全维护已于 2026-12-31 终止。

## 2. 技术栈分层

| 层 | 职责 | Spring AI 2.x 对应能力 |
| --- | --- | --- |
| L1 模型连接 | 多模型可切换、流式、结构化输出 | `ChatClient` fluent API：`prompt().user().advisors().call().entity(Record.class)`；ChatModel 降为底层积木 |
| L2 拦截治理 | 记忆、RAG、工具循环、日志、审计 | Advisor 链：`ToolCallingAdvisor`、`MessageChatMemoryAdvisor`、`QuestionAnswerAdvisor`、`SimpleLoggerAdvisor` |
| L3 工具层 | 读代码、跑命令、查 Jira、提 PR、触发流水线 | `@Tool` 注解自动生成 JSON Schema，或 MCP Server 暴露工具 |
| L4 知识与记忆 | 团队规范、历史踩坑、架构文档 | VectorStore + ETL Pipeline（Tika 解析 → 切分 → 向量化）+ Session API |
| L5 编排 | 按研发阶段串起多 Agent、状态、人工中断 | **不在 Spring AI 核心**，需 Graph / Agent 框架 |
| L6 可观测与评估 | 追踪、指标、工具选择正确率 | Micrometer + OpenTelemetry（兼容 Langfuse、ARMS） |

2.0 相对 1.x 最关键的改动：工具调用循环从"藏在每个 ChatModel 里"提升为 Advisor 链中的一等公民（`ToolCallingAdvisor`），并开放 `doInitializeLoop / doBeforeCall / doAfterCall / doFinalizeLoop` 四个扩展点——这正是全流程系统做**审批门、条件路由、轮次上限**的落点。

两个对研发场景特别实用的能力：

- `ToolSearchToolCallingAdvisor`（渐进式工具披露）：工具库很大时不一次性下发全部 schema，让模型按需检索，实测省 34–64% token 且精度无可见损失。配置：`spring.ai.chat.client.tool-search-advisor.enabled=true`。
- `AugmentedToolCallbackProvider` + `AgentThinking`：每次工具调用携带 `innerThought`，直接得到可记录、可展示的结构化思维链。
- **记忆位置语义**：`MessageChatMemoryAdvisor` 放在 `ToolCallingAdvisor` 之前 = 瘦身会话历史；之后 = 保留完整工具请求/响应便于审计。受监管场景选后者。

## 3. 编排层选型：三条路线

| 方案 | 本质 | 适合 | 代价 |
| --- | --- | --- | --- |
| **Spring AI Alibaba Graph（推荐）** | 借鉴 LangGraph 的 DAG 状态图 | 研发流程本质是带条件分支的长流程，需 HITL、快照恢复、可视化 | 引入阿里系组件；Graph API 偏底层 |
| Spring AI 官方 Agent | Experimental，2027 并入 3.0 | 希望纯官方栈 | 尚未 GA，上生产自担风险 |
| spring-ai-agents / Agent Client | 把 CLI 编码 Agent 封装为 Spring Bean，带 Docker 沙箱 | 只想复用成熟 CLI Agent 的编码能力 | 依赖外部 CLI 进程；0.x 孵化期 |

推荐主线的核心概念：`StateGraph`（状态图）+ `Node`（执行单元，返回状态增量）+ `Edge`（固定边/条件边）+ `OverAllState`（贯穿全图的共享状态，本质是 `Map<String,Object>`）。

用 Graph 表达大厂流程的直接收益：

- **条件边 = 质量门**：`review` 不通过 → 回到 `fix` → 再回 `review`，设最多 N 轮；通过 → 走向 `test` 或 `END`。
- **Human-in-the-loop**：方案确认、合并主干这类点用人工确认节点挂起，支持修改状态后恢复。
- **快照与持久化**：跨天流程可中断续跑。
- **ReactAgent 可作子图节点**：`agent.asNode(includeContents, returnReasoningContents)`，把"需求分析师/架构师/编码师/测试师"拆成独立 Agent，与纯 Java 校验节点混合编排。
- **可视化**：可导出 PlantUML / Mermaid。

代码骨架：

```java
StateGraph g = new StateGraph("sdlc", keyStrategyFactory, serializer)
    .addNode("intake",        node_async(new RequirementIntakeNode(chatClientBuilder)))  // 需求追问
    .addNode("feasibility",   node_async(new FeasibilityNode(chatClientBuilder)))        // 7 维打分
    .addNode("design",        node_async(new DesignReviewNode(chatClientBuilder)))       // 方案+自审
    .addNode("human_approve", node_async(new HumanApprovalNode()))                       // 人工拍板
    .addNode("coding",        node_async(new CodingNode(agentClient)))                   // 仿 Claude Code
    .addNode("review",        node_async(new CodeReviewNode(chatClientBuilder)))         // 五轴审查
    .addNode("fix",           node_async(new FixNode(agentClient)))                      // 精确修复
    .addNode("deliver",       node_async(new DeployGateNode(pipelineTools)));            // CI/CD 门
// 条件边：review 的结论决定 fix→review 循环或直通 deliver，并设最多 N 轮上限
```

容量参考：官方压测中，2 Pod × 2C4G 下 Spring AI Alibaba 有效并发上限约 150 RPS，Dify 低于 10 RPS；1000 RPS 极限场景下前者成功率维持 99% 以上。

## 4. 六阶段 + 四道质量门

| 阶段 | 大厂标准动作 | 产出物 | 质量门 | AI 承担 | 人保留 |
| --- | --- | --- | --- | --- | --- |
| 1 需求 | 需求池、评审、优先级/工作量评估、排期 | PRD / 用户故事 / 验收标准 | **需求门** | 访谈式追问、结构化复述、可行性 7 维打分 | 判断需求真伪、优先级、价值 |
| 2 设计 | 架构设计、接口设计、详细设计、方案评审 | 架构图 / 接口契约 / 技术方案 / ADR | **方案门** | 生成方案 + 对抗式自审、待确认问题清单 | 做 trade-off、拍板 |
| 3 编码 | 建分支、编码、单测、自测 | feature 分支 / MR | 自测门 | 编码 Agent（读写文件/跑命令/grep/Todo） | 补隐性上下文、范围裁决 |
| 4 评审 | Code Review、SAST/SCA、合规 | 评审意见 + 扫描报告 | **评审门** | 五轴审查 + 自动修复（限轮次） | 意图级 Review、安全底线确认 |
| 5 测试与合入 | 提测、自动化测试、UAT、合并主干 | 测试报告 / 合并记录 | **合入门** | 生成/修复测试、CI 结果回读 | 验收、批准合并 |
| 6 发布与运维 | 灰度（账号/地区/流量）、监控、复盘 | 版本记录 / 复盘 / 踩坑库 | 发布门 | 灰度编排、日志根因分析、知识蒸馏 | 发布/回滚决策 |

**实跑参照**（某 E2E 平台 2026 年 4–6 月）：254 条需求中 172 条（68%）AI 端到端完成；传统中位耗时 3–5 工作日的简单需求，51% 在 2 小时内完成；人只在方案确认、测试验收、合入主干三个点介入。

### 4.1 需求门

- 用 Advisor + 结构化输出做访谈式追问：先复述理解让用户确认，再顺着回答挖新暴露的模糊点；极模糊时列 2–3 种解释让用户选。
- `entity(RequirementSpec.class)` 落到强类型 record，四项必需（做什么/为谁做/关键业务规则/验收标准）未填满不放行。
- 可行性 7 维打分：需求清晰度 20%、仓库匹配度 20%、改动范围 15%、技术复杂度 15%、外部依赖 10%、风险 10%、交付形态 10%，**总分 < 60 不进开发流水线**。

### 4.2 方案门

- 生成方案后强制"对抗式自审"：假设作者过度自信，最可能错在哪、有哪些未言明假设。
- 四条硬纪律：按**依赖图**而非重要性排序（数据库 → 接口 → 业务逻辑 → 调用方）；垂直切片优先（每片可编译可验证）；单步骤触碰文件 > 5 或跨 2 个以上子系统必须拆；每 2–3 步插检查点。
- 不确定项收进"待确认问题"清单给人工拍板。

### 4.3 评审门

- "**改善即审批**"：只有会导致 bug、崩溃、安全漏洞、数据损坏、功能缺失、越权的问题列为"关键问题"必须修；命名/风格/可选优化一律"改进建议"，只出现改进建议时结论必须是**通过**。
- 安全六项零妥协：UID 取登录态而非入参、新接口接鉴权、SQL 参数化、敏感信息不硬编码、外部入参边界校验、资源访问校验归属。
- 用 `doAfterCall` 扩展点做"最多 4 轮修复"熔断。
- 编码阶段三条纪律：简单优先（注入后架构过度复杂类问题下降约一半）、范围纪律（只碰方案列出的文件，"发现但不碰"）、关键路径先写失败测试再实现。

### 4.4 合入门

- 所有 AI 产出**只走 Git 不绕分支**：提 PR → 触发既有 CI（编译、单测、集成测试）→ SAST/SCA → 报告回传 Agent 读取并修复。
- 人 Gate 原则："AI 不拥有任何初级工程师不该有的权限"——不合并代码、不推受保护分支、不接触密钥。

## 5. 工具层：双轨方案

这是工程量最大、最容易被低估的部分。

**(1) 本地代码/文件/命令 → spring-ai-agent-utils。** 把 Claude Code 的 13 个核心工具用 `@Tool` 重写（ShellTools / FileSystemTools / GrepTool / TodoWriteTool / SkillsTool / 子 Agent），通过 `.defaultTools(...)` 挂到 ChatClient。SkillsTool 只注入技能元信息、按需加载全文；`exec-backends` 提供 Docker 沙箱后端，适合多租户。

**(2) 企业系统集成 → MCP Server（Spring Boot + Spring AI MCP）。**

- 依赖 `spring-ai-starter-mcp-server-webmvc`，方法加 `@McpTool(name, description)`，参数加 `@McpToolParam`；只读工具标 `@McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false)`——**模型和审批层都会据此判断风险**。
- 2.1 支持 MCP 2026-07-28 无状态版本（`spring.ai.mcp.server.protocol=MODERN`），同时保留 STDIO / SSE / Streamable HTTP；`@McpTool / @McpResource / @McpPrompt / @McpComplete` 四注解，OAuth 2.0 与 API Key，OpenTelemetry 指标。
- 接入 CLI Agent：`claude mcp add --transport http --scope project order http://127.0.0.1:18080/mcp`。
- 现成参考：Git+Jira+终端三合一 MCP Internal Server（Spring AI MCP + JGit 7.3 + Jira REST Client，Java 21）；jenkins-mcp-server 封装 Jenkins Remote API，但第三方评估 agent-friendliness 45/100、reliability 22/100，**不提供幂等/限流/错误语义，不要直接上生产**。

**工具粒度纪律**：不要做 `doEverythingForRequirement()`，拆成 `findRepoByRequirement()`、`createBranch()`、`triggerBuild()`、`getBuildLog()`、`readScanReport()` 这类窄工具。每个工具必须能在不调用模型的情况下单测：有效输入、无效输入、权限失败、空结果、下游报错五类。

**MCP 安全硬约束**：① 不要把客户端 token 原样转发给下游，校验入站 token 后以自身服务身份或受控 on-behalf-of 访问；② 不记录完整参数和返回值，只记 `traceId/tenantId/agentId/toolName/toolVersion/inputHash/outputSize/latencyMs/status/errorCode` 摘要。

## 6. 上下文工程与知识飞轮

决定长期上限。**前置强注入**团队规范、架构背景、历史踩坑，而不是等 Agent 自己召回——Agent 不知道自己不知道什么。检索注入率从不可控提升到 >90% 确定性覆盖。

- 三层规范体系：L1 程序强制（ESLint / 类型检查 / Git Hooks / 测试）、L2 目录级规则、L3 项目级 `AGENTS.md` / `CLAUDE.md`。**能程序强制的规范绝不要只靠 Prompt。**
- 知识蒸馏：每次交付后把评审问题沉淀为仓库踩坑记录、通过的方案骨架沉淀为模板、复盘沉淀为经验；只保留跨需求可复用的结论。
- 老化退场三防线：TTL 到期进复核队列、Agent 用 `knowledge_feedback` 字段反馈知识不符、代码合入主干时增量刷新架构文档。
- 真实知识资产规模参照：技术方案模板 223 条、PRD 模板 101 条、踩坑记录 112 条、复盘 111 条，合计 547 条。

## 7. 分阶段实施路线（按可运行 Commit 递进，不要一次做全流程）

1. 最简 ChatClient（单模型、结构化输出）
2. 向量库 + ETL（团队规范入库）
3. 引用溯源（回答带出处）
4. Memory / Advisor 链（日志、审计）
5. 只读工具（查订单、查仓库）
6. 写工具 + 租户校验（建分支、提 PR）
7. 接一个外部 MCP（Jira 或 Git）
8. 多步任务记录中间态（StateGraph 雏形）
9. 流式与结构化输出（体验与稳定性）
10. 多租户 + 评估集 + 指标（治理闭环）
11. 四道质量门 + HITL 节点（完整六阶段流程）

每完成一步自问：**这个能力去掉，系统会不会出问题？** 不会就先不做。

## 8. 风险与边界（必须正视）

1. **权限与执行安全**：让 Agent 执行任意 shell = 模型能在你机器上跑任何命令。生产必须白名单 + Docker 沙箱隔离。沙箱 + MCP 工具组合是"AI 软件工厂"和普通代码生成工具的分水岭——没有安全可控的执行环境，Agent 无法闭环验证自己的工作。
2. **能力边界写死并每月校准**：
   - 适合 AI 端到端：标准 CRUD/RPC 接口、已有架构上的逻辑增改、配置变更、明确定位的 Bug 修复、纯前端 UI 改动、单仓库闭环。
   - 不建议：跨仓库/跨服务联动、大规模架构重构、接入新中间件、需 DBA 审批的 Schema 重大变更、资金与核心安全链路、数据迁移与灰度交付。
3. **不要把"接 AI"和"升框架"混为一谈**：Boot 4 是采用 Spring AI 2.x 的前置条件。
4. **孵化项目风险**：ACP Harness、agent-client、Agent Utils 仍属 0.x，API 可能变动。

## 9. 参考来源

- Spring AI 2.0.0 GA：https://spring.io/blog/2026/06/12/spring-ai-2-0-0-GA-available-now/
- Spring AI 2.1.0 GA：https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now
- Spring AI Alibaba 工作流文档：https://www.java2ai.com/docs/frameworks/agent-framework/advanced/workflow
- 端到端 AI 研发平台实践（51CTO / 玄姐）：https://www.cioage.com/article/857791.html
- Spring AI MCP 企业集成边界：https://agentupdate.ai/zh/news/building-mcp-servers-with-spring-ai-for-ai-agents
- 基于 MCP 构建私有研发智能体：https://blog.csdn.net/afjkdajs/article/details/169366331
- Agent Client：https://github.com/spring-ai-community/agent-client
