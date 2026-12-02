package com.hengshucredit.rule.server.transfer;

import static com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.server.governance.ResourceVersionLines;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;

import jakarta.annotation.Resource;

import org.springframework.stereotype.Service;

import java.util.*;

/** Resolve a fixed import against approved business heads on this target, after remapping its dependencies. */
@Service
final class TransferFixedVersionPlan {
    @Resource private GovernedResourceVersionMapper versions;

    record Choice(
            GovernedResourceVersion same, GovernedResourceVersion numbered, boolean overwrite) {}

    Choice compare(
            TransferBundle.Resource source,
            long target,
            Map<String, Object> incoming,
            boolean overwrite,
            DecisionArtifactPackage.Component file,
            boolean lock) {
        var type = TransferKey.parse(source.key()).type();
        var history =
                readPublished(
                        () ->
                                versions.selectList(
                                        new LambdaQueryWrapper<GovernedResourceVersion>()
                                                .eq(
                                                        GovernedResourceVersion::getResourceType,
                                                        type.name())
                                                .eq(GovernedResourceVersion::getResourceId, target)
                                                .orderByDesc(GovernedResourceVersion::getVersionNo)
                                                .last(lock, "FOR UPDATE")));
        GovernedResourceVersion numbered = null, same = null;
        for (var head : ResourceVersionLines.heads(history)) {
            if (!ResourceVersionLines.published(head)) continue;
            boolean sameNumber =
                    Objects.equals(source.fixedBusinessVersion(), head.getDisplayVersion());
            if (sameNumber) numbered = head;
            var existing = CanonicalJson.readMap(head.getSnapshotJson());
            boolean equal;
            if (type == TransferResourceType.RULE) {
                equal =
                        Objects.equals(incoming.get("modelType"), existing.get("modelType"))
                                && sameRuleContent(incoming.get("content"), existing.get("content"))
                                && sameFieldLabels(incoming, existing);
            } else
                equal =
                        "IDENTICAL"
                                .equals(
                                        TransferResourceComparison.conflict(
                                                type,
                                                incoming,
                                                existing,
                                                head.getEffectiveStatus(),
                                                file));
            if (equal && (same == null || sameNumber)) same = head;
        }
        if (overwrite && numbered == null)
            throw new IllegalArgumentException("目标没有可覆盖的同号业务版本 v" + source.fixedBusinessVersion());
        if (overwrite && same != null && !same.getId().equals(numbered.getId())) same = null;
        return new Choice(same, numbered, overwrite);
    }

    private static boolean sameFieldLabels(Map<String, Object> source, Map<String, Object> target) {
        String requested =
                com.hengshucredit.rule.server.service.ImportedRuleFieldLabels.capture(source);
        return requested == null
                || requested.equals(
                        com.hengshucredit.rule.server.service.ImportedRuleFieldLabels.capture(
                                target));
    }

    private static boolean sameRuleContent(Object incoming, Object target) {
        if (!(incoming instanceof Map<?, ?> left) || !(target instanceof Map<?, ?> right))
            return false;
        for (String key : List.of("modelJson", "openApiConfigJson")) {
            Object a = left.get(key), b = right.get(key);
            if (a == null || b == null) {
                if (!Objects.equals(a, b)) return false;
            } else if (!CanonicalJson.sameDocument(
                    a instanceof String s ? s : CanonicalJson.write(a),
                    b instanceof String s ? s : CanonicalJson.write(b))) return false;
        }
        return true;
    }

    GovernedResourceVersion applied(long requestId) {
        var result =
                versions.selectOne(
                        new LambdaQueryWrapper<GovernedResourceVersion>()
                                .eq(GovernedResourceVersion::getApprovalRequestId, requestId));
        if (!ResourceVersionLines.published(result))
            throw new IllegalStateException("迁移审批缺少生效业务版本：" + requestId);
        return result;
    }
}
