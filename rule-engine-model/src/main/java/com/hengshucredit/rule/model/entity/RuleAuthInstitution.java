package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 全局调用机构。同一机构可配置多种鉴权方式，机构停用时其关联凭据一并失效。 */
@Data
@TableName("rule_auth_institution")
public class RuleAuthInstitution {
    /** 调用机构标识，同一机构的多种凭据共享此标识。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 用于识别调用方的机构名称。 */
    private String institutionName;
    /** 机构状态，1=启用，0=停用全部机构凭据。 */
    private Integer status;
}
