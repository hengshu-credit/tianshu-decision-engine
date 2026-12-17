package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.runtime.Value;
import com.alibaba.qlexpress4.runtime.context.ExpressContext;
import com.alibaba.qlexpress4.runtime.data.MapItemValue;

import java.util.AbstractMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** QL 全局变量直接读写请求上下文；局部变量仍由 QL 的词法作用域管理。 */
final class RequestMapExpressContext extends AbstractMap<String, Object> implements ExpressContext, RuntimeWriteTarget {
    private final Map<String, Object> source;
    private final RequestContext request;
    private final Map<String, Value> handles = new HashMap<>();
    private Map<String, Object> readOnlyWrites;

    /**
     * 将请求参数适配为 QLExpress 可直接读写的全局变量上下文。
     *
     * @param source 调用方传入的原始字段映射
     * @param request 负责写入保护与监听通知的请求状态
     */
    RequestMapExpressContext(Map<String, Object> source, RequestContext request) {
        this.source = source;
        this.request = request;
    }

    /**
     * 为变量名缓存读写句柄。赋值经 RequestContext.setValue 处理，
     * 以便普通脚本赋值和内置函数写入走同一套请求上下文。
     *
     * @param attachments 引擎附加信息，字段查找只依赖变量名
     * @param name 脚本读取或赋值的全局变量名
     * @return 同一变量在本次执行中复用的读写句柄
     */
    @Override public Value get(Map<String, Object> attachments, String name) {
        return handles.computeIfAbsent(name, key -> new MapItemValue(key, this, key) {
            /**
             * 将引擎内部赋值委托给请求上下文，统一触发字段保护和同步回写。
             *
             * @param value 当前变量要写入的值
             */
            @Override public void setInner(Object value) { request.setValue(key, value); }
        });
    }

    /**
     * 读取脚本字段，优先返回只读输入上本次执行产生的覆盖值。
     *
     * @param key 字段键
     * @return 当前可见值，未找到时为 null
     */
    @Override public Object get(Object key) {
        if (readOnlyWrites != null && readOnlyWrites.containsKey(key)) return readOnlyWrites.get(key);
        return source.get(key);
    }

    /**
     * 写入前读取原始值，在底层支持时跳过惰性取数。
     *
     * @param key 待写入的字段键
     * @return 执行覆盖值或底层原始值
     */
    @Override public Object runtimeValue(String key) {
        if (readOnlyWrites != null && readOnlyWrites.containsKey(key)) return readOnlyWrites.get(key);
        return source instanceof RuntimeWriteTarget target ? target.runtimeValue(key) : source.get(key);
    }

    /**
     * 优先写回原 Map。若调用方传入只读 Map，则把赋值保存在本次执行的覆盖层，
     * 后续读取可见，调用方持有的只读对象保持原样。
     *
     * @param key 目标字段键
     * @param value 本次写入的值
     * @return 写入前可见的字段值
     */
    @Override public Object put(String key, Object value) {
        try { return source.put(key, value); }
        catch (UnsupportedOperationException readOnly) {
            Object previous = runtimeValue(key);
            if (readOnlyWrites == null) readOnlyWrites = new LinkedHashMap<>();
            readOnlyWrites.put(key, value);
            return previous;
        }
    }

    /**
     * 判断当前上下文是否定义字段，包括显式赋值为 null 的覆盖项。
     *
     * @param key 待查找的键
     * @return 覆盖层或原始输入包含该键时为 true
     */
    @Override public boolean containsKey(Object key) {
        return readOnlyWrites != null && readOnlyWrites.containsKey(key) || source.containsKey(key);
    }

    /**
     * 枚举脚本当前可见的字段，存在只读覆盖值时先生成合并副本。
     *
     * @return 原始映射或合并副本的条目集合
     */
    @Override public Set<Entry<String, Object>> entrySet() {
        if (readOnlyWrites == null) return source.entrySet();
        Map<String, Object> combined = new LinkedHashMap<>(source);
        combined.putAll(readOnlyWrites);
        return combined.entrySet();
    }
}
