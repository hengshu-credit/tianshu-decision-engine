package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleModelInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/** 生成资源选择列表和上下游血缘图。以资源类型和主键区分节点，按可见范围限制依赖查询。 */
@Service
public class RuleLineageService {
    private static final int MAX_DISPLAY_NODES = 1000;
    @Resource private com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper ruleVersionBindings;
    @Resource private com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper ruleVersionSnapshots;
    @Resource
    private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;

    @Resource private RuleProjectMapper projectMapper;
    @Resource private RuleVariableMapper variableMapper;
    @Resource private RuleDefinitionMapper definitionMapper;
    @Resource private RuleDefinitionContentMapper definitionContentMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleRevisionMapper revisionMapper;
    @Resource private RulePublishedMapper publishedMapper;
    @Resource private RuleDefinitionInputFieldMapper definitionInputFieldMapper;
    @Resource private RuleDefinitionOutputFieldMapper definitionOutputFieldMapper;
    @Resource private RuleModelMapper modelMapper;
    @Resource private RuleModelInputFieldMapper modelInputFieldMapper;
    @Resource private RuleModelOutputFieldMapper modelOutputFieldMapper;
    @Resource private RuleExternalDatasourceMapper externalDatasourceMapper;
    @Resource private RuleExternalApiConfigMapper externalApiConfigMapper;
    @Resource private RuleDbDatasourceMapper dbDatasourceMapper;
    @Resource private RuleSftpDatasourceMapper sftpDatasourceMapper;
    @Resource private RuleListLibraryMapper listLibraryMapper;
    @Resource private RuleDataObjectFieldMapper dataObjectFieldMapper;
    @Resource private RuleDataObjectMapper dataObjectMapper;
    @Resource private RuleFunctionMapper functionMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleBillingConfigMapper billingConfigMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleFieldValidationMapper fieldValidationMapper;
    @Resource private RuleExperimentMapper experimentMapper;
    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceMapper governedResourceMapper;

    /**
     * 为旧版资源选择器查询符合授权与关键词的首批候选。
     *
     * @param nodeType 血缘节点的资源类型
     * @param keyword 按名称或编码筛选的关键词
     * @param projectId 当前业务所属项目主键
     * @return 第一页至多 80 个节点选项
     */
    public List<Map<String, Object>> options(String nodeType, String keyword, Long projectId) {
        return pageOptions(nodeType, keyword, projectId, 1, 80).getRecords();
    }

    /**
     * 根据资源类型选择业务查询入口并按可见项目筛选，未知或不可用来源按约定处理。
     *
     * @param nodeType 血缘节点的资源类型
     * @param keyword 按名称或编码筛选的关键词
     * @param projectId 当前业务所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @return 候选资源及分页统计
     */
    public Page<Map<String, Object>> pageOptions(String nodeType, String keyword, Long projectId,
                                                 int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("候选分页参数无效：页码需大于 0，每页数量需为 1 至 100");
        }
        String type = normalizeType(nodeType);
        if (accessGuard != null) accessGuard.requireResource(type, "view");
        if ("SFTP".equals(type) && sftpDatasourceMapper == null) {
            return new Page<Map<String, Object>>(pageNum, pageSize).setRecords(List.of());
        }
        OptionSource source = switch (type) {
            case "PROJECT" -> new OptionSource(projectMapper, "project_code", "project_name", false, "id");
            case "RULE" -> new OptionSource(definitionMapper, "rule_code", "rule_name", true, "project_id");
            case "VARIABLE" -> new OptionSource(variableMapper, "var_code", "var_label", true, "project_id");
            case "DATA_OBJECT" -> new OptionSource(dataObjectMapper, "object_code", "object_label", true, "project_id");
            case "FUNCTION" -> new OptionSource(functionMapper, "func_code", "func_name", true, "project_id");
            case "MODEL" -> new OptionSource(modelMapper, "model_code", "model_name", true, "project_id");
            case "BILLING_CONFIG" -> new OptionSource(billingConfigMapper, "billing_code", "billing_name", true, "project_id");
            case "FIELD_VALIDATION" -> new OptionSource(fieldValidationMapper, "validation_code", "validation_name", true, "project_id");
            case "EXPERIMENT" -> new OptionSource(experimentMapper, "experiment_code", "experiment_name", false, "project_id");
            case "DB" -> new OptionSource(dbDatasourceMapper, "datasource_code", "datasource_name", true, "project_id");
            case "SFTP" -> new OptionSource(sftpDatasourceMapper, "datasource_code", "datasource_name", true, "project_id");
            case "LIST" -> new OptionSource(listLibraryMapper, "list_code", "list_name", true, "project_id");
            case "DATASOURCE" -> new OptionSource(externalDatasourceMapper, "datasource_code", "datasource_name", true, "project_id");
            case "API" -> new OptionSource(externalApiConfigMapper, "api_code", "api_name", false, "datasource_id");
            default -> null;
        };
        if (source == null) return new Page<Map<String, Object>>(pageNum, pageSize).setRecords(List.of());
        Page<Map<String, Object>> result = queryOptions(source.mapper(), source, type, keyword, projectId, pageNum, pageSize);
        enrichOptionProjects(type, result.getRecords());
        return result;
    }

    /**
     * 只查询选择器需要的主键、编码、名称和归属字段，排除已删除记录。
     *
     * @param <T> 本次操作涉及的泛型数据类型
     * @param mapper 目标资源表的查询映射器
     * @param source 该资源的展示列及归属信息配置
     * @param type 资源节点的类型编码
     * @param keyword 按名称或编码筛选的关键词
     * @param projectId 当前业务所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @return 当前页的资源选项
     */
    private <T> Page<Map<String, Object>> queryOptions(BaseMapper<T> mapper, OptionSource source, String type,
                                                      String keyword, Long projectId, int pageNum, int pageSize) {
        QueryWrapper<T> query = new QueryWrapper<>();
        List<String> columns = new ArrayList<>(List.of("id", source.codeColumn() + " AS code",
                source.labelColumn() + " AS label", source.ownerColumn() + ("API".equals(type) ? " AS datasourceId" : " AS projectId")));
        if (source.scoped()) columns.add("scope");
        query.select(columns).orderByDesc("id");
        query.and(w -> w.isNull("status").or().ne("status", -1));
        if (keyword != null && !keyword.trim().isEmpty()) {
            String search = keyword.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            query.and(w -> w.like(source.codeColumn(), search).or().like(source.labelColumn(), search));
        }
        if (projectId != null && projectId > 0 && !"PROJECT".equals(type) && !"API".equals(type)) {
            if (source.scoped() && !"RULE".equals(type)) {
                query.and(w -> w.eq("scope", "GLOBAL").or().eq("scope", "PROJECT").eq("project_id", projectId));
            } else query.eq("project_id", projectId);
        }
        return mapper.selectMapsPage(new Page<>(pageNum, pageSize), query);
    }

    /**
     * 为候选项批量补齐项目名称和编码，外数接口沿所属数据源确定项目。
     *
     * @param type 资源节点的类型编码
     * @param records 要原地补充的选项页数据
     */
    private void enrichOptionProjects(String type, List<Map<String, Object>> records) {
        if (records.isEmpty()) return;
        if ("API".equals(type)) {
            Set<Long> datasourceIds = new LinkedHashSet<>();
            for (Map<String, Object> row : records) {
                if (row.get("datasourceId") instanceof Number id) datasourceIds.add(id.longValue());
            }
            Map<Long, RuleExternalDatasource> datasources = new LinkedHashMap<>();
            if (!datasourceIds.isEmpty()) {
                for (RuleExternalDatasource item : externalDatasourceMapper.selectList(new LambdaQueryWrapper<RuleExternalDatasource>()
                        .select(RuleExternalDatasource::getId, RuleExternalDatasource::getProjectId, RuleExternalDatasource::getScope)
                        .in(RuleExternalDatasource::getId, datasourceIds))) datasources.put(item.getId(), item);
            }
            for (Map<String, Object> row : records) {
                RuleExternalDatasource item = row.get("datasourceId") instanceof Number id ? datasources.get(id.longValue()) : null;
                row.put("projectId", item == null ? null : item.getProjectId());
                row.put("scope", item == null ? "UNBOUND" : item.getScope());
            }
        }
        Set<Long> projectIds = new LinkedHashSet<>();
        for (Map<String, Object> row : records) {
            if (row.get("projectId") instanceof Number id && id.longValue() > 0) projectIds.add(id.longValue());
        }
        Map<Long, RuleProject> projects = new LinkedHashMap<>();
        if (!projectIds.isEmpty()) {
            for (RuleProject project : projectMapper.selectList(new LambdaQueryWrapper<RuleProject>()
                    .select(RuleProject::getId, RuleProject::getProjectCode, RuleProject::getProjectName)
                    .in(RuleProject::getId, projectIds))) projects.put(project.getId(), project);
        }
        for (Map<String, Object> row : records) {
            Long id = row.get("projectId") instanceof Number value ? value.longValue() : null;
            row.put("type", type);
            if (row.get("scope") == null) row.put("scope", id != null && id > 0 ? "PROJECT" : "GLOBAL");
            RuleProject project = projects.get(id);
            if (project != null) {
                row.put("projectCode", project.getProjectCode());
                row.put("projectName", project.getProjectName());
            }
            Object label = row.get("label");
            row.put("displayName", (label == null || label.toString().trim().isEmpty() ? row.get("code") : label) + " (" + row.get("code") + ")");
        }
    }

    /**
     * 定义一个资源目录的可查询列，避免选择器读取完整业务配置。
     *
     * @param mapper 资源表的映射器
     * @param codeColumn 用于搜索和显示的编码列
     * @param labelColumn 名称或标签列
     * @param scoped 资源表是否存储作用域
     * @param ownerColumn 所属项目或上级数据源的关联列
     */
    private record OptionSource(BaseMapper<?> mapper, String codeColumn, String labelColumn, boolean scoped, String ownerColumn) { }

    /**
     * 验证起点权限，按方向和深度加载相邻节点并组织可视化结果，超过展示上限时拒绝不完整图。
     *
     * @param nodeType 血缘节点的资源类型
     * @param nodeId 当前血缘节点的业务主键
     * @param direction 血缘遍历的方向
     * @param maxDepth 最多向外遍历的关联层数
     * @return 包含起点、可见节点与关系边的图数据
     */
    public Map<String, Object> graph(String nodeType, Long nodeId, String direction, Integer maxDepth) {
        if (accessGuard != null) accessGuard.requireResource(normalizeType(nodeType), "view");
        Neighborhood request = new Neighborhood(false);
        FullGraph full = request.graph;
        String startKey = nodeKey(normalizeType(nodeType), nodeId);
        if (!request.load(startKey)) {
            throw new IllegalArgumentException("血缘起点不存在");
        }
        String dir = normalizeDirection(direction);
        int depth = normalizeMaxDepth(maxDepth);
        Set<String> selectedNodes = new LinkedHashSet<>();
        Set<String> selectedEdges = new LinkedHashSet<>();
        selectedNodes.add(startKey);
        if ("ALL".equals(dir) || "UPSTREAM".equals(dir)) {
            request.traverse(startKey, "UPSTREAM", depth, selectedNodes, selectedEdges);
        }
        if ("ALL".equals(dir) || "DOWNSTREAM".equals(dir)) {
            request.traverse(startKey, "DOWNSTREAM", depth, selectedNodes, selectedEdges);
        }
        // 边界节点只探测邻接关系以提供展开按钮，不把下一层加入返回图。
        for (String key : selectedNodes) for (String side : List.of("UPSTREAM", "DOWNSTREAM")) {
            if (!hasValidNeighbor(full, key, side)) request.expand(key, side, true);
        }
        enrichNodeVersions(full);
        return graphResult(full, startKey, selectedNodes, selectedEdges);
    }

    /**
     * 描述单类节点可读取的字段及数据源，展示标签与业务主键分别处理。
     *
     * @param <T> 查询映射器返回的实体类型
     * @param mapper 对应实体的数据库映射器
     * @param code 编码属性名
     * @param label 名称属性名
     * @param valueType 可选的字段类型属性
     * @param columns 允许查询的必要列
     */
    private record NodeSource<T>(BaseMapper<T> mapper, String code, String label, String valueType, String columns) { }

    /**
     * 按规范节点类型选择固定的资源表与查询字段。
     *
     * @param type 资源节点的类型编码
     * @return 当前节点类型的数据来源说明
     */
    private NodeSource<?> nodeSource(String type) {
        return switch (type) {
            case "PROJECT" -> new NodeSource<>(projectMapper, "projectCode", "projectName", null, "id,project_code,project_name,status");
            case "VARIABLE" -> new NodeSource<>(variableMapper, "varCode", "varLabel", "varType", "id,project_id,var_code,var_label,var_type,status,var_source,source_config");
            case "DATA_OBJECT" -> new NodeSource<>(dataObjectMapper, "objectCode", "objectLabel", null, "id,project_id,object_code,object_label,status");
            case "DATA_FIELD" -> new NodeSource<>(dataObjectFieldMapper, "varCode", "varLabel", "varType", "id,object_id,parent_field_id,project_id,script_name,var_code,var_label,var_type,status");
            case "RULE" -> new NodeSource<>(definitionMapper, "ruleCode", "ruleName", null, "id,project_id,rule_code,rule_name,status");
            case "MODEL" -> new NodeSource<>(modelMapper, "modelCode", "modelName", null, "id,project_id,model_code,model_name,status");
            case "DATASOURCE" -> new NodeSource<>(externalDatasourceMapper, "datasourceCode", "datasourceName", null, "id,project_id,datasource_code,datasource_name,status");
            case "API" -> new NodeSource<>(externalApiConfigMapper, "apiCode", "apiName", null, "id,datasource_id,api_code,api_name,status");
            case "DB" -> new NodeSource<>(dbDatasourceMapper, "datasourceCode", "datasourceName", null, "id,project_id,datasource_code,datasource_name,status");
            case "SFTP" -> new NodeSource<>(sftpDatasourceMapper, "datasourceCode", "datasourceName", null, "id,project_id,datasource_code,datasource_name,status");
            case "LIST" -> new NodeSource<>(listLibraryMapper, "listCode", "listName", null, "id,project_id,list_code,list_name,status");
            case "FUNCTION" -> new NodeSource<>(functionMapper, "funcCode", "funcName", "returnType", "id,project_id,func_code,func_name,return_type,status");
            default -> null;
        };
    }

    /**
     * 通过 MyBatis 元对象读取已存在的实体属性。
     *
     * @param value 需要读取的业务实体
     * @param name 字段对应的实体属性名
     * @return 当前属性值，缺少可读属性时为空
     */
    private Object property(Object value, String name) {
        var meta = org.apache.ibatis.reflection.SystemMetaObject.forObject(value);
        return meta.hasGetter(name) ? meta.getValue(name) : null;
    }
    /**
     * 从实体属性获取数值形式的主键。
     *
     * @param value 需要读取的业务实体
     * @param name 字段对应的实体属性名
     * @return 主键的长整数值，非数字时为空
     */
    private Long identity(Object value, String name) { return property(value, name) instanceof Number id ? id.longValue() : null; }
    /**
     * 将节点标签等属性转换为可展示文本。
     *
     * @param value 需要读取的业务实体
     * @param name 字段对应的实体属性名
     * @return 属性的字符串表示，空值保持为空
     */
    private String textProperty(Object value, String name) { Object field = property(value, name); return field == null ? null : String.valueOf(field); }
    /**
     * 按固定列与目标主键查询未删除节点，展示时可额外读取一条用于判断超限。
     *
     * @param <T> 本次操作涉及的泛型数据类型
     * @param source 目标节点表及其允许读取的列
     * @param column 预先选定的关联列名
     * @param id 目标资源的稳定主键
     * @param bounded 是否按图形展示上限截取查询结果
     * @return 当前授权范围下的资源行列表
     */
    private <T> List<T> nodeRows(NodeSource<T> source, String column, Long id, boolean bounded) {
        if (source == null || source.mapper() == null) return List.of();
        return source.mapper().selectList(new QueryWrapper<T>().select(source.columns().split(",")).eq(column, id).and(q -> q.isNull("status").or().ne("status", -1)).last(bounded, "LIMIT " + (MAX_DISPLAY_NODES + 1)));
    }

    /** 每次请求独立缓存已授权节点，沿稳定 ID 扩展；不缓存其他账户的范围。 */
    private final class Neighborhood {
        private final boolean governance;
        /**
         * 创建一次遍历专属的已授权邻接索引，区分管理界面和治理引用检查。
         *
         * @param governance 是否按治理消费者关系解析
         */
        private Neighborhood(boolean governance) { this.governance = governance; }
        private final FullGraph graph = new FullGraph();
        private final Map<String, Object> entities = new LinkedHashMap<>();
        private final Map<String, Object> prefetched = new LinkedHashMap<>();
        private final Set<String> checked = new LinkedHashSet<>(), expanded = new LinkedHashSet<>(), edgeKeys = new LinkedHashSet<>();

        /**
         * 以节点标识加载已授权资源并复用请求内缓存，限制单次展示节点数量。
         *
         * @param key 由节点类型和业务主键组合的标识
         * @return 节点在当前图中可用时为 true
         */
        private boolean load(String key) {
            if (key == null) return false;
            if (!checked.add(key)) return graph.nodes.containsKey(key);
            int separator = key.indexOf(':');
            String type = key.substring(0, separator);
            Long id;
            try { id = Long.valueOf(key.substring(separator + 1)); } catch (NumberFormatException error) { return false; }
            if (id <= 0 || !governance && accessGuard != null && !accessGuard.can(com.hengshucredit.rule.server.security.ConsoleAccessGuard.resourceModule(type) + ":view")) return false;
            NodeSource<?> source = nodeSource(type);
            if (source == null) return false;
            List<?> rows = prefetched.containsKey(key) ? List.of(prefetched.remove(key)) : nodeRows(source, "id", id, false);
            for (Object row : rows) {
                if (!id.equals(identity(row, "id")) || Integer.valueOf(-1).equals(property(row, "status"))) continue;
                if (!governance && graph.nodes.size() >= MAX_DISPLAY_NODES) throw new IllegalArgumentException("血缘展示超过 " + MAX_DISPLAY_NODES + " 个节点，请选择更具体的资源起点或减小查询深度；未返回不完整图");
                entities.put(key, row);
                String code = "DATA_FIELD".equals(type) && hasText(textProperty(row, "scriptName")) ? textProperty(row, "scriptName") : textProperty(row, source.code());
                if (source.valueType() == null) addNode(graph, type, id, code, textProperty(row, source.label()));
                else addNode(graph, type, id, code, textProperty(row, source.label()), textProperty(row, source.valueType()));
                // 仅使用已授权的当前行。无归属字段的节点保持未知，不按业务编码反查。
                Long projectId = "PROJECT".equals(type) ? id : identity(row, "projectId");
                if (!governance && projectId != null) graph.nodes.get(key).put("projectId", projectId);
                if ("DATA_FIELD".equals(type)) {
                    Long objectId = identity(row, "objectId");
                    String objectKey = nodeKey("DATA_OBJECT", objectId);
                    if (objectId != null && objectId > 0 && !load(objectKey)) {
                        // 不可见/已删除对象的字段不能退化为项目字段而绕过对象权限。
                        graph.nodes.remove(key); return false;
                    }
                    if (graph.nodes.containsKey(objectKey)) {
                        graph.nodes.get(key).put("objectNodeId", objectKey);
                        String parentKey = nodeKey("DATA_FIELD", identity(row, "parentFieldId"));
                        boolean validParent = !key.equals(parentKey) && load(parentKey) && objectId.equals(identity(entities.get(parentKey), "objectId"));
                        graph.nodes.get(key).put("parentNodeId", validParent ? parentKey : objectKey);
                        graph.nodes.get(validParent ? parentKey : objectKey).put("hasFieldChildren", true);
                    }
                }
                return true;
            }
            return false;
        }

        /**
         * 为已找到的节点补上项目或其他上级资源的归属关系。
         *
         * @param candidate 待补充邻接关系的候选子图
         * @param key 由节点类型和业务主键组合的标识
         */
        private void ownership(FullGraph candidate, String key) {
            Object row = entities.get(key);
            if (row == null) return;
            String parent = (String) graph.nodes.get(key).get("parentNodeId");
            if (parent != null) addEdge(candidate, parent, key, "包含字段");
            else if (key.startsWith("API:")) addEdge(candidate, nodeKey("DATASOURCE", identity(row, "datasourceId")), key, "包含API");
            else if (!key.startsWith("PROJECT:")) addProjectEdge(candidate, identity(row, "projectId"), key);
        }

        /**
         * 查询直接子资源并建立父子关系，治理模式还要区分对象字段对所属对象的引用。
         *
         * @param candidate 待补充邻接关系的候选子图
         * @param type 资源节点的类型编码
         * @param column 预先选定的关联列名
         * @param id 目标资源的稳定主键
         * @param parentKey 发起展开的父节点标识
         * @param probe 是否只探测相邻资源而暂不完整展开
         */
        private void children(FullGraph candidate, String type, String column, Long id, String parentKey, boolean probe) {
            for (Object child : nodeRows(nodeSource(type), column, id, !governance)) {
                String key = nodeKey(type, identity(child, "id"));
                prefetched.put(key, child);
                if (load(key)) {
                    ownership(candidate, key);
                    if (governance && parentKey.startsWith("DATA_OBJECT:") && "DATA_FIELD".equals(type)
                            && id.equals(identity(child, "objectId"))) addReference(candidate, parentKey, key);
                }
                if (probe && candidate.outgoingEdges.containsKey(parentKey)) return;
            }
        }

        /**
         * 将血缘节点类型转换为操作数中可能出现的引用类型。
         *
         * @param type 资源节点的类型编码
         * @return 用于识别变量、常量、对象字段等引用的类型集合
         */
        private List<String> refTypes(String type) {
            return switch (type) {
                case "VARIABLE" -> List.of("VARIABLE", "CONSTANT");
                case "DATA_FIELD" -> List.of("DATA_FIELD", "DATA_OBJECT");
                case "DATA_OBJECT" -> List.of("DATA_OBJECT_ROOT");
                case "API" -> List.of("API", "EXTERNAL_API");
                case "LIST" -> List.of("LIST", "LIST_LIBRARY");
                default -> List.of(type);
            };
        }

        /**
         * 批量定位引用中各模型输出所属的实际模型。
         *
         * @param references 已提取的结构化引用集合
         * @return 由输出字段主键索引的模型主键
         */
        private Map<Long, Long> outputOwners(List<JSONObject> references) {
            Set<Long> ids = new LinkedHashSet<>();
            for (JSONObject ref : references) if ("MODEL_OUTPUT".equalsIgnoreCase(ref.getString("refType")) && ref.getLong("refId") != null) ids.add(ref.getLong("refId"));
            if (ids.isEmpty()) return Map.of();
            var result = new LinkedHashMap<Long, Long>();
            for (var field : modelOutputFieldMapper.selectList(new QueryWrapper<RuleModelOutputField>().select("id", "model_id").in("id", ids))) {
                if (ids.contains(field.getId())) result.put(field.getId(), field.getModelId());
            }
            return result;
        }

        /**
         * 解析变量来源配置中的受管引用并补齐外部资源及模型关联。
         *
         * @param candidate 待补充邻接关系的候选子图
         * @param variable 引擎变量的当前定义
         */
        private void variableEdges(FullGraph candidate, RuleVariable variable) {
            List<JSONObject> refs = new ArrayList<>();
            for (var ref : OperandDependencyCollector.collectReferences(parseObject(variable.getSourceConfig()))) {
                JSONObject value = new JSONObject(); value.put("refType", ref.getRefType()); value.put("refId", ref.getRefId()); refs.add(value);
            }
            addVariableSourceEdges(candidate, variable, outputOwners(refs));
        }

        /**
         * 沿指定方向查找当前节点的相邻资源，合并授权范围内有效的节点及依赖边。
         *
         * @param key 由节点类型和业务主键组合的标识
         * @param direction 血缘遍历的方向
         * @param probe 是否只探测相邻资源而暂不完整展开
         */
        private void expand(String key, String direction, boolean probe) {
            if (!load(key) || !expanded.add(key + ":" + direction)) return;
            String type = (String) graph.nodes.get(key).get("type");
            Long id = (Long) graph.nodes.get(key).get("refId");
            FullGraph candidate = new FullGraph();
            if ("UPSTREAM".equals(direction)) ownership(candidate, key);
            if ("DOWNSTREAM".equals(direction)) {
                if ("PROJECT".equals(type)) {
                    for (String child : List.of("VARIABLE", "DATA_OBJECT", "DATA_FIELD", "RULE", "MODEL", "DATASOURCE", "DB", "SFTP", "LIST", "FUNCTION")) {
                        children(candidate, child, "project_id", id, key, probe);
                        if (probe && candidate.outgoingEdges.containsKey(key)) break;
                    }
                } else if ("DATASOURCE".equals(type)) children(candidate, "API", "datasource_id", id, key, probe);
                else if ("DATA_OBJECT".equals(type)) children(candidate, "DATA_FIELD", "object_id", id, key, probe);
                else if ("DATA_FIELD".equals(type)) children(candidate, "DATA_FIELD", "parent_field_id", id, key, probe);
            }

            if (!Set.of("PROJECT", "DATASOURCE").contains(type)) {
                var inputQuery = new QueryWrapper<RuleDefinitionInputField>().select("definition_id", "var_id", "ref_type");
                var outputQuery = new QueryWrapper<RuleDefinitionOutputField>().select("definition_id", "var_id", "ref_type");
                if (!governance && "RULE".equals(type)) { inputQuery.eq("definition_id", id); outputQuery.eq("definition_id", id); }
                else { inputQuery.eq("var_id", id).in("ref_type", refTypes(type)); outputQuery.eq("var_id", id).in("ref_type", refTypes(type)); }
                for (var field : definitionInputFieldMapper.selectList(inputQuery)) addEdge(candidate, refNodeKey(field.getRefType(), field.getVarId()), nodeKey("RULE", field.getDefinitionId()), "规则输入");
                for (var field : definitionOutputFieldMapper.selectList(outputQuery)) addEdge(candidate, nodeKey("RULE", field.getDefinitionId()), refNodeKey(field.getRefType(), field.getVarId()), "规则输出", true);

                var modelOutputs = new QueryWrapper<RuleModelOutputField>().select("id", "model_id", "ref_type", "var_id");
                if ("MODEL".equals(type) && governance) modelOutputs.and(q -> q.eq("model_id", id).or().eq("var_id", id).in("ref_type", refTypes(type)));
                else if ("MODEL".equals(type)) modelOutputs.eq("model_id", id);
                else modelOutputs.eq("var_id", id).in("ref_type", refTypes(type));
                var ownOutputs = modelOutputFieldMapper.selectList(modelOutputs);
                List<Long> searchIds = new ArrayList<>(List.of(id));
                if ("MODEL".equals(type)) for (var output : ownOutputs) if (id.equals(output.getModelId()) && output.getId() != null) searchIds.add(output.getId());
                for (var field : ownOutputs) addEdge(candidate, nodeKey("MODEL", field.getModelId()), refNodeKey(field.getRefType(), field.getVarId()), "模型输出", true);
                var modelInputs = new QueryWrapper<RuleModelInputField>().select("id", "model_id", "status", "source_operand", "default_operand", "ref_type", "var_id");
                modelInputs.and(q -> {
                    if ("MODEL".equals(type)) q.eq("model_id", id).or();
                    q.and(ref -> ref.eq("var_id", id).in("ref_type", refTypes(type)));
                    if ("MODEL".equals(type) && searchIds.size() > 1) q.or().and(ref -> ref.eq("ref_type", "MODEL_OUTPUT").in("var_id", searchIds.subList(1, searchIds.size())));
                    for (Long searchId : searchIds) q.or().like("source_operand", String.valueOf(searchId)).or().like("default_operand", String.valueOf(searchId));
                });
                for (var field : modelInputFieldMapper.selectList(modelInputs)) {
                    if (Integer.valueOf(0).equals(field.getStatus())) continue;
                    List<JSONObject> refs = new ArrayList<>();
                    collectOperandReferences(field.getSourceOperand(), refs); collectOperandReferences(field.getDefaultOperand(), refs);
                    if (!hasText(field.getSourceOperand()) && !hasText(field.getDefaultOperand())) {
                        JSONObject ref = new JSONObject(); ref.put("refType", field.getRefType()); ref.put("refId", field.getVarId()); refs.add(ref);
                    }
                    var owners = outputOwners(refs);
                    for (JSONObject ref : refs) addEdge(candidate, modelInputRefNodeKey(ref.getString("refType"), ref.getLong("refId"), owners), nodeKey("MODEL", field.getModelId()), "模型输入");
                }
                if ("UPSTREAM".equals(direction) && entities.get(key) instanceof RuleVariable variable) variableEdges(candidate, variable);
                // JSON 引用先按 ID 文本缩小候选，再按结构化 refType/refId 精确匹配；不按编码猜测。
                var variables = new QueryWrapper<RuleVariable>().select("id", "var_source", "source_config", "status");
                variables.and(q -> { for (int i = 0; i < searchIds.size(); i++) { if (i > 0) q.or(); q.like("source_config", String.valueOf(searchIds.get(i))); } });
                if ("DOWNSTREAM".equals(direction)) for (var variable : variableMapper.selectList(variables)) if (!Integer.valueOf(-1).equals(variable.getStatus())) variableEdges(candidate, variable);
            }
            if ("RULE".equals(type) || governance && Set.of("VARIABLE", "FUNCTION", "MODEL", "API", "DATA_FIELD", "LIST").contains(type)) {
                boolean byOwner = !governance && "UPSTREAM".equals(direction);
                ruleReferences(candidate, id, byOwner, type);
            }
            if (governance) {
                for (String consumer : candidate.referenceConsumers.getOrDefault(key, Set.of())) {
                    if (load(consumer)) addReference(graph, key, consumer);
                }
                return;
            }
            for (var edge : candidate.edges) {
                String from = (String) edge.get("from"), to = (String) edge.get("to");
                if (!("UPSTREAM".equals(direction) ? key.equals(to) : key.equals(from))) continue;
                if (load(from) && load(to)) {
                    if (edgeKeys.add(edgeKey(edge))) addEdge(graph, from, to, (String) edge.get("label"));
                    if (probe) return;
                }
            }
        }

        /**
         * 从起点按指定层数展开血缘，维护已选节点和边，避免重复遍历。
         *
         * @param start 血缘起点的节点标识
         * @param direction 血缘遍历的方向
         * @param depth 本次查询允许展开的最大层数
         * @param selectedNodes 遍历选中的节点标识集合
         * @param selectedEdges 遍历选中的关系标识集合
         */
        private void traverse(String start, String direction, int depth, Set<String> selectedNodes, Set<String> selectedEdges) {
            Set<String> visited = new LinkedHashSet<>(); Queue<TraversalStep> queue = new ArrayDeque<>();
            visited.add(start); queue.add(new TraversalStep(start, 0));
            while (!queue.isEmpty()) {
                var step = queue.remove();
                if (step.depth >= depth) continue;
                expand(step.nodeKey, direction, false);
                var edges = "UPSTREAM".equals(direction) ? graph.incomingEdges.getOrDefault(step.nodeKey, List.of()) : graph.outgoingEdges.getOrDefault(step.nodeKey, List.of());
                for (var edge : edges) {
                    String next = (String) edge.get("UPSTREAM".equals(direction) ? "from" : "to");
                    selectedNodes.add(next); selectedEdges.add(edgeKey(edge));
                    if (visited.add(next)) queue.add(new TraversalStep(next, step.depth + 1));
                }
            }
        }
    }

    /**
     * 治理操作按配置实际持有的稳定主键反查使用者，与页面显示的数据流方向独立。
     *
     * @param nodeType 血缘节点的资源类型
     * @param nodeId 当前血缘节点的业务主键
     * @return 直接引用该目标的可见消费者清单
     */
    public List<Map<String, Object>> directReferenceConsumers(String nodeType, Long nodeId) {
        return directReferenceConsumers(nodeType, List.of(nodeId)).getOrDefault(nodeId, List.of());
    }

    /**
     * 在一次请求内共享相邻资源索引批量检查使用方，避免跨账户缓存配置或权限。
     *
     * @param nodeType 血缘节点的资源类型
     * @param nodeIds 同一类型下需要反查的目标主键集合
     * @return 按被引用资源主键索引的直接使用方列表
     */
    public Map<Long, List<Map<String, Object>>> directReferenceConsumers(String nodeType, List<Long> nodeIds) {
        if (nodeIds.isEmpty()) return Map.of();
        String type = normalizeType(nodeType);
        Neighborhood request = new Neighborhood(true);
        for (Long id : new LinkedHashSet<>(nodeIds)) request.expand(nodeKey(type, id), "DOWNSTREAM", false);
        FullGraph full = request.graph;
        enrichNodeVersions(full);
        Map<Long, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (Long nodeId : nodeIds) {
            String target = nodeKey(type, nodeId);
            List<Map<String, Object>> consumers = new ArrayList<>();
            if (full.nodes.containsKey(target)) for (String key : full.referenceConsumers.getOrDefault(target, Collections.emptySet())) {
                Map<String, Object> node = full.nodes.get(key);
                if (node != null) consumers.add(nodeWithRelations(full, key, node));
            }
            result.put(nodeId, consumers);
        }
        return result;
    }

    // 从父规则按 ID 查配置；从目标按引用 ID 粗筛，再用共享语法解析确认类型与 ID。
    /**
     * 按所属规则查原配置，或通过待更新标记、精确主键、分桶和异常标记筛选候选，命中后仍需精确解析。
     *
     * @param <T> 本次操作涉及的泛型数据类型
     * @param id 目标资源的稳定主键
     * @param byOwner 是否按所属规则查询，为 false 时反查使用者
     * @param columns 调用方指定的必要读取列
     * @return 适用于相应规则来源表的查询条件
     */
    private <T> QueryWrapper<T> ruleReferenceCandidates(long id, boolean byOwner, String... columns) {
        var query = new QueryWrapper<T>().select(columns);
        if (byOwner) return query.eq("definition_id", id);
        // 同一条查询检查 DB 自动维护的脏标记和多值索引，写入与回填交错时仍能看到匹配来源。
        return query.and(q -> q.eq("lineage_index_pending", 1)
                .or().apply("JSON_OVERLAPS(lineage_ref_ids,JSON_ARRAY(0,CAST({0} AS SIGNED),CAST({1} AS SIGNED)))",
                        id, RuleLineageReferenceIndex.bucket(id)));
    }

    /**
     * 汇集设计、修订和已发布内容中的规则引用，按目标类型与主键核实候选。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param id 目标资源的稳定主键
     * @param byOwner 是否按所属规则查询，为 false 时反查使用者
     * @param type 资源节点的类型编码
     */
    private void ruleReferences(FullGraph graph, long id, boolean byOwner, String type) {
        String target = byOwner ? null : nodeKey(type, id);
        for (var row : definitionContentMapper.selectList(ruleReferenceCandidates(id, byOwner, "definition_id", "model_json"))) {
            if (!byOwner || Long.valueOf(id).equals(row.getDefinitionId()))
                addRuleReferences(graph, row.getDefinitionId(), row.getModelJson(), target, "工作区");
        }
        if (revisionMapper != null) {
            var stages = Map.of("DRAFT", "草稿", "REVIEW", "审核中", "APPROVED", "已批准");
            var query = this.<com.hengshucredit.rule.model.entity.RuleRevision>ruleReferenceCandidates(id, byOwner,
                    "definition_id", "revision_no", "state", "model_json").in("state", stages.keySet());
            for (var row : revisionMapper.selectList(query)) {
                if (stages.containsKey(row.getState()) && (!byOwner || Long.valueOf(id).equals(row.getDefinitionId())))
                    addRuleReferences(graph, row.getDefinitionId(), row.getModelJson(), target, stages.get(row.getState()) + "修订 " + row.getRevisionNo());
            }
        }
        var publishedQuery = this.<RulePublished>ruleReferenceCandidates(id, byOwner, "definition_id", "status", "version", "model_json");
        for (var row : publishedMapper.selectList(publishedQuery.eq("status", 1))) {
            if (Integer.valueOf(1).equals(row.getStatus()) && (!byOwner || Long.valueOf(id).equals(row.getDefinitionId())))
                addRuleReferences(graph, row.getDefinitionId(), row.getModelJson(), target, versionLabel("线上", row.getVersion()));
        }
        if (ruleVersionBindings == null || ruleVersionSnapshots == null) return;
        var versionQuery = this.<com.hengshucredit.rule.model.entity.RuleDefinitionVersion>ruleReferenceCandidates(id, byOwner,
                "id", "definition_id", "business_version", "model_json");
        versionQuery.inSql("id", "SELECT snapshot_id FROM rule_version_binding WHERE status=1");
        var snapshots = com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(() -> ruleVersionSnapshots.selectList(versionQuery));
        if (snapshots.isEmpty()) return;
        var snapshotIds = snapshots.stream().map(com.hengshucredit.rule.model.entity.RuleDefinitionVersion::getId).toList();
        Map<Long,Long> active = new LinkedHashMap<>();
        for (var binding : com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(() -> ruleVersionBindings.selectList(new QueryWrapper<com.hengshucredit.rule.model.entity.RuleVersionBinding>()
                .select("snapshot_id", "definition_id", "status").eq("status", 1).in("snapshot_id", snapshotIds)))) {
            if (Integer.valueOf(1).equals(binding.getStatus())) active.put(binding.getSnapshotId(), binding.getDefinitionId());
        }
        for (var row : snapshots) {
            if (row.getDefinitionId() != null && row.getDefinitionId().equals(active.get(row.getId()))
                    && (!byOwner || Long.valueOf(id).equals(row.getDefinitionId())))
                addRuleReferences(graph, row.getDefinitionId(), row.getModelJson(), target, versionLabel("线上业务版本", row.getBusinessVersion()));
        }
    }

    /**
     * 为历史或生效配置补充版本说明。
     *
     * @param source 规则配置的来源说明
     * @param version 要查看或恢复的历史版本号
     * @return 带版本号的来源标签，版本未知时保留原文
     */
    private String versionLabel(String source, Integer version) {
        return version == null ? source : source + " v" + version;
    }

    /**
     * 解析一份规则模型内的显式引用，按引用语义维护数据流边和使用者关系。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param ownerId 包含该配置的规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param targetKey 目标资源的节点标识
     * @param source 规则配置的来源说明
     */
    private void addRuleReferences(FullGraph graph, Long ownerId, String modelJson, String targetKey, String source) {
        if (!hasText(modelJson)) return;
        List<OperandDependencyCollector.Reference> references;
        try {
            references = OperandDependencyCollector.collectReferences(JSON.parse(modelJson));
        } catch (RuntimeException invalidHistoricalJson) {
            // 不用可变编码猜测格式错误或动态脚本的关联，编译阶段负责对应诊断。
            return;
        }
        for (OperandDependencyCollector.Reference reference : references) {
            String type = normalizeType(reference.getRefType());
            if (reference.getRefId() == null) continue;
            String target = Set.of("RULE", "FUNCTION").contains(type) ? nodeKey(type, reference.getRefId())
                    : "EXTERNAL_API".equals(type) ? nodeKey("API", reference.getRefId()) : refNodeKey(type, reference.getRefId());
            if (targetKey != null && !targetKey.equals(target)) continue;
            if ("RULE".equals(type)) addEdge(graph, target, nodeKey("RULE", ownerId), "调用规则 · " + source);
            else addReference(graph, target, nodeKey("RULE", ownerId));
        }
    }

    /**
     * 根据遍历范围提取已授权的可展示节点和边，附带起点说明。
     *
     * @param full 当前请求已加载的节点和关系
     * @param startKey 本次查询的起始节点标识
     * @param selectedNodes 遍历选中的节点标识集合
     * @param selectedEdges 遍历选中的关系标识集合
     * @return 可直接供前端绘图的结构化结果
     */
    private Map<String, Object> graphResult(FullGraph full, String startKey,
                                            Set<String> selectedNodes, Set<String> selectedEdges) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (String key : selectedNodes) {
            Map<String, Object> node = full.nodes.get(key);
            if (node != null) nodes.add(nodeWithRelations(full, key, node));
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        for (String key : selectedNodes) {
            for (Map<String, Object> edge : full.outgoingEdges.getOrDefault(key, List.of())) {
                if (selectedEdges.contains(edgeKey(edge))) edges.add(edge);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("startNode", nodeWithRelations(full, startKey, full.nodes.get(startKey)));
        result.put("nodes", nodes);
        result.put("edges", edges);
        return result;
    }

    /**
     * 复制节点展示属性并检查是否仍有可展开的上下游关系。
     *
     * @param full 当前请求已加载的节点和关系
     * @param key 由节点类型和业务主键组合的标识
     * @param source 当前节点的原始展示数据
     * @return 带相邻关系提示的节点副本
     */
    private Map<String, Object> nodeWithRelations(FullGraph full, String key, Map<String, Object> source) {
        Map<String, Object> node = new LinkedHashMap<>(source);
        node.put("hasUpstream", hasValidNeighbor(full, key, "UPSTREAM"));
        node.put("hasDownstream", hasValidNeighbor(full, key, "DOWNSTREAM"));
        Object objectKey = source.get("objectNodeId");
        if (objectKey != null && full.nodes.containsKey(objectKey)) {
            node.put("dataObject", new LinkedHashMap<>(full.nodes.get(objectKey)));
            List<Map<String, Object>> ancestors = new ArrayList<>();
            Set<String> visited = new LinkedHashSet<>();
            visited.add(key);
            String parentKey = (String) source.get("parentNodeId");
            while (parentKey != null && visited.add(parentKey)) {
                Map<String, Object> parent = full.nodes.get(parentKey);
                if (parent == null || !"DATA_FIELD".equals(parent.get("type"))) break;
                Map<String, Object> ancestor = new LinkedHashMap<>(parent);
                ancestor.put("dataObject", node.get("dataObject"));
                ancestors.add(0, ancestor);
                parentKey = (String) parent.get("parentNodeId");
            }
            node.put("ancestorFields", ancestors);
        }
        return node;
    }

    /**
     * 在指定方向查找仍存在且可见的相邻节点。
     *
     * @param full 当前请求已加载的节点和关系
     * @param key 由节点类型和业务主键组合的标识
     * @param direction 血缘遍历的方向
     * @return 至少有一条有效相邻关系时为 true
     */
    private boolean hasValidNeighbor(FullGraph full, String key, String direction) {
        List<Map<String, Object>> related = "UPSTREAM".equals(direction)
                ? full.incomingEdges.getOrDefault(key, Collections.emptyList())
                : full.outgoingEdges.getOrDefault(key, Collections.emptyList());
        for (Map<String, Object> edge : related) {
            String next = "UPSTREAM".equals(direction)
                    ? (String) edge.get("from")
                    : (String) edge.get("to");
            if (full.nodes.containsKey(next)) return true;
        }
        return false;
    }

    /**
     * 用起点、终点和关系标签构成去重标识。
     *
     * @param edge 待比较的关系边
     * @return 同一次血缘查询内的关系键
     */
    private String edgeKey(Map<String, Object> edge) {
        return edge.get("from") + "->" + edge.get("to") + ":" + edge.get("label");
    }

    /**
     * 统一遍历方向并拒绝未定义的取值。
     *
     * @param direction 血缘遍历的方向
     * @return ALL、UPSTREAM 或 DOWNSTREAM，缺省时为 ALL
     */
    private String normalizeDirection(String direction) {
        String value = direction == null || direction.trim().isEmpty()
                ? "ALL" : direction.trim().toUpperCase();
        if (!"ALL".equals(value) && !"UPSTREAM".equals(value) && !"DOWNSTREAM".equals(value)) {
            throw new IllegalArgumentException("不支持的血缘方向");
        }
        return value;
    }

    /**
     * 检查展开层数必须为正数，未指定时保留不限制深度的语义。
     *
     * @param maxDepth 最多向外遍历的关联层数
     * @return 有效层数上限，缺省使用整数最大值
     */
    private int normalizeMaxDepth(Integer maxDepth) {
        if (maxDepth == null) return Integer.MAX_VALUE;
        if (maxDepth <= 0) throw new IllegalArgumentException("血缘层级必须大于 0");
        return maxDepth;
    }

    /**
     * 补充节点当前生效的治理版本信息，便于区分同一名称下不同的依赖快照。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     */
    private void enrichNodeVersions(FullGraph graph) {
        if (governedResourceMapper == null || graph.nodes.isEmpty()) return;
        for (var resource : governedResourceMapper.selectList(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.GovernedResource>()
                .select(com.hengshucredit.rule.model.entity.GovernedResource::getResourceType,
                        com.hengshucredit.rule.model.entity.GovernedResource::getResourceId,
                        com.hengshucredit.rule.model.entity.GovernedResource::getEffectiveVersionId,
                        com.hengshucredit.rule.model.entity.GovernedResource::getEffectiveVersionNo)
                .in(com.hengshucredit.rule.model.entity.GovernedResource::getResourceId, graph.nodes.values().stream().map(node -> node.get("refId")).distinct().toList()))) {
            if (resource.getResourceType() == null || resource.getResourceId() == null) continue;
            String key = nodeKey(graphNodeType(resource.getResourceType()), resource.getResourceId());
            Map<String, Object> node = graph.nodes.get(key);
            if (node == null) continue;
            Integer version = resource.getEffectiveVersionNo();
            if (version == null) continue;
            node.put("version", version);
            node.put("versionLabel", "最新 · v" + version);
            node.put("versionId", resource.getEffectiveVersionId());
        }
    }

    /**
     * 将治理资源类型映射到血缘图采用的节点类别。
     *
     * @param resourceType 治理目录中的资源类型
     * @return 图中使用的规范类型编码
     */
    private String graphNodeType(String resourceType) {
        return switch (normalizeType(resourceType)) {
            case "DATABASE" -> "DB";
            case "EXTERNAL_DATASOURCE" -> "DATASOURCE";
            case "EXTERNAL_API" -> "API";
            case "LIST_LIBRARY" -> "LIST";
            default -> normalizeType(resourceType);
        };
    }

    /**
     * 结合变量的来源配置，为接口、数据库、名单、模型或其他取值依赖添加关联。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param variable 引擎变量的当前定义
     * @param outputModelIds 模型输出字段主键到所属模型主键的索引
     */
    private void addVariableSourceEdges(FullGraph graph, RuleVariable variable, Map<Long, Long> outputModelIds) {
        if (variable == null || variable.getId() == null) {
            return;
        }
        JSONObject config = parseObject(variable.getSourceConfig());
        String target = nodeKey("VARIABLE", variable.getId());
        if ("API".equals(variable.getVarSource())) {
            Long apiConfigId = config.getLong("apiConfigId");
            if (apiConfigId != null) addEdge(graph, nodeKey("API", apiConfigId), target, "接口取数");
        } else if ("DB".equals(variable.getVarSource())) {
            Long datasourceId = config.getLong("datasourceId");
            if (datasourceId != null) addEdge(graph, nodeKey("DB", datasourceId), target, "数据库查询");
        } else if ("SFTP".equals(variable.getVarSource())) {
            Long datasourceId = config.getLong("sftpDatasourceId");
            if (datasourceId != null) addEdge(graph, nodeKey("SFTP", datasourceId), target, "SFTP 文件读取");
        } else if ("LIST".equals(variable.getVarSource())) {
            Set<Long> listIds = new LinkedHashSet<>();
            var configured = config.getJSONArray("listIds");
            if (configured != null) {
                for (int i = 0; i < configured.size(); i++) listIds.add(configured.getLong(i));
            } else {
                Long listId = config.getLong("listId");
                listIds.add(listId == null ? config.getLong("listLibraryId") : listId);
            }
            for (Long listId : listIds) if (listId != null) addEdge(graph, nodeKey("LIST", listId), target, "名单匹配");
        }
        Set<String> added = new LinkedHashSet<>();
        for (var reference : OperandDependencyCollector.collectReferences(config)) {
            String from = modelInputRefNodeKey(reference.getRefType(), reference.getRefId(), outputModelIds);
            if (from != null && added.add(from)) addEdge(graph, from, target, "取值引用");
        }
    }

    /**
     * 从操作数 JSON 中收集显式声明的资源主键与类型，空配置时跳过。
     *
     * @param operandJson 模型输入或其他取值操作数的 JSON 文本
     * @param references 已提取的结构化引用集合
     */
    private void collectOperandReferences(String operandJson, List<JSONObject> references) {
        if (!hasText(operandJson)) return;
        try {
            references.addAll(OperandValueResolver.collectReferences(operandJson));
        } catch (RuntimeException ignored) {
            // Invalid historical operands are not guessed from mutable code or label fields.
        }
    }

    /**
     * 把模型输出引用转到所属模型节点，其他输入沿通用类型映射定位。
     *
     * @param refType 引用所属资源类型，与主键共同定位目标
     * @param refId 按引用类型解释的业务资源主键
     * @param outputModelIds 模型输出字段主键到所属模型主键的索引
     * @return 对应的血缘节点标识，无法确定时为空
     */
    private String modelInputRefNodeKey(String refType, Long refId, Map<Long, Long> outputModelIds) {
        if (refId == null || !hasText(refType)) return null;
        String type = normalizeType(refType);
        if ("MODEL_OUTPUT".equals(type)) {
            Long modelId = outputModelIds.get(refId);
            return modelId == null ? null : nodeKey("MODEL", modelId);
        }
        return refNodeKey(type, refId);
    }

    /**
     * 检查关键词、来源和标签是否实际含有文本。
     *
     * @param value 需要读取的业务实体
     * @return 去除首尾空白后仍有内容时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 对拥有实际项目主键的资源建立项目包含关系，全局内容跳过。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param projectId 当前业务所属项目主键
     * @param targetKey 目标资源的节点标识
     */
    private void addProjectEdge(FullGraph graph, Long projectId, String targetKey) {
        if (projectId != null && projectId > 0) {
            addEdge(graph, nodeKey("PROJECT", projectId), targetKey, "项目包含");
        }
    }

    /**
     * 结合引用类型和主键生成血缘目标标识，区分对象整体与对象字段。
     *
     * @param refType 引用所属资源类型，与主键共同定位目标
     * @param refId 按引用类型解释的业务资源主键
     * @return 规范节点键，缺少主键或不支持的引用返回 null
     */
    private String refNodeKey(String refType, Long refId) {
        if (refId == null) return null;
        String type = normalizeType(refType);
        if ("CONSTANT".equals(type) || "VARIABLE".equals(type)) return nodeKey("VARIABLE", refId);
        if ("DATA_OBJECT".equals(type) || "DATA_FIELD".equals(type)) return nodeKey("DATA_FIELD", refId);
        if ("DATA_OBJECT_ROOT".equals(type)) return nodeKey("DATA_OBJECT", refId);
        if ("MODEL".equals(type)) return nodeKey("MODEL", refId);
        if ("EXTERNAL_API".equals(type)) return nodeKey("API", refId);
        if ("LIST_LIBRARY".equals(type)) return nodeKey("LIST", refId);
        if (Set.of("API", "DB", "SFTP", "LIST", "FUNCTION", "RULE").contains(type)) return nodeKey(type, refId);
        return null;
    }

    /**
     * 添加无需额外字段类型的基础资源节点，沿用统一去重流程。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param type 资源节点的类型编码
     * @param id 目标资源的稳定主键
     * @param code 展示用的资源编码
     * @param label 节点或关系的展示名称
     */
    private void addNode(FullGraph graph, String type, Long id, String code, String label) {
        String valueType = switch (type) {
            case "DATA_OBJECT" -> "OBJECT";
            case "DB" -> "DATABASE";
            default -> type;
        };
        addNode(graph, type, id, code, label, valueType);
    }

    /**
     * 以类型和主键为唯一身份追加节点，缺少展示标签时使用编码，已存在的节点保留原值。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param type 资源节点的类型编码
     * @param id 目标资源的稳定主键
     * @param code 展示用的资源编码
     * @param label 节点或关系的展示名称
     * @param valueType 字段声明的取值类型
     */
    private void addNode(FullGraph graph, String type, Long id, String code, String label, String valueType) {
        if (id == null) return;
        String key = nodeKey(type, id);
        if (graph.nodes.containsKey(key)) return;
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", key);
        node.put("type", type);
        node.put("refId", id);
        node.put("code", code);
        node.put("label", label != null && !label.trim().isEmpty() ? label : code);
        node.put("valueType", valueType);
        graph.nodes.put(key, node);
    }

    /**
     * 登记普通依赖的数据流关系，采用默认的引用方向。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param from 数据流起点的节点标识
     * @param to 数据流终点的节点标识
     * @param label 节点或关系的展示名称
     */
    private void addEdge(FullGraph graph, String from, String to, String label) {
        addEdge(graph, from, to, label, false);
    }

    /**
     * 同步维护边列表、入边和出边索引。输出赋值的引用方向与展示数据流相反，空端点或自环跳过。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param from 数据流起点的节点标识
     * @param to 数据流终点的节点标识
     * @param label 节点或关系的展示名称
     * @param outputReference 是否属于指向输出目标的配置引用
     */
    private void addEdge(FullGraph graph, String from, String to, String label, boolean outputReference) {
        if (from == null || to == null || from.equals(to)) return;
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("from", from);
        edge.put("to", to);
        edge.put("label", label);
        graph.edges.add(edge);
        graph.outgoingEdges.computeIfAbsent(from, key -> new ArrayList<>()).add(edge);
        graph.incomingEdges.computeIfAbsent(to, key -> new ArrayList<>()).add(edge);
        // 输出数据流是所有者→目标，而配置引用是目标ID被所有者持有。
        addReference(graph, outputReference ? to : from, outputReference ? from : to);
    }

    /**
     * 按被引用节点登记直接使用者，供删除或治理影响分析反向查找。
     *
     * @param graph 当前请求内维护的血缘节点与边索引
     * @param target 被引用目标的节点键
     * @param consumer 配置中引用该目标的消费者节点键
     */
    private void addReference(FullGraph graph, String target, String consumer) {
        if (target == null || consumer == null || target.equals(consumer)) return;
        graph.referenceConsumers.computeIfAbsent(target, key -> new LinkedHashSet<>()).add(consumer);
    }

    /**
     * 将可选的资源配置解析为对象，缺少配置时按空对象继续。
     *
     * @param json 来源配置原文
     * @return 可用于扫描依赖的 JSON 对象
     */
    private JSONObject parseObject(String json) {
        if (json == null || json.trim().isEmpty()) return new JSONObject();
        try {
            return JSON.parseObject(json);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * 使用规范资源类型与稳定主键构造唯一节点名。
     *
     * @param type 资源节点的类型编码
     * @param id 目标资源的稳定主键
     * @return 用于节点索引及连接边的键
     */
    private String nodeKey(String type, Long id) {
        return normalizeType(type) + ":" + id;
    }

    /**
     * 规范类型大小写并兼容 DEFINITION 和 DATABASE 等历史名称。
     *
     * @param type 资源节点的类型编码
     * @return 血缘内部使用的类型，空值返回空字符串
     */
    private String normalizeType(String type) {
        if (type == null || type.trim().isEmpty()) return "";
        String value = type.trim().toUpperCase();
        if ("DEFINITION".equals(value)) return "RULE";
        if ("DATABASE".equals(value)) return "DB";
        return value;
    }

    /** 一次血缘请求内的图数据和邻接索引，数据流方向与配置引用关系统一收录、分别查询。 */
    private static class FullGraph {
        private final Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        private final List<Map<String, Object>> edges = new ArrayList<>();
        private final Map<String, List<Map<String, Object>>> outgoingEdges = new LinkedHashMap<>();
        private final Map<String, List<Map<String, Object>>> incomingEdges = new LinkedHashMap<>();
        private final Map<String, Set<String>> referenceConsumers = new LinkedHashMap<>();
    }

    /** 队列中待展开的血缘节点及其当前层级，用于控制遍历深度。 */
    private static class TraversalStep {
        private final String nodeKey;
        private final int depth;

        /**
         * 保存下一次访问的目标及其离起点的层级。
         *
         * @param nodeKey 待访问节点的唯一标识
         * @param depth 当前展开层数
         */
        private TraversalStep(String nodeKey, int depth) {
            this.nodeKey = nodeKey;
            this.depth = depth;
        }
    }
}
