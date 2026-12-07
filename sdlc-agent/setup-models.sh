#!/usr/bin/env bash
# 语义召回所需的本地模型与 native 库初始化脚本。
# 运行一次即可，产物放在 models/ 目录（已加入 .gitignore，不进版本库）。
set -euo pipefail

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
MODEL_DIR="$BASE_DIR/models/all-MiniLM-L6-v2"
NATIVE_DIR="$BASE_DIR/models/djl-native"
ONNX_URL="https://hf-mirror.com/sentence-transformers/all-MiniLM-L6-v2/resolve/main/onnx/model.onnx"
EXPECTED_SIZE=90405214

mkdir -p "$MODEL_DIR" "$NATIVE_DIR"

echo "==> 下载 all-MiniLM-L6-v2 ONNX 模型（约 86MB，走国内镜像）"
curl -L --fail --retry 3 --max-time 600 -o "$MODEL_DIR/model.onnx" "$ONNX_URL"

# 校验：LFS 指针文件只有 133 字节，真实模型约 86MB
ACTUAL_SIZE=$(wc -c < "$MODEL_DIR/model.onnx")
if [ "$ACTUAL_SIZE" -lt 1000000 ]; then
  echo "错误：下载的模型文件过小（$ACTUAL_SIZE 字节），可能是 LFS 指针，请重试或更换镜像" >&2
  exit 1
fi
echo "    模型下载完成：$ACTUAL_SIZE 字节"

echo "==> 从本地 Maven 仓库提取 tokenizer.json 与 DJL native 库"
LOCAL_REPO="${MAVEN_REPO:-$HOME/.m2/repository}"
# 本项目实际 Maven 仓库在 D:/Tools/repository，自动探测
if [ -d "D:/Tools/repository" ]; then
  LOCAL_REPO="D:/Tools/repository"
fi

TOKENIZER_JAR="$LOCAL_REPO/org/springframework/ai/spring-ai-transformers/2.1.0/spring-ai-transformers-2.1.0.jar"
NATIVE_JAR="$LOCAL_REPO/ai/djl/huggingface/tokenizers/0.36.0/tokenizers-0.36.0.jar"

if [ ! -f "$TOKENIZER_JAR" ] || [ ! -f "$NATIVE_JAR" ]; then
  echo "错误：找不到依赖 jar，请先执行 mvn dependency:resolve" >&2
  exit 1
fi

unzip -o -p "$TOKENIZER_JAR" onnx/all-MiniLM-L6-v2/tokenizer.json > "$MODEL_DIR/tokenizer.json"
for lib in tokenizers.dll libgcc_s_seh-1.dll libstdc++-6.dll libwinpthread-1.dll; do
  unzip -o -j "$NATIVE_JAR" "native/lib/win-x86_64/cpu/$lib" -d "$NATIVE_DIR" > /dev/null
done

echo "==> 完成。产物："
ls -lh "$MODEL_DIR" "$NATIVE_DIR"
echo ""
echo "启动应用：mvn spring-boot:run"
echo "应用会自动设置 RUST_LIBRARY_PATH，无需手动 export。"
