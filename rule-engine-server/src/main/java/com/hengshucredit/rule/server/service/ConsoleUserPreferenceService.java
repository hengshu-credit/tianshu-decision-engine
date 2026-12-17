package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.mapper.ConsoleUserPreferenceMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按账户和偏好键保存控制台选项，使同一账户可以在不同会话中复用设置。 */
@Service
public class ConsoleUserPreferenceService {

    private final ConsoleUserPreferenceMapper preferenceMapper;

    /**
     * 初始化控制台账户偏好所需的协作组件。
     *
     * @param preferenceMapper 控制台账户偏好数据访问接口
     */
    public ConsoleUserPreferenceService(
            ConsoleUserPreferenceMapper preferenceMapper) {
        this.preferenceMapper = preferenceMapper;
    }

    /**
     * 查找匹配的控制台账户偏好。调用入口见 {@code DashboardMappingService.load}。
     *
     * @param userId 控制台账户主键
     * @param preferenceKey 偏好键
     * @return 匹配的控制台账户偏好
     */
    public String find(Long userId, String preferenceKey) {
        requireUserId(userId);
        String key = requireText(preferenceKey, "偏好键不能为空");
        return preferenceMapper.findValue(userId, key);
    }

    /**
     * 按账户和偏好键保存当前设置。调用入口见 {@code DashboardMappingService.saveScope}。
     *
     * @param userId 控制台账户主键
     * @param preferenceKey 偏好键
     * @param preferenceValue 偏好值
     * @param operator 当前操作人标识
     */
    @Transactional
    public void save(Long userId, String preferenceKey,
                     String preferenceValue, String operator) {
        requireUserId(userId);
        String key = requireText(preferenceKey, "偏好键不能为空");
        String value = requireText(preferenceValue, "偏好内容不能为空");
        String username = requireText(operator, "操作人不能为空");
        preferenceMapper.upsertValue(userId, key, value, username);
    }

    /**
     * 删除指定的控制台账户偏好。
     *
     * @param userId 控制台账户主键
     * @param preferenceKey 偏好键
     */
    @Transactional
    public void delete(Long userId, String preferenceKey) {
        requireUserId(userId);
        String key = requireText(preferenceKey, "偏好键不能为空");
        preferenceMapper.deleteValue(userId, key);
    }

    /**
     * 验证当前操作有可用的账户主键。供 {@code find} 使用。
     *
     * @param userId 控制台账户主键
     * @throws IllegalArgumentException 用户ID不能为空
     */
    private static void requireUserId(Long userId) {
        if (userId == null || userId <= 0L) {
            throw new IllegalArgumentException("用户ID不能为空");
        }
    }

    /**
     * 检查偏好键或内容是否为有效文本。供 {@code find} 使用。
     *
     * @param value 待处理的原值
     * @param message 返回或记录的提示信息
     * @return 通过非空检查的文本
     */
    private static String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }
}
