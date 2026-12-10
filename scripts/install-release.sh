#!/usr/bin/env bash
# 在现有安装目录运行，首次和后续发布使用同一入口。
set -euo pipefail

usage() {
  printf '%s\n' 'bash install-release.sh 发布包.zip [--with mysql redis sftp es ...] [--sdk] [--python-offline] [--migration-script 迁移脚本]' \
    'bash install-release.sh services' \
    'bash install-release.sh verify [服务 ...]' \
    'bash install-release.sh start 服务 [服务 ...] [--dry-run] [--python-offline] [-p 原项目名] [-f Compose文件 ...]' \
    '同机部署：bash install-release.sh start core，可追加 es、kafka、clamd、kibana、python 或 sdk。'
}
if (( $# < 1 )); then
  usage >&2
  exit 2
fi
if [[ $1 == --help || $1 == -h ]]; then usage; exit 0; fi
if [[ $1 == start || $1 == services || $1 == verify || $1 == status ]]; then
  helper="$(dirname -- "${BASH_SOURCE[0]}")/deploy.py"
  [[ -f "$helper" ]] || { echo '请将同版 deploy.py 放在 install-release.sh 旁，或先用新版 ZIP 执行日常更新。' >&2; exit 1; }
  exec python3 -B -X utf8 "$helper" "$@"
fi

target=$(pwd -P)
archive=$(realpath -e -- "$1")
shift
checksum="$archive.sha256"
IFS= read -r manifest_line < "$checksum"
expected=${manifest_line:0:64}
if [[ ! $expected =~ ^[[:xdigit:]]{64}$ || ${manifest_line:64} != "  ${archive##*/}" ]]; then
  echo "校验文件与指定发布包不匹配：$checksum" >&2
  exit 1
fi
actual=$(sha256sum < "$archive")
if [[ ${actual:0:64} != "${expected,,}" ]]; then
  echo 'ZIP 的 SHA256 校验失败。' >&2
  exit 1
fi

releases="$target/releases"
if [[ -f "$target/.deployment-layout.json" ]]; then
  releases="$target/deploy-prod/releases"
elif [[ -d "$target/deploy-prod/docker" || -d "$target/config" || -e "$target/deploy-prod/current" ]]; then
  echo '检测到未整理或缺少布局记录的目录，请按 README-DEPLOY.md 核对原运行目录。' >&2
  exit 1
fi
if [[ "$target" == / || "$target" == "$HOME" || -L "$releases" || -L "$target/deploy-prod" ]]; then
  echo '请进入真实的天枢安装目录运行。' >&2
  exit 1
fi
mkdir -p -- "$releases"
release=$(mktemp -d "$releases/update-XXXXXXXX")
# 制品会被挂载给非 root 容器。解包权限与现场终端的 umask 分开处理。
(umask 022 && python3 -X utf8 -m zipfile -e "$archive" "$release")
for config in "$release/.env.server" "$release/.env.client"; do
  if [[ -f "$config" ]]; then chmod 0600 -- "$config"; fi
done
printf '已校验并解压至 %s\n' "$release"
echo '正在识别安装环境。server 启动时会按本包 schema.sql 核对数据库并输出结构升级记录。'

# 两条路径都由已校验的新包执行，启动升级开关只作用于本次部署。
export SPRING_SQL_INIT_MODE=always
exec python3 -X utf8 "$release/deploy.py" --target "$target" --install-app "$@"
