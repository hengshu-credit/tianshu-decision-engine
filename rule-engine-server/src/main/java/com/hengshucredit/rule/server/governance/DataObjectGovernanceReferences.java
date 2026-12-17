package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import java.util.List;

/** Operand 引用字段ID，治理资源则是字段所属的数据对象ID。 */
public final class DataObjectGovernanceReferences {
    /**
     * 限制实例化，对象依赖统一按资源身份转换。
     */
    private DataObjectGovernanceReferences() { }

    /**
     * 将普通对象字段依赖定位到所属对象，显式对象根和固定版本继续使用原身份。
     *
     * @param references 原始依赖列表
     * @param fields 查询字段所属对象的映射器
     * @return 调整后的依赖列表，无法定位时保留原引用
     */
    static List<ResourceDependencyRef> owners(List<ResourceDependencyRef> references, RuleDataObjectFieldMapper fields) {
        if (fields == null) return references;
        return references.stream().map(reference -> {
            String path = reference.referencePath();
            if (reference.versionSelection() != null || "DATA_OBJECT_ROOT".equals(reference.refType()) || !GovernanceResourceTypes.DATA_OBJECT.equals(reference.targetResourceType()) || path == null
                    || !isFieldReferencePath(path)) return reference;
            var field = fields.selectById(reference.targetResourceId());
            if (field == null || field.getObjectId() == null) return reference;
            return new ResourceDependencyRef(GovernanceResourceTypes.DATA_OBJECT, field.getObjectId(),
                    GovernanceResourceTypes.DATA_OBJECT, path, reference.relationType(), reference.required());
        }).toList();
    }

    /**
     * 根据末级属性名判断数据对象引用是否指向子字段。
     *
     * @param path 配置字段路径
     * @return 路径指向已知字段 ID 属性时为 true
     */
    public static boolean isFieldReferencePath(String path) {
        if (path == null) return false;
        String field = path.substring(path.lastIndexOf('.') + 1);
        return switch (field) {
            case "refId", "varId", "sourceVarId", "targetVarId", "_varId", "leftVarId", "rightVarId", "_targetVarId",
                    "_condVarId", "_matchVarId", "_checkVarId", "_rightVarId" -> true;
            default -> false;
        };
    }
}
