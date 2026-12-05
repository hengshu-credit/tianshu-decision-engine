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
    public PythonModelPrivateData(CredentialCipher cipher) { this.cipher = cipher; }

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
    JSONObject controls(RuleModel model) {
        JSONObject config = JSON.parseObject(model.getModelConfig());
        String encrypted = config.getString("protectedControls");
        if (encrypted != null) return JSON.parseObject(open(model,"controls",encrypted));
        JSONObject source = config.getJSONObject("sourceControls");
        if (source == null || !source.containsKey("warmupCases")) throw new IllegalArgumentException("原始模型控件不可用");
        return source;
    }

    public void saveSample(RuleModel model, JSONObject config, String params) {
        config.remove("testParams");
        config.put("protectedTestParams",seal(model,"sample",params,config));
        config.put("testParamsSource","SAVED");
    }
    public String sample(RuleModel model) {
        JSONObject config = JSON.parseObject(model.getModelConfig());
        String encrypted = config.getString("protectedTestParams");
        return encrypted == null ? config.getString("testParams") : open(model,"sample",encrypted);
    }
    private String seal(RuleModel model,String kind,String text,JSONObject previous) {
        if (text == null) return null;
        String key = "controls".equals(kind) ? "protectedControls":"protectedTestParams";
        String existing = previous == null ? null : previous.getString(key);
        if (existing != null && text.equals(open(model,kind,existing))) return existing;
        return cipher.encrypt(CanonicalJson.write(Map.of("type",kind,"model",model.getId().toString(),
                "project",PythonRuntimeClient.project(model.getProjectId()),"text",text)));
    }
    private String open(RuleModel model,String kind,String encrypted) {
        JSONObject envelope = JSON.parseObject(cipher.decrypt(encrypted));
        if (!Objects.equals(kind,envelope.getString("type")) || !Objects.equals(model.getId().toString(),envelope.getString("model"))
                || !Objects.equals(PythonRuntimeClient.project(model.getProjectId()),envelope.getString("project")))
            throw new IllegalArgumentException("Python 模型私有配置不属于此模型及项目");
        return envelope.getString("text");
    }
}
