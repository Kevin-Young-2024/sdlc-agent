# 方案 002：Agent 写工具（沙箱 + 审批门）

**状态**：待评审
**前置**：`RepositoryReadTools`（4 个只读工具）、`RepositoryPathGuard`、需求→设计 Graph
**范围**：只做工具层与审批闭环，不改动已有读路径代码

---

## 一句话结论

模型只拥有「在一次性沙箱里改文件」的能力，**不拥有任何 git 能力**；变更集由服务层在会话结束时自动采集，经人审批后才允许提交。审批门设在「落地」边界，不设在「写入」边界。

---

## 1. 要解决的问题

只读工具让模型能看懂仓库，但无法产出代码。加写工具时真正的风险不是「模型写错代码」，而是三件事：

| 风险 | 后果 | 传统做法的失效点 |
| --- | --- | --- |
| 污染主工作区 | 用户未提交的改动被覆盖，无法区分人改还是 AI 改 | 直接 `writeFile` 到仓库 |
| 越权改动 | 模型改 CI 配置、提权脚本、依赖版本，形成供应链投毒 | 路径守卫只管「不能出仓库」，不管「仓库内哪些不能碰」 |
| 审批退化 | 每次写都问人 → 一次重构 30 次确认 → 人变成点确认的机器 | 逐操作审批 |

所以方案的重心不是「怎么让模型写文件」，而是 **怎么让写入成为一个可丢弃、可审计、只需审批一次的动作**。

---

## 2. 四条核心决策

### 决策 1：沙箱用 `git worktree`，不用复制目录、不原地改

每次 Agent 会话创建一个独立工作副本，主仓库工作区在任何时刻都不被触碰。

| 方案 | 隔离性 | 磁盘成本 | 丢弃成本 | 能否并行 | 结论 |
| --- | --- | --- | --- | --- | --- |
| 复制整个仓库 | 完全 | 全量副本（含 node_modules/target） | 删目录 | 可以 | 太慢 |
| 原地改 + stash | 无 | 0 | 可能丢用户改动 | 不能 | 否决 |
| **git worktree** | 完全 | 仅一份工作区，对象库共享 | `git worktree remove --force` | 可以 | **采用** |

worktree 的额外好处：天然带分支、天然有 `baseCommit` 概念、`git diff` 直接可用（省掉自己算 diff）。

### 决策 2：模型不持有任何 git 工具，也没有「提交」工具

模型只有 4 个文件写工具。`git add/commit/branch/push/PR` 全部在服务层，模型无法触达。

这条是审批门能成立的前提：如果模型能自己 commit，审批门就是装饰品——它可以先 commit 再 push，绕开整个流程。

### 决策 3：变更集由服务层自动采集，不靠模型「申报」

模型跑完自然语言总结后，服务层直接 `git status --porcelain` + `git diff` 收集真实变更，生成 `ChangeSet`。

比让模型调用 `proposeDelivery(files)` 更可靠：模型的自述和磁盘实际状态可能不一致，以磁盘为准。

### 决策 4：审批绑定 diff 指纹，不绑定会话

审批时记录 `diffHash`，commit 前重新计算并比对。不一致就拒绝，要求重新审批。

堵住的漏洞：审批的是 diff A，审批之后模型又被调用一次改了文件，然后拿旧 token 提交 diff B。

---

## 3. 架构分层

```
Controller (REST)
    │
    ├── WorkspaceService      创建/查询/丢弃沙箱，管 worktree 生命周期
    ├── ChangeSetService      采集变更、算 diff 指纹、状态流转
    └── DeliveryService       审批校验 → commit → (可选) push / PR
              │
              ▼
        WorkspaceSandbox      git worktree 封装，唯一能执行 git 的组件
              │
              ▼
        RepositoryWriteTools  @Tool 注解，模型唯一能看到的写能力
              │
              ▼
        SandboxPathGuard      基础守卫(复用) + 写向规则(新增)
```

`RepositoryPathGuard` **不改动**，新建 `SandboxPathGuard` 组合它：先跑基础校验（越界/敏感目录/符号链接），再叠加写向规则。零回归风险（现有 62 个测试不受影响）。

---

## 4. 工具清单

### 给模型的（4 个）

| 工具 | 签名 | 说明 |
| --- | --- | --- |
| `writeFile` | `(path, content, reason)` | 新建或整体覆盖。新文件首选 |
| `replaceInFile` | `(path, oldText, newText, reason)` | **精确替换，主力工具**。`oldText` 必须唯一匹配，否则报错不落盘 |
| `deleteFile` | `(path, reason)` | 删除。`reason` 必填，进审计日志 |
| `moveFile` | `(from, to, reason)` | 重命名/移动 |

`replaceInFile` 是主力，因为整体覆盖整个文件最容易把无关代码改坏（缩进、换行风格、无关导入）。触发替换前记录原文件 EOL 风格（CRLF/LF），写回时保持一致。

### 不给模型的（服务层）

| 动作 | 位置 | 触发方式 |
| --- | --- | --- |
| 采集变更集 | `ChangeSetService.collect()` | 会话结束自动 |
| `git add` / `commit` | `DeliveryService.commit()` | 审批通过后 |
| 建分支 / `push` | `DeliveryService.push()` | 审批通过后，配置开关 |
| 提 PR | `DeliveryService.openPr()` | 需要远程仓库 + gh，一期只留接口 |

---

## 5. 状态流转

```
CREATED ──write──> DIRTY ──collect──> PENDING ──approve──> APPROVED ──commit──> COMMITTED
                     ↑                   │                                          │
                     │                reject                                       push(可选)
                     └────── 继续改 ──────┘                                          ▼
                                                                                 PUSHED
任意状态 ──discard──> DESTROYED（worktree 删除，磁盘无残留）
```

关键约束：

- `PENDING` 状态下沙箱只读，写工具返回 409，逼迫「先审批、再继续改」
- `APPROVED` 有 TTL（默认 30 分钟），过期需重新审批
- `commit` 前检测 base 漂移：主仓库 base 分支若已前进，拒绝并提示，不自动 rebase

---

## 6. 安全护栏

### 6.1 写禁止路径（在只读规则之上新增）

| 路径 | 理由 |
| --- | --- |
| `.git/**` | 可写 hooks/config 直接执行任意代码 |
| `.github/workflows/**`、`.gitlab-ci.yml`、`Jenkinsfile` | 改 CI = 拿 CI 的凭证 |
| `pom.xml`、`build.gradle*`、`package.json` 的依赖段 | 依赖投毒 |
| `.env*`、`*.pem`、`*.key`、`*.jks` | 凭证 |
| `Dockerfile`、`docker-compose*` | 容器逃逸面 |

### 6.2 写入内容扫描

命中即拒绝，不落盘：`sk-` 开头密钥、`AKIA`、`ghp_`/`github_pat_`、`-----BEGIN * PRIVATE KEY-----`。

### 6.3 体积上限

| 限制 | 默认值 | 目的 |
| --- | --- | --- |
| 单文件行数 | 2000 | 防模型吐垃圾 |
| 单会话文件数 | 20 | 防失控 |
| 单会话 diff 行数 | 5000 | 防「重写整个项目」 |
| 扩展名白名单 | 源码/配置/文档 | 防写二进制 |

超限时工具返回明确错误，让模型自己收敛，而不是静默截断。

### 6.4 沙箱内编译验证（已实现）

`CompileCheckService` 只接受 `app.code-review.compile.commands` 里的管理员配置，模型既看不到也传不进命令。按「标记文件存在 + 改动后缀命中」选第一条规则：

| 标记 | 触发后缀 | 命令 |
| --- | --- | --- |
| `pom.xml` | `.java` / `.kt` | `mvn -o -q -DskipTests compile` |
| `build.gradle` | `.java` / `.kt` | `gradle compileJava --offline --no-daemon` |
| `package.json` | `.js` / `.jsx` / `.ts` / `.tsx` | `npm run build --if-present` |

只在改动涉及源码时跑；README 之类文档改动直接跳过。命令用 `ProcessBuilder` 参数数组、**不经过 shell**，shell 解释器作为可执行程序时直接拒绝；环境变量剔除含 TOKEN/KEY/SECRET/PASSWORD/CREDENTIAL 的项；超时 180s 后强杀，输出上限 4000 字符。编译失败作为一条 `reviewIssue` 让自审回流 `code`，而不是只记日志。

---

## 7. 配置

```yaml
app:
  agent:
    write:
      enabled: ${AGENT_WRITE_ENABLED:false}     # 默认关闭，生产 profile 强制 false
      workspace-dir: ${AGENT_WORKSPACE_DIR:./data/workspaces}
      max-files-per-session: 20
      max-lines-per-file: 2000
      max-diff-lines: 5000
      allowed-extensions: [.java, .kt, .xml, .yml, .yaml, .properties, .json, .sql, .md, .js, .ts, .py, .go, .rs, .html, .css, .vue]
    git:
      base-branch: ${AGENT_BASE_BRANCH:main}
      branch-prefix: ai/
      author-name: sdlc-agent
      author-email: agent@local
      approval-ttl-minutes: 30
      push-enabled: false
      pr-enabled: false
```

---

## 8. 接口

| 方法 | 端点 | 说明 |
| --- | --- | --- |
| `POST` | `/api/agent/workspaces` | 建沙箱，返回 `workspaceId` + `baseCommit` |
| `GET` | `/api/agent/workspaces/{id}` | 沙箱状态 + 已改文件列表 |
| `GET` | `/api/agent/workspaces/{id}/changes` | 采集并返回 `ChangeSet`（含 unified diff） |
| `POST` | `/api/agent/workspaces/{id}/approve` | 审批，返回一次性 `approvalToken`（绑 diffHash） |
| `POST` | `/api/agent/workspaces/{id}/reject` | 驳回，附理由 |
| `POST` | `/api/agent/workspaces/{id}/commit` | 携带 token，校验 diffHash → commit |
| `DELETE` | `/api/agent/workspaces/{id}` | 丢弃，删 worktree |

`enabled=false` 时整个 `AgentWriteController` 不注册（`@ConditionalOnProperty`），生产环境不暴露攻击面。

---

## 9. 与 Graph 的接入

```
design → code → selfReview → [门禁] → approval → END
```

- `code` 节点：输入 `DesignSpec`，跑「模型 + 4 个写工具」的循环，输出 `workspaceId` / `changes`
- `selfReview` 节点：**确定性**检查变更集——是否为空、是否碰禁写路径、diff 是否疑似含凭据、diff 是否被截断。不交给模型自评
- 门禁不通过 → 回到 `code` 继续改**同一沙箱**（靠 `workspaceId` 复用，避免变更集碎片化），上一轮问题通过 `reviewFeedback` 注入指令；最多重试一轮，仍失败则转人工，防止 `code ↔ selfReview` 无限循环烧 token

**双图设计**：`requirementToDesignGraph` 保持原行为；`requirementToCodeGraph` 仅在写工具开启时注册。原因是 `CodeService` / `WorkspaceRegistry` 都受 `app.agent.write.enabled` 控制——若直接把 `CodeNode` 注入原图，默认配置下连设计流程都启动不了。

**两条审批路径并存**：

1. 老入口 `POST /api/workflow/implement/{sessionId}` / `/from-spec` 不传 `pauseForApproval`，`approval` 节点直通，图结束于变更集就绪，审批仍走 `/api/agent/workspaces/{id}/submit|approve|commit|push|pull-request`。
2. 新入口 `/api/workflow/approvals/start` 传 `pauseForApproval=true`，`ApprovalNode` 用 `MemorySaver` + `InterruptableAction` 在图内挂起；`decide` 通过 `updateState` + `withResume()` 恢复，恢复后复用既有 `freeze()` / `approve()` 发放一次性 token。

一次性 token **不写进图状态**，只在 `decide` 的响应里返回。图内不放 git 能力这条原则不变。

**threadId 归属绑定**：`start` 时把线程绑到请求头 `X-User-Id`（缺失时默认 `anonymous`），`status` / `decide` 在访问图状态前先校验归属，越权返回 403 且不泄漏 `workspaceId` / 变更集 / token。threadId 一经占用不可复用，防止读到 `MemorySaver` 里的旧检查点。

**sessionId 归属绑定**：归属强制点在 `RequirementAnalysisService`——`start` 在创建会话**之前**绑定 `X-User-Id`（身份为空直接 403，不产生无主会话、不白烧模型调用），`answer` / `getSession` 先校验归属再读内存。所有入口（`intake` / `answer` / `snapshot`、`/design/{id}`、`/implement/{id}`、带 sessionId 的审批 `start`）都只能拿到已校验身份的方法签名，Controller 另留一层边界校验做纵深防御。`SessionOwnership` 采用 **fail-closed**：未绑定的会话一律拒绝，将来新增入口若漏绑，后果是"会话不可访问"而不是"会话公开"。sessionId 由服务端 UUID 生成，客户端无法指定，绑定用于防猜到 UUID 后越权读取访谈内容或消费已通过的 Spec。身份解析 `RequestIdentity` 是全局组件，写工具关闭时访谈接口同样可用。

生产环境应设 `AGENT_REQUIRE_IDENTITY=true`，并由可信网关覆盖客户端传入的同名头；服务若直接暴露在公网，客户端可自行伪造该头，归属校验只能防「猜到 ID」，不能防身份伪造。

---

## 10. 测试计划

| 测试 | 验证点 |
| --- | --- |
| `WorkspaceSandboxTest` | 建→写→主仓库 `git status` 干净→丢弃→`git worktree list` 复原 |
| `SandboxPathGuardTest` | `../../etc/passwd`、`C:\Windows\x`、`.git/hooks/pre-commit`、`.github/workflows/ci.yml`、`pom.xml` 全部拒绝 |
| `SecretScanTest` | 写入含 `sk-`、`BEGIN PRIVATE KEY` 被拒且磁盘无痕迹 |
| `ReplaceInFileTest` | `oldText` 不存在 / 多处匹配 → 报错不落盘；CRLF 保持 |
| `ChangeSetTest` | diff 统计正确；超上限拒绝 |
| `ApprovalGateTest` | 未审批 commit → 403；审批后改文件 → diffHash 不匹配 → 拒绝；token 过期 → 拒绝 |
| `WriteToolsDisabledTest` | `enabled=false` 时 bean 不存在、端点 404 |
| 集成 | `@SpringBootTest` 起上下文不报错 |

沿用已有教训：测试 teardown 临时目录 `deleteOnExit` 兜底；`@AutoConfigureMockMvc` 包名是 Boot 4 的新包。

---

## 11. 实施分期

| 阶段 | 内容 | 可独立验收 |
| --- | --- | --- |
| P1 | `WorkspaceSandbox` + `SandboxPathGuard` + 4 个写工具 | curl 让模型改一个 README，主仓库不受影响 |
| P2 | `ChangeSet` + 审批 REST + 本地 commit | 完整走一遍：改→看 diff→审批→提交→丢弃 |
| P3 | 挂 Graph `code` + `selfReview` 节点 | 从需求一路跑到待审批变更集 |
| P4 | push + PR | 需远程仓库与凭证，当前仓库无 remote，一期只留接口 |

建议按 P1 → P2 先落地，跑通再进 P3。

---

## 12. 风险与不做的部分

| 风险 | 应对 |
| --- | --- |
| Windows 路径含中文（当前路径 `D:\公司\code\...`） | git 2.55 实测可用；worktree 目录用 ASCII 名 `ws-{uuid}`，不用项目名 |
| worktree 删除时文件被占用（H2 踩过） | 删除重试 3 次 + 启动时清理残留 |
| 模型产出编译不过 | 一期靠人工看 diff；二期加 `verifyBuild` 白名单命令 |
| 磁盘增长 | 会话数上限 + 启动清理 `CREATED` 超 24h 的孤儿沙箱 |
| **新建空仓库时 PR diff 偏大** | `auto_init=true` 保证 main 存在能建 PR，但远程 main 只有初始 README，本地项目分支未推上去时 PR 会显示「整个项目」作为新增。要拿到干净的增量 diff，需先把本地分支推到远程并把 `GITHUB_PR_BASE` 设为该分支名 |

**明确不做**：

- 不给模型 `runCommand`（任意命令执行是新攻击面，且和「写工具」是两件事）
- 不做多会话并发写同一分支的冲突合并（worktree 各自独立分支，冲突留给人）
- 不自动 rebase、不自动解决冲突

---

## 13. 已确认决策

| 议题 | 结论 |
| --- | --- |
| 写工具默认状态 | 默认关闭 `enabled: false`，验证时用 `AGENT_WRITE_ENABLED=true` 显式开启 |
| 写代码用哪个模型 | 复用当前 `ChatClient`（DeepSeek），不单独配置 `write.model` |
| P4 PR 环节 | 直接接 GitHub，代码已实现（`GitHubClient`），需 `GITHUB_TOKEN` 与 owner/repo |

---

## 14. 实现进度

### 已完成（P1 + P2）

| 组件 | 职责 |
| --- | --- |
| `WriteProperties` | `app.agent.write.*` 配置绑定 |
| `GitCommand` | 唯一执行 git 的入口，`GIT_TERMINAL_PROMPT=0` + 超时 60s |
| `WorkspaceSandbox` | worktree 生命周期、变更集采集、diff 指纹、base 漂移检测 |
| `SandboxPathGuard` | 只读守卫 + 写向规则（CI/依赖/容器/密钥/扩展名白名单）+ 凭据扫描 |
| `SessionBudget` | 单文件行数、文件数、体积配额 |
| `ManagedWorkspace` | 状态机（CREATED/DIRTY/PENDING/APPROVED/COMMITTED）+ 审批凭证 |
| `RepositoryWriteTools` | 4 写 2 读，按会话绑定沙箱 |
| `WorkspaceRegistry` | 沙箱注册表 + 启动清理孤儿 worktree + 关闭时清理 |
| `ChangeSet` / `FileChange` | 变更集与逐文件摘要 |
| `DeliveryService` | 冻结 → 审批 → commit → push → PR |
| `GitHubClient` | 仓库自建、PR 创建；token 只从环境变量读，占位符视为未配置 |
| `CodeService` | 模型 + 写工具的 ReAct 循环，变更集自动采集 |
| `AgentWriteController` | 9 个端点，`enabled=false` 时整类不注册 |
| `.env.example` / `.env.local` | 可提交的配置模板 / 本机密钥文件；P4 两项按常见做法预填一版 |

### 测试

`WorkspaceSandboxTest`(8)、`SandboxPathGuardTest`(9)、`RepositoryWriteToolsTest`(14)、`ApprovalFlowTest`(9)、`WriteToolsDisabledTest`(4)。

### 环境注意

Maven 默认指向 JDK 8（`platform encoding: GBK`），会把 UTF-8 源码读成乱码。编译前必须：

```bash
export JAVA_HOME="/c/Program Files/Microsoft/jdk-21.0.13.103-hotspot"
```

`pom.xml` 里已显式配置 `maven-compiler-plugin` 的 `<encoding>UTF-8</encoding>` 作为兜底。

另外两处实测修正：

- **中文路径可用**：在当前 `D:\公司\code\全流程开发系统` 上实测 `git worktree add` 正常，沙箱内新建的文件只出现在沙箱里，主仓库不受影响。
- **`data/` 需要忽略**：沙箱目录放在项目内 `./data/workspaces`，会被主仓库识别为未跟踪目录。`.gitignore` 已补 `data/`（同时解决 H2 数据库文件被 git 看到的问题）。

### 已完成（P3：Graph 接入）

| 组件 | 职责 |
| --- | --- |
| `CodeNode` | 设计通过后编码；自审回流时复用同一 `workspaceId` 并注入 `reviewFeedback` |
| `SelfReviewNode` | 确定性审查变更集，判定通过/回流/转人工，最多重试一轮 |
| `CodeWorkflowConfig` | 全流程图 `requirementToCodeGraph`，仅在写工具开启时注册 |
| `WorkflowCodeController` | `/api/workflow/implement/{sessionId}` 等入口，同样受开关控制 |

公共前半段抽到 `SdlcWorkflowConfig.keyStrategies()` / `addFrontHalf()`，两张图复用；原图拓扑与行为不变。

测试：`SelfReviewNodeTest`(7)、`CodeNodeTest`(3)、`CodeWorkflowGraphTest`(3)，覆盖正常通过、空变更、禁写路径、凭据扫描、diff 截断、回流重试与上限转人工。

### 已完成（P5：可选增强）

| 组件 | 职责 |
| --- | --- |
| `CompileCheckProperties` / `CompileCheckService` | 白名单编译校验，沙箱内执行、去凭证、限时、输出截断 |
| `ApprovalNode` | `AsyncNodeActionWithConfig` + `InterruptableAction`，仅 `pauseForApproval=true` 时挂起 |
| `WorkflowApprovalController` | `/api/workflow/approvals/start|{threadId}|{threadId}/decide` |
| `CodeWorkflowConfig` | 全流程图加 `approval` 节点与 `MemorySaver`，自审通过才进入审批 |

**一个实测坑**：`graph.invoke()` 中断时返回的是 `InterruptionMetadata` 输出，但 `getPendingInterruption(threadId)` 查不到。跨请求的挂起索引由 Controller 自己登记，不能依赖该 API；恢复仍用官方的 `updateState` + `withResume()`。

**限制**：`MemorySaver` 与 `SessionOwnership` 都是进程内的，应用重启后未决审批丢失、会话归属映射清空；身份头 `X-User-Id` 必须由可信网关注入，否则客户端可伪造身份（详见第 9 节）。访谈会话本身也仍在内存里，重启后会话数据一并丢失。

### 待做

无明确待做项。

---

## 15. 验证方式

DeepSeek 配置已写入 Windows **用户级环境变量**；由于 Windows 新进程不会立即继承 `setx` 后的值，另备了 `sdlc-agent/.env.local`（被 `.gitignore` 忽略，模板为同目录 `.env.example`）+ `run-local.sh`，让变量无需重开终端即可生效。P4 的 token 与仓库名也在其中按常见做法预填了一版，详见第 16 节。

```bash
# 校验：JDK 21、DeepSeek 三项、写工具默认关、P4 就绪度
bash run-local.sh --check

# 启动；需要写工具时临时打开，不改动任何默认值
AGENT_WRITE_ENABLED=true bash run-local.sh
# P4 端到端：AGENT_WRITE_ENABLED=true AGENT_PUSH_ENABLED=true AGENT_PR_ENABLED=true bash run-local.sh

# 1. 建沙箱
curl -X POST localhost:18080/api/agent/workspaces
# {"workspaceId":"ws-xxxx","branch":"ai/ws-xxxx","baseCommit":"..."}

# 2. 让模型写
curl -X POST localhost:18080/api/agent/workspaces/ws-xxxx/implement \
  -H 'Content-Type: application/json' \
  -d '{"instruction":"在 README.md 末尾加一节「快速开始」，说明如何构建与运行"}'

# 3. 看变更集
curl localhost:18080/api/agent/workspaces/ws-xxxx/changes

# 4. 冻结 + 审批
curl -X POST localhost:18080/api/agent/workspaces/ws-xxxx/submit
curl -X POST localhost:18080/api/agent/workspaces/ws-xxxx/approve
# {"token":"...","diffHash":"..."}

# 5. 提交
curl -X POST localhost:18080/api/agent/workspaces/ws-xxxx/commit \
  -H 'Content-Type: application/json' -d '{"token":"...","message":"docs: 新增快速开始"}'

# 6. 推送 + PR（需 GITHUB_TOKEN / AGENT_PUSH_ENABLED / AGENT_PR_ENABLED）
curl -X POST localhost:18080/api/agent/workspaces/ws-xxxx/push
curl -X POST localhost:18080/api/agent/workspaces/ws-xxxx/pull-request \
  -H 'Content-Type: application/json' -d '{"title":"docs: 新增快速开始"}'

# 7. 丢弃（不提交的话）
curl -X DELETE localhost:18080/api/agent/workspaces/ws-xxxx
```

全程 `git status` 在主仓库应当始终保持干净。

---

## 16. P4 默认配置（预填一版）

`GITHUB_TOKEN` 与仓库名按常见做法预填。模板 `sdlc-agent/.env.example` 可提交，本机 `sdlc-agent/.env.local` 被忽略（`git check-ignore` 已验证）。

| 项 | 预填值 | 理由 |
| --- | --- | --- |
| `GITHUB_REPO` | `sdlc-agent` | 仓库名取项目名，与 `spring.application.name` 一致 |
| `GITHUB_OWNER` | 空 | owner 由 token 调 `/user` 自动解析，不用手填，也不会填错 |
| `GITHUB_PR_BASE` | `main` | PR 默认目标集成分支 |
| `GITHUB_TOKEN` | `REPLACE_ME` | 凭证不能编造；这是占位符，必须替换 |
| `AGENT_PUSH_ENABLED` / `AGENT_PR_ENABLED` | 不写进文件，保持 `false` | 遵守「默认关」，需要时临时 `export` |

`GitHubClient.isPlaceholderToken()` 把 `REPLACE_ME`、`your-token`、`${...}`、`ghp_xxx` 等视为未配置：`configured()` 返回 false、`send()` 快速失败并提示替换、push 侧不会把假 token 注入 git 凭证。

这一点不只是洁癖：不识别占位符时，`configured()` 会返回 true，随后拿假凭证请求 `/user` 拿到 401，最终报出「无法确定 GitHub 仓库」——把「token 没换」误诊成「仓库名没配」，排查方向完全跑偏。

**替换 token 后才会真正执行 P4。** 推荐细粒度 token，最小权限：`Contents(read+write)`、`Pull requests(read+write)`、`Metadata(read)`。不要写进 `application.yml`、不要提交、不要贴进聊天记录。

```bash
# 一次性：把 .env.local 里的 REPLACE_ME 换成真实 token
# 临时打开全部开关（不改动任何默认值）
AGENT_WRITE_ENABLED=true AGENT_PUSH_ENABLED=true AGENT_PR_ENABLED=true bash run-local.sh
```

**已知限制**：`ensureRepository()` 用 `auto_init=true` 建私有仓库，远程 `main` 只有初始 README；而本地 worktree 基于 `feature/agent-write-tools`（`base-branch: HEAD`）。此时 PR 到 `main` 会把整个项目显示成新增。要拿到干净的增量 diff：先把本地 base 分支推到远程，再把 `GITHUB_PR_BASE` 改成该分支名。

**已有仓库的替代做法**：给主仓库配 `git remote add origin https://github.com/<owner>/<repo>.git`，`resolveRepo()` 会优先从 remote url 解析 owner/repo，此时 `GITHUB_REPO` / `GITHUB_OWNER` 可以不填。

---

## 17. 端到端验证结果（2026-12-08）

仓库：https://github.com/Kevin-Young-2024/sdlc-agent （Private，空仓库起步）
PR：https://github.com/Kevin-Young-2024/sdlc-agent/pull/1

| 步骤 | 结果 |
| --- | --- |
| 配 remote + 推 `main` / `feature/agent-write-tools` | 成功，两分支同点 `ccdcbcc` |
| 建沙箱 + 模型写 `README.md` | 1 文件 +22 行，主仓库 `git status` 全程为空 |
| 冻结 + 审批（diffHash 绑定） | 通过 |
| commit | `6f0946d` |
| push | 成功，远程分支 `ai/ws-1e0de5ec37ba` |
| PR | #1，head → main，1 commit / 1 文件 / +22 -0 |

**关键发现**：本机 Windows Git 凭证管理器已登录 GitHub，HTTPS push 不需要 `GITHUB_TOKEN`；token 只在 REST API（建 PR、查 PR）时必需。

**验证占位拦截**：token 仍为 `REPLACE_ME` 时调用建 PR，返回 HTTP 400「GITHUB_TOKEN 仍是模板占位符」，错误可操作，不会误报成仓库配置问题。

---

## 18. P3 全流程图端到端验证（2026-12-08）

用 `POST /api/workflow/implement/from-spec` 跑真实全流程（需求打分 → 设计 → 编码 → 自审）：

```
total=92, passed=true
workspaceId=ws-5bbdb2f511ad
reviewPassed=true, reviewRound=1, reviewEscalated=false, reviewIssues=[]
changes.files=[README.md]
needHumanReview=true   // 设计自审提示的人工确认项，仅作信息，不阻断
```

测试沙箱已通过 `DELETE /api/agent/workspaces/{id}` 丢弃，主仓库工作区无残留。

**一个环境坑**：首次调用在 DesignNode 的模型请求处报 `OpenAIInvalidDataException: Error reading response`，根因是 `okhttp3 ... StreamResetException: stream was reset: CANCEL`——代理的 HTTP/2 抖动，不是图逻辑问题；原样重试即成功。排查时先看堆栈根因，不要急着改 Graph。

**测试**：全套 128 个用例通过（123 执行 + 5 集成跳过），比接入前多 13 个。另外带 `AGENT_WRITE_ENABLED=true` 实际启动过应用，确认两张 `CompiledGraph` bean 的 `@Qualifier` 注入无歧义。

---

## 19. P5 增强验证结果（2026-12-08）

**编译白名单**：`CompileCheckServiceTest`(7) 覆盖命中成功、失败退出码/输出、后缀未命中、标记文件缺失、总开关关闭、shell 拒绝、凭证剔除；`SelfReviewCompileTest`(3) 确认编译失败会让自审回流、"没跑编译"不算失败。

**断点续跑**：`ApprovalNodeTest`(4) 在真实 `StateGraph` + `MemorySaver` 上跑通挂起 → `updateState` → `withResume()` → 完成，覆盖批准、驳回、不暂停直通、已有决策不二次中断。

**REST 端到端**（`POST /api/workflow/approvals/start`）：

```
threadId      = approval-431df9e5-ea88-45cf-bba3-5698cfa4b9d0
status        = WAITING_APPROVAL
workspaceId   = ws-0c852462aad5
files         = [README.md]  (+8/-0)
```

`GET /{threadId}` 返回 `waiting=true, node=approval`；`POST /{threadId}/decide` 提交 `approved` 后返回 `approvalStatus=APPROVED` 和一次性 `approvalToken`，再次查询 `waiting=false`。主仓库无沙箱残留，测试沙箱已丢弃。

**环境坑**：v4-pro 在这轮验证中连续三次触发 `StreamResetException: stream was reset: CANCEL`（代理 HTTP/2 抖动，直接调 API 正常）。临时切到 `deepseek-flash` 后一次通过，验证完已把 `.env.local` 恢复为 `deepseek-v4-pro`。这与 Graph 逻辑无关。

**全套测试**：142 个用例通过（137 执行 + 5 集成跳过），比 P3 多 14 个。

---

## 20. P6：threadId 多用户归属校验（2026-12-08）

**问题**：`threadId` 是恢复凭证，原先只校验存在性——猜到 ID 的人可查询他人变更集、提交决策并拿到一次性 token。

**实现**：不引入认证框架，用网关注入的 `X-User-Id` 做轻量归属绑定。

| 组件 | 职责 |
| --- | --- |
| `ApprovalIdentity` | 解析 `X-User-Id`，trim、限长 128；缺失时默认 `anonymous` 或按配置拒绝 |
| `ApprovalOwnership` | `threadId → owner` 进程内绑定，一经占用不可复用 |
| `ForbiddenException` | 403，响应体只有 `error`，不含 `workspaceId` / 变更集 / token |

`start` 在跑图**之前**绑定归属（冲突时不覆盖他人检查点、不白烧模型调用）；`status` / `decide` 在访问图状态**之前**校验归属。越权一律 403，且无法借错误信息探测线程是否存在。

**配置**：

```yaml
app.agent.write.auth:
  require-identity: false   # AGENT_REQUIRE_IDENTITY=true 时缺失身份头直接 403
  anonymous-user: anonymous
```

**部署约束（重要）**：`X-User-Id` 必须由可信网关/反向代理注入并覆盖客户端同名头。若服务直接暴露公网或客户端可自行指定该头，归属校验只能防「猜到 threadId」，**不能防身份伪造**。这是部署侧责任，代码无法独自解决。

**未覆盖**：访谈会话 `sessionId` 尚未做归属绑定，当前只保护 `threadId`。`MemorySaver` 与归属映射同为进程内状态，重启后未决审批丢失。

**测试**：新增 21 个用例——`ApprovalIdentityTest`(6)、`ApprovalOwnershipTest`(6)、`WorkflowApprovalOwnershipTest`(6，含越权不触碰图/检查点)、`ApprovalHttpSecurityTest`(3，真实 HTTP 层确认 header 解析与 403 无泄漏)。全套 163 个用例通过（158 执行 + 5 集成跳过）。

---

## 21. P7：sessionId 归属绑定（2026-12-08）

**实现**：身份解析从写工具专属的 `ApprovalIdentity` 提升为全局 `RequestIdentity`（`com.example.sdlc.identity`），写工具关闭时访谈接口同样可用；`IdentityProperties` 保留历史前缀 `app.agent.write.auth`，配置无需迁移。

| 组件 | 职责 |
| --- | --- |
| `RequestIdentity` | 全局解析 `X-User-Id`，缺失默认 anonymous，限长 128 |
| `SessionOwnership` | `sessionId → owner` 进程内绑定，与 `ApprovalOwnership` 同构 |

`intake` 在 `service.start()` 后绑定归属（身份先解析，避免强制模式下白烧模型调用）；`answer` / `snapshot` 以及 `/design/{id}`、`/implement/{id}`、带 sessionId 的审批 `start` 都在读会话前校验归属。sessionId 由服务端 UUID 生成，客户端无法指定，绑定用于防猜到 UUID 后越权读取访谈内容或消费已通过的 Spec。

**顺带修了一个既有缺陷**：`GET /api/requirements/{sessionId}` 原先把 `InterviewSession` 直接交给 Jackson，但其 accessor 是 `id()` 形式而非 `getId()`，实际响应一直是 `{}`。Controller 现在显式组装 `id / round / status / spec / score / transcript` 字段。

**测试**：新增 11 个用例——`SessionOwnershipTest`(5)、`RequirementControllerOwnershipTest`(5，HTTP 层越权 403 且不泄漏 transcript/spec)、`WorkflowApprovalOwnershipTest` 增加 sessionId 越权场景(1)；`ApprovalIdentityTest` 重命名为 `RequestIdentityTest`。全套 **174 个用例通过**（169 执行 + 5 集成跳过）。

---

## 22. P8：归属强制点下沉到 Service（2026-12-08）

**P7 留下的问题**：归属校验写在 Controller 里，Service 层完全不设防；`requireOwner` 对未绑定会话直接放行（fail-open）。前者意味着任何新入口（CLI、批处理、消息队列、Graph 内部调用）都能绕开校验；后者意味着任何一条漏绑的创建路径都会让会话变成公开可访问。

**改动**：

| 项 | 之前 | 现在 |
| --- | --- | --- |
| 强制点 | Controller 逐个判断 | `RequirementAnalysisService` 的 `start` / `answer` / `getSession` |
| 方法签名 | `start(req)` / `answer(id, text)` / `getSession(id)` | 全部追加 `owner` 参数，漏传编译不过 |
| 未绑定会话 | 放行 | 403（fail-closed） |
| 重复绑定 | 覆盖归属 | 同 owner 幂等；他人占用则 403 |
| 包位置 | `com.example.sdlc.graph` | `com.example.sdlc.identity`（`SessionOwnership`、`ForbiddenException` 一起迁移，消除 identity → graph 反向依赖） |

`start` 在**创建会话之前**绑定：身份为空直接拒绝，不会留下"已创建但无主"的会话，也不会白跑一次模型调用。Controller 仍保留一层归属校验，作为进入业务前的快速拦截（越权不触达 Service、不触达模型）。

新增 `release(sessionId)`，供会话结束/归档时清理进程内映射；目前尚无自动淘汰，映射与会话同生命周期（都随重启清空）。

**测试**：新增 `RequirementAnalysisServiceOwnershipTest`（6 个用例，含"绕过 Controller 直接读会话仍被拒""他人推进在进模型前被拦""空身份不产生会话"）；`SessionOwnershipTest` 增加 fail-closed / 重复绑定 / release 场景（7 个）；`RequirementControllerOwnershipTest` 改为验证身份透传到 Service。全套 **182 个用例通过**（177 执行 + 5 集成跳过）。

---

## 23. P9：网关身份签名 + 会话 TTL 淘汰（2026-12-08）

### 23.1 身份签名（防伪造，不只是防猜 ID）

P8 之后归属校验已经闭环，但身份仍来自客户端自报的 `X-User-Id`——猜到别人的 ID 就能冒充。现在改成网关签名：

```
X-User-Id:        alice
X-User-Timestamp: 1765000000                       (Unix 秒)
X-User-Signature: hex(HMAC-SHA256(secret, userId + "\n" + timestamp))
```

| 防线 | 做法 |
| --- | --- |
| 防篡改 | 签名覆盖 userId 与 timestamp，改任一字段即失效 |
| 防重放 | 时间戳超出 `signature-tolerance`（默认 5 分钟）直接拒绝 |
| 防时序攻击 | `MessageDigest.isEqual` 常量时间比较，不泄漏有效前缀长度 |
| 防配置疏漏 | **缺密钥 fail-closed**：签名模式下密钥缺失时全部拒绝，不降级放行 |

`signature-required` **默认 true**。本地直连没有网关签名，`run-local.sh` 会显式设成 false；要验证签名链路就 `AGENT_REQUIRE_SIGNATURE=true IDENTITY_SIGNING_SECRET=xxx bash run-local.sh`。裸请求头模式会打一条 WARN，说明它只能防猜 ID。

**踩到的一个真实陷阱**：我原本想把三个请求头封装成一个 `IdentityHeaders` record 参数，减少每个端点的重复声明。写完 HTTP 测试发现全部返回"缺少身份请求头"——Spring 并不把 record 组件上的 `@RequestHeader` 当作请求参数，而是把整个对象当请求体，**静默绑成 null**。`@RequestHeader` 的 `@Target` 也只允许方法参数，放字段上直接编译失败。这个陷阱危险的地方在于它不会报错，只会让校验以"缺头"的形式误判——如果当初写成"缺头就放行"，签名校验就整体失效了。最终保留逐参数声明，用 `IdentityHeaders.of(...).resolve(identity)` 收敛成一行。

### 23.2 会话 TTL 淘汰

会话与归属映射都在内存里，原先无界增长。新增 `InterviewSessionStore` 统一管理：

| 状态 | 默认 TTL | 理由 |
| --- | --- | --- |
| `INTERVIEWING` / `REFINING` | 2h | 还在用的会话，超时短一些 |
| `PASSED` | 24h | 后续还要被设计/编码阶段消费 |
| `ESCALATED` | 12h | 不再推进，但可能有人来看结论 |

- **访问即续期**：`get()` 命中后刷新 `lastAccessAt`，活跃会话不会被误淘汰。
- **绑定同生共死**：淘汰时同步 `ownership.release()`，避免"归属残留 → 访问已删会话被判越权"。
- **批量上限**：单轮最多 `batch-size`（默认 500），剩余留到下一轮，避免长停顿。
- **定时任务**：`SessionEvictionTask` + `@Scheduled`，异常只记日志不取消后续调度。

**一个必须修的细节**：`InterviewSession.touch()` 原先内部调 `Instant.now()`，而 TTL 判定用注入的 `Clock`。两个时钟不一致时，测试里"每 90 分钟访问一次"会被判成过期——这不只是测试问题，任何自定义时钟的部署都会误杀活跃会话。已改为 `touch(Instant)` 由仓库传入同一个时钟。

### 23.3 顺带收紧

`ApprovalOwnership.requireOwner` 与 `SessionOwnership` 对齐改为 fail-closed（未绑定即 403）。同时给 `start` 补了终态释放：未挂起（同步跑完）的线程立即 `release`，否则 fail-closed 下会留下一个永远访问不了的"已绑定"线程。

### 23.4 验证

- 签名拒绝路径（真实 HTTP）：自报身份无签名 → 403「缺少签名时间戳」；伪造签名 → 403「签名无效」；过期时间戳 → 403「已过期或时间超前」。
- 签名通过路径：正确签名 → 200，会话正常创建。
- **跨用户隔离**：bob 持有**合法签名**查询 alice 的会话 → 403「无权访问会话」。
- TTL 淘汰：以 `SESSION_INTERVIEWING_TTL=1s` + 5 秒间隔启动，日志确认 `会话 TTL 淘汰 1 个，剩余 0` 连续执行。
- 测试：新增 30 个用例（签名校验 13、签名 HTTP 层 4、会话仓库 13），全套 **213 个通过**（208 执行 + 5 集成跳过）。

### 23.5 仍未覆盖

- 签名密钥轮换（`kid` 多密钥）未做，改密钥需重启；
- 网关与服务时钟不同步会导致 5 分钟窗口内的合法请求被拒，需 NTP；
- 会话仍在内存，重启后会话、归属、未决审批一起丢（TTL 不改变这一点）。

---

## 24. P10：会话与审批断点持久化（2026-12-08）

### 24.1 会话落库

| 层 | 组件 | 职责 |
| --- | --- | --- |
| 接口 | `InterviewSessionRepository` | 存/取/删 + 按访问时间过滤，只关心序列化 |
| 生产 | `JdbcInterviewSessionRepository` | H2 `interview_session` 表，MERGE 幂等 |
| 测试 | `InMemoryInterviewSessionRepository` | 行为一致但不跨重启，做深拷贝防外部改内部实例 |
| 编排 | `InterviewSessionStore` | 内存为主 + 写库；TTL、归属、续期都在这里 |
| 启动 | `SessionBootstrap` | `ApplicationRunner` 里恢复，失败不拦启动 |

写库时机：**创建、首轮对话、每轮追问、过门、回炉、转人工**——即每次状态变更后同步 MERGE。这是有意选的"每次同步写"而不是批量回写：会话量小，丢一次变更的代价比多一次写库高。

`spec` / `score` 以 JSON 存 CLOB 而不是拆成固定列。它们是与模型交互的契约对象，字段会随需求演进，拆列会导致频繁改表。

**写库失败不阻断业务**，只记 ERROR。访谈不该因为一次 DB 抖动就失败，但必须留下可查痕迹。

### 24.2 审批断点持久化

三处改动缺一不可：

1. **检查点**：`MemorySaver` → 官方 `H2Saver`（同一 DataSource，`CREATE_IF_NOT_EXISTS` 自建表）。`app.session.store=memory` 时退回内存。
2. **挂起索引**：原本是 Controller 里的 `ConcurrentHashMap`，重启即丢。现在落 `approval_thread` 表，`status`/`decide` 从库里读。
3. **归属绑定**：`ApprovalOwnership` 仍是进程内状态，新增 `ApprovalRecoveryBootstrap` 在启动时按库里的 owner 重建，并清理超过审批有效期的僵尸记录。

不做第 3 步的话，重启后 fail-closed 会拒绝所有人——断点存了却谁也恢复不了。

### 24.3 一个必须修的连带问题：沙箱被停机主动销毁

前两步做完后实测，重启后 `decide` 报"沙箱不存在"。根因不是持久化没做对，而是 `WorkspaceRegistry.@PreDestroy` 会在应用停止时 `destroy()` 所有 worktree——检查点还在，沙箱里的变更集已经被删了。

改正：

- **停机不再销毁**：只清内存引用，日志说明"保留 N 个沙箱以便重启后恢复"；
- **停机后可重新挂载**：新增 `WorkspaceSandbox.reattach()`，按 id/branch 把磁盘上的 worktree 接回注册表，并 `git worktree repair` 兜住"进程被 kill 导致未登记"的情况；
- **启动清理改为只清 7 天前的孤儿**：原来是无差别删除所有 `ws-*` 目录，会把即将恢复的沙箱一起删掉；
- **`decide` 自动重新挂载**：`issueApproval` 前先看目录是否还在，在就 reattach。

重新挂载后的 base 漂移检测也要改：`baseCommit` 此时是 merge-base，不能直接和 base 的 tip 比，改成判断"base 的 tip 是否仍是当前 HEAD 的祖先"。

### 24.4 验证

真实重启（停进程 → 重启 → 继续操作），不只是单测：

| 场景 | 结果 |
| --- | --- |
| 建会话 → 停 → 启 → 查 | `从存储恢复 1 个访谈会话`，HTTP 200，`round=1`、访谈记录完整 |
| 重启后归属 | alice 200 / bob 403，说明归属随会话一起恢复 |
| 建审批断点 → 停 → 启 → 查 | `恢复 1 个待审批线程的归属绑定`，`waiting=true`，变更集与 diffHash 一致 |
| 重启后 `decide approved` | 返回 `APPROVED` + 一次性 token |
| 用该 token `commit` | 成功，`commitSha=cfa8704` |

测试：新增 19 个用例（会话持久化 10、JDBC 仓储 5、沙箱重新挂载 4），全套 **232 个通过**（227 执行 + 5 集成跳过）。

### 24.5 仍未覆盖

- 会话仓储只做 H2，没有多实例共享锁：多副本部署时同一 sessionId 可能被两个实例同时推进；
- `approval_thread` 的僵尸清理依赖启动扫描，长时间不重启的实例不会自动回收；
- 沙箱目录靠 7 天窗口兜底，异常中断产生的目录最长会残留一周。

---

## 25. P11：并发互斥、僵尸回收与密钥轮换（2026-12-09）

P10 之后还剩四件"不影响主流程、但会在生产上咬人"的事，本轮一并做完。

### 25.1 为什么必须先解决并发，而不是先加功能

一次审批决策串起四步：更新检查点 → 恢复图 → 删挂起索引 → 发放 token。
这四步**没法放进一个事务**——图执行不可回滚。于是并发请求或双实例部署下会出现：

- 两个请求都读到 pending 记录 → 都恢复成功 → 后完成的把索引删掉；
- 表现为"两个 200、token 多签一次、预算扣两遍"，**不报错**；
- 沙箱层面还可能两个进程同时 `git add` / `commit`，把 worktree 踩坏。

请求内的状态检查挡不住这个（两边都是合法请求），只能在最前面加互斥。

### 25.2 库内 CAS 租约（`WorkflowLease` + `workflow_lease` 表）

| 设计点 | 选择 | 理由 |
| --- | --- | --- |
| 仲裁位置 | 数据库主键，不用 Redis | 不引入新依赖；单实例等价于一把锁，多实例靠主键做仲裁 |
| 占用表示 | `expires_at` 时间戳，不用布尔 | 进程被 kill 后到点可被抢占，不会永久卡死 |
| 抢占用什么 | `UPDATE ... WHERE expires_at <= now` + 冲突则 `INSERT` | CAS 语义，插入冲突由主键仲裁，冲突即"别人抢先了" |
| 续期/释放 | 带 `owner` 条件 | 防止误改/误删别人那一行 |
| 对外表现 | 抢不到 → **409**（`LeaseConflictException`） | 400 会让客户端以为参数错了；409 才知道该重试 |

租约键约定为 `approval:<threadId>` 与 `workspace:<id>`，避免各处手拼前缀。

包住的位置：

- `WorkflowApprovalController.start` / `decide` —— 同 threadId 的挂起登记与恢复流程；
- `DeliveryService.submit / approve / reject / commit` —— 沙箱状态机的读写，顺带保证 worktree 不被并发 git 操作踩坏。

**这是一个弱锁**：保证不并发，不保证不重复。默认 5 分钟的时长必须覆盖最长的图恢复耗时，否则慢请求的租约会被下一个请求抢走，互斥就失效了。

### 25.3 僵尸断点从"启动扫一次"改为"周期回收"（`ApprovalSweeper`）

原来清理逻辑埋在 `ApprovalRecoveryBootstrap` 里，只有启动才跑；长跑实例等于从不清理。现在拆成独立的 `ApprovalSweeper`，由 `@Scheduled` 周期驱动（默认 5 分钟，`app.agent.write.approval-sweep-interval-ms`），启动引导只负责恢复。

**一个容易写错的顺序**：必须"先取待删列表 → 再删库 → 最后释放归属"。反过来写的话，删完就查不到 threadId 了，内存里的归属绑定会永久残留——fail-closed 下表现为"绑着但查不到断点"的幽灵记录。

`approval-ttl-minutes` 配成 0 时按 30 分钟兜底：直接按 0 算会把刚挂起的断点当场清掉，比不清理更危险。

### 25.4 一个实测才发现的连带问题：已完成线程重启后被 403

真实重启验证时发现：**已决策完成**的线程，重启后原主人查询是 403。

根因不是新代码，而是 P10 留下的语义空洞：

1. `decide` 成功后删掉 `approval_thread` 行（正确）；
2. `ApprovalOwnership` 里的绑定**没有随之释放**，于是本次进程内 `requireOwner` 仍然通过；
3. 重启后 `ApprovalRecoveryBootstrap` 只按 pending 记录重建绑定 → 该 threadId 没有绑定 → fail-closed → 403。

`requireOwner` 的契约本来就是"先校验归属，再决定要不要看断点"，所以这里 403 是**正确且安全**的行为（应答 `线程没有待处理的审批断点`，与"不是你的线程"同一类结果）。本轮做的是把文档与注释的语义对齐，而不是放松校验——放松就变成 fail-open。

### 25.5 签名密钥轮换（`IdentitySecretRing`）

原先改密钥必须重启，且只能有一把密钥有效，切换窗口内所有请求都会 403。现在支持多把密钥同时有效：

```
AGENT_SIGNING_KEYS=k2=新密钥,k1=旧密钥     # 或 ENV:变量名，密钥不进配置文件
AGENT_CURRENT_KID=k2
X-User-Kid: k2                             # 网关新增一个头，签名算法不用改
```

- **kid 不参与签名计算**，只是"去哪把密钥里找"的索引，网关改动最小；
- 带 kid → 只在该 kid 对应密钥上验；**未知 kid 直接拒绝**，不遍历所有密钥去撞（否则密钥数量就成了攻击面）；
- 不带 kid → 单密钥模式用唯一密钥；轮换模式只认当前密钥，这样旧网关的请求在切完后自然失效，不需要额外开关；
- 两个配置都留空即单密钥模式，协议不带 kid，与未升级网关完全兼容；
- 解析失败 **fail-closed 并报错**，不"少认几把密钥"——静默缺一把会让用它签的所有请求变 403，且极难定位；异常信息里对密钥做掩码。

安全轮换的三步顺序：①服务先同时认新旧 → ②网关改用新 kid 签 → ③删掉旧密钥。

### 25.6 沙箱孤儿目录改为按活跃度回收

原实现只按"创建超过 7 天"判断：真正的活跃断点靠一条粗糙的线保护，而异常中断的目录要残留一周。现在三个条件同时满足才回收：

1. 不在内存注册表里；
2. 没有对应的待审批断点（`approval_thread.workspace_id`）；
3. 目录超过静默期未被触碰（`workspace-orphan-grace-minutes`，默认 2 小时）。

用**目录 mtime**而不是创建时间：写文件、git 操作都会刷新 mtime，正在被用的沙箱不会因为建得早被误删。

两个保守设计：

- 待审批查询失败时，**本轮一个都不清**——宁可占磁盘，也不能删掉别人不可恢复的断点；
- 只处理 `ws-` 前缀目录，人工放进沙箱根目录的东西不碰。

注册表改由 `WorkspaceGovernanceConfig` 声明 bean，用 `Supplier<Set<String>>` 注入"待审批沙箱 id"。这样 workspace 包不必反向依赖 graph 包（否则是循环依赖），审批功能关掉时查询自然退化为空集。

### 25.7 验证

真实启动（`AGENT_WRITE_ENABLED=true`、签名开启、单密钥 `IDENTITY_SIGNING_SECRET`）：

| 场景 | 结果 |
| --- | --- |
| 无签名自报身份 | 403 |
| 带 `X-User-Kid: k9`（单密钥模式下未知 kid） | 403 |
| 正确签名 + 无 kid | 200，会话正常创建 |
| 同一 threadId 重复 `decide` | 首次 200，第二次 **409**（`没有待处理的审批断点`） |
| 以 1 分钟静默期重启 | 清理孤儿沙箱 4 个；仍在待审批的 `ws-1dbf366b5757` 保留；`从存储恢复 1 个访谈会话`、`恢复 1 个待审批线程的归属绑定` |
| 已完成线程重启后查询 | 403（fail-closed 语义，见 25.4） |

测试：新增 **28 个用例**（租约 6、僵尸回收 4、密钥轮换 11、孤儿回收 6、归属拦截补 1），分三批执行（重 git 用例单独跑以避免超时），全套 **259 个通过**（254 执行 + 5 集成跳过）。

### 25.8 仍未覆盖（P14 已全部补完）

> 状态（2026-12-11）：前两项由 P12 补齐（第 26 节），后两项由 P13 补齐（第 27 节）；
> P13 自己在这两项上留下的收尾缺口由 P14 补完，见第 28 节。

- 租约是**库内弱锁**：跨机房高延迟下，5 分钟租约可能不足以覆盖一次慢恢复；也没有续期心跳，超长恢复仍可能被抢占；
- 租约键在成功后不保留，没有"决策幂等表"：同一决策被重放会被判 409，但客户端无法据此区分"上次成功了"还是"别人正在处理"；
- 沙箱 `mtime` 可能被外部备份工具刷新，导致僵尸目录延后回收（只影响磁盘占用，不影响正确性）；
- 密钥轮换只做 HMAC（对称），没有非对称签名与 JWKS 发布，网关仍是唯一可信签发方。

---

## 26. P12：租约续期心跳与审批决策幂等（2026-12-11）

P11 的 25.8 节留了两个尾巴，本轮补齐。两者都不是"加个功能"，而是堵住同一类沉默故障：
请求看起来失败了/成功了，但底层状态已经悄悄走偏。

### 26.1 为什么只加租约还不够

库内 CAS 租约解决了"同一时刻只有一个请求推进"，但有两个前提没保证：

1. **租约时长要覆盖最长恢复耗时。** 图恢复里包含模型调用，慢的时候超过默认 5 分钟并非不可能。
   一旦 TTL 先到，另一个请求就能合法抢走租约，两个流程同时在跑——互斥名存实亡。
2. **凭证必须唯一。** 原实现用 `owner`（即 `X-User-Id`）当凭证。同一用户超时重试时 owner 相同：
   旧请求的迟到 `renew()` 会命中新请求持有的那一行并把它续期，旧请求的迟到 `release()`
   会直接删掉新请求的租约。两个操作都不报错，互斥被静默绕过。

### 26.2 fencing token + 心跳（`WorkflowLease` / `LeaseSession`）

`workflow_lease` 增加 `fence_token VARCHAR(64)`，每次 `tryAcquire` 生成随机 token 写入；
续期和释放都改成 `WHERE lease_key = ? AND fence_token = ?`。续期额外带
`AND expires_at > now`：已经过期的租约即使 token 还在手里也不能"续活"。
表结构通过 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` 增量升级，老行的 token 为 NULL，
自然无法续期/释放，等到点被抢占即可。

心跳由 `LeaseSession` 承担：

- 间隔取 TTL 的 1/3，守护线程，临界区结束 `close()` 时停心跳并凭 token 释放；
- 续期失败（过期、被抢占、数据库异常）只置 `lost` 标志并停止后续续期，不再反复打库；
- 调用方在**不可逆动作之前**（写检查点、发 token、git commit）调 `ensureHeld()`，
  已丢租约就立刻抛 409 停手。已经提交给图的动作无法回滚，这是弱锁的固有边界。

接入点：`start` / `decide` 的整段图执行，`DeliveryService.submit/approve/reject/commit` 的沙箱状态机操作。

### 26.3 决策幂等（`approval_decision` / `ApprovalDecisionStore`）

恢复流程不可回滚，所以客户端超时重试不能真的再跑一遍：那会签发第二个 token、扣两遍预算。
原有 409 只能告诉客户端"冲突"，没法把首次结果还给它。

新增 `approval_decision` 表，按 `(thread_id, idem_key)` 做主键：

- 幂等键来自 `X-Idempotency-Key`，**缺省就是 threadId**——一个线程本来就只允许一次决策，
  因此不升级客户端也能享受重放保护；
- `payload_hash` 是 `decision + note` 的 SHA-256。同键不同载荷返回 409，不会把旧结果错配给新请求；
- 两阶段写入：`reserve` 先落 `IN_PROGRESS`，跑完图再 `complete` 写 `DONE` 和完整响应（含 token）。
  进程在恢复途中被 kill 时，占位记录保留，重试得到 409"正在处理中"，而不是二次推进；
  若失败发生在动图状态之前，则 `abandon` 撤销占位，客户端可原样重试；
- 重放校验归属时以**落库记录的 owner** 为准，不再依赖进程内 `ApprovalOwnership`。
  这也顺带补上了 25.4 留下的语义缺口：重启后原主人查 `status` 能得到 `COMPLETED`，
  别人依然是 403。

`status` 对已决策线程返回 `COMPLETED / DECIDING`；`decide` 重放时响应多一个 `replay: true`，
便于客户端区分首次结果与回放。同一线程换一把幂等键再决策返回 409。

### 26.4 一个只在重启后才暴露的坑

第一次真实验证时：首次 `decide` 200 并拿到 token，同键重放也 200 且 token 相同；
但**重启后** `status` 返回 `DECIDING`，重放返回 409"正在处理中"。
查库发现 `approval_decision` 那一行仍是 `IN_PROGRESS`、`completed_at` 为 NULL。

根因不是逻辑分支，而是**写回没有在方法返回前真正落盘**：图恢复过程中会触碰数据库连接，
紧随其后的 `complete()` 更新受该连接的未提交状态影响，进程被 kill 时回滚；
`reserve()` 发生在图执行之前，所以留下来了。更隐蔽的是服务运行期间重放能读到 DONE——
只有重启才暴露。

修复：`ApprovalDecisionStore` 的所有写操作（reserve/complete/abandon/删除）
走 `TransactionTemplate` 的 `PROPAGATION_REQUIRES_NEW`，强制独立提交，
不跟图恢复的脚步。修完后停机查库为 `DONE`，重启重放返回同一 token。

**结论**：凡是"响应返回后必须可重放"的状态，不能依赖外围事务的默认行为，
必须在方法边界内显式提交并验证一次重启。

### 26.5 验证

真实启动（签名模式开启，H2 文件库）：

| 场景 | 结果 |
| --- | --- |
| 首次 `decide` + `X-Idempotency-Key: idem-key-fixed` | 200，签发 token |
| 同键同载荷重放 | 200，`replay: true`，**同一个 token**，图未二次恢复 |
| 同键不同载荷 | 409"已用于不同的决策" |
| 他人用同键重放 | 403，响应无 token |
| 停机后重启，`status` | 200，`COMPLETED` |
| 重启后重放 | 200，仍返回同一 token |
| 修复前对照 | 重启后变 `DECIDING` / 409（见 26.4） |

测试新增 **14 个用例**（租约 fencing 4、心跳 2、决策仓储 5、控制器重放 5；
另有归属测试参数调整），全套 **273 个通过**（268 执行 + 5 集成跳过），
分三批执行：232 + 31 + 10。中途一次 `RepositoryToolsSecurityTest` 因系统临时文件被占用
偶发失败，单独重跑通过，重跑全批次后全绿。

### 26.6 仍未覆盖

- 决策保留期默认 30 分钟，与审批 token 有效期对齐；超过后重放会变成 409，
  如果需要"隔天还能拿回 token"，得同时延长 token 有效期和保留期；
- `IN_PROGRESS` 占位没有管理员接口，只能等保留期到期由 `ApprovalSweeper` 清理；
- 心跳异常只记录日志并置 `lost`，没有主动中断正在跑的图调用（线程中断对模型调用不可靠）；
- 幂等记录保存的是明文审批 token，数据库备份/日志脱敏策略需把它当凭证对待。

---

## 27. P13：补完文档遗留的六项（2026-12-11）

26.6 与 25.8 里还剩六项"不影响主流程、但会在生产上咬人"的尾巴，本轮一次补齐。
共同点仍然是**沉默失效**：配错了不报错、越权了不报错、token 泄漏了不报错。

### 27.1 决策保留期与 token 有效期联动（26.6 第 1 项）

原来两个值各配各的。若保留期比 token 有效期短，客户端重放时记录已被清扫，拿到的是一个
"查无此决策"的 409，而它以为自己拿回了一个还能用的凭证。

`DecisionRetentionValidator` 在启动时校验 `decisionRetentionMinutes >= git.approvalTtlMinutes`，
不满足就拒绝启动。要"隔天还能拿回 token"就同时调高两个值，配置层面不允许只调一边。
非正数沿用 30 分钟兜底，与 `ApprovalSweeper` 的口径一致。

### 27.2 IN_PROGRESS 决策管理接口（26.6 第 2 项）

新增 `GET /api/admin/approvals/decisions` 列出卡住的占位，`POST /{threadId}/{idemKey}/abandon` 撤销单条。

三个安全约束：

1. **白名单**：只有 `AGENT_ADMIN_USERS` 里列出的身份能进，留空则谁都进不来（fail-closed）；
2. **身份仍走网关签名**：管理员也得有合法签名，不是自报 `X-User-Id: admin` 就能进；
3. **不泄漏 token**：列表只返回 threadId / idemKey / owner / decision / createdAt，
   不返回 response_json；撤销只能碰 IN_PROGRESS，DONE 记录不受影响。

撤销是危险操作（原流程若还在跑，等于放开二次推进），响应里明确带 warning，
并要求运维先确认流程已停止。

### 27.3 节点边界租约检查（26.6 第 3 项）

心跳线程发现租约丢失后只置 `lost` 标志，图节点不检查就会继续调模型、编译、写 git。
新增 `LeaseGuard`：Controller 用 `LeaseGuard.run(session, ...)` 包住整段图推进，把会话放进
ThreadLocal；`CodeNode` / `SelfReviewNode` / `ApprovalNode` 在不可逆动作前 `ensureHeld()`，
租约已丢就抛 409 停手。

没用 `Thread.interrupt()`：对阻塞式模型 HTTP 调用不可靠，还会打断共享线程池里的无关任务。
作用域结束（含异常）一定清理 ThreadLocal，避免线程池复用时把上一个请求的租约带给下一个。

### 27.4 决策响应加密与日志脱敏（26.6 第 4 项）

`approval_decision.response_json` 保存完整响应（含一次性 token），数据库备份、日志导出、
运维查表都会让明文 token 泄漏，而 token 等于提交权限。

`DecisionTokenCipher` 用 AES-GCM 加密整个响应，密文带 `enc:v1:` 前缀，读取时自动识别；
无前缀的历史明文行继续可读，升级不会让旧决策失效。密钥来自 `APPROVAL_DECISION_KEY`（SHA-256 派生为 256 位），
写工具开启而密钥缺失时**拒绝启动**——加密开着却没密钥等于静默明文落库，比直接报错更危险。
随机数每次加密都不同，同一响应两次落库密文不一样。

日志侧确认：现有日志只打印 threadId / 幂等键 / 沙箱 id，异常信息里不含 token，
全局异常处理器只回 `error` 字段，没有新增泄漏点。

### 27.5 沙箱活跃度改用显式标记（25.8 第 3 项）

原来用目录 mtime 判断"多久没碰过"，但备份/同步工具会批量刷新 mtime，
让一个几天没动的僵尸目录看起来"刚刚还在用"，永远逃过回收。

现在每次真正使用沙箱（`create` / `get` / `reattach`）都写 `.activity/{id}` 标记文件，
内容是本服务写入的 ISO-8601 时间；回收时优先读它，老目录没有标记才退回目录 mtime。
标记损坏时保守当成"刚用过"，不删除。

**标记不能写进 worktree 根目录**：`collect()` 会 `git add -A`，写进去会被当成交付内容，
还会破坏审批绑定的 diff 指纹。所以放在与 ws-* 同级的 `.activity/` 隐藏目录，
回收沙箱时同步删标记，避免该目录无限增长。

### 27.6 非对称签名与 JWKS（25.8 第 4 项）

原来只有 HMAC 共享密钥，网关和服务都得知道，泄漏任一端就得整体轮换，且网关是唯一签发方。

新增 `IdentityPublicKeyRing`：kid → RSA / EC 公钥，按实际公钥类型自动选 RS256 / ES256。
签名协议不变（仍覆盖 `userId + "\n" + timestamp`，签名字节用 hex 传），网关只需换用私钥签发并带 kid。

- **并存而非替换**：kid 命中非对称公钥就走 RSA/EC 验签，否则回退 HMAC；未知 kid 一律拒绝，
  不会退化成"不验签"；
- **JWKS 端点** `GET /.well-known/jwks.json` 只发布公钥字段（kid / kty / alg / n,e 或 crv,x,y），
  不含 HMAC 共享密钥或本地私钥；配置有误时返回空 keys 而不是 500，避免暴露内部细节；
- 公钥配置同样支持 `ENV:变量名`，轮换时新旧公钥可同时发布，无需重启。

### 27.7 验证

纯单测 23 个（加密 6、租约守卫 6、配置校验 4、非对称验签 7）+ 集成 17 个
（决策存储 6、管理接口 4、孤儿回收 9）全绿；全套分三批 **304 个通过**（260 + 31 + 13，5 个集成跳过）。

真实启动（签名模式 + 非对称公钥）：

| 场景 | 结果 |
| --- | --- |
| 未配公钥时 `/.well-known/jwks.json` | 200，`{"keys":[]}` |
| 配 RSA 公钥后 JWKS | 200，含 `kid=rsa-1 / kty=RSA / alg=RS256 / n / e`，无私钥字段 |
| RSA 私钥签名 + `X-User-Kid: rsa-1` 访问管理接口 | 200，管理员身份通过 |
| 篡改 userId | 403「身份签名无效」 |
| 未知 kid | 403 |
| 管理员签名访问管理接口 | 200；非管理员签名 | 403「无权访问审批管理接口」 |
| 缺签名访问管理接口 | 403 |
| `decisionRetention=10 < approvalTtl=30` 启动 | 拒绝启动，给出同时调整两个变量的提示 |
| 缺 `APPROVAL_DECISION_KEY` 启动 | 拒绝启动，提示设置环境变量 |

### 27.8 仍未覆盖（P14 已全部补完）

> 状态（2026-12-11）：下列 5 项已在 P14 全部落地，设计与实测见第 28 节。

- 非对称只做验签，本服务不签发身份 token；`local-private-key` 配置项预留但未接入 JWKS 的私钥派生逻辑；
- JWKS 端点无缓存与 `Cache-Control`，对端每次请求都会重新解析公钥配置（成本很低，但高 QPS 下可加缓存）；
- 管理接口没有操作审计日志，撤销动作只在响应里带 warning，若要追责需在对端网关记录；
- 活跃度标记只在 `WorkspaceRegistry` 的几个入口写，直接操作 `ManagedWorkspace` 的旁路不会刷新标记；
- EC 验签的 JWKS 按曲线字段大小补零，自定义曲线未测。

---

## 28. P14：补完 25.8 两项的收尾缺口（2026-12-11）

按"先做 25.8 那两项"的顺序，本轮先把**沙箱活跃度**与**非对称签名/JWKS**这两组在 P13 留下的
收尾缺口补实，再补 27.8 剩余的管理审计。25.8 的 4 项至此全部闭环（前两项见第 26 节）。

### 28.1 沙箱活跃标记：从"三个入口"到"所有使用入口"（27.8 第 4 项）

P13 把判决依据从目录 mtime 换成 `.activity/{id}` 标记文件，但写标记只发生在
`WorkspaceRegistry.create / get / reattach`。**直接拿到 `ManagedWorkspace` 再操作的旁路不刷新标记**：
一个长时间写文件的会话反而会被当成僵尸回收。

现在把刷新能力下沉到沙箱对象本身：`ManagedWorkspace` 持有一个 `Runnable onUse`（由注册表注入），
状态机的每个入口（`tools / ensureWritable / freeze / peek / reject / approve / verifyApproval /
markCommitted / markPushed / isPushed / destroy`）都调一次；`RepositoryWriteTools` 的 6 个工具方法
也在方法开头调一次。刷新失败只记日志，不让业务操作失败。`remove()` 同步删标记，避免 `.activity/` 无限增长。

标记仍放在沙箱目录**外**的同级隐藏目录：写进 worktree 根目录会被 `collect()` 的 `git add -A`
当成交付内容，并破坏审批绑定的 diff 指纹。

### 28.2 本地私钥不再是"预留未接入"（27.8 第 1 项）

`IdentityPublicKeyRing.resolve()` 现在会读 `local-private-key`（裸 Base64 / PEM / `ENV:变量名`），
从 PKCS#8 RSA 私钥取出 modulus 与 publicExponent 构造公钥，用 `local-private-kid`（默认 `local`）
作为 kid 加入验签环，**同时发布到 JWKS**。于是这个配置项真正生效：既能验该私钥签出的请求，也能让对端核对公钥。

三条 fail-closed 规则：

- `local-private-kid` 为空 → 报错；
- kid 与 `verification-keys` 冲突 → 报错，不静默覆盖；
- EC 私钥 → 明确报错要求改用 `verification-keys` 配公钥。PKCS#8 EC 私钥里只有标量 d，
  JDK 没有从它算回公钥点的公开 API；与其让配置静默失效，不如把话说清楚。

"本服务不签发身份 token"保持不变：私钥只用于派生公钥，签发仍在网关。让服务同时持有签发能力
会扩大攻击面，这是设计选择而非缺口。

### 28.3 JWKS 缓存、Cache-Control 与 ETag（27.8 第 2 项）

`JwksController` 现在按**配置指纹**（verification-keys + local-private-key + kid）缓存解析结果，
配置串一变立即失效，另有 `jwks-cache-seconds`（默认 300）兜底 TTL。响应带
`Cache-Control: public,max-age=N` 与内容寻址的强 ETag（keys 的 SHA-256），
`If-None-Match` 命中返回 **304**（支持 `*` 与弱校验 `W/...`）。

两个细节：解析失败返回空 keys 且**不写缓存**，环境变量改好后下一个请求就可见；
304 也带 ETag 与 Cache-Control，不回 body。

### 28.4 EC 曲线按强度选算法（27.8 第 5 项）

原来验签固定 `SHA256withECDSA`、JWKS 固定 `ES256`/`P-256`，P-384 网关用 ES384 签的请求**永远验不过**，
且不报错。现在按曲线字段大小统一映射：

| 位数 | 曲线 | JWK alg | 验签算法 | 坐标字节 |
| --- | --- | --- | --- | --- |
| 256 | P-256 | ES256 | SHA256withECDSA | 32 |
| 384 | P-384 | ES384 | SHA384withECDSA | 48 |
| 521 | P-521 | ES512 | SHA512withECDSA | 66 |

未知曲线直接报错（fail-closed），坐标补零改为按曲线字节数右对齐，超长输入截断高位而不是越界。

### 28.5 管理接口操作审计（27.8 第 3 项）

新增 `approval_admin_audit` 表与 `ApprovalAdminAudit`：记录 actor / action / threadId / idemKey /
outcome / detail / 时间，覆盖 `LIST`、`ABANDON` 的成功、**失败**以及**越权被拒**（含身份解析失败）。
响应带 `auditId`。撤销成功、撤销无目标、白名单拒绝都各有记录，便于追责与发现白名单被探测。

写入走 `PROPAGATION_REQUIRES_NEW` 独立事务——P12 的教训在这里同样适用：审计不能依赖外围事务。
审计失败只记日志并返回 null，不让管理操作本身失败。审计保留期 30 天，由 `@Scheduled` 周期清理，
避免表无界增长（清理同样走独立事务）。

### 28.6 一个实测才看清的边界：H2 文件库 + 强杀进程

真实验证时发现：审计日志打印成功、响应里也有 `auditId`，但**停机后查库 0 行**。
这与 P12 踩过的"响应返回了但没落盘"长得一模一样，所以一路查到底：

1. 用 `AUTO_SERVER=TRUE` 在应用运行时从**另一个进程**连库，能查到刚写入的那一行
   → 独立事务确实提交了，代码没问题；
2. 依次试 `WRITE_DELAY=0`、去掉 `DB_CLOSE_DELAY=-1`、在写入后执行 H2 `CHECKPOINT`，
   强杀后仍然 0 行 → 与这些参数无关；
3. 结论是 **H2 文件库在进程异常终止时恢复，会丢弃最后一个未 clean-shutdown 的 chunk**。
   本机验证用 `TaskStop` 强杀，正好每次都命中；生产外置数据库（PostgreSQL/MySQL）没有这个行为。

因此回退了无效的 `CHECKPOINT` 加固，不留"看起来有用但实测无效"的代码。
**审计的落盘保证以"运行中跨进程可见 + 独立事务"为准**；若要在本机 H2 上做跨重启追责验证，
应走优雅停机或改用 AUTO_SERVER 实时查询，而不是拿强杀后的查库结果当判据。

### 28.7 验证

纯单测与集成测试共新增 **31 个用例**（活跃标记旁路 2、本地私钥 6、JWKS 缓存 5、EC 曲线 3、
审计组件 3、管理接口审计 3，另含已有测试的构造调整），全套分三批 **326 个通过**
（280 + 31 + 15，5 个集成跳过）。

真实启动（签名模式开启、本地 RSA 私钥配置）：

| 场景 | 结果 |
| --- | --- |
| `/.well-known/jwks.json` | 200，`Cache-Control: max-age=300, public` + ETag |
| JWKS 内容 | `kid=local-1 / kty=RSA / alg=RS256 / n / e`，无私钥字段 |
| `If-None-Match` 带该 ETag | **304**，无 body |
| 私钥签名 + `X-User-Kid: local-1` 访问管理接口 | 200，返回 `auditId` |
| 合法私钥签名的非管理员 | 403，审计记 `DENIED` |
| AUTO_SERVER 实时查 `approval_admin_audit` | 能查到刚写入的 `LIST/OK` 行 |
| 强杀后查库 | 0 行（见 28.6，H2 恢复行为） |

### 28.8 仍未覆盖（P15 已全部补完）

> 状态（2026-12-14）：下列 4 项已在 P15 全部落地，设计与实测见第 29 节。

- 本机 H2 文件库在**强杀**下会丢最后一批已提交写入；要严谨的跨重启审计需外置数据库或优雅停机；
- JWKS 缓存是进程内的，多实例部署下各实例各自缓存（配置指纹一致，内容相同，不影响正确性）；
- 审计表只有写入与清理，没有查询端点；追责目前靠直接查库或日志；
- 非对称仍只验签，服务不签发身份 token；EC 私钥派生公钥未支持（明确报错引导配公钥）。

---

## 29. P15：补完 28.8 四项遗留（2026-12-14）

按"先做审计表"的顺序，把 P14 在 28.8 留下的四项尾巴一次补齐。四项都不是"加个功能"，
而是把已经写进去的数据变成**查得到、warn 得早、配得上、签得出**：审计能查、落盘边界开机就提示、
缓存可关、本机没有网关也能跑通签名链路。

### 29.1 审计表查询端点（28.8 第 3 项，本轮先做）

新增 `GET /api/admin/approvals/audit`，把 28.5 只写不查的 `approval_admin_audit` 变成可追责的查询面：

| 维度 | 说明 |
| --- | --- |
| 过滤 | actor / action / outcome / threadId / idemKey / from / to（ISO-8601），全部走 `?` 占位，列名来自代码常量 |
| 分页 | `limit` 默认 50、夹紧到 200；`offset` 夹紧到 0~100000；固定 `created_at DESC, audit_id DESC` 稳定排序 |
| 鉴权 | 与 LIST/ABANDON 共用签名身份 + fail-closed 管理员白名单；越权/身份解析失败记 `AUDIT_QUERY / DENIED` |
| 自审计 | 查询本身记一条 `AUDIT_QUERY / OK`，但**先查后记**——本次结果不含自己那条，下次查询才看得到，追责链完整不留自指噪音 |
| 防回显 | detail 只写"用了哪些筛选维度"，不回显筛选值，避免把任意客户端内容写进审计表再借查询端点读出来 |

`ApprovalAdminAudit.query(AuditFilter)` 在组件层就夹紧 limit/offset、拒绝倒置时间范围，
Controller 之外调用同样受保护；3 参构造（无审计组件）下查询可用，只是不写自身审计行。

### 29.2 H2 强杀边界：启动即告警 + 外置库配置通道（28.8 第 1 项）

28.6 实测的"H2 文件库强杀丢最后一批已提交写入"不是代码能修的，但过去只有读到那节文档才知道。
新增 `H2DurabilityNotice`（`ApplicationRunner`）：写工具开启且数据源是 `jdbc:h2:file:` 时，
**启动日志直接 WARN**，给出外置库四变量与优雅停机两条出路；拿不到连接元数据只 debug 不阻断启动。

`application.yml` 的数据源改为 `DB_URL / DB_DRIVER / DB_USER / DB_PASSWORD` 可整体覆盖，
`DB_FILE` 保留为回退变量名；`SQL_INIT_MODE=never` 让外置库关闭 H2 方言自动建表、自行迁移 DDL。
边界本身仍在（本机 H2 强杀照丢），但"什么时候会咬人"从隐性变成开机可见。

### 29.3 JWKS 进程内缓存可关（28.8 第 2 项）

新增 `AGENT_JWKS_CACHE_ENABLED`（默认 true）。多实例部署若要求"配置一改各实例零延迟可见"，
关掉这层进程内缓存：每次请求重新解析，`ETag` 仍按内容算，304 语义不变，且关闭时不覆盖已有缓存。
缓存指纹一致时多实例内容本就相同，开/关只影响新鲜度与解析成本，不影响正确性。

### 29.4 服务本地签发身份 token + EC 私钥派生公钥（28.8 第 4 项）

- **本地签发**：新增 `LocalIdentityTokenIssuer` / `POST /api/identity/local-token`，返回一组能直接发给本服务的 `X-User-*` 签名头（不是 JWT、不碰会话 token），优先用 `local-private-key` 非对称签，否则用 HMAC 当前密钥。四道限制叠加防止误开成公网身份伪造接口：显式 `local-token-enabled`（默认 false）、`prod` profile 不注册、只接受回环地址、userId 校验长度与控制字符。响应只回请求头与协议元数据，密钥/私钥一概不回显。架构结论不变——生产身份仍由网关签发，这是为"没有网关时跑通签名链路"开的唯一例外。
- **EC 私钥派生公钥**：`IdentityPublicKeyRing` 原先对 EC 私钥明确报错；现按 PKCS#8 的标量 d 与曲线参数用倍点-加法算回公钥点 `W = d·G`，再用曲线方程 self-check（算错即 fail-closed，不往 JWKS 发假 JWK）。P-256/P-384/P-521 分别映射 ES256/ES384/ES512，验签、JWKS 与本地签发共用同一张曲线映射表。

### 29.5 验证

新增 **36 个用例**（审计查询 11、本地签发 5、签发端点 HTTP 4、默认关闭 1、JWKS 关缓存 2、
EC 派生/曲线 3 组扩充、H2 告警 1，另含已有测试构造调整），全套 **351 个用例、0 失败 0 错误、5 个集成跳过**。

真实启动（写工具开启、签名必填、本地签发开启、HMAC 多密钥、独立验证库）端到端结果：

| 场景 | 结果 |
| --- | --- |
| 启动日志 | `H2DurabilityNotice` WARN 命中文件库边界，给出外置库指引 |
| `POST /api/identity/local-token?userId=admin-1` | 200，回 `X-User-Id/Timestamp/Signature/Kid`，`mode=hmac`，不回密钥 |
| admin 首次查 `/audit` | 200，`total=0`，响应带自身 `auditId` |
| admin 按 `action=AUDIT_QUERY` 再查 | 200，查到上一次查询那条（先查后记，无自指噪音） |
| bob 用**自己的**合法签名查 | 403，审计记 `AUDIT_QUERY / DENIED` |
| admin 按 `actor=bob&outcome=DENIED` 查 | 200，查到 bob 被拒那条，追责链闭合 |
| 无签名查 `/audit` | 403（身份签名无效） |
| bob 拿 admin 的签名查 | 403（签名与 userId 绑定，串改无效） |
