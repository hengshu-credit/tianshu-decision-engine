package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.InputParameterBinder;
import org.springframework.stereotype.Service;

/** 服务端与本地 SDK 共用入参转换。需要来源状态时传入当前请求的 VariableResolveOptions。 */
@Service
public class ExecutionParameterBinder extends InputParameterBinder {
}
