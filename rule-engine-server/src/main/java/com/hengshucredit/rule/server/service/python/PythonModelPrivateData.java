package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 模型私有用例随同冻结版本携带密文。热推理只校验签名，不读取或解密样例。 */
@Component
public final class PythonModelPrivateData {
    private final CredentialCipher cipher;
    /**
     * 为模型私有配置绑定部署侧加密组件。
     *
     * @param cipher 平台凭据加解密服务
     */
    public PythonModelPrivateData(CredentialCipher cipher) { this.cipher = cipher; }

    /**
     * 在保存预热结果前加密原始控件，仅保留入口、进程数与环境版本供公开展示。
     *
     * @param model 提供归属和历史密文的模型
     * @param prepared 待原地移除明文用例的预热结果
     * @param source 运行时未返回原始控件时采用的来源配置
     */
    void protect(RuleModel model, JSONObject prepared, JSONObject source) {
        JSONObject controls = prepared.getJSONObject("sourceControls");
        if (controls == null) controls = source;
        JSONObject old = model.getModelConfig() == null ? null : JSON.parseObject(model.getModelConfig());
        prepared.put("protectedControls",seal(model,"controls",CanonicalJson.write(controls),old));
        prepared.remove("warmupCases");
        JSONObject publicControls = new JSONObject();
        for (String key : List.of("entrypoint","workers","environmentVersionId")) {
            if (controls.containsKey(key)) publicControls.put(key,controls.get(key));
        }
        prepared.put("sourceControls",publicControls);
    }
    /**
     * 管理端读取完整控件时优先解密，兼容仍保存预热用例的历史明文配置。
     *
     * @param model 绑定冻结执行身份的模型
     * @return 模型包编辑与重新预热需要的原始参数
     */
    JSONObject controls(RuleModel model) {
        JSONObject config = JSON.parseObject(model.getModelConfig());
        String encrypted = config.getString("protectedControls");
        if (encrypted != null) return JSON.parseObject(open(model,"controls",encrypted));
        JSONObject source = config.getJSONObject("sourceControls");
        if (source == null || !source.containsKey("warmupCases")) throw new IllegalArgumentException("原始模型控件不可用");
        return source;
    }

    /**
     * 保存样例时移除旧明文并标记来源为已保存。
     *
     * @param model 绑定冻结执行身份的模型
     * @param config 待原地更新的模型配置
     * @param params 待加密的样例参数文本
     */
    public void saveSample(RuleModel model, JSONObject config, String params) {
        config.remove("testParams");
        config.put("protectedTestParams",seal(model,"sample",params,config));
        config.put("testParamsSource","SAVED");
    }
    /**
     * 取回模型保存的样例，历史配置未加密时沿用原字段。
     *
     * @param model 绑定冻结执行身份的模型
     * @return 解密后的样例参数或原有明文，未配置时可为空
     */
    public String sample(RuleModel model) {
        JSONObject config = JSON.parseObject(model.getModelConfig());
        String encrypted = config.getString("protectedTestParams");
        return encrypted == null ? config.getString("testParams") : open(model,"sample",encrypted);
    }
    /**
     * 将内容类型、模型和项目主键封装后加密，内容相同则复用已核验的旧密文。
     *
     * @param model 绑定冻结执行身份的模型
     * @param kind 私有内容类型，区分执行配置与样例
     * @param text 待保护的明文
     * @param previous 保存旧密文的配置，可为空
     * @return 与当前模型绑定的密文，输入为空时为空
     */
    private String seal(RuleModel model,String kind,String text,JSONObject previous) {
        if (text == null) return null;
        String key = "controls".equals(kind) ? "protectedControls":"protectedTestParams";
        String existing = previous == null ? null : previous.getString(key);
        if (existing != null && text.equals(open(model,kind,existing))) return existing;
        return cipher.encrypt(CanonicalJson.write(Map.of("type",kind,"model",model.getId().toString(),
                "project",PythonRuntimeClient.project(model.getProjectId()),"text",text)));
    }
    /**
     * 解密后同时核对内容类型和模型、项目归属，防止跨资源复用密文。
     *
     * @param model 绑定冻结执行身份的模型
     * @param kind 私有内容类型，区分执行配置与样例
     * @param encrypted 待解密的配置密文
     * @return 确认归属后的私有内容
     */
    private String open(RuleModel model,String kind,String encrypted) {
        JSONObject envelope = JSON.parseObject(cipher.decrypt(encrypted));
        if (!Objects.equals(kind,envelope.getString("type")) || !Objects.equals(model.getId().toString(),envelope.getString("model"))
                || !Objects.equals(PythonRuntimeClient.project(model.getProjectId()),envelope.getString("project")))
            throw new IllegalArgumentException("Python 模型私有配置不属于此模型及项目");
        return envelope.getString("text");
    }
}
