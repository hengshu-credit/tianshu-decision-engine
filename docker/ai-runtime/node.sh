#!/bin/sh
set -eu
runtime=/opt/tianshu/rule-engine-ai
if [ -r /certificates/tianshu-ai.crt ]; then
    export NODE_EXTRA_CA_CERTS=/certificates/tianshu-ai.crt
fi
if [ "${1:-}" = "$runtime/node_modules/@deepseek-ai/dsh/lib/bin.js" ]; then
    # Java 的原生子进程白名单使用历史变量名。内网凭据只交给现场登记的路由。
    unset DEEPSEEK_API_KEY
    case "${2:-}" in
        tianshu-web)
            cli=$1
            shift 2
            if [ "${1:-}" = "--from-default-profile" ] && [ "${2:-}" = "web" ]; then
                shift 2
            fi
            node "$runtime/offline/profile.mjs"
            exec node "$cli" tianshu-web --patch "$DSH_HOME/tmp/tianshu-intranet.yml" "$@"
            ;;
        plugin)
            # ai-profiles 由离线镜像初始化。旧目录缺少插件时不从公共仓库拉取。
            echo '请检查 ai-profiles 目录中的离线插件和符号链接。' >&2
            exit 1 ;;
    esac
fi
exec node "$@"
