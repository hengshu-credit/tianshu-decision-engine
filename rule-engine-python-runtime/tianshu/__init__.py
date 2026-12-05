"""Optional, standard-library-only API for a Tianshu Python model."""

import copy
import inspect
import threading
import time
from dataclasses import dataclass
from functools import wraps

__version__ = "1.0.0"


class _Missing:
    def __deepcopy__(self, memo):
        return self


MISSING = _Missing()


@dataclass(frozen=True)
class FieldSpec:
    type_hint: object = MISSING
    required: bool | None = None
    default: object = MISSING
    alias: str | None = None
    aliases: tuple = ()
    label: str = ""
    description: str = ""
    ge: int | float | None = None
    gt: int | float | None = None
    le: int | float | None = None
    lt: int | float | None = None
    min_length: int | None = None
    max_length: int | None = None
    pattern: str | None = None
    example: object = MISSING


def field(type_hint=MISSING, **options):
    aliases = options.get("aliases", ())
    if not isinstance(aliases, (list, tuple)):
        raise ValueError("field aliases must be a list of names")
    names = ([options["alias"]] if options.get("alias") is not None else []) + list(aliases)
    if any(not isinstance(k, str) or not k for k in names) or len(set(names)) != len(names):
        raise ValueError("empty or duplicate field alias")
    options["aliases"] = tuple(aliases)
    if options.get("required") is not None and type(options["required"]) is not bool:
        raise ValueError("field required must be boolean")
    if options.get("required") and "default" in options:
        raise ValueError("required field cannot have a platform default")
    return FieldSpec(type_hint, **copy.deepcopy(options))


def model(fn=None, *, inputs=None, outputs=None, input_mode=None, output_name=None):
    if input_mode is not None:
        input_mode = input_mode.upper()
        if input_mode not in ("PAYLOAD", "PARAMETERS"):
            raise ValueError("unsupported input mode")
    if output_name is not None and (not isinstance(output_name, str) or not output_name):
        raise ValueError("output_name must be a nonempty string")

    def decorate(target):
        target.__tianshu_contract__ = copy.deepcopy({
            "inputs": inputs, "outputs": outputs, "input_mode": input_mode, "output_name": output_name
        })
        return target

    return decorate(fn) if fn is not None else decorate


class ResourceError(RuntimeError):
    """The process must retire after a resource fails."""


@dataclass
class _Resource:
    load: object
    preload: bool
    state: str = "REGISTERED"
    value: object = None
    load_seconds: float = 0
    failure: str = ""


class _Registry:
    def __init__(self):
        self.entries = {}
        self.warmups = []
        self.shutdowns = []
        self.lock = threading.RLock()
        self.frozen = False

    def register(self, loader, collection):
        if self.frozen or not inspect.isfunction(loader) or loader.__qualname__ != loader.__name__:
            raise ValueError("lifecycle functions must be registered at module scope before loading")
        if inspect.signature(loader).parameters or inspect.iscoroutinefunction(loader) or inspect.isgeneratorfunction(loader):
            raise ValueError("lifecycle function must be synchronous and take no arguments")
        key = f"{loader.__module__}:{loader.__qualname__}"
        if key in collection:
            raise ValueError(f"duplicate lifecycle function {key}")
        return key

    def load(self, key):
        with self.lock:
            item = self.entries[key]
            if item.state == "READY":
                return item.value
            if item.state != "REGISTERED":
                raise ResourceError(f"resource {key} is {item.state}")
            item.state = "LOADING"
            started = time.monotonic()
            try:
                value = item.load()
                if value is None:
                    raise ResourceError(f"resource {key} returned None")
            except BaseException as exc:
                item.state = "FAILED"
                item.failure = type(exc).__name__
                raise ResourceError(f"resource {key} failed ({item.failure})") from exc
            finally:
                item.load_seconds = time.monotonic() - started
            item.value = value
            item.state = "READY"
            return value

    def preload(self):
        with self.lock:
            self.frozen = True
            for key, item in self.entries.items():
                if item.preload:
                    self.load(key)


_registry = _Registry()


def resource(fn=None, *, preload=True):
    if type(preload) is not bool:
        raise ValueError("preload must be boolean")

    def decorate(loader):
        with _registry.lock:
            key = _registry.register(loader, _registry.entries)
            _registry.entries[key] = _Resource(loader, preload)

        @wraps(loader)
        def get():
            return _registry.load(key)

        return get

    return decorate(fn) if fn is not None else decorate


def _register_hook(fn, collection):
    with _registry.lock:
        keys = {f"{f.__module__}:{f.__qualname__}" for f in collection}
        _registry.register(fn, keys)
        collection.append(fn)
    return fn


def warmup(fn):
    return _register_hook(fn, _registry.warmups)


def shutdown(fn):
    return _register_hook(fn, _registry.shutdowns)


__all__ = ["model", "field", "resource", "warmup", "shutdown"]
