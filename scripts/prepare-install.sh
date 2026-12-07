#!/usr/bin/env bash
# 首次安装只准备文件。应用的启动和版本更新继续使用原有入口。
set -euo pipefail

fail() { printf '%s\n' "$*" >&2; exit 1; }
if (( $# < 1 || $# > 2 )) || [[ -z $1 ]]; then
  fail '用法：bash prepare-install.sh 安装目录 [引擎ZIP路径]'
fi
[[ ! -L "$1" ]] || fail '请选择实际的安装目录。'
target=$(realpath -m -- "$1")
if [[ -e "$target" ]]; then
  [[ -d "$target" ]] || fail "安装路径已被文件占用：$target"
  first_entry=$(find "$target" -mindepth 1 -maxdepth 1 -print -quit)
  [[ -z "$first_entry" ]] || fail "目录已有文件：$target。已有天枢请按教程第 5 节更新，首次安装请选择空目录。"
fi

if (( $# == 2 )); then
  archive=$(realpath -e -- "$2")
else
  media=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
  shopt -s nullglob
  packages=("$media"/tianshu-deployment-*.zip)
  (( ${#packages[@]} == 1 )) || fail '请把准备脚本与一个引擎 ZIP 放在同一目录，或在命令末尾指定要用的引擎 ZIP。'
  archive=${packages[0]}
fi
name=${archive##*/}
[[ -f "$archive.sha256" ]] || fail "缺少校验文件：$name.sha256"
checksum=$(<"$archive.sha256")
if [[ ! ${checksum:0:64} =~ ^[[:xdigit:]]{64}$ || ${checksum:64} != "  $name" ]]; then
  fail "校验文件与引擎 ZIP 不匹配：$name"
fi

parent=$(dirname -- "$target")
mkdir -p -- "$parent"
work=$(mktemp -d -- "$parent/.tianshu-prepare-XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
ready="$work/install"
release="$work/release"
install -d -m 0755 -- "$ready"
install -m 0600 -- "$archive" "$ready/$name"
printf '%s\n' "$checksum" > "$ready/$name.sha256"
(cd -- "$ready" && sha256sum -c "$name.sha256")
(umask 022; python3 -X utf8 -m zipfile -e "$ready/$name" "$release")
(cd -- "$release" && python3 -B -X utf8 -c 'from pathlib import Path; from deploy import verify_release; verify_release(Path.cwd())')

mv -- "$release/docker" "$ready/docker"
install -m 0755 -- "$release/install-release.sh" "$release/compose-down.sh" "$ready/"
install -m 0644 -- "$release/deploy.py" "$ready/"
install -m 0644 -- "$release/SHA256SUMS.txt" "$ready/"
for config in .env.server .env.client; do
  source_config="$release/$config.example"
  if [[ -f "$release/$config" ]]; then source_config="$release/$config"; fi
  install -m 0600 -- "$source_config" "$ready/$config"
done
install -D -m 0644 -- "$ready/docker/runtime/server.jar" "$ready/docker/rule-engine-sftp/server.jar"
if [[ ! -f "$release/.env.server" ]] && ! grep -Eq '^[[:space:]]*(export[[:space:]]+)?SFTP_SERVER_JAR[[:space:]]*=' "$ready/.env.server"; then
  printf '\nSFTP_SERVER_JAR=./rule-engine-sftp/server.jar\n' >> "$ready/.env.server"
fi

# 临时目录与目标在同一文件系统，校验失败时不会留下半套安装文件。
if [[ -d "$target" ]]; then
  chown --reference="$target" "$ready"
  chmod --reference="$target" "$ready"
fi
mv -T -- "$ready" "$target"
printf '首次安装文件已准备好。\n安装目录：%s\n填写 %s/.env.server 后，同机基础部署执行 bash install-release.sh start core；查看组件用 bash install-release.sh services。\n' "$target" "$target"
