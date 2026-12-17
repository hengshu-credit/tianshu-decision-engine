package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.server.service.RuleLineageService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import java.util.Map;

/** 提供血缘分析的可见起点和引用图，以资源类型加主键确定起点，按方向限制遍历。 */
@RestController
@RequestMapping("/api/rule/lineage")
public class RuleLineageController {

    @Resource
    private RuleLineageService lineageService;

    /**
     * 筛选血缘起点，传入页码时按页返回，兼容原有非分页查询。
     *
     * @param nodeType 起始资源的节点类型
     * @param keyword 用于匹配资源编码或名称的关键词
     * @param projectId 所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 当前可选资源或其分页结果
     */
    @GetMapping("/options")
    public ApiResponse<?> options(@RequestParam String nodeType,
                                                @RequestParam(required = false) String keyword,
                                                @RequestParam(required = false) Long projectId,
                                                @RequestParam(required = false) Integer pageNum,
                                                @RequestParam(required = false, defaultValue = "20") int pageSize) {
        try {
            return ApiResponse.ok(pageNum == null ? lineageService.options(nodeType, keyword, projectId)
                    : lineageService.pageOptions(nodeType, keyword, projectId, pageNum, pageSize));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 从指定节点沿引用关系展开血缘。
     *
     * @param nodeType 起始资源的节点类型
     * @param nodeId 起始资源主键
     * @param direction 遍历上游或下游的方向
     * @param maxDepth 最多向外展开的层数
     * @return 可见的资源节点及依赖边
     */
    @GetMapping("/graph")
    public ApiResponse<Map<String, Object>> graph(@RequestParam String nodeType,
                                        @RequestParam Long nodeId,
                                        @RequestParam(required = false, defaultValue = "ALL") String direction,
                                        @RequestParam(required = false) Integer maxDepth) {
        try {
            return ApiResponse.ok(lineageService.graph(nodeType, nodeId, direction, maxDepth));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }
}
