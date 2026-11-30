CREATE TABLE IF NOT EXISTS supplier_pboc_token (
 token_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '访问令牌摘要',
 tenant VARCHAR(64) NOT NULL COMMENT '授权机构',
 expires_at BIGINT NOT NULL COMMENT '失效时间戳（毫秒）',
 KEY idx_pboc_token_expiry(expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模拟征信短期访问令牌';

CREATE TABLE IF NOT EXISTS supplier_pboc_application (
 serial CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '异步申请受理号',
 tenant VARCHAR(64) NOT NULL COMMENT '申请所属机构',
 request_id VARCHAR(128) NOT NULL COMMENT '机构内业务请求号',
 request_digest CHAR(64) CHARACTER SET ascii NOT NULL COMMENT '规范化入参摘要',
 request_json JSON NOT NULL COMMENT '受理时的申请及材料引用',
 state VARCHAR(12) NOT NULL COMMENT '材料处理状态 PENDING、READY 或 ERROR',
 next_check BIGINT NOT NULL COMMENT '允许领取材料校验的时间戳（毫秒）',
 claim_id CHAR(36) DEFAULT NULL COMMENT '当前材料校验工作租约标识',
 attempts INT NOT NULL DEFAULT 0 COMMENT '材料校验尝试次数',
 material_snapshot JSON DEFAULT NULL COMMENT '实际读取四份材料的摘要与长度',
 report_json JSON DEFAULT NULL COMMENT '冻结的合成征信报告',
 report_ready_at BIGINT DEFAULT NULL COMMENT '报告可交付时间戳（毫秒）',
 error_code VARCHAR(64) DEFAULT NULL COMMENT '终态失败原因编码',
 created_at BIGINT NOT NULL COMMENT '首次受理时间戳（毫秒）',
 UNIQUE KEY uk_pboc_request(tenant,request_id),
 KEY idx_pboc_due(state,next_check)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模拟征信申请和重启恢复记录';

CREATE TABLE IF NOT EXISTS supplier_pboc_receipt (
 serial CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '每笔受理单唯一计费回执',
 report_found BOOLEAN NOT NULL COMMENT '征信是否查得',
 billable BOOLEAN NOT NULL COMMENT '供应商是否收费',
 confirmed_at BIGINT NOT NULL COMMENT '终态回执生成时间戳（毫秒）',
 CONSTRAINT fk_pboc_receipt_application FOREIGN KEY (serial) REFERENCES supplier_pboc_application(serial)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='征信收费与免收费回执';

CREATE TABLE IF NOT EXISTS supplier_pboc_model_snapshot (
 serial CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '所属征信受理号',
 model_json JSON NOT NULL COMMENT '受理时选定的评分版本、固定权重和边界',
 report_version VARCHAR(32) NOT NULL COMMENT '本次申请约定的报告结构版本',
 delivery_failed BOOLEAN NOT NULL COMMENT '本次合成申请是否模拟取报失败',
 score_failed BOOLEAN NOT NULL COMMENT '本次合成申请是否模拟评分失败',
 score_json JSON DEFAULT NULL COMMENT '第五步已确认的分数和缺失字段',
 scored_at BIGINT DEFAULT NULL COMMENT '同步评分首次成功时间戳（毫秒）',
 CONSTRAINT fk_pboc_model_application FOREIGN KEY (serial) REFERENCES supplier_pboc_application(serial)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='受理时冻结的征信模型参数及评分回执';
