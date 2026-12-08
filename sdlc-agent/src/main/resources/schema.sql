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
