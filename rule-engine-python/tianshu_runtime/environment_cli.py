"""运维命令入口。使用与运行时相同的环境目录、依赖审批规则和离线安装流程。"""

import argparse
import json
import os
from pathlib import Path

from tianshu_runtime.environments import Environments
from tianshu_runtime.wheelhouse import CPU_PROFILES


def main():
    """读取命令行参数，按项目登记 Wheel、构建、列举、恢复或验证环境。profiles 只展示 CPU 模板，其他子命令会初始化受管目录。
    状态根路径和解释器可通过 --state、--installs 与 --python 指定。参数非法时 argparse 会退出，制品核验错误向上传播。

    输入参数
        无

    返回值
        None 将子命令结果按 JSON 输出到标准输出。写入类操作会修改共享目录或当前节点安装目录。

    使用示例
        # 只查看模板，不初始化解释器或写入环境目录。
        from unittest.mock import patch
        from tianshu_runtime.environment_cli import main
        with patch("sys.argv", ["environment_cli", "profiles"]):
            main()
    """
    parser = argparse.ArgumentParser(description="管理受管 Python 环境和离线制品")
    parser.add_argument("--state", type=Path, default=Path(os.getenv("PYTHON_STATE_DIR", "/state")) / "environments")
    parser.add_argument("--installs", type=Path, help="节点本地安装目录，离线恢复可使用全新目录")
    parser.add_argument("--python", default=os.getenv("PYTHON_MANAGED_VERSION", "3.12.12"))
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("profiles")
    for cmd in ("register-wheel", "list-wheels", "build", "list", "restore", "verify"):
        sub = commands.add_parser(cmd)
        sub.add_argument("--project", required=True)
        if cmd == "register-wheel":
            sub.add_argument("--file", type=Path, required=True)
            sub.add_argument("--sha256", required=True)
        if cmd == "build":
            sub.add_argument("--name", required=True)
            sub.add_argument("--profile", choices=CPU_PROFILES, default="custom")
            sub.add_argument("--requirement", action="append", default=[])
        if cmd in ("restore", "verify"):
            sub.add_argument("--version-id", required=True)
    args = parser.parse_args()
    if args.command == "profiles":
        result = CPU_PROFILES
    else:
        envs = Environments(args.state, args.python, args.installs)
        if args.command == "register-wheel":
            result = envs.register_wheel(args.project, args.file, args.sha256)
        elif args.command == "list-wheels":
            result = envs.private_wheels(args.project)
        elif args.command == "build":
            result = envs.build(args.project, args.name, args.requirement, profile=args.profile)
        elif args.command == "list":
            result = envs.catalog(args.project)
        elif args.command == "verify":
            result = envs.verify(args.project, args.version_id)
        else:
            desc, executable = envs.resolve(args.project, args.version_id)
            result = {"envDigest": desc["envDigest"], "interpreter": str(executable)}
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
