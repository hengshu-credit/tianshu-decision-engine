package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 所选测试来源的只读引用目录。页面按引用命名空间解析展示标签，目录不携带可执行实现。 */
@Data
public class RuleReferenceCatalog {
    /** 目录是否可用，默认 UNAVAILABLE，读取成功后为 AVAILABLE。 */
    private String status = "UNAVAILABLE";
    /** 字段主键所属环境，LOCAL 对应本地，ARTIFACT_SOURCE 对应制品来源。 */
    private String referenceNamespace = "ARTIFACT_SOURCE";
    /** 用于核对当前目录与所选修订或快照是否一致。 */
    private RuleTestExecutionIdentity executionIdentity;
    /** 引用来源检查判定的导入标记，用于控制再次编辑。 */
    private boolean imported;
    /** 当前选中的历史制品本身是否经过导入。 */
    private boolean selectedArtifactImported;
    /** 能否把所选配置的引用按本地资源主键继续编辑。 */
    private boolean localEditingAllowed;
    /** 所选来源下可展示的变量和常量元数据。 */
    private List<Map<String, Object>> variables = new ArrayList<>();
    /** 按嵌套关系整理的数据对象与子字段。 */
    private List<Map<String, Object>> objectTree = new ArrayList<>();
    /** 引用模型的展示信息，省略模型原件。 */
    private List<Map<String, Object>> models = new ArrayList<>();
    /** 引用函数的签名和展示信息，省略实际实现。 */
    private List<Map<String, Object>> functions = new ArrayList<>();
    /** 引用的其他规则及其展示信息。 */
    private List<Map<String, Object>> rules = new ArrayList<>();
    /** 所引用外数接口的展示信息。 */
    private List<Map<String, Object>> apis = new ArrayList<>();
    /** 所引用名单库的展示信息。 */
    private List<Map<String, Object>> lists = new ArrayList<>();
    /** 配置中显式选定的资源版本引用。 */
    private List<Map<String, Object>> versionReferences = new ArrayList<>();
    /** 按引用类型和主键组成的键查找字段展示名。 */
    private Map<String, String> displayLabels = new LinkedHashMap<>();
    /** 来源核验或读取目录时发现的问题。 */
    private List<String> diagnostics = new ArrayList<>();
}
