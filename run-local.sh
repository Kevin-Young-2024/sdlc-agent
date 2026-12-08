#!/usr/bin/env bash
# 本地验证启动脚本（Git Bash）。
# 解决三件事：Maven 默认 JDK 8、Windows 用户级环境变量需重开终端才生效、
# Agent 写工具默认关闭需要按需显式打开。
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
  exit 0
fi

# 需要验证写工具/P4 时：
#   AGENT_WRITE_ENABLED=true bash run-local.sh
#   AGENT_WRITE_ENABLED=true AGENT_PUSH_ENABLED=true AGENT_PR_ENABLED=true bash run-local.sh
exec mvn spring-boot:run
