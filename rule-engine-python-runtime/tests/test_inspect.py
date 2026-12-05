from tianshu_runtime.inspect_source import candidates


def test_inspect_does_not_import_and_reports_actual_module_method_and_argument(tmp_path):
    pkg = tmp_path / "business"
    pkg.mkdir()
    (pkg / "__init__.py").write_text("", encoding="utf8")
    (pkg / "score.py").write_text("""
raise RuntimeError("this module must not be imported when selecting the entry")
def score(payload): return payload
class A:
    def predict(self, a, b): return a + b
    @staticmethod
    def twice(n): return n * 2
async def not_a_synchronous_entry(x): return x
""", encoding="utf8")
    rows = candidates(tmp_path)
    assert [(r["kind"],r["target"],r.get("method"),r["parameters"]) for r in rows] == [
        ("FUNCTION", "business.score:score", None, ["payload"]),
        ("FACTORY", "business.score:A", "predict", ["a","b"]),
        ("FUNCTION", "business.score:A.twice", None, ["n"])]
