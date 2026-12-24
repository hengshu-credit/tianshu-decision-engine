package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;

/**
 * 预检和执行共用的导入选项，构造时只校验选择。项目级写入须明确目标项目、项目映射或新建项目意图。
 * 发布规则和更新函数均需显式开启，固定版本依赖按具体引用与目标快照绑定。
 *
 * @param targetProjectId 单个目标项目的主键
 * @param targetScope 全局或项目级导入范围
 * @param variablePolicy 同编码变量的处理方式
 * @param resourcePolicy 其他资源的默认冲突处理方式
 * @param suffix 为新建副本追加的后缀
 * @param createProject 是否创建目标项目
 * @param projectCode 拟创建或更新的项目编码
 * @param projectName 新建项目名称
 * @param projectBindings 源项目 ID 文本到真实目标 ID 的映射
 * @param publishRules 是否要求发布导入的规则
 * @param selectedResourceKeys 需要处理的包内资源键
 * @param resourceBindings 外部上游资源的指定目标主键
 * @param fieldBindings 按具体引用指定的目标字段主键
 * @param resourceActions 单个资源对默认策略的覆盖
 * @param versionBindings 固定版本所选的目标资源、字段及快照身份
 * @param updateFunctions 是否允许更新已部署函数
 * @param setTargets 各合集成员绑定的已有项目主键
 * @param overwriteSelection 当前包已选覆盖项与预检令牌
 * @param setOverwriteSelections 按项目成员独立保存的覆盖清单
 * @param skipTestCases 是否跳过附带的固定用例
 * @param decisions 对项目和资源逐项复核后的决定
 */
public record TransferImportOptions(Long targetProjectId,
                                    String targetScope,
                                    String variablePolicy,
                                    String resourcePolicy,
                                    String suffix,
                                    Boolean createProject,
                                    String projectCode,
                                    String projectName,
                                    Map<String, Long> projectBindings,
                                    Boolean publishRules,
                                    List<String> selectedResourceKeys,
                                    Map<String, Long> resourceBindings,
                                    Map<String, Long> fieldBindings,
                                    Map<String, String> resourceActions,
                                    Map<String, TransferVersionBinding> versionBindings,
                                    Boolean updateFunctions,
                                    Map<String, Long> setTargets,
                                    Map<String, String> overwriteSelection,
                                    Map<String, Map<String, String>> setOverwriteSelections,
                                    boolean skipTestCases, TransferImportDecisions decisions) {
    /**
     * 组装带覆盖选择和用例策略的导入选项，兼容没有逐项交付决定的旧请求。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     * @param selectedResourceKeys 选定的包内资源键，未指定时使用默认选择
     * @param resourceBindings 外部资源到目标主键的显式绑定
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     * @param resourceActions 逐资源的冲突处理策略
     * @param versionBindings 固定版本向目标快照或绑定的显式映射
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param overwriteSelection 已勾选覆盖项及预检令牌
     * @param setOverwriteSelections 按项目成员分组的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     */
    public TransferImportOptions(Long targetProjectId,
                                    String targetScope,
                                    String variablePolicy,
                                    String resourcePolicy,
                                    String suffix,
                                    Boolean createProject,
                                    String projectCode,
                                    String projectName,
                                    Map<String, Long> projectBindings,
                                    Boolean publishRules,
                                    List<String> selectedResourceKeys,
                                    Map<String, Long> resourceBindings,
                                    Map<String, Long> fieldBindings,
                                    Map<String, String> resourceActions,
                                    Map<String, TransferVersionBinding> versionBindings,
                                    Boolean updateFunctions,
                                    Map<String, Long> setTargets,
                                    Map<String, String> overwriteSelection,
                                    Map<String, Map<String, String>> setOverwriteSelections,
                                    boolean skipTestCases) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName, projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions, versionBindings, updateFunctions, setTargets, overwriteSelection, setOverwriteSelections, skipTestCases,null);
    }

    /**
     * 统一显式函数更新开关并校验单包、合集成员的目标和覆盖令牌。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     * @param selectedResourceKeys 选定的包内资源键，未指定时使用默认选择
     * @param resourceBindings 外部资源到目标主键的显式绑定
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     * @param resourceActions 逐资源的冲突处理策略
     * @param versionBindings 固定版本向目标快照或绑定的显式映射
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param overwriteSelection 已勾选覆盖项及预检令牌
     * @param setOverwriteSelections 按项目成员分组的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @param decisions 逐项确认的导入动作与交付方式
     */
    public TransferImportOptions {
        updateFunctions = Boolean.TRUE.equals(updateFunctions);
        setTargets = validateSetTargets(setTargets);
        overwriteSelection = validatedSelection(overwriteSelection);
        if (setOverwriteSelections != null) {
            var members = new java.util.LinkedHashMap<String, Map<String,String>>();
            for (var entry : setOverwriteSelections.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null)
                    throw new IllegalArgumentException("合集覆盖选择需要成员编码和资源清单");
                members.put(entry.getKey(), validatedSelection(entry.getValue()));
            }
            setOverwriteSelections = Map.copyOf(members);
        }
    }

    /** 旧版覆盖请求一律拒绝，不能通过 API、合集或审批续办绕过生产隔离。 */
    void requireIsolatedImport() {
        if ("OVERWRITE".equals(normalizedResourcePolicy()) || Boolean.TRUE.equals(updateFunctions)
                || normalizedResourceActions().values().stream().anyMatch(a -> a.startsWith("OVERWRITE"))
                || overwriteSelection != null && !overwriteSelection.isEmpty()
                || setOverwriteSelections != null && setOverwriteSelections.values().stream().anyMatch(m -> !m.isEmpty())
                || decisions != null && decisions.rows() != null && decisions.rows().stream().anyMatch(r -> r.action().startsWith("OVERWRITE")))
            throw new IllegalArgumentException("迁移禁止覆盖生产版本，请重新预检并选择新增独立版本");
    }

    // 旧版请求可省略覆盖选择，显式提交空映射表示不覆盖任何资源。
    /**
     * 检查覆盖资源键和令牌，保留未提供选择与显式空选的区别。
     *
     * @param selection 用户确认的覆盖项目及对应令牌
     * @return 只读的确认清单，未提供时为 null
     */
    private static Map<String,String> validatedSelection(Map<String,String> selection) {
        if (selection == null) return null;
        for (var entry : selection.entrySet()) {
            TransferKey.parse(entry.getKey());
            if (entry.getValue() == null || entry.getValue().isBlank())
                throw new IllegalArgumentException("覆盖项缺少预检标识");
        }
        return Map.copyOf(selection);
    }

    /**
     * 配置项目合集的目标映射，使用默认的覆盖和固定用例处理方式。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     * @param selectedResourceKeys 选定的包内资源键，未指定时使用默认选择
     * @param resourceBindings 外部资源到目标主键的显式绑定
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     * @param resourceActions 逐资源的冲突处理策略
     * @param versionBindings 固定版本向目标快照或绑定的显式映射
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     */
    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings,
                                 Map<String, String> resourceActions, Map<String, TransferVersionBinding> versionBindings,
                                 Boolean updateFunctions, Map<String,Long> setTargets) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions,
                versionBindings, updateFunctions, setTargets, null, null, false);
    }

    /**
     * 将当前导入限定到新确认的覆盖候选。
     *
     * @param selection 用户确认的覆盖项目及对应令牌
     * @return 保留其余选项的导入配置副本
     */
    public TransferImportOptions withOverwriteSelection(Map<String,String> selection) {
        return new TransferImportOptions(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject,
                projectCode, projectName, projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings,
                resourceActions, versionBindings, updateFunctions, setTargets, selection, setOverwriteSelections, skipTestCases,decisions);
    }

    /**
     * 为本次导入指定附属用例的处理方式。
     *
     * @param skip 是否跳过随包用例
     * @return 保留其余选项的导入配置副本
     */
    public TransferImportOptions withSkippedTestCases(boolean skip) {
        return new TransferImportOptions(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject,
                projectCode, projectName, projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings,
                resourceActions, versionBindings, updateFunctions, setTargets, overwriteSelection, setOverwriteSelections, skip,decisions);
    }

    /**
     * 替换目标资源和子字段的绑定，保留已有版本映射。
     *
     * @param ids 源键到目标资源 ID 的映射
     * @param fields 外部引用到目标字段 ID 的映射
     * @return 保留其余选项的导入配置副本
     */
    TransferImportOptions withBindings(Map<String,Long> ids,Map<String,Long> fields) {
        return new TransferImportOptions(targetProjectId,targetScope,variablePolicy,resourcePolicy,suffix,createProject,projectCode,
                projectName,projectBindings,publishRules,selectedResourceKeys,ids,fields,resourceActions,versionBindings,updateFunctions,setTargets,
                overwriteSelection,setOverwriteSelections,skipTestCases,decisions);
    }

    /**
     * 关联本次复核确认的逐项迁移决定。
     *
     * @param value 项目去向和资源交付策略
     * @return 保留其余选项的导入配置副本
     */
    TransferImportOptions withDecisions(TransferImportDecisions value) {
        return new TransferImportOptions(targetProjectId,targetScope,variablePolicy,resourcePolicy,suffix,createProject,projectCode,
                projectName,projectBindings,publishRules,selectedResourceKeys,resourceBindings,fieldBindings,resourceActions,versionBindings,
                updateFunctions,setTargets,overwriteSelection,setOverwriteSelections,skipTestCases,value);
    }

    /**
     * 提取指定项目成员的已确认操作和目标，将其资源、字段及版本绑定合并进本次选项。
     *
     * @param member 所属项目合集成员标识
     * @param review 整包提交的处理决定
     * @return 仅保留该成员决定的选项，无复核内容时返回原对象
     */
    TransferImportOptions reviewedMember(String member, TransferImportDecisions review) {
        if (review == null) return this;
        var selected = review.member(member);
        if (review.rows()!=null && selected.isEmpty()) throw new IllegalArgumentException("没有勾选需要提交的资源");
        var ids=new java.util.LinkedHashMap<>(normalizedResourceBindings());
        var fields=new java.util.LinkedHashMap<>(normalizedFieldBindings());
        var versions=new java.util.LinkedHashMap<>(normalizedVersionBindings());
        for(var row:selected) {
            if(row.resourceBindings()!=null) row.resourceBindings().forEach((k,v)->mergeBinding(ids,k,v));
            if(row.fieldBindings()!=null) row.fieldBindings().forEach((k,v)->mergeBinding(fields,k,v));
            if(row.versionBindings()!=null) row.versionBindings().forEach((k,v)->mergeBinding(versions,k,v));
        }
        var actions = new java.util.LinkedHashMap<>(normalizedResourceActions());
        for (var row : selected) actions.put(row.key(), switch (row.action()) {
            case "NEW_VERSION" -> "NEW_FIXED";
            case "CREATE" -> "SUFFIX";
            default -> row.action();
        });
        var destination = review.projects().get(member);
        boolean create = destination == null ? Boolean.TRUE.equals(createProject) : "NEW".equals(destination.mode());
        Long project = destination != null && "EXISTING".equals(destination.mode()) ? destination.projectId() : targetProjectId;
        String code = create && destination != null ? destination.code() : projectCode;
        String name = create && destination != null ? destination.name() : projectName;
        return new TransferImportOptions(project,targetScope,variablePolicy,resourcePolicy,suffix,create,code,name,projectBindings,
                publishRules,review.rows()==null ? selectedResourceKeys : selected.stream().map(TransferImportDecisions.Row::key).toList(),ids,fields,
                actions,versions,updateFunctions,setTargets,overwriteSelection,setOverwriteSelections,skipTestCases,
                new TransferImportDecisions(review.projects(),review.global(),review.rows()==null ? null : selected));
    }

    /**
     * 合并同一成员的多个引用选择，遇到同键不同目标时拒绝提交。
     *
     * @param <T> 绑定目标类型
     * @param bindings 正在汇总的绑定表
     * @param key 源引用键
     * @param id 指定的目标主键或版本绑定
     */
    private static <T> void mergeBinding(Map<String,T> bindings,String key,T id) {
        T old=bindings.putIfAbsent(key,id);
        if(old!=null && !java.util.Objects.equals(old,id)) throw new IllegalArgumentException("同一项目的关联选择不一致："+key);
    }

    /**
     * 按当前成员的资源键读取已确认操作。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @return 单项处理决定，未配置时为 null
     */
    TransferImportDecisions.Row decision(String key) {
        return decisions == null || decisions.rows()==null ? null : decisions.rows().stream().filter(row -> key.equals(row.key())).findFirst().orElse(null);
    }

    /**
     * 按逐项决定识别独立版本导入，旧包回退到归档业务版本号。
     *
     * @param resource 当前迁移资源及引用描述
     * @return 导入新固定版本或覆盖固定版本时为 true
     */
    boolean fixedImport(TransferBundle.Resource resource) {
        var choice = decision(resource.key());
        if (choice == null) return resource.fixedBusinessVersion() != null
                || resource.configuration().containsKey(TransferFreeze.META) && !resource.key().startsWith("PROJECT:")
                && !Boolean.TRUE.equals(resource.configuration().get("_transferProtectedGlobal"));
        return "NEW_VERSION".equals(choice.action()) || "OVERWRITE_FIXED".equals(choice.action())
                || "REUSE".equals(choice.action()) && !resource.key().startsWith("PROJECT:")
                && !Boolean.TRUE.equals(resource.configuration().get("_transferProtectedGlobal"));
    }

    /**
     * 确认目标是否为显式选中的固定版本覆盖。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @param projectSet 是否为项目合集，兼容按成员的旧覆盖选择
     * @return 用户决定覆盖固定版本时为 true
     */
    boolean overwritesFixed(String key, boolean projectSet) {
        var choice = decision(key);
        if (choice != null) return "OVERWRITE_FIXED".equals(choice.action());
        return "OVERWRITE_FIXED".equals(normalizedResourceActions().get(key))
                || projectSet && overwriteSelection != null && overwriteSelection.containsKey(key);
    }

    /**
     * 校验每个成员都有有效目标且不同成员不能写入同一个项目。
     *
     * @param targets 成员编码到已有项目主键的对应关系
     * @return 已验证的只读成员目标映射
     */
    static Map<String, Long> validateSetTargets(Map<String, Long> targets) {
        if (targets == null || targets.isEmpty()) return Map.of();
        var used = new java.util.HashSet<Long>();
        for (var entry : targets.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue() <= 0)
                throw new IllegalArgumentException("合集成员绑定须指定项目编码和有效目标项目 ID");
            if (!used.add(entry.getValue())) throw new IllegalArgumentException("多个合集成员不能更新同一个目标项目");
        }
        return Map.copyOf(targets);
    }

    /**
     * 判断本成员是否正更新已有项目。
     *
     * @return 成员配置的目标项目与当前目标 ID 一致时为 true
     */
    public boolean updatingSetProject() {
        return projectCode != null && targetProjectId != null && targetProjectId.equals(setTargets.get(projectCode));
    }

    /**
     * 单包导入前拒绝只适用于项目合集的目标或覆盖选项。
     */
    public void requireSinglePackageOptions() {
        if (!setTargets.isEmpty() || setOverwriteSelections != null) throw new IllegalArgumentException("合集成员选项只适用于项目合集");
    }

    /**
     * 构建允许显式函数更新的单包选项，默认无合集目标。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     * @param selectedResourceKeys 选定的包内资源键，未指定时使用默认选择
     * @param resourceBindings 外部资源到目标主键的显式绑定
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     * @param resourceActions 逐资源的冲突处理策略
     * @param versionBindings 固定版本向目标快照或绑定的显式映射
     * @param updateFunctions 是否允许更新目标函数
     */
    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings,
                                 Map<String, String> resourceActions, Map<String, TransferVersionBinding> versionBindings,
                                 Boolean updateFunctions) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions,
                versionBindings, updateFunctions, Map.of());
    }

    /**
     * 使用指定版本绑定构建单包选项，默认不更新函数。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     * @param selectedResourceKeys 选定的包内资源键，未指定时使用默认选择
     * @param resourceBindings 外部资源到目标主键的显式绑定
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     * @param resourceActions 逐资源的冲突处理策略
     * @param versionBindings 固定版本向目标快照或绑定的显式映射
     */
    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings,
                                 Map<String, String> resourceActions, Map<String, TransferVersionBinding> versionBindings) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions,
                versionBindings, false);
    }

    /**
     * 切换目标端函数更新开关。
     *
     * @param update 是否允许通过审批更新已有函数
     * @return 保留其余选项的导入配置副本
     */
    public TransferImportOptions withUpdateFunctions(boolean update) {
        return new TransferImportOptions(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject,
                projectCode, projectName, projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings,
                resourceActions, versionBindings, update, setTargets, overwriteSelection, setOverwriteSelections, skipTestCases,decisions);
    }

    /**
     * 使用资源与字段绑定构建选项，未指定固定版本映射。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     * @param selectedResourceKeys 选定的包内资源键，未指定时使用默认选择
     * @param resourceBindings 外部资源到目标主键的显式绑定
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     * @param resourceActions 逐资源的冲突处理策略
     */
    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings, Map<String, String> resourceActions) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions, Map.of());
    }
    /**
     * 为预检和导入读取固定版本选择。
     *
     * @return 只读版本绑定表，未配置时为空
     */
    public Map<String, TransferVersionBinding> normalizedVersionBindings() { return versionBindings == null ? Map.of() : Map.copyOf(versionBindings); }
    /**
     * 构建基础导入选项，规则默认保留为草稿。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     */
    public TransferImportOptions(Long targetProjectId, String targetScope,
                                 String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject,
                                 String projectCode, String projectName,
                                 Map<String, Long> projectBindings) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix,
                createProject, projectCode, projectName, projectBindings, false,
                List.of(), Map.of(), Map.of(), Map.of());
    }

    /**
     * 指定规则是否发布，其他资源选择和外部绑定采用缺省值。
     *
     * @param targetProjectId 目标项目主键
     * @param targetScope 导入目标的全局或项目范围
     * @param variablePolicy 同编码变量的处理策略
     * @param resourcePolicy 普通资源的冲突处理策略
     * @param suffix 新建副本时追加的后缀
     * @param createProject 是否新建目标项目
     * @param projectCode 新建目标项目编码
     * @param projectName 新建目标项目名称
     * @param projectBindings 源项目主键到目标项目主键的映射
     * @param publishRules 是否在导入时发布规则
     */
    public TransferImportOptions(Long targetProjectId, String targetScope,
                                 String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject,
                                 String projectCode, String projectName,
                                 Map<String, Long> projectBindings,
                                 Boolean publishRules) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix,
                createProject, projectCode, projectName, projectBindings, publishRules,
                List.of(), Map.of(), Map.of(), Map.of());
    }
    /**
     * 统一导入范围标记。
     *
     * @return 明确选择 GLOBAL 时为全局，其他情况按项目处理
     */
    public String normalizedScope() {
        return "GLOBAL".equalsIgnoreCase(targetScope) ? "GLOBAL" : "PROJECT";
    }
    /**
     * 为同编码变量选择冲突处理方式。
     *
     * @return 明确选择时复用，其他情况追加后缀
     */
    public String normalizedVariablePolicy() {
        return "REUSE".equalsIgnoreCase(variablePolicy) ? "REUSE" : "SUFFIX";
    }
    /**
     * 读取普通资源的默认冲突策略。
     *
     * @return 覆盖、复用或默认追加后缀
     */
    public String normalizedResourcePolicy() {
        if ("OVERWRITE".equalsIgnoreCase(resourcePolicy)) return "OVERWRITE";
        if ("REUSE".equalsIgnoreCase(resourcePolicy)) return "REUSE";
        return "SUFFIX";
    }
    /**
     * 为新建副本读取配置的后缀。
     *
     * @return 去除两端空白的后缀，缺省为 _imported
     */
    public String normalizedSuffix() {
        return suffix == null || suffix.isBlank() ? "_imported" : suffix.trim();
    }

    /**
     * 取得调用方指定的资源选择。
     *
     * @return 只读资源键列表，缺省时为空
     */
    public List<String> normalizedSelectedResourceKeys() {
        return selectedResourceKeys == null ? List.of() : List.copyOf(selectedResourceKeys);
    }

    /**
     * 提供可直接查找的外部资源绑定。
     *
     * @return 源键到目标主键的只读映射，未设置时为空
     */
    public Map<String, Long> normalizedResourceBindings() {
        return resourceBindings == null ? Map.of() : Map.copyOf(resourceBindings);
    }

    /**
     * 读取外部关联中逐项指定的目标字段。
     *
     * @return 引用键到目标字段主键的只读映射，未设置时为空
     */
    public Map<String, Long> normalizedFieldBindings() {
        return fieldBindings == null ? Map.of() : Map.copyOf(fieldBindings);
    }

    /**
     * 规范逐资源动作，过滤未知方式和缺失的键值。
     *
     * @return 仅包含支持的复用、覆盖、新建和固定版本策略的映射
     */
    public Map<String, String> normalizedResourceActions() {
        if (resourceActions == null || resourceActions.isEmpty()) return Map.of();
        java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
        resourceActions.forEach((key, value) -> {
            if (key == null || value == null) return;
            String normalized = value.trim().toUpperCase();
            if (java.util.Set.of("REUSE", "OVERWRITE", "SUFFIX", "NEW_FIXED", "OVERWRITE_FIXED").contains(normalized)) {
                result.put(key, normalized);
            }
        });
        return java.util.Map.copyOf(result);
    }
}
