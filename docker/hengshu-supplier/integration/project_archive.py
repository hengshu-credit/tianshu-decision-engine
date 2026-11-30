"""Read and write TianShu transfer archives without changing untouched component bytes."""

import hashlib
import io
import json
import zipfile
from pathlib import Path


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True,
                      allow_nan=False).encode("utf-8")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def pack(entries, compression=zipfile.ZIP_DEFLATED):
    result = io.BytesIO()
    with zipfile.ZipFile(result, "w") as archive:
        for name, data in entries.items():
            info = zipfile.ZipInfo(name, date_time=(2026, 11, 30, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            archive.writestr(info, data, compress_type=compression)
    return result.getvalue()


def lookup(value, pointer):
    for token in pointer[1:].split("/"):
        token = token.replace("~1", "/").replace("~0", "~")
        if token == "@json" and isinstance(value, str):
            value = json.loads(value)
        else:
            value = value[int(token) if isinstance(value, list) else token]
    return value


class Project:
    def __init__(self, path):
        with zipfile.ZipFile(path) as archive:
            self.manifest = json.loads(archive.read("manifest.json"))
            self.entries = {p: archive.read(p) for p in archive.namelist() if p != "manifest.json"}
            if len(archive.namelist()) != len(self.entries) + 1:
                raise ValueError("ZIP 条目重复")
        original = self.manifest.pop("artifactDigest")
        if digest(encode(self.manifest)) != original:
            raise ValueError("配置包清单摘要不匹配")
        if self.manifest["components"] != self.components():
            raise ValueError("配置包组件清单不匹配")
        self.resources = {}
        for name, data in self.entries.items():
            if name.startswith("resources/"):
                row = json.loads(data)
                if name != self.resource_path(row["key"]):
                    raise ValueError("配置资源与文件名不匹配")
                self.resources[row["key"]] = row
        self.check_references()

    @staticmethod
    def resource_path(key):
        return "resources/" + key.replace(":", "/") + ".json"

    def components(self):
        return [{"path": p, "size": len(v), "digest": digest(v),
                 "mediaType": "application/json" if p.endswith(".json") else "application/octet-stream"}
                for p, v in sorted(self.entries.items())]

    def check_references(self):
        for key, row in self.resources.items():
            paths = set()
            for ref in row["references"]:
                if ref["path"] in paths:
                    raise ValueError(f"{key} 引用路径重复 {ref['path']}")
                paths.add(ref["path"])
                actual = lookup(row["configuration"], ref["path"])
                if ref["external"]:
                    continue
                target = self.resources[ref["targetKey"]]["configuration"]
                expected = lookup(target, ref["childPath"]) if ref["childPath"] else target["id"]
                if str(actual) != str(expected):
                    raise ValueError(f"{key} {ref['path']} 取值 {actual} 与 {ref['targetKey']} 不符")
            for ref in row["versionReferences"]:
                lookup(row["configuration"], ref["path"])

    def build(self):
        self.check_references()
        for key, row in self.resources.items():
            path = self.resource_path(key)
            if path not in self.entries or json.loads(self.entries[path]) != row:
                self.entries[path] = encode(row)
        manifest = dict(self.manifest, components=self.components())
        manifest["artifactDigest"] = digest(encode(manifest))
        return pack({"manifest.json": encode(manifest), **dict(sorted(self.entries.items()))})


def save(directory, filename, data):
    path = Path(directory) / filename
    path.write_bytes(data)
    (path.parent / (filename + ".sha256")).write_text(f"{digest(data)}  {filename}\n", encoding="ascii")
    return path
