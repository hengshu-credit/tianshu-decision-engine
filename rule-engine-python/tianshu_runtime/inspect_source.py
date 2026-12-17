"""静态候选只用于选择入口。此命令不导入模型或执行装饰器。"""
import ast
import json
from pathlib import Path
import sys


def candidates(root):
    """扫描模型源码的语法树，列出最多 256 个同步入口。不会导入模型或执行装饰器。
    单个脚本上限为 512 KiB，整个扫描的读取预算为 4 MiB。超限或无法解析的脚本会被跳过。
    候选的传参方式由形参推断。真正装载入口时，Worker 还会核对签名和契约。

    输入参数
        root (pathlib.Path) 解包后的模型根目录。相对于此目录的路径决定候选的模块名。

    返回值
        list[dict] 每项含 kind、target、inputMode、path、line 和 parameters。
            普通函数、静态方法和类方法使用 FUNCTION，需构造实例的方法使用 FACTORY 并附加 method。
            未找到可选入口时返回空列表。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.inspect_source import candidates

        with TemporaryDirectory() as folder:
            root = Path(folder)
            script = root / "risk.py"
            script.write_text("def score(age, income): return age + income", encoding="utf-8")
            row = candidates(root)[0]
            assert row["target"] == "risk:score"
            assert row["inputMode"] == "PARAMETERS"
            assert row["parameters"] == ["age", "income"]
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
            """在当前模块的扫描过程中追加候选，跳过私有名称和超出总量上限的条目。
            只有一个实际位置参数且无关键字专用、可变位置和可变关键字参数时，候选才标记为 PAYLOAD。

            输入参数
                fn (ast.FunctionDef) 当前遍历到的同步函数或方法声明。
                target (str) 模块内的目标名称。实例方法传工厂名，静态方法可传“类名.方法名”。
                kind (str) FUNCTION 表示可直接调用，FACTORY 表示需先构造实例。
                method (str | None) FACTORY 的实例方法名，默认 None。
                bound (bool) 为 True 时从参数列表去掉已绑定的首个位置参数，例如 self，默认 False。

            返回值
                None 通过闭包向 rows 写入候选信息，复用外层已解析的 module 和 path。

            使用示例
                # 在 candidates 遍历类成员时调用，add 只在该作用域内可见。
                import ast

                node = ast.parse("class Risk:\\n    def score(self, age): return age").body[0]
                fn = node.body[0]
                add(fn, node.name, "FACTORY", method=fn.name, bound=True)
                assert rows[-1]["parameters"] == ["age"]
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
