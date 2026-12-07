#!/usr/bin/env bash
# 语义召回所需的本地模型与 native 库初始化脚本。
# 运行一次即可，产物放在 models/ 目录（已加入 .gitignore，不进版本库）。
#
# 用法：
#   ./setup-models.sh          # 只装默认的中文模型 bge-small-zh-v1.5（推荐）
#   ./setup-models.sh --all    # 额外装英文模型 all-MiniLM-L6-v2（用于对比测试）
set -euo pipefail

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
MODELS_DIR="$BASE_DIR/models"
NATIVE_DIR="$MODELS_DIR/djl-native"
HF_MIRROR="https://hf-mirror.com"

WITH_MINILM=false
if [ "${1:-}" = "--all" ]; then
  WITH_MINILM=true
fi

mkdir -p "$MODELS_DIR" "$NATIVE_DIR"

# 校验并下载单个模型文件：LFS 指针文件只有百来字节，真实模型几十 MB
download() {
  local url="$1" dest="$2" label="$3"
  if [ -f "$dest" ] && [ "$(wc -c < "$dest")" -gt 1000000 ]; then
    echo "    已存在，跳过：$label"
    return
  fi
  echo "==> 下载 $label"
  curl -sL --fail --retry 3 --max-time 600 -o "$dest" "$url"
  local size
  size=$(wc -c < "$dest")
  if [ "$size" -lt 1000000 ]; then
    echo "错误：$label 过小（$size 字节），可能是 LFS 指针或镜像返回错误页，请重试" >&2
    exit 1
  fi
  echo "    完成：$size 字节"
}

# 默认模型：中文专用，512 维，中文近义改写召回明显优于英文模型
BGE_DIR="$MODELS_DIR/bge-small-zh-v1.5"
mkdir -p "$BGE_DIR"
download "$HF_MIRROR/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model.onnx" \
         "$BGE_DIR/model.onnx" "bge-small-zh-v1.5 model.onnx（约 91MB）"
download "$HF_MIRROR/Xenova/bge-small-zh-v1.5/resolve/main/tokenizer.json" \
         "$BGE_DIR/tokenizer.json" "bge-small-zh-v1.5 tokenizer.json"
download "$HF_MIRROR/Xenova/bge-small-zh-v1.5/resolve/main/config.json" \
         "$BGE_DIR/config.json" "bge-small-zh-v1.5 config.json"

# 可选模型：仅在做中英文对比测试时需要（EmbeddingModelComparisonTest）
if [ "$WITH_MINILM" = true ]; then
  MINI_DIR="$MODELS_DIR/all-MiniLM-L6-v2"
  mkdir -p "$MINI_DIR"
  download "$HF_MIRROR/sentence-transformers/all-MiniLM-L6-v2/resolve/main/onnx/model.onnx" \
           "$MINI_DIR/model.onnx" "all-MiniLM-L6-v2 model.onnx（约 86MB）"
  LOCAL_REPO="${MAVEN_REPO:-$HOME/.m2/repository}"
  # 本项目实际 Maven 仓库可能不在默认位置，自动探测
  if [ -d "D:/Tools/repository" ]; then
    LOCAL_REPO="D:/Tools/repository"
  fi
  TOKENIZER_JAR="$LOCAL_REPO/org/springframework/ai/spring-ai-transformers/2.1.0/spring-ai-transformers-2.1.0.jar"
  if [ -f "$TOKENIZER_JAR" ]; then
    unzip -o -p "$TOKENIZER_JAR" onnx/all-MiniLM-L6-v2/tokenizer.json > "$MINI_DIR/tokenizer.json"
  else
    echo "    提示：找不到 spring-ai-transformers jar，请先 mvn dependency:resolve 再重跑" >&2
  fi
fi

echo "==> 提取 DJL tokenizer native 库（绕过 Windows 上的 native 加载 bug）"
LOCAL_REPO="${MAVEN_REPO:-$HOME/.m2/repository}"
if [ -d "D:/Tools/repository" ]; then
  LOCAL_REPO="D:/Tools/repository"
fi
NATIVE_JAR="$LOCAL_REPO/ai/djl/huggingface/tokenizers/0.36.0/tokenizers-0.36.0.jar"
if [ ! -f "$NATIVE_JAR" ]; then
  echo "错误：找不到 $NATIVE_JAR，请先执行 mvn dependency:resolve" >&2
  exit 1
fi
for lib in tokenizers.dll libgcc_s_seh-1.dll libstdc++-6.dll libwinpthread-1.dll; do
  unzip -o -j "$NATIVE_JAR" "native/lib/win-x86_64/cpu/$lib" -d "$NATIVE_DIR" > /dev/null
done

echo "==> 完成。产物："
ls -lh "$BGE_DIR" "$NATIVE_DIR"
echo ""
echo "启动应用：mvn spring-boot:run"
echo "应用会自动设置 RUST_LIBRARY_PATH，无需手动 export。"
echo "换回英文模型：EMBEDDING_MODEL_DIR=./models/all-MiniLM-L6-v2（并删除 data/vectors.json，索引会自动重建）"
