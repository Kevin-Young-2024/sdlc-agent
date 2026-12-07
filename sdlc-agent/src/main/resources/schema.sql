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
