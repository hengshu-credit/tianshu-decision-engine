CREATE TABLE IF NOT EXISTS ordinary_receipt (
    tenant_id VARCHAR(64) NOT NULL COMMENT '通过接口鉴权的机构标识',
    api_code VARCHAR(16) NOT NULL COMMENT '普通外数接口的路由编码',
    idempotency_key VARCHAR(160) NOT NULL COMMENT '调用方提供的幂等键或单次查询编号',
    input_digest CHAR(64) NOT NULL COMMENT '四个业务输入的带密钥摘要',
    receipt_id CHAR(36) NOT NULL COMMENT '供应商生成的唯一业务回执编号',
    billable BOOLEAN NOT NULL COMMENT '按此接口查询或命中条件确认的收费标识',
    payload JSON NOT NULL COMMENT '原始业务返回，供重复调用复用',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '首次完成查询的时间',
    PRIMARY KEY (tenant_id, api_code, idempotency_key),
    UNIQUE KEY uk_ordinary_receipt (receipt_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='普通外数接口的幂等结果和计费回执';

CREATE TABLE IF NOT EXISTS ordinary_signed_nonce (
    tenant_id VARCHAR(64) NOT NULL COMMENT '已验证签名的机构标识',
    api_code VARCHAR(16) NOT NULL COMMENT '签名接口路由编码',
    nonce VARCHAR(80) NOT NULL COMMENT '调用方生成的随机签名标识',
    idempotency_key VARCHAR(160) NOT NULL COMMENT '首次使用该随机标识的查询幂等键',
    expires_at TIMESTAMP NOT NULL COMMENT '该签名重放保护的失效时间',
    PRIMARY KEY (tenant_id, api_code, nonce),
    KEY ix_signed_nonce_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='签名随机数与同一次逻辑查询的绑定';
