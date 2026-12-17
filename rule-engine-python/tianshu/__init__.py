"""模型可选用的标准库 SDK。装饰器负责声明字段和入口契约，并在每个 Worker 内独立管理资源与生命周期钩子。"""

import copy
import inspect
import threading
import time
from dataclasses import dataclass
from functools import wraps

__version__ = "1.0.0"


class _Missing:
    """表示字段没有提供值的单例类型。声明和编译字段时用 MISSING 与显式传入的 None 区分。"""
    def __deepcopy__(self, memo):
        """复制字段声明时由 copy.deepcopy 传入缓存 memo。直接返回原单例，使复制后的默认值仍能用身份比较判断是否缺省。"""
        return self


MISSING = _Missing()


@dataclass(frozen=True)
class FieldSpec:
    """field 生成的只读字段声明，供契约编译器解析类型、必填性、默认值、公开名称、兼容别名、显示信息与校验条件。
    数值界限分含端点与不含端点两类，长度对字符串按字符数、对数组按元素数计算。
    """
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
    """在 Annotated 或模型输入输出声明中，用可选的 type_hint 指定字段类型，options 提供别名、默认值及范围等 FieldSpec 选项。
    返回复制后的字段声明。输入可用 aliases 接受旧名称，alias 决定公开名称，必填字段不可同时指定平台默认值。
    """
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
    """用作模型入口装饰器。fn 可直接传入，也可省略以先配置 inputs 和 outputs 字段声明。
    input_mode 选择整份载荷 PAYLOAD 或按签名传参 PARAMETERS，output_name 将单个结果包装为具名字段。
    返回原入口或待应用的装饰器，元数据由 Worker 加载时读取。
    """
    if input_mode is not None:
        input_mode = input_mode.upper()
        if input_mode not in ("PAYLOAD", "PARAMETERS"):
            raise ValueError("unsupported input mode")
    if output_name is not None and (not isinstance(output_name, str) or not output_name):
        raise ValueError("output_name must be a nonempty string")

    def decorate(target):
        """将本次入口配置的深拷贝挂到 target 的 __tianshu_contract__ 并返回原对象，保留原调用签名。"""
        target.__tianshu_contract__ = copy.deepcopy({
            "inputs": inputs, "outputs": outputs, "input_mode": input_mode, "output_name": output_name
        })
        return target

    return decorate(fn) if fn is not None else decorate


class ResourceError(RuntimeError):
    """资源处于加载中、已失败或加载结果为空时抛出。该异常传播到 Worker 后会使当前进程退出，避免复用不完整的资源。"""


@dataclass
class _Resource:
    """记录单个进程内的资源加载函数 load、预加载开关 preload 和状态。成功后缓存 value，失败时记录异常类型，load_seconds 以秒计。"""
    load: object
    preload: bool
    state: str = "REGISTERED"
    value: object = None
    load_seconds: float = 0
    failure: str = ""


class _Registry:
    """进程内共享的资源和钩子登记表。模型导入期间接受注册，预加载时冻结登记，并通过可重入锁保护资源的首次加载。"""
    def __init__(self):
        """为当前进程建立空资源表、按注册顺序排列的预热和关闭钩子列表，以及保护注册与加载的锁。"""
        self.entries = {}
        self.warmups = []
        self.shutdowns = []
        self.lock = threading.RLock()
        self.frozen = False

    def register(self, loader, collection):
        """注册装饰器在持锁时传入模块级无参函数 loader 和已有标识集合 collection。校验通过后返回由模块与函数名组成的唯一键。
        登记已冻结、签名不符合要求或同类名称重复时抛出 ValueError，实际登记由调用方完成。
        """
        if self.frozen or not inspect.isfunction(loader) or loader.__qualname__ != loader.__name__:
            raise ValueError("lifecycle functions must be registered at module scope before loading")
        if inspect.signature(loader).parameters or inspect.iscoroutinefunction(loader) or inspect.isgeneratorfunction(loader):
            raise ValueError("lifecycle function must be synchronous and take no arguments")
        key = f"{loader.__module__}:{loader.__qualname__}"
        if key in collection:
            raise ValueError(f"duplicate lifecycle function {key}")
        return key

    def load(self, key):
        """按登记键 key 获取资源，多次访问返回同一个成功加载的对象。首次调用在锁内执行加载函数并记录秒数。
        递归加载、加载失败或返回 None 时抛出 ResourceError，防止继续使用故障资源。
        """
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
        """模型完成契约核验后调用。冻结后续登记，按注册顺序加载标记为预加载的资源，其他资源等首次访问时再加载。"""
        with self.lock:
            self.frozen = True
            for key, item in self.entries.items():
                if item.preload:
                    self.load(key)


_registry = _Registry()


def resource(fn=None, *, preload=True):
    """将模块级无参函数 fn 注册为进程内资源，返回同名的无参访问函数。可省略 fn 先指定布尔开关 preload。
    默认在预热前加载，设为 False 时首次调用才加载。访问成功后复用同一对象，失败由 ResourceError 报告。
    """
    if type(preload) is not bool:
        raise ValueError("preload must be boolean")

    def decorate(loader):
        """把加载函数 loader 及预加载策略登记到当前进程的资源表，返回保留原函数元数据的资源访问函数。"""
        with _registry.lock:
            key = _registry.register(loader, _registry.entries)
            _registry.entries[key] = _Resource(loader, preload)

        @wraps(loader)
        def get():
            """模型按原函数名无参调用，按闭包保存的登记键获取缓存对象。尚未加载时由登记表串行完成首次加载。"""
            return _registry.load(key)

        return get

    return decorate(fn) if fn is not None else decorate


def _register_hook(fn, collection):
    """把模块级无参函数 fn 追加到指定钩子列表 collection，注册前在锁内核对签名和重名，成功后返回原函数。"""
    with _registry.lock:
        keys = {f"{f.__module__}:{f.__qualname__}" for f in collection}
        _registry.register(fn, keys)
        collection.append(fn)
    return fn


def warmup(fn):
    """用作预热装饰器，登记并返回同步无参函数 fn。资源预加载完成后、执行预热用例前按登记顺序调用，异常会使模型准备失败。"""
    return _register_hook(fn, _registry.warmups)


def shutdown(fn):
    """用作关闭装饰器，登记并返回同步无参函数 fn。Worker 收到正常关闭请求后按登记逆序调用，强制终止进程时无法保证执行。"""
    return _register_hook(fn, _registry.shutdowns)


__all__ = ["model", "field", "resource", "warmup", "shutdown"]
