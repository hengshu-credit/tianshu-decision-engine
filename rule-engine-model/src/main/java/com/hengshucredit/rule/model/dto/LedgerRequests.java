package com.hengshucredit.rule.model.dto;

/** 台账写入请求。按文章、事件、类型或素材选择对应记录，编辑已有内容时携带读取到的乐观锁版本。 */
public final class LedgerRequests {
    /** 外层类仅组织写入请求类型，直接构造对应的嵌套记录。 */
    private LedgerRequests() { }
    /**
     * 新建或更新台账草稿。发布前可先保存不完整的内容。
     *
     * @param version 更新已有草稿时读取到的锁版本
     * @param content 本次要保存的文章内容和引用
     */
    public record SaveDraft(Long version, LedgerContent content) { }
    /**
     * 发布指定文章的已保存草稿。服务端按锁版本取当前草稿并冻结发布快照。
     *
     * @param version 发布前读取的文章锁版本
     */
    public record Publish(Long version) { }
    /** 台账文章独立发布可保留默认阅读版本，旧客户端未传时默认切换。 */
    public record PublishArticle(Long version, Boolean setLatest) { }
    /**
     * 保存台账事件及其状态选项。更新时可保留原编码，新建事件须显式指定唯一编码。
     *
     * @param title 事件名称
     * @param status 当前状态，须属于本事件的可选值
     * @param scope GLOBAL 或 PROJECT 作用域
     * @param projectId 项目作用域下的项目主键
     * @param version 更新时读取的事件锁版本
     * @param typeId 可选的事件类型主键
     * @param statusOptions 事件可用的状态值及标签，旧客户端省略时沿用已有配置
     * @param code 唯一事件编码，新增时必填
     */
    public record Event(String title, String status, String scope, Long projectId, Long version, Long typeId, java.util.List<StatusOption> statusOptions, String code) {
        /**
         * 兼容只提交基本属性的事件编辑请求，类型、状态列表及编码留空。
         *
         * @param title 事件名称
         * @param status 当前状态，须属于本事件的可选值
         * @param scope GLOBAL 或 PROJECT 作用域
         * @param projectId 项目作用域下的项目主键
         * @param version 更新时读取的事件锁版本
         */
        public Event(String title, String status, String scope, Long projectId, Long version) { this(title, status, scope, projectId, version, null, null, null); }
        /**
         * 兼容同时指定事件类型的编辑请求，状态列表及编码留空。
         *
         * @param title 事件名称
         * @param status 当前状态，须属于本事件的可选值
         * @param scope GLOBAL 或 PROJECT 作用域
         * @param projectId 项目作用域下的项目主键
         * @param version 更新时读取的事件锁版本
         * @param typeId 可选的事件类型主键
         */
        public Event(String title, String status, String scope, Long projectId, Long version, Long typeId) { this(title, status, scope, projectId, version, typeId, null, null); }
        /**
         * 编辑已有事件及状态选项，编码留空以复用原值。
         *
         * @param title 事件名称
         * @param status 当前状态，须属于本事件的可选值
         * @param scope GLOBAL 或 PROJECT 作用域
         * @param projectId 项目作用域下的项目主键
         * @param version 更新时读取的事件锁版本
         * @param typeId 可选的事件类型主键
         * @param options 事件可用的状态值及标签，旧客户端省略时沿用已有配置
         */
        public Event(String title, String status, String scope, Long projectId, Long version, Long typeId, java.util.List<StatusOption> options) { this(title, status, scope, projectId, version, typeId, options, null); }
    }
    /**
     * 事件的一项可选状态。当前状态保存选项值，界面使用对应标签。
     *
     * @param value 事件状态的存储值
     * @param label 界面展示的状态名称
     */
    public record StatusOption(String value, String label) { }
    /**
     * 编辑台账类型。新建时提供唯一编码，修改时按锁版本核对当前记录。
     *
     * @param name 类型名称
     * @param sortOrder 列表展示顺序
     * @param version 已有类型的锁版本
     * @param code 唯一类型编码
     */
    public record EventType(String name, Integer sortOrder, Long version, String code) {
        /**
         * 兼容省略编码的类型编辑请求，由服务端读取已有编码。
         *
         * @param name 类型名称
         * @param sortOrder 列表展示顺序
         * @param version 编辑时取得的锁版本
         */
        public EventType(String name, Integer sortOrder, Long version) { this(name, sortOrder, version, null); }
    }
    /**
     * 修改台账素材的名称与归属，已有引用时由服务端复核可见范围。
     *
     * @param name 素材展示名称
     * @param scope 素材的全局或项目作用域
     * @param projectId 项目级素材所属项目主键
     * @param version 修改前的素材锁版本
     */
    public record Asset(String name, String scope, Long projectId, Long version) { }
}
