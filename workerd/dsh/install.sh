#!/bin/sh
# DeepSeek dsh 按需安装入口（App「安装 DeepSeek dsh」按钮在内置终端里跑它）。
# 使用运行时自带的 Node.js 执行 install.cjs。
exec /opt/node/bin/node "$(dirname "$0")/install.cjs" "$@"
