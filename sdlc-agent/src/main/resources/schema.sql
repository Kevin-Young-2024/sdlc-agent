-- 历史需求归档表。app.archive.store=jdbc 时由 JdbcArchiveRepository 使用。
-- outOfScope / openQuestions 使用 JSON 数组文本（Jackson 序列化格式）。
-- score 七维分拆列存储，便于后续按维度筛选；total_score 冗余存储便于 SQL 筛选。

CREATE TABLE IF NOT EXISTS requirement_archive (
    project_key        VARCHAR(100)  NOT NULL,
    id                 VARCHAR(100)  NOT NULL,
    title              VARCHAR(500)  NOT NULL,
    target_user        VARCHAR(500),
    business_rule      CLOB,
    acceptance_criteria CLOB,
    out_of_scope       CLOB,
    open_questions     CLOB,
    clarity            INT,
    repo_match         INT,
    change_scope       INT,
    complexity         INT,
    external_deps      INT,
    risk               INT,
    delivery_form      INT,
    total_score        INT,
    reasoning          CLOB,
    passed_at          TIMESTAMP(9)  NOT NULL,
    PRIMARY KEY (project_key, id)
);

-- 访谈会话快照。每次变更同步 MERGE，进程重启后据此恢复未过期会话。
-- transcript 存纯文本访谈记录；spec / score 以 JSON 存 CLOB，供 Jackson 反序列化。
-- 归属 (owner) 与会话同表，避免"会话在、归属丢"导致的越权或不可访问。
CREATE TABLE IF NOT EXISTS interview_session (
    id             VARCHAR(100)  NOT NULL PRIMARY KEY,
    owner          VARCHAR(128)  NOT NULL,
    status         VARCHAR(32)   NOT NULL,
    round          INT           NOT NULL,
    transcript     CLOB,
    spec_json      CLOB,
    score_json     CLOB,
    last_access_at TIMESTAMP(9)  NOT NULL,
    created_at     TIMESTAMP(9)  NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_interview_session_last_access
    ON interview_session (last_access_at);

-- 待审批的图线程索引。Graph 检查点由 H2Saver 自己管理，
-- 这张表只记录"该线程在等审批 + 对应的变更集摘要"，重启后 status/decide 仍可用。
CREATE TABLE IF NOT EXISTS approval_thread (
    thread_id    VARCHAR(128) NOT NULL PRIMARY KEY,
    owner        VARCHAR(128) NOT NULL,
    workspace_id VARCHAR(128),
    changes_json CLOB,
    created_at   TIMESTAMP(9) NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_approval_thread_created
    ON approval_thread (created_at);

-- 线程级互斥租约。同一 threadId 的恢复流程（更新检查点 + 跑图 + 写库）
-- 不可回滚，靠请求内的状态检查挡不住并发/双实例的重复推进，只能前置一把库内锁。
-- 用"到期时间"而不是"布尔占用"：进程被 kill 后租约到点自动可抢，不会永久卡死。
-- fence_token 是每次获取租约的唯一凭证：续期/释放必须带上它。
-- 只用 owner 判断是不够的——同一用户并发重试时 owner 相同，旧请求的迟续期
-- 会把新请求持有的租约延长，互斥就悄悄失效了。
CREATE TABLE IF NOT EXISTS workflow_lease (
    lease_key   VARCHAR(160) NOT NULL PRIMARY KEY,
    owner       VARCHAR(128) NOT NULL,
    expires_at  TIMESTAMP(9) NOT NULL,
    fence_token VARCHAR(64)
);

-- 老库增量升级：schema.sql 每次启动都跑，老表没有 fencing 列时必须补齐。
-- H2 支持 IF NOT EXISTS；历史遗留行的 token 为 NULL，自然无法续期/释放，等到期被抢占即可。
ALTER TABLE workflow_lease ADD COLUMN IF NOT EXISTS fence_token VARCHAR(64);

-- 审批决策幂等记录。恢复流程不可回滚，重放同一决策必须返回首次结果（含同一 token），
-- 否则客户端超时重试会拿到两个有效凭证。response_json 保存完整响应，重启后仍可回放。
-- status 分 IN_PROGRESS / DONE：先占位再跑图，进程在跑图途中被杀时不会误判成"可再次推进"。
CREATE TABLE IF NOT EXISTS approval_decision (
    thread_id    VARCHAR(128) NOT NULL,
    idem_key     VARCHAR(128) NOT NULL,
    owner        VARCHAR(128) NOT NULL,
    decision     VARCHAR(16)  NOT NULL,
    payload_hash VARCHAR(64)  NOT NULL,
    status       VARCHAR(16)  NOT NULL,
    response_json CLOB,
    created_at   TIMESTAMP(9) NOT NULL,
    completed_at TIMESTAMP(9),
    PRIMARY KEY (thread_id, idem_key)
);

CREATE INDEX IF NOT EXISTS idx_approval_decision_created
    ON approval_decision (created_at);

-- 审批管理操作审计。撤销 IN_PROGRESS 是危险动作（等于放开二次推进），
-- 连被拒绝的访问尝试也记录下来，便于追责与发现白名单被探测。
CREATE TABLE IF NOT EXISTS approval_admin_audit (
    audit_id   VARCHAR(64)  NOT NULL PRIMARY KEY,
    actor      VARCHAR(128) NOT NULL,
    action     VARCHAR(32)  NOT NULL,
    thread_id  VARCHAR(128),
    idem_key   VARCHAR(128),
    outcome    VARCHAR(32)  NOT NULL,
    detail     VARCHAR(500),
    created_at TIMESTAMP(9) NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_approval_admin_audit_created
    ON approval_admin_audit (created_at);
