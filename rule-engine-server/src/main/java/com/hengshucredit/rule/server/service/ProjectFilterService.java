package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 将项目筛选条件转换为业务查询可使用的项目范围。 */
@Service
public class ProjectFilterService {

    @Resource
    private RuleProjectMapper projectMapper;

    /**
     * 将项目选择条件解析为实际可查询的范围。调用入口见 {@code RuleBillingVersionSummaryService.page}。
     *
     * @param projectCode 项目编码
     * @param projectName 项目名称
     * @return 项目匹配
     */
    public ProjectMatches resolve(String projectCode, String projectName) {
        boolean hasCode = StringUtils.hasText(projectCode);
        boolean hasName = StringUtils.hasText(projectName);
        if (!hasCode && !hasName) {
            return ProjectMatches.inactive();
        }

        LambdaQueryWrapper<RuleProject> wrapper = new LambdaQueryWrapper<>();
        if (hasCode) {
            wrapper.like(RuleProject::getProjectCode, projectCode);
        }
        if (hasName) {
            wrapper.like(RuleProject::getProjectName, projectName);
        }
        List<RuleProject> projects = projectMapper.selectList(wrapper);
        return ProjectMatches.active(projects);
    }

    /** 项目筛选条件使用的项目匹配。 */
    public static final class ProjectMatches {
        private final boolean active;
        private final List<Long> projectIds;
        private final List<String> projectCodes;

        /**
         * 构造项目匹配，供项目筛选条件使用。
         *
         * @param active 是否有效
         * @param projectIds 允许涉及的项目主键集合
         * @param projectCodes 项目编码
         */
        private ProjectMatches(boolean active, List<Long> projectIds, List<String> projectCodes) {
            this.active = active;
            this.projectIds = projectIds;
            this.projectCodes = projectCodes;
        }

        /**
         * 标记当前查询未启用项目过滤。
         *
         * @return 项目匹配
         */
        private static ProjectMatches inactive() {
            return new ProjectMatches(false, Collections.emptyList(), Collections.emptyList());
        }

        /**
         * 将有效的项目条件转换为查询限制。
         *
         * @param projects 项目
         * @return 项目匹配
         */
        private static ProjectMatches active(List<RuleProject> projects) {
            Set<Long> ids = new LinkedHashSet<>();
            Set<String> codes = new LinkedHashSet<>();
            if (projects != null) {
                for (RuleProject project : projects) {
                    if (project == null) continue;
                    if (project.getId() != null) ids.add(project.getId());
                    if (StringUtils.hasText(project.getProjectCode())) codes.add(project.getProjectCode());
                }
            }
            return new ProjectMatches(
                    true,
                    Collections.unmodifiableList(new ArrayList<>(ids)),
                    Collections.unmodifiableList(new ArrayList<>(codes)));
        }

        /**
         * 判断是否为有效。
         *
         * @return 是否为有效
         */
        public boolean isActive() {
            return active;
        }

        /**
         * 检查当前内容是否为空。
         *
         * @return 当前内容是否为空
         */
        public boolean isEmpty() {
            return projectIds.isEmpty();
        }

        /**
         * 读取项目主键集合。
         *
         * @return 允许涉及的项目主键集合
         */
        public List<Long> getProjectIds() {
            return projectIds;
        }

        /**
         * 读取项目编码。
         *
         * @return 项目编码
         */
        public List<String> getProjectCodes() {
            return projectCodes;
        }
    }
}
