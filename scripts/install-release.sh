#!/usr/bin/env bash
# 在现有安装目录运行，首次和后续发布使用同一入口。
set -euo pipefail

usage() {
  printf '%s\n' 'bash install-release.sh 发布包.zip --quickstart [--web-port 9090] [--api-port 8080] [--replicas 2] [--subnet 私网CIDR]' \
    'bash install-release.sh 发布包.zip [--with mysql redis sftp es ...] [--sdk] [--python-offline] [--migration-script 迁移脚本]' \
    'bash install-release.sh cluster --help' \
    'bash install-release.sh services' \
    'bash install-release.sh verify [服务 ...] [--public | --login] [--node http://节点:8080 ...] [--requests 20 --concurrency 4]' \
    'bash install-release.sh archive [--output /备份盘/历史版本.tar]' \
    'bash install-release.sh start 服务 [服务 ...] [--dry-run] [--python-offline] [-p 原项目名] [-f Compose文件 ...]' \
    '快速安装仅用于新目录，启动 MySQL、Redis、SFTP、server 和 web。自选服务参考 README-DEPLOY.md。'
}
if (( $# < 1 )); then
  usage >&2
  exit 2
fi
if [[ $1 == --help || $1 == -h ]]; then usage; exit 0; fi
if [[ $1 == cluster ]]; then
  helper="$(dirname -- "${BASH_SOURCE[0]}")/cluster.py"
  [[ -f "$helper" ]] || { echo '请将同版 cluster.py 放在 install-release.sh 旁。' >&2; exit 1; }
  shift
  exec python3 -B -X utf8 "$helper" "$@"
fi
if [[ $1 == start || $1 == services || $1 == verify || $1 == status || $1 == archive ]]; then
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
python3 -X utf8 - "$archive" "$releases" <<'PY'
import os, shutil, sys, zipfile
archive, directory = sys.argv[1:]
usage = shutil.disk_usage(directory)
with zipfile.ZipFile(archive) as package:
    expanded = sum(entry.file_size for entry in package.infolist())
print(f'发布包 {os.path.getsize(archive) / 2**20:.1f} MiB，解压预计 {expanded / 2**20:.1f} MiB，'
      f'发布目录可用 {usage.free / 2**20:.1f} MiB。')
if usage.free < expanded:
    sys.exit('发布目录空间不足，请先检查历史版本及备份占用。')
PY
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
