#!/usr/bin/env bash
# 默认仅准备文件。--local 在空目录完成同机初始化、启动及核验。
set -euo pipefail

fail() { printf '%s\n' "$*" >&2; exit 1; }
local_install=false
if [[ ${1:-} == --local ]]; then local_install=true; shift; fi
if (( $# < 1 || $# > 2 )) || [[ -z $1 ]]; then
  fail '用法：bash prepare-install.sh [--local] 安装目录 [引擎ZIP路径]'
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

if $local_install && [[ -e "$release/.env.server" || -e "$release/.env.client" ]]; then
  fail '发布包已携带私有配置，请使用默认准备模式并核对现场连接。'
fi
mv -- "$release/docker" "$ready/docker"
install -m 0755 -- "$release/install-release.sh" "$release/compose-down.sh" "$ready/"
install -m 0644 -- "$release/deploy.py" "$ready/"
install -m 0644 -- "$release/SHA256SUMS.txt" "$ready/"
for config in .env.server .env.client; do
  if $local_install && [[ "$config" == .env.client ]]; then
    install -m 0600 -- "$release/$config.example" "$ready/$config.example"
    continue
  fi
  source_config="$release/$config.example"
  if [[ -f "$release/$config" ]]; then source_config="$release/$config"; fi
  install -m 0600 -- "$source_config" "$ready/$config"
done
install -D -m 0644 -- "$ready/docker/runtime/server.jar" "$ready/docker/rule-engine-sftp/server.jar"
if [[ ! -f "$release/.env.server" ]] && ! grep -Eq '^[[:space:]]*(export[[:space:]]+)?SFTP_SERVER_JAR[[:space:]]*=' "$ready/.env.server"; then
  printf '\nSFTP_SERVER_JAR=./rule-engine-sftp/server.jar\n' >> "$ready/.env.server"
fi

if $local_install; then
  # 每次新安装独立生成凭据。禁止把外部同名环境变量带入正在初始化的数据库。
  python3 -B -X utf8 - "$ready/.env.server" <<'PY'
import os
import re
import secrets
import sys
from pathlib import Path

path = Path(sys.argv[1])
text = path.read_text(encoding='utf-8')
values = dict(MYSQL_HOST='mysql', REDIS_HOST='redis', ENGINE_SFTP_HOST='sftp',
              ENGINE_SFTP_HOST_FINGERPRINT='', RULE_GLOBAL_ACCESS_ENABLED='false',
              RULE_GLOBAL_ACCESS_PUBLIC_KEY='')
for service in ('APP', 'SERVER_PUBLIC', 'MYSQL', 'REDIS', 'ENGINE_SFTP'):
    values[service + '_BIND_ADDRESS'] = '127.0.0.1'
for name in ('MYSQL_PASSWORD', 'MYSQL_ROOT_PASSWORD', 'REDIS_PASSWORD', 'RULE_AUTH_MASTER_KEY',
             'ENGINE_SFTP_PASSWORD', 'KAFKA_PASSWORD'):
    values[name] = secrets.token_hex(32)
conflicts = set(re.findall(r'(?m)^([A-Z0-9_]+)=', text)).intersection(os.environ)
if conflicts:
    raise SystemExit('请清理与同机配置重名的环境变量后重试：' + ', '.join(sorted(conflicts)))
for key, value in values.items():
    text, count = re.subn(r'(?m)^' + key + r'=.*$', key + '=' + value, text)
    if count != 1:
        raise SystemExit('同机安装模板缺项或重复：' + key)
path.write_text(text, encoding='utf-8')
PY
fi

# 临时目录与目标在同一文件系统，校验失败时不会留下半套安装文件。
if [[ -d "$target" ]]; then
  chown --reference="$target" "$ready"
  chmod --reference="$target" "$ready"
fi
mv -T -- "$ready" "$target"
if $local_install; then
  printf '同机配置已写入 %s/.env.server，请妥善备份。\n' "$target"
  cd -- "$target"
  if ! bash install-release.sh start core; then
    fail '服务启动未完成，配置与数据已保留。排查后在安装目录执行 bash install-release.sh start core 继续。'
  fi
  bash install-release.sh verify core
  printf '同机核心服务已核验。请从本机访问 http://127.0.0.1:9090/ 初始化管理员。\n'
  exit 0
fi
printf '首次安装文件已准备好。\n安装目录：%s\n填写 %s/.env.server 后，同机基础部署执行 bash install-release.sh start core；查看组件用 bash install-release.sh services。\n' "$target" "$target"
