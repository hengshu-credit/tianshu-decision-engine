package com.hengshucredit.rule.core.engine;

/**
 * 在显式写入时提供原始值读取能力，允许实现绕过惰性加载，同时保留普通 Map 读取的原有行为。
 */
public interface RuntimeWriteTarget {
    /**
     * 运行时写入嵌套字段前读取原始值，允许实现绕过常规取值时的惰性加载。
     *
     * @param key 当前层字段名
     * @return 用于继续写入的原始值
     */
    Object runtimeValue(String key);
}
