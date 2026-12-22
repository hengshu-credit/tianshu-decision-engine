import json
import subprocess
import zipfile

import pytest

from tianshu_runtime.environments import Environments


def test_explicit_rebuild_advances_catalog_without_changing_frozen_identity(tmp_path, monkeypatch):
    envs = Environments(tmp_path / "env", "3.12.12")
    monkeypatch.setenv("UV_OFFLINE", "1")
    first = envs.build("0", "CPU", [])
    path = envs.catalog_dir / (first["id"] + ".json")
    legacy = {k: v for k, v in first.items() if k != "catalogRevision"}
    path.write_text(json.dumps(legacy), encoding="utf-8")
    assert envs.resolve("0", first["id"])[0] == legacy
    again = envs.build("0", "CPU", [])
    last = envs.build("0", "CPU", [])
    assert first["id"] == again["id"] == last["id"]
    assert last["catalogRevision"] > again["catalogRevision"] > 0
    assert envs.catalog("0") == [last]
    assert envs.verify("0", first["id"])["inventoryVerified"]


def test_build_and_offline_restore_pinned_python_environment(tmp_path, monkeypatch):
    envs = Environments(tmp_path / "env", "3.12.12")
    first = envs.build("11", "信用评分", ["packaging==24.2"])
    second = envs.build("11", "信用评分", ["packaging==25.0"])
    assert first["envDigest"] != second["envDigest"]
    assert first["baseProfileDigest"] == second["baseProfileDigest"]
    assert envs.catalog("12") == []
    with pytest.raises(ValueError):
        envs.resolve("12", first["id"])
    for e, expected in [(first, "24.2"), (second, "25.0")]:
        python = envs.resolve("11", e["id"])[1]
        assert subprocess.check_output([python, "-I", "-c", "import packaging; print(packaging.__version__)"], text=True).strip() == expected
    # A fresh installation prefix and empty uv cache are restored solely from the original frozen artifacts.
    monkeypatch.setenv("UV_CACHE_DIR", str(tmp_path / "empty-cache"))
    monkeypatch.setenv("UV_OFFLINE", "1")
    replica = Environments(envs.root, "3.12.12", installs=tmp_path / "replica")
    restored = replica.resolve("11", first["id"])[1]
    assert restored != python and subprocess.check_output([restored, "-I", "-c", "import packaging;print(packaging.__version__)"]).strip() == b"24.2"
    wheel = next((envs.root / "wheels").glob("*/packaging-24.2-*.whl"))
    wheel.write_bytes(b"damaged")
    with pytest.raises(ValueError, match="摘要"):
        Environments(envs.root, "3.12.12", installs=tmp_path / "another").resolve("11", first["id"])


@pytest.mark.parametrize("requirement", ["-e .", "demo @ https://example.org/x.whl", "../anything", "--extra-index-url x"])
def test_only_registry_requirements_are_accepted(requirement):
    with pytest.raises(ValueError):
        Environments.requirements([requirement])


def private_wheel(directory, version, value, name="example_weights", requirements=()):
    dist = f"{name}-{version}.dist-info"
    path = directory / f"{name}-{version}-py3-none-any.whl"
    with zipfile.ZipFile(path, "w") as wheel:
        files = {name + ".py": f"VALUE = {value!r}\n",
                 f"{dist}/METADATA": f"Metadata-Version: 2.1\nName: {name}\nVersion: {version}\n" +
                                     "".join(f"Requires-Dist: {req}\n" for req in requirements),
                 f"{dist}/WHEEL": "Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n"}
        for name, content in files.items():
            wheel.writestr(name, content)
        wheel.writestr(f"{dist}/RECORD", "".join(f"{name},,\n" for name in [*files, f"{dist}/RECORD"]))
    return path


def test_approved_private_wheel_sdk_and_interpreter_are_restorable_without_network_or_source(tmp_path, monkeypatch):
    state = tmp_path / "state"
    envs = Environments(state, "3.12.12")
    first = private_wheel(tmp_path, "1.0", 3)
    entry = envs.register_wheel("11", first)
    assert envs.private_wheels("12") == []
    assert envs.register_wheel("11", first) == entry
    with pytest.raises(ValueError):
        envs.register_wheel("11", private_wheel(tmp_path, "1.0", 7))
    bundle = private_wheel(tmp_path, "1.0", "fixture", "example_bundle", ["example-weights==1.0"])
    envs.register_wheel("11", bundle)
    old = envs.build("11", "model one", ["example-bundle==1.0"])
    envs.register_wheel("11", private_wheel(tmp_path, "2.0", 7))
    new = envs.build("11", "model two", ["example-weights==2.0"])
    assert old["envDigest"] != new["envDigest"]
    assert old["interpreter"]["sha256"] == new["interpreter"]["sha256"]
    assert old["sdk"]["sha256"] in {w["sha256"] for w in old["wheels"]}
    monkeypatch.setenv("UV_OFFLINE", "1")
    monkeypatch.setenv("UV_PYTHON_INSTALL_DIR", str(tmp_path / "empty-managed-python"))
    monkeypatch.setenv("UV_CACHE_DIR", str(tmp_path / "empty-cache"))
    replica = Environments(state, "3.12.12", installs=tmp_path / "fresh-installs")
    script = "import json,sys,tianshu,example_weights as w; print(json.dumps([w.VALUE,tianshu.__version__,sys.base_prefix]))"
    for desc, expected in [(old, 3), (new, 7)]:
        _, python = replica.resolve("11", desc["id"])
        value, sdk, restored_prefix = json.loads(subprocess.check_output([python, "-I", "-c", script]))
        assert value == expected
        assert sdk == old["sdk"]["version"]
        assert str(tmp_path) in restored_prefix
    assert not list((tmp_path / "empty-managed-python").glob("cpython*"))
