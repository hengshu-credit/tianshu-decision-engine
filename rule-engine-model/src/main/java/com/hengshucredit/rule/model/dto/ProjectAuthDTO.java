package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;

import java.util.List;

@Data
public class ProjectAuthDTO {
    private Long id;
    private Long projectId;
    private Long institutionId;
    private String institutionName;
    private Boolean sftpEnabled;
    private Long managementProjectId;
    private String projectAccessMode;
    private List<Long> accessProjectIds;
    private String sftpLogin;
    private String authCode;
    private String authName;
    private String authType;
    private String identifier;
    private String identifierMasked;
    private String secret;
    private String secretMasked;
    private String placement;
    private String parameterName;
    private String accessPolicyJson;
    private Integer asyncAccessLogEnabled;
    private Integer tokenTtlSeconds;
    private Integer tokenGraceSeconds;
    private Integer status;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
