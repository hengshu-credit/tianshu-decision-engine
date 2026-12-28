package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 同步给 SDK 的输入声明，仅填充绑定所需字段。校验项按字段分开保留各自选定的业务版本。 */
@Getter
@Setter
public class SdkInputField extends RuleDefinitionInputField {
    private List<RuleFieldValidation> validations;
}
