#!/bin/sh
# DeepSeek dsh「CLI 自身登录」：把 DeepSeek API Key 写进 dsh 自己的凭据回落位
# $DSH_HOME/.env（缺省 ~/.dsh/.env，headless 模式启动时读取）。不配 Provider 时
# letoy 就用它；配了 Provider 则以 Provider 的 Key 为准（启动环境优先于 .env）。
# 没装 dsh 时先装。Key 在 https://platform.deepseek.com/api_keys 创建。
set -eu
DIR="$(dirname "$0")"
BIN="${LETOY_DSH_HOME:-$HOME/.local/share/letoy-dsh}/bin/dsh"
[ -x "$BIN" ] || sh "$DIR/install.sh"
ENV_DIR="${DSH_HOME:-$HOME/.dsh}"
ENV_FILE="$ENV_DIR/.env"
echo "DeepSeek API Key（在 https://platform.deepseek.com/api_keys 创建；输入不回显，直接回车取消）："
stty -echo 2>/dev/null || true
IFS= read -r KEY || KEY=""
stty echo 2>/dev/null || true
echo
KEY="$(printf '%s' "$KEY" | tr -d '[:space:]')"
if [ -z "$KEY" ]; then echo "已取消，未改动。"; exit 1; fi
mkdir -p "$ENV_DIR"
umask 077
TMP="$ENV_FILE.tmp.$$"
# 保留 .env 里的其他变量，只替换 DEEPSEEK_API_KEY 这一行
if [ -f "$ENV_FILE" ]; then grep -v '^[[:space:]]*\(export[[:space:]]\{1,\}\)\{0,1\}DEEPSEEK_API_KEY[[:space:]]*=' "$ENV_FILE" > "$TMP" || true; else : > "$TMP"; fi
printf 'DEEPSEEK_API_KEY=%s\n' "$KEY" >> "$TMP"
mv "$TMP" "$ENV_FILE"
chmod 600 "$ENV_FILE"
echo "已保存到 ${ENV_FILE}。回到 App 即可用 DeepSeek dsh 聊天。"
