#!/usr/bin/env bash
# 本地验证启动脚本（Git Bash）。
# 解决四件事：Maven 默认 JDK 8、Windows 用户级环境变量需重开终端才生效、
# Agent 写工具默认关闭需要按需显式打开、身份签名默认开启但本地没有网关注入。
set -euo pipefail

cd "$(dirname "$0")/sdlc-agent"

# Maven 默认 JAVA_HOME 指向 JDK 8（platform encoding GBK），会把 UTF-8 源码读成乱码
export JAVA_HOME="/c/Program Files/Microsoft/jdk-21.0.13.103-hotspot"

# .env.local 被 .gitignore 忽略，只存在于本机；模板见 .env.example。
# 它不含 AGENT_* 变量，所以外部 export 的开关不会被覆盖。
if [ -f ./.env.local ]; then
  set -a
  source ./.env.local
  set +a
fi

# 身份签名默认开启（安全默认值），但本地直连没有网关来签名。
# 本地默认退回裸请求头模式；要验证签名链路时显式设 AGENT_REQUIRE_SIGNATURE=true。
export AGENT_REQUIRE_SIGNATURE="${AGENT_REQUIRE_SIGNATURE:-false}"

if [ "${1:-}" = "--check" ]; then
  echo "JAVA_HOME           = $JAVA_HOME"
  echo "OPENAI_BASE_URL     = ${OPENAI_BASE_URL:-(未设置)}"
  echo "OPENAI_MODEL        = ${OPENAI_MODEL:-(未设置)}"
  if [ -n "${OPENAI_API_KEY:-}" ]; then
    echo "OPENAI_API_KEY      = ${OPENAI_API_KEY:0:6}...${OPENAI_API_KEY: -4}"
  else
    echo "OPENAI_API_KEY      = (未设置)"
  fi
  echo "AGENT_WRITE_ENABLED = ${AGENT_WRITE_ENABLED:-false (application.yml 默认)}"
  echo "--- 身份校验 ---"
  echo "AGENT_REQUIRE_SIGNATURE = $AGENT_REQUIRE_SIGNATURE"
  if [ "$AGENT_REQUIRE_SIGNATURE" = "true" ]; then
    if [ -n "${IDENTITY_SIGNING_SECRET:-}" ]; then
      echo "IDENTITY_SIGNING_SECRET = 已设置（长度 ${#IDENTITY_SIGNING_SECRET}）"
      echo "身份模式                = 签名校验（需网关签名，未签名请求一律 403）"
    else
      echo "IDENTITY_SIGNING_SECRET = (未设置)"
      echo "身份模式                = 签名校验，但缺密钥 → 所有请求都会被拒绝"
    fi
  else
    echo "身份模式                = 裸请求头（仅本机开发，不能防伪造身份）"
  fi
  echo "--- P4: GitHub 交付 ---"
  echo "GITHUB_REPO         = ${GITHUB_REPO:-(未设置)}"
  echo "GITHUB_OWNER        = ${GITHUB_OWNER:-(留空，从 token 自动解析)}"
  echo "GITHUB_PR_BASE      = ${GITHUB_PR_BASE:-main (默认)}"
  echo "AGENT_PUSH_ENABLED  = ${AGENT_PUSH_ENABLED:-false (默认)}"
  echo "AGENT_PR_ENABLED    = ${AGENT_PR_ENABLED:-false (默认)}"
  tok="${GITHUB_TOKEN:-}"
  case "$tok" in
    ""|REPLACE_ME*|replace_me*|your*|changeme*|xxx*|placeholder*|ghp_xxx*|github_pat_xxx*)
      echo "GITHUB_TOKEN        = (占位/未设置 → P4 不会真正执行)"
      echo "P4 就绪             = 否：请替换 GITHUB_TOKEN，并临时打开两个 AGENT_* 开关"
      ;;
    *)
      echo "GITHUB_TOKEN        = ${tok:0:4}...${tok: -4}  长度=${#tok}"
      echo "P4 就绪             = 是（还需 AGENT_WRITE/PUSH/PR_ENABLED=true）"
      ;;
  esac
  echo "--- 会话存储与 TTL ---"
  echo "SESSION_STORE            = ${SESSION_STORE:-jdbc (默认，重启不丢)}"
  echo "DB_FILE                  = ${DB_FILE:-./data/sdlc (默认)}"
  echo "SESSION_INTERVIEWING_TTL = ${SESSION_INTERVIEWING_TTL:-2h (默认)}"
  echo "SESSION_PASSED_TTL       = ${SESSION_PASSED_TTL:-24h (默认)}"
  echo "SESSION_ESCALATED_TTL    = ${SESSION_ESCALATED_TTL:-12h (默认)}"
  echo "SESSION_CLEANUP_INTERVAL = ${SESSION_CLEANUP_INTERVAL:-5m (默认)}"
  echo "--- 并发与回收 ---"
  echo "AGENT_APPROVAL_SWEEP_INTERVAL_MS    = ${AGENT_APPROVAL_SWEEP_INTERVAL_MS:-300000 (5m，僵尸断点周期回收)}"
  echo "AGENT_WORKSPACE_ORPHAN_GRACE_MINUTES = ${AGENT_WORKSPACE_ORPHAN_GRACE_MINUTES:-120 (2h，无引用且静默超时才回收)}"
  echo "AGENT_DECISION_RETENTION_MINUTES     = ${AGENT_DECISION_RETENTION_MINUTES:-30 (与审批 token 有效期对齐)}"
  echo "APPROVAL_DECISION_KEY                = ${APPROVAL_DECISION_KEY:+(已配置)}"
  echo "AGENT_ADMIN_USERS                    = ${AGENT_ADMIN_USERS:-(空 → 管理接口不可用)}"
  echo "--- 密钥轮换 ---"
  if [ -n "${AGENT_SIGNING_KEYS:-}" ]; then
    echo "AGENT_SIGNING_KEYS = 已配置（${AGENT_SIGNING_KEYS%%=*}... 多密钥模式）"
    echo "AGENT_CURRENT_KID  = ${AGENT_CURRENT_KID:-(未设置，多密钥模式必须设置)}"
  else
    echo "AGENT_SIGNING_KEYS = (未设置 → 单密钥模式，沿用 IDENTITY_SIGNING_SECRET)"
  fi
  echo "--- 非对称验签与 JWKS ---"
  echo "AGENT_VERIFICATION_KEYS  = ${AGENT_VERIFICATION_KEYS:+(已配置)}"
  echo "AGENT_LOCAL_PRIVATE_KEY  = ${AGENT_LOCAL_PRIVATE_KEY:+(已配置 → 派生公钥加入验签环与 JWKS)}"
  echo "AGENT_LOCAL_PRIVATE_KID  = ${AGENT_LOCAL_PRIVATE_KID:-local (默认)}"
  echo "AGENT_JWKS_ENABLED       = ${AGENT_JWKS_ENABLED:-true}"
  echo "AGENT_JWKS_CACHE_SECONDS = ${AGENT_JWKS_CACHE_SECONDS:-300 (Cache-Control max-age 与服务端缓存)}"
  echo "AGENT_JWKS_CACHE_ENABLED = ${AGENT_JWKS_CACHE_ENABLED:-true (false=每次请求重解析，多实例零延迟)}"
  echo "JWKS 端点               = /.well-known/jwks.json（ETag / If-None-Match → 304）"
  echo "--- P15: 审计查询与本地签发 ---"
  echo "审计查询端点            = GET /api/admin/approvals/audit（需管理员签名身份）"
  echo "AGENT_LOCAL_TOKEN_ENABLED = ${AGENT_LOCAL_TOKEN_ENABLED:-false (本机联调签发端点，默认关)}"
  echo "DB_URL                  = ${DB_URL:-${DB_FILE:-jdbc:h2:file:./data/sdlc (H2 文件库，强杀丢边界见 28.6)}}"
  echo "SQL_INIT_MODE           = ${SQL_INIT_MODE:-always (外置库改 never 自行迁移 DDL)}"
  exit 0
fi

# 需要验证写工具/P4 时：
#   AGENT_WRITE_ENABLED=true bash run-local.sh
#   AGENT_WRITE_ENABLED=true AGENT_PUSH_ENABLED=true AGENT_PR_ENABLED=true bash run-local.sh
# 需要验证签名链路时：
#   AGENT_REQUIRE_SIGNATURE=true IDENTITY_SIGNING_SECRET=xxx bash run-local.sh
exec mvn spring-boot:run
