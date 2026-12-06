"""静态候选只用于选择入口。此命令不导入模型或执行装饰器。"""
import ast
import json
from pathlib import Path
import sys


def candidates(root):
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
