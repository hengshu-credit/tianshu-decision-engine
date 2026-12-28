package com.hengshucredit.rule.server.service.python;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** 迁移环境的可移植版本约束。解释器、Wheel 和下载凭据由目标运行时管理。 */
public record PythonEnvironmentLock(String pythonVersion, List<String> dependencies) {
    public PythonEnvironmentLock {
        if (pythonVersion == null || pythonVersion.length() > 100 || !pythonVersion.matches("[0-9]+\\.[0-9]+\\.[0-9]+"))
            throw new IllegalArgumentException("迁移环境须提供精确的 Python 版本号");
        if (dependencies == null || dependencies.isEmpty() || dependencies.size() > 4096)
            throw new IllegalArgumentException("Python 锁定清单须包含 1 到 4096 项");
        var names = new HashSet<String>();
        for (String pin : dependencies) {
            if (pin == null || pin.length() > 512
                    || !pin.matches("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?==[0-9][A-Za-z0-9.!_+-]*"))
                throw new IllegalArgumentException("Python 锁定依赖必须为精确的 name==version");
            if (!names.add(pin.substring(0, pin.indexOf("==")).toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-")))
                throw new IllegalArgumentException("Python 锁定清单含重复包名");
        }
        dependencies = List.copyOf(dependencies);
    }
}
