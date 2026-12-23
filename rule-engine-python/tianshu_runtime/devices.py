"""按节点实际可见的 CUDA 设备提供运行基座。旧模板只用于恢复和重建。"""

import ctypes
import os
from copy import copy


LEGACY_PROFILES = {
    "custom": [],
    "general-cpu": ["numpy==2.2.6", "pandas==2.3.3"],
    "torch-pyg-cpu": ["numpy==2.2.6", "pandas==2.3.3", "pydantic==2.11.7", "torch==2.5.1+cpu",
                      "torch-geometric==2.6.1", "torch-scatter==2.1.2+pt25cpu"],
}
PROFILES = {"cpu": [], "gpu": [], **LEGACY_PROFILES}
TORCH_PACKAGES = ("torch", "torchvision", "torchaudio")
CUDA_INDEX = "pytorch-cu128"
TORCH_SUFFIX = {"cpu": "+cpu", "gpu": "+cu128"}


def gpu_error():
    """直接询问运行时可见的驱动，避免宿主机有显卡、容器却不能使用时误报可用。"""
    if os.getenv("CUDA_VISIBLE_DEVICES", "0").strip() in ("", "-1"):
        return "部署已隐藏 CUDA 设备"
    try:
        driver = ctypes.WinDLL("nvcuda.dll") if os.name == "nt" else ctypes.CDLL("libcuda.so.1")
        count, version = ctypes.c_int(), ctypes.c_int()
        if driver.cuInit(0) or driver.cuDeviceGetCount(ctypes.byref(count)) or count.value < 1:
            return "运行节点没有可用的 NVIDIA GPU"
        if driver.cuDriverGetVersion(ctypes.byref(version)) or version.value < 12080:
            return "GPU 基座需要支持 CUDA 12.8 或更高版本的驱动"
    except (OSError, AttributeError):
        return "运行节点未检测到 NVIDIA 驱动或未挂载 GPU"
    return ""


def profiles():
    """向控制台及命令行返回同一套设备状态与不可用原因。"""
    reason = gpu_error()
    return [{"id": "cpu", "name": "CPU", "available": True},
            {"id": "gpu", "name": "GPU", "available": not reason, "reason": reason}]


def check_device(profile):
    """构建和恢复时独立校验，禁止未识别的设备或静默回退。"""
    if profile not in PROFILES:
        raise ValueError("未知的运行基座")
    if profile == "gpu" and (reason := gpu_error()):
        raise ValueError(reason)


def device_sources(envs, profile):
    """按本次构建的设备选择 PyTorch 源，不修改共享的下载源配置。"""
    if profile != "gpu":
        return envs
    result = copy(envs)
    store = result.store = copy(envs.store)
    store.routes = {**store.routes, **dict.fromkeys(TORCH_PACKAGES, CUDA_INDEX)}
    return result
