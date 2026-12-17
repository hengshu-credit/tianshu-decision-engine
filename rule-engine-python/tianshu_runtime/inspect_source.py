"""静态候选只用于选择入口。此命令不导入模型或执行装饰器。"""
import ast
import json
from pathlib import Path
import sys


def candidates(root):
    """检查进程按路径遍历 root 下的 Python 源文件，仅解析语法树。跳过超限或无法解析的脚本，
    返回最多 256 个同步入口候选，含定位信息、参数名和推测的输入方式，实际签名由 Worker 加载时确认。
    """
    rows = []
    budget = 4 << 20
    for file in sorted(root.rglob("*.py")):
        size = file.stat().st_size
        if size > 512 * 1024 or size > budget:
            continue
        budget -= size
        path = file.relative_to(root)
        parts = list(path.with_suffix("").parts)
        if parts[-1] == "__init__":
            parts.pop()
        if not parts or not all(p.isidentifier() for p in parts):
            continue
        try:
            block = ast.parse(file.read_text(encoding="utf-8-sig")).body
        except (SyntaxError, RecursionError, ValueError):
            continue
        module = ".".join(parts)

        def add(fn, target, kind, *, method=None, bound=False):
            """从函数节点 fn 提取形参，给 rows 追加由 target 和 kind 标识的入口。工厂入口另记实例方法 method，
            bound 为真时去掉已绑定的首个位置参数。忽略私有函数及超出候选上限的条目。
            """
            if fn.name.startswith("_") or len(rows) >= 256:
                return
            args = fn.args
            positional = [*args.posonlyargs, *args.args][int(bound):]
            names = [arg.arg for arg in [*positional, *args.kwonlyargs]]
            mode = "PAYLOAD" if len(positional) == 1 and not (args.kwonlyargs or args.vararg or args.kwarg) else "PARAMETERS"
            row = dict(kind=kind, target=f"{module}:{target}", inputMode=mode,
                       path=path.as_posix(), line=fn.lineno, parameters=names)
            if method:
                row["method"] = method
            rows.append(row)
        for node in block:
            if isinstance(node, ast.FunctionDef):
                add(node, node.name, "FUNCTION")
            if isinstance(node, ast.ClassDef) and not node.name.startswith("_"):
                for method in node.body:
                    if not isinstance(method, ast.FunctionDef):
                        continue
                    decorators = {d.id for d in method.decorator_list if isinstance(d, ast.Name)}
                    if decorators & {"staticmethod", "classmethod"}:
                        add(method, node.name + "." + method.name, "FUNCTION", bound="classmethod" in decorators)
                    else:
                        add(method, node.name, "FACTORY", method=method.name, bound=True)
    return rows


if __name__ == "__main__":
    sys.stdout.buffer.write(json.dumps(candidates(Path(sys.argv[1])), ensure_ascii=False).encode())
