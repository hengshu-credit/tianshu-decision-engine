package com.hengshucredit.rule.model.dto;

import lombok.Data;
import lombok.ToString;

@Data
public class ConsolePasswordResetRequest {
    @ToString.Exclude
    private String password;
    private String sftpPasswordAction;
    @ToString.Exclude
    private String sftpPassword;
}
