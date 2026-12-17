"""模型可选用的标准库 SDK。装饰器负责声明字段和入口契约，并在每个 Worker 内独立管理资源与生命周期钩子。"""

import copy
import inspect
import threading
import time
from dataclasses import dataclass
from functools import wraps

__version__ = "1.0.0"


class _Missing:
    """标记声明中没有提供的值，供字段编译器区分“未指定”和“显式设置为 None”。
    业务代码应使用模块已有的 MISSING，另建实例无法通过相同的身份检查。

    输入参数
        无

    返回值
        _Missing 缺省标记。身份比较使用 is，不能用真假值判断。

    使用示例
        from tianshu import MISSING, field

        assert field(int).default is MISSING
        assert field(int | None, default=None).default is None
    """
    def __deepcopy__(self, memo):
        """保留缺省标记的身份，避免深拷贝字段声明后误认为它带有默认值。

        输入参数
            memo (dict) copy.deepcopy 维护的对象缓存。标记不含子对象，无需向其中写入。

        返回值
            _Missing 原标记自身，和复制前指向同一个对象。

        使用示例
            from copy import deepcopy
            from tianshu import MISSING

            assert deepcopy(MISSING) is MISSING
        """
        return self


MISSING = _Missing()


@dataclass(frozen=True)
class FieldSpec:
    """描述单个模型字段的公开名称、取值约束和默认行为。
    通常通过 field 创建，随入口函数的声明交给契约编译器。构造对象本身不做模型推理。

    输入参数
        type_hint (object) Python 类型或嵌套字段声明。省略时由函数的类型注解推断。
        required (bool | None) 是否必填。默认 None 表示沿用签名或类型声明的约定。
        default (object) 输入缺失时采用的默认值。缺省为 MISSING，和显式 None 有区别。
        alias (str | None) 对外使用的字段名，默认沿用模型内的原名。
        aliases (tuple[str, ...]) 额外接受的历史输入名，默认空元组。输出字段不支持历史别名。
        label (str) 控制台中展示的字段名称，默认为空字符串。
        description (str) 字段的业务解释，默认为空字符串。
        ge (int | float | None) 允许的最小值，含端点。默认不指定。
        gt (int | float | None) 不含端点的数值下界。默认不指定。
        le (int | float | None) 允许的最大值，含端点。默认不指定。
        lt (int | float | None) 不含端点的数值上界。默认不指定。
        min_length (int | None) 字符串最少字符数或数组最少元素数。默认不限制。
        max_length (int | None) 字符串最多字符数或数组最多元素数。默认不限制。
        pattern (str | None) 普通字符串的正则匹配规则，要求整串匹配时需加起止锚点。
        example (object) 供字段目录展示的示例值，默认 MISSING，不参与缺失值填充。

    返回值
        FieldSpec 只读字段声明。编译时还会核对字段类型和约束是否兼容。

    使用示例
        from tianshu import FieldSpec, field

        age = field(int, alias="years", aliases=["oldAge"], ge=0, le=120, example=28)
        assert isinstance(age, FieldSpec)
        assert age.alias == "years" and age.aliases == ("oldAge",)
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
    """创建可放入 Annotated 或模型输入输出声明的字段配置。
    别名为空或重复、required 不是布尔值或必填字段同时设置了默认值时抛出 ValueError。

    输入参数
        type_hint (object) 可选的位置参数，传 int、list[str] 等类型或嵌套字段声明。已有注解时可省略。
        **options (关键字参数) FieldSpec 的其余字段。alias 指定公开名，aliases 兼容旧输入名，
            default 用于补齐缺失输入。ge、gt、le、lt 控制数值范围，min_length、max_length 和
            pattern 约束长度或格式。输出声明不可设置 default 或 aliases。

    返回值
        FieldSpec 复制配置后得到的字段声明。别名列表统一保存为元组。

    使用示例
        from typing import Annotated
        from tianshu import field

        Amount = Annotated[int, field(ge=0, label="金额（分）")]
        channel = field(str, default="APP", aliases=["source"])
        assert channel.default == "APP" and channel.aliases == ("source",)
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
    """在模型入口上登记契约，支持直接写 @model 或先指定参数再装饰。
    装饰器只登记元数据。Worker 加载时才核对签名、输入模式与输出结构是否一致。

    输入参数
        fn (Callable | None) 要暴露的模型入口。使用带参数的装饰器时省略。
        inputs (dict | None) 输入声明。PARAMETERS 用函数参数名作键，PAYLOAD 描述整份输入。
        outputs (object | None) 输出的类型、FieldSpec 或字段声明字典。未指定时沿用返回注解。
        input_mode (str | None) PAYLOAD 把整份输入作为一个位置参数，PARAMETERS 按函数签名绑定。
            默认不限定，指定时必须和运行时所选入口模式一致。
        output_name (str | None) 把单个返回值包成对象时使用的非空字段名，默认不额外包装。

    返回值
        Callable 传入 fn 时返回带契约的原函数，否则返回接收入口函数的装饰器。直接调用仍返回原始业务值。

    使用示例
        from tianshu import field, model

        @model(inputs={"amount": field(ge=0)}, input_mode="PARAMETERS", output_name="score")
        def predict(amount: int) -> int:
            return amount * 2

        assert predict(21) == 42
        # Worker 接收 {"amount": 21}，按 output_name 输出 {"score": 42}。
    """
    if input_mode is not None:
        input_mode = input_mode.upper()
        if input_mode not in ("PAYLOAD", "PARAMETERS"):
            raise ValueError("unsupported input mode")
    if output_name is not None and (not isinstance(output_name, str) or not output_name):
        raise ValueError("output_name must be a nonempty string")

    def decorate(target):
        """把外层 model 提供的契约复制到目标的 __tianshu_contract__，不改变原函数签名。

        输入参数
            target (Callable) 装饰器接收的实际入口函数。

        返回值
            Callable 已登记元数据的同一个入口函数。

        使用示例
            from tianshu import model

            def double(n: int) -> int:
                return n * 2

            decorate = model(input_mode="PARAMETERS", output_name="score")
            assert decorate(double) is double
            assert double.__tianshu_contract__["output_name"] == "score"
        """
        target.__tianshu_contract__ = copy.deepcopy({
            "inputs": inputs, "outputs": outputs, "input_mode": input_mode, "output_name": output_name
        })
        return target

    return decorate(fn) if fn is not None else decorate


class ResourceError(RuntimeError):
    """表示 Worker 的模型资源不能再安全复用。
    资源递归加载、加载函数失败、返回 None 或访问已失败资源时触发。Worker 会结束当前代进程。

    输入参数
        args (tuple[object, ...]) 传给异常构造器的位置参数，通常为包含资源标识和失败原因的消息。

    返回值
        ResourceError 可由资源管理器抛出或由 Worker 捕获的运行时异常。

    使用示例
        from tianshu import ResourceError

        try:
            raise ResourceError("词表加载失败")
        except ResourceError as exc:
            assert str(exc) == "词表加载失败"
    """


@dataclass
class _Resource:
    """记录一个进程内资源从注册到可用或失败的状态。登记表通过此对象缓存首次加载的结果。

    输入参数
        load (Callable) 同步无参加载函数，应返回非 None 的资源。
        preload (bool) 为 True 时在模型准备期间加载，为 False 时等首次访问再加载。
        state (str) 初始为 REGISTERED，加载期间为 LOADING，最终为 READY 或 FAILED。
        value (object) 已加载的资源对象。加载完成前为 None。
        load_seconds (float) 首次加载的耗时，单位为秒，初始为 0。
        failure (str) 失败时保存的异常类型名，初始为空字符串。

    返回值
        _Resource 由登记表管理的资源条目，实例化时不会执行 load。

    使用示例
        from tianshu import _Resource

        item = _Resource(load=lambda: {"factor": 2}, preload=False)
        assert item.state == "REGISTERED" and item.value is None
    """
    load: object
    preload: bool
    state: str = "REGISTERED"
    value: object = None
    load_seconds: float = 0
    failure: str = ""


class _Registry:
    """管理一个 Worker 进程内的模型资源、预热函数和关闭函数。
    模型导入期间注册，预加载后冻结登记。首次加载使用可重入锁，允许一个加载函数访问另一个资源。

    输入参数
        无

    返回值
        _Registry 独立登记表。运行时的公共装饰器共用模块级 _registry。

    使用示例
        from tianshu import _Registry, _Resource

        registry = _Registry()
        registry.entries["demo:weights"] = _Resource(lambda: (1, 2), preload=True)
        registry.preload()
        assert registry.load("demo:weights") == (1, 2)
    """
    def __init__(self):
        """初始化资源字典、两类生命周期钩子和保护首次加载的可重入锁。

        输入参数
            无

        返回值
            None 构造函数在实例上建立空登记表，此时仍可注册资源。

        使用示例
            from tianshu import _Registry

            registry = _Registry()
            assert not registry.frozen and not registry.entries
        """
        self.entries = {}
        self.warmups = []
        self.shutdowns = []
        self.lock = threading.RLock()
        self.frozen = False

    def register(self, loader, collection):
        """检查生命周期函数并生成本进程内的登记键。调用方应持有 lock，并在同一临界区完成写入。
        已冻结、重名、非模块级函数、带参数的函数、异步函数或生成器函数均会导致 ValueError。

        输入参数
            loader (Callable) 在模型模块顶层定义的同步无参函数。
            collection (Collection[str]) 已登记的同类标识集合或以标识为键的字典，用于查重。

        返回值
            str 由模块名和函数限定名组成的键。此方法不会把函数加入集合。

        使用示例
            from tianshu import _Registry, _Resource

            def weights():
                return (1, 2)

            registry = _Registry()
            with registry.lock:
                key = registry.register(weights, registry.entries)
                registry.entries[key] = _Resource(weights, preload=False)
            assert key.endswith(":weights")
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
        """在锁内完成首次加载，后续调用复用缓存对象。找不到登记键时抛出 KeyError。
        递归加载、先前已失败、加载异常或返回 None 时抛出 ResourceError。

        输入参数
            key (str) register 返回的完整资源键，必须来自当前登记表。

        返回值
            object 成功加载的资源实例。同一进程按相同键访问时取得同一个对象。

        使用示例
            from tianshu import _Registry, _Resource

            registry = _Registry()
            registry.entries["demo:rates"] = _Resource(lambda: {"base": 3}, False)
            first = registry.load("demo:rates")
            assert registry.load("demo:rates") is first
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
        """先冻结登记，再按注册顺序初始化设置了 preload 的资源。延迟加载的条目仍可在预测时首次访问。

        输入参数
            无

        返回值
            None 成功后登记表保持冻结。遇到加载错误时中断预热并向上抛出 ResourceError。

        使用示例
            from tianshu import _Registry, _Resource

            registry = _Registry()
            registry.entries["demo:hot"] = _Resource(lambda: 2, True)
            registry.entries["demo:cold"] = _Resource(lambda: 3, False)
            registry.preload()
            assert registry.frozen and registry.entries["demo:hot"].state == "READY"
            assert registry.entries["demo:cold"].state == "REGISTERED"
        """
        with self.lock:
            self.frozen = True
            for key, item in self.entries.items():
                if item.preload:
                    self.load(key)


_registry = _Registry()


def resource(fn=None, *, preload=True):
    """把模型模块内的无参加载函数注册为进程内资源。加载函数只能在登记表冻结前定义。
    加载失败时抛出 ResourceError。不同 Worker 不共享资源实例。

    输入参数
        fn (Callable | None) 模块顶层的同步无参函数。直接写 @resource 时由装饰器接收。
        preload (bool) 仅限关键字。默认 True，在预热前加载。传 False 时首次访问才加载。

    返回值
        Callable 传入 fn 时得到无参资源访问函数，省略 fn 时得到配置好的装饰器。

    使用示例
        from tianshu import resource

        @resource(preload=False)
        def rates():
            return {"base": 3}

        assert rates()["base"] == 3
        assert rates() is rates()
    """
    if type(preload) is not bool:
        raise ValueError("preload must be boolean")

    def decorate(loader):
        """按外层的预加载设置登记资源，保留原加载函数的名称和模块信息。
        同一模型进程内不能重复登记相同的资源键。

        输入参数
            loader (Callable) 模型模块顶层的同步无参函数。加载成功时必须返回非 None 对象。

        返回值
            Callable 无参访问函数。调用时由登记表决定加载还是复用资源。

        使用示例
            from tianshu import resource

            def load_table():
                return {"A": 10}

            get_table = resource(preload=False)(load_table)
            assert get_table()["A"] == 10
        """
        with _registry.lock:
            key = _registry.register(loader, _registry.entries)
            _registry.entries[key] = _Resource(loader, preload)

        @wraps(loader)
        def get():
            """执行装饰后的无参访问函数。资源键由注册时的闭包保存，调用者无需传递。

            输入参数
                无

            返回值
                object 当前 Worker 内首次成功加载的对象。资源处于失败状态时抛出 ResourceError。

            使用示例
                from tianshu import resource

                @resource(preload=False)
                def threshold():
                    return 600

                assert threshold() == 600
            """
            return _registry.load(key)

        return get

    return decorate(fn) if fn is not None else decorate


def _register_hook(fn, collection):
    """在登记锁内核对生命周期回调的签名和唯一性，按注册顺序追加到指定列表。

    输入参数
        fn (Callable) 模块级同步无参回调，不能是生成器。
        collection (list[Callable]) 接收回调的列表。运行时分别使用预热列表和关闭列表。

    返回值
        Callable 登记的原函数，仍可按原名称调用。

    使用示例
        from tianshu import _register_hook

        def prepare_cache():
            return None

        hooks = []
        assert _register_hook(prepare_cache, hooks) is prepare_cache
        assert hooks == [prepare_cache]
    """
    with _registry.lock:
        keys = {f"{f.__module__}:{f.__qualname__}" for f in collection}
        _registry.register(fn, keys)
        collection.append(fn)
    return fn


def warmup(fn):
    """登记模型预热钩子。资源预加载完成后，Worker 按登记顺序执行钩子，再处理预热用例。
    钩子抛出异常会使本次准备失败。

    输入参数
        fn (Callable) 模型模块顶层的同步无参函数，通常用于检查资源或初始化缓存。

    返回值
        Callable 原函数。装饰时只登记，运行时忽略钩子的返回值。

    使用示例
        from tianshu import resource, warmup

        @resource
        def weights():
            return (1, 2)

        @warmup
        def verify_weights():
            if len(weights()) != 2:
                raise ValueError("权重数量错误")
    """
    return _register_hook(fn, _registry.warmups)


def shutdown(fn):
    """登记正常关闭时的清理钩子。Worker 按登记的逆序执行，进程被强制终止时无法保证执行。

    输入参数
        fn (Callable) 模块顶层的同步无参清理函数。推荐容许资源尚未加载或已清理。

    返回值
        Callable 原函数。登记时不执行清理，关闭阶段忽略其返回值。

    使用示例
        from tianshu import shutdown

        cache = {}

        @shutdown
        def clear_cache():
            cache.clear()
    """
    return _register_hook(fn, _registry.shutdowns)


__all__ = ["model", "field", "resource", "warmup", "shutdown"]
