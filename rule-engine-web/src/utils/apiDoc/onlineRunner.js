import { renderCodeEditor } from './editor'
import { projectEndpoints, runtimeOperations } from './runtimeContract'

export function renderOnlineRunner() {
  return `<aside id="online-runner" class="runner" aria-label="在线调用">
    <div class="runner-heading"><div><div class="runner-kicker">接口调试台</div><h2>在线调用</h2><p>凭据仅保留在当前页面内存</p></div><div class="runner-heading-actions"><span id="runner-connection-state" class="runner-connection-state">浏览器直连</span><button id="runner-close" class="button secondary" type="button">关闭</button></div></div>
    <div class="runner-config-grid">
      <label class="runner-base-url-field">服务地址 / Base URL<input id="runner-base-url" value="https://api.example.com" placeholder="https://api.example.com 或 https://gateway.example.com/risk" autocomplete="off" spellcheck="false"></label>
      <label>接口<select id="runner-endpoint"></select></label>
      <label>执行入口<select id="runner-entry"><option value="sync">同步执行</option><option value="open">OpenAPI 契约</option><option value="experiment" hidden>执行分流实验</option>${[...projectEndpoints, ...runtimeOperations].map(item => `<option value="${item.id}">${item.title}</option>`).join('')}</select></label>
      <label id="runner-identifier-field" hidden><span id="runner-identifier-label"></span><input id="runner-identifier" autocomplete="off" spellcheck="false"></label>
      <label>鉴权方式<select id="runner-auth"></select></label>
      <label>超时（毫秒）<input id="runner-timeout" type="number" min="1000" max="180000" value="30000"></label>
    </div>
    <div class="runner-connection-bar"><span class="runner-connection-dot" aria-hidden="true"></span><span id="runner-connection-help">浏览器会直接请求目标地址；目标服务需要允许当前文档来源的 CORS。</span><button id="runner-use-page-origin" class="button secondary" type="button" hidden>使用当前域名</button></div>
    <div class="runner-request-bar"><span class="method" id="runner-method">POST</span><code id="runner-path">/api/rule/sync/execute/</code></div>
    <div class="runner-actions"><button id="runner-copy-curl" class="button secondary" type="button">复制 cURL</button><button id="runner-send" class="button primary" type="button">发送请求</button><button id="runner-cancel" class="button secondary" type="button" disabled>取消请求</button></div>
    <details class="runner-auth-details"><summary>鉴权凭据 <span id="runner-auth-summary" class="muted"></span></summary><div id="runner-credentials"></div></details>
    <div class="runner-tabs tabs" data-tabs="runner-params">
      <button class="tab" type="button" data-tab-target="runner-header-panel" data-runner-tab="header">Header</button>
      <button class="tab active" type="button" data-tab-target="runner-body-panel" data-runner-tab="body">Body</button>
    </div>
    <div id="runner-header-panel" class="tab-panel">${renderCodeEditor({ id: 'runner-headers', mode: 'kv', rows: 6 })}</div>
    <div id="runner-body-panel" class="tab-panel active">
      <div class="body-type-tabs">
        <button type="button" data-body-type="none">none</button>
        <button type="button" data-body-type="form-data">form-data</button>
        <button class="active" type="button" data-body-type="json">JSON</button>
      </div>
      <div class="body-type-panel" data-body-panel="none"><div class="runner-empty">该请求不发送 Body</div></div>
      <div class="body-type-panel" data-body-panel="form-data">
        <div class="form-data-table-wrap"><table class="form-data-table"><thead><tr><th>启用</th><th>参数名</th><th>类型</th><th>值</th><th>说明</th><th></th></tr></thead><tbody id="runner-form-data-rows"></tbody></table></div>
        <button id="runner-form-data-add" class="button secondary" type="button">+ 新增参数</button>
      </div>
      <div class="body-type-panel active" data-body-panel="json">${renderCodeEditor({ id: 'runner-body', mode: 'json', value: '{}', rows: 10 })}</div>
    </div>
    <section class="runner-response">
      <details id="runner-mock" hidden>
        <summary>离线 Mock 示例</summary>
        <label>响应场景<select id="runner-mock-scenario"></select></label>
        <p class="muted">使用导出文档中的样例，不发送请求。</p>
        <div id="runner-mock-request"><strong>请求 Body</strong><pre><code></code></pre></div>
        <strong>响应 Body</strong><pre><code id="runner-mock-response"></code></pre>
      </details>
      <div class="runner-response-title"><h3>返回结果</h3><div class="runner-response-actions"><div id="runner-response-meta" class="response-meta"></div><button id="runner-copy-response" class="button secondary" type="button">复制响应</button></div></div>
      <div id="runner-status" class="runner-empty">填写鉴权与 Body 后，点击“发送请求”查看响应</div>
      <details open><summary>响应 Body</summary><p id="runner-preview-note" class="muted" hidden></p><pre><code id="runner-response-body">—</code></pre></details>
      <details><summary>响应 Header</summary><pre><code id="runner-response-headers">—</code></pre></details>
    </section>
  </aside>`
}

export function renderOnlineRunnerScript() {
  return `(function () {
  'use strict';
  var doc = window.__API_DOC__ || { rules: [], authentications: [] };
  var state = { endpointId: '', controller: null, timeoutMs: 30000, credentialValues: {}, bodyType: 'json', formRows: [], nextFormRowId: 1, abortReason: '' };
  var elements = {};

  function byId(id) { return document.getElementById(id); }
  function styleSelect(select) {
    if (!window.CSS?.supports('appearance: base-select')) return;
    var trigger = document.createElement('button');
    trigger.type = 'button';
    trigger.appendChild(document.createElement('selectedcontent'));
    select.prepend(trigger);
  }
  function text(value) { return value == null ? '' : String(value); }
  function normalizeBaseUrl(value) {
    var raw = text(value).trim();
    if (!raw) throw new Error('请输入服务地址');
    if (!/^[a-z][a-z\\d+.-]*:\\/\\//i.test(raw)) {
      raw = /^(localhost|127(?:\\.\\d{1,3}){3}|0\\.0\\.0\\.0)(?::\\d+)?(?:\\/|$)/i.test(raw) ? 'http://' + raw : 'https://' + raw;
    }
    var parsed = new URL(raw);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') throw new Error('服务地址只支持 HTTP 或 HTTPS');
    return parsed;
  }
  function endpointUrl(baseValue, path) {
    var base = normalizeBaseUrl(baseValue);
    var prefix = base.pathname.replace(/\\/+$/, '');
    base.pathname = (prefix + '/' + text(path).replace(/^\\/+/, '')).replace(/\\/{2,}/g, '/');
    base.search = '';
    base.hash = '';
    return base;
  }
  window.ApiDocServerUrl = function () {
    try {
      var base = normalizeBaseUrl(elements.baseUrl.value);
      if (base.hostname === 'api.example.com' || base.username || base.password) return '';
      return base.origin + base.pathname.replace(/\\/+$/, '');
    } catch { return ''; }
  };
  function renderMockExamples(path, method) {
    var operation = window.__OPEN_API__?.paths[path]?.[method.toLowerCase()];
    var picker = byId('runner-mock-scenario');
    var request = operation?.requestBody?.content['application/json'];
    var samples = [];
    picker.replaceChildren();
    styleSelect(picker);
    Object.entries(operation?.responses || {}).forEach(function (pair) {
      var media = pair[1].content?.['application/json'];
      if (!media) return;
      var examples = media.examples || { platform: { value: media.example } };
      Object.entries(examples).forEach(function (entry) {
        var example = entry[1];
        if (example.value === undefined) return;
        var title = example.value?.message && (!example.summary || entry[0] === 'platform' || entry[0] === 'contract')
          ? example.value.message : example.summary || pair[1].description;
        picker.add(new Option((pair[0] === 'default' ? '其他' : 'HTTP ' + pair[0]) + ' · ' + title, String(samples.length)));
        samples.push({
          request: request?.examples?.[entry[0]]?.value ?? request?.example ?? request?.examples?.platform?.value,
          response: example.value
        });
      });
    });
    byId('runner-mock').hidden = !samples.length;
    picker.onchange = function () {
      var sample = samples[picker.selectedIndex];
      if (!sample) return;
      var input = byId('runner-mock-request');
      input.hidden = sample.request === undefined;
      input.querySelector('code').textContent = JSON.stringify(sample.request, null, 2) || '';
      byId('runner-mock-response').textContent = JSON.stringify(sample.response, null, 2);
    };
    picker.onchange();
  }
  var services = ${JSON.stringify(projectEndpoints)};
  var business = doc.rules.concat(doc.experiments || []);
  var runnerAuths = doc.authentications.slice();
  if (runnerAuths.length && !runnerAuths.some(function (auth) { return auth.authType === 'BEARER_TOKEN'; })) {
    runnerAuths.push({ authName: '临时 Bearer Token', authType: 'BEARER_TOKEN', managedHeaderNames: ['authorization','content-type','accept'] });
  }
  var runtime = ${JSON.stringify(runtimeOperations.map(({ id, title, method, path, idName }) => ({ id, title, method: method.toUpperCase(), path, idName })))};
  var operations = services.concat(runtime);
  var endpoints = services.concat(business, runtime);
  var traceValue = '', callValue = '';
  function currentEndpoint() { return endpoints.find(function (item) { return text(item.id || item.ruleCode) === state.endpointId; }) || endpoints[0]; }
  function currentOperation() { return operations.find(function (item) { return item.id === elements.entry.value; }); }
  function currentAuth() {
    if (elements.entry.value === 'checkReadiness' || elements.auth.selectedIndex < 0) return null;
    var auth = runnerAuths[Number(elements.auth.value)];
    if (elements.entry.value === 'issueProjectToken' && auth?.authType === 'BEARER_TOKEN') return null;
    return auth || null;
  }
  function isOpenEntry(rule) { return Boolean(rule && rule.openApiEnabled && elements.entry.value === 'open'); }
  function endpointPath(rule) {
    var op = currentOperation();
    if (op) {
      if (!op.idName) return op.path;
      var id = byId('runner-identifier').value.trim();
      return id ? op.path.replace('{' + op.idName + '}', function () { return encodeURIComponent(id); }) : op.path;
    }
    if (!rule) return '/api/rule/sync/execute/';
    if (rule.experimentCode) return '/api/rule/runtime/experiment/execute/' + encodeURIComponent(rule.experimentCode);
    const prefix = isOpenEntry(rule) ? '/api/rule/openapi/' : '/api/rule/sync/execute/'
    return prefix + encodeURIComponent(rule.ruleCode)
  }
  function inputValue(name) { var input = byId('credential-' + name); return input ? input.value : ''; }
  function escapeMarkup(value) { return text(value).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;'); }
  function exampleValue(field) { return field && field.exampleValue !== undefined ? field.exampleValue : ''; }
  function formValue(value) { return value != null && typeof value === 'object' ? JSON.stringify(value) : text(value); }
  var orderKeys = new Map();
  function buildBody(rule) {
    if (!rule.experimentCode) return isOpenEntry(rule) ? rule.openApiExample : rule.exampleBody;
    if (!orderKeys.has(rule.id)) {
      var suffix = window.crypto?.randomUUID?.() || (Date.now().toString(36) + '-' + Math.random().toString(36).slice(2));
      orderKeys.set(rule.id, 'doc-' + suffix);
    }
    return Object.assign({}, rule.exampleBody, { requestKey: orderKeys.get(rule.id) });
  }
  function newFormRow(field) {
    return { id: state.nextFormRowId++, enabled: true, name: field ? field.path : '', type: 'TEXT', value: field ? formValue(exampleValue(field)) : '', description: field ? (field.label || field.description || '') : '', file: null };
  }
  function resetFormRows(rule) {
    var fields = isOpenEntry(rule) ? (rule.openApiRequestFields || []) : (rule.requestFields || []);
    state.formRows = (isOpenEntry(rule) ? [] : [newFormRow({ path: 'clientAppName', exampleValue: 'api-doc-example', label: '调用方应用名' })]).concat(fields.map(newFormRow));
    renderFormRows();
  }
  function renderFormRows() {
    elements.formRows.innerHTML = state.formRows.map(function (row) {
      var valueControl = row.type === 'FILE'
        ? '<input type="file" data-form-field="file" aria-label="' + escapeMarkup(row.name || '文件参数') + '">'
        : '<input value="' + escapeMarkup(typeof row.value === 'object' ? JSON.stringify(row.value) : row.value) + '" data-form-field="value" autocomplete="off">';
      return '<tr data-form-row="' + row.id + '"><td><input type="checkbox" data-form-field="enabled" ' + (row.enabled ? 'checked' : '') + ' aria-label="启用参数"></td><td><input value="' + escapeMarkup(row.name) + '" data-form-field="name" placeholder="参数名" autocomplete="off"></td><td><select data-form-field="type"><option value="TEXT"' + (row.type === 'TEXT' ? ' selected' : '') + '>Text</option><option value="FILE"' + (row.type === 'FILE' ? ' selected' : '') + '>File</option></select></td><td>' + valueControl + '</td><td><input value="' + escapeMarkup(row.description) + '" data-form-field="description" placeholder="说明" autocomplete="off"></td><td><button class="form-row-delete" type="button" data-form-row-delete="' + row.id + '" aria-label="删除参数">×</button></td></tr>';
    }).join('');
    elements.formRows.querySelectorAll('select').forEach(styleSelect);
  }
  function defaultEntry(rule) {
    return rule.path ? rule.id : rule.experimentCode ? 'experiment' : 'sync';
  }
  function renderEndpoint() {
    var rule = currentEndpoint();
    if (state.controller) {
      state.abortReason = '';
      state.controller.abort();
    }
    elements.responseMeta.textContent = '';
    elements.responseHeaders.textContent = '—';
    clearResponseBody();
    var experiment = Boolean(rule && rule.experimentCode);
    var sync = elements.entry.querySelector('[value="sync"]'), open = elements.entry.querySelector('[value="open"]');
    var exp = elements.entry.querySelector('[value="experiment"]');
    sync.disabled = !!rule.path || experiment;
    open.disabled = !rule || !rule.openApiEnabled;
    exp.hidden = exp.disabled = !experiment;
    services.forEach(function (service) {
      var option = elements.entry.querySelector('[value="' + service.id + '"]');
      option.hidden = option.disabled = service !== rule;
    });
    if (elements.entry.selectedOptions[0]?.disabled) elements.entry.value = defaultEntry(rule);
    var op = currentOperation();
    var health = op?.id === 'checkReadiness';
    var token = op?.id === 'issueProjectToken';
    var service = health || token;
    byId('runner-identifier-field').hidden = !op?.idName;
    if (op?.idName) {
      byId('runner-identifier-label').textContent = op.idName === 'callId' ? '外数调用号 callId' : '原订单根追踪号 traceId';
      byId('runner-identifier').value = op.idName === 'callId' ? callValue : traceValue;
    }
    byId('runner-method').textContent = op ? op.method : 'POST';
    byId('runner-method').classList.toggle('get', op?.method === 'GET');
    elements.path.textContent = endpointPath(rule);
    renderMockExamples(op?.path || elements.path.textContent, byId('runner-method').textContent);
    elements.entry.parentElement.hidden = !!rule.path;
    elements.auth.parentElement.hidden = health;
    elements.credentials.closest('details').hidden = health;
    Array.from(elements.auth.options).forEach(function (option) {
      option.hidden = option.disabled = token && runnerAuths[Number(option.value)]?.authType === 'BEARER_TOKEN';
    });
    if (!elements.auth.selectedOptions.length || elements.auth.selectedOptions[0].disabled) {
      elements.auth.selectedIndex = Array.from(elements.auth.options).findIndex(function (option) { return !option.disabled; });
    }
    if (health) elements.credentials.replaceChildren();
    else renderCredentials();
    elements.send.disabled = Boolean(state.controller) || (token && !currentAuth());
    elements.copyCurl.disabled = token && !currentAuth();
    var prompt = health ? '无需项目凭据或请求体，点击发送请求检查服务状态' :
      token ? (currentAuth() ? '填写项目基础凭据后发送请求，换取临时令牌' : '项目未配置可换取令牌的基础凭据') :
      op ? '填写调用标识与鉴权凭据后发送请求' : '填写鉴权与 Body 后，点击“发送请求”查看响应';
    showState(prompt);
    connectionHelp(health ? '请使用内网服务地址。健康检查不会发送项目凭据。' :
      location.protocol === 'file:' ? '本地联调可使用开发服务器地址。其他部署需允许当前文档来源。' :
      '浏览器会直接请求目标地址，目标服务需要允许当前文档来源的 CORS。');
    document.querySelectorAll('.runner-tabs, .runner > .tab-panel').forEach(function (element) { element.hidden = service; });
    var bodyTab = document.querySelector('[data-runner-tab="body"]');
    bodyTab.hidden = op?.method === 'GET';
    if (!service) (bodyTab.hidden ? document.querySelector('[data-runner-tab="header"]') : bodyTab).click();
    var managed = currentAuth()?.managedHeaderNames || [];
    var headers = isOpenEntry(rule) ? rule.openApiHeaderFields.filter(function (header) { return !managed.includes(header.name.toLowerCase()); }) : [];
    window.ApiDocEditors.set('runner-headers', headers.map(function (h) { return h.name + '=' + h.example; }).join('\\n'), true);
    var example = op?.id === 'resumeExecution'
      ? window.__OPEN_API__.paths[op.path].post.requestBody.content['application/json'].example
      : op ? undefined : buildBody(rule);
    window.ApiDocEditors.set('runner-body', example === undefined ? '' : JSON.stringify(example, null, 2), true);
    var canSendForm = !op && !experiment && !isOpenEntry(rule);
    document.querySelector('[data-body-type="form-data"]').disabled = !canSendForm;
    document.querySelector('[data-body-type="json"]').disabled = service || op?.method === 'GET';
    setBodyType(op ? 'none' : 'json');
    if (!op) resetFormRows(rule);
  }
  function credentialField(name, label, secret) {
    return '<label for="credential-' + name + '">' + label + '</label><input id="credential-' + name + '" ' + (secret ? 'type="password" ' : '') + 'autocomplete="off" value="' + escapeMarkup(state.credentialValues[name] || '') + '">';
  }
  function rememberCredentialFields() {
    elements.credentials.querySelectorAll('input').forEach(function (input) {
      input.addEventListener('input', function () { state.credentialValues[input.id.replace('credential-', '')] = input.value; });
    });
  }
  function renderCredentials() {
    var auth = currentAuth();
    elements.authSummary.textContent = auth ? '· ' + (auth.authName || auth.authType) : '· 未配置';
    if (!auth) { elements.credentials.innerHTML = '<div class="notice">该文档没有可用鉴权配置，请联系平台管理员。</div>'; return; }
    if (auth.authType === 'LEGACY_TOKEN') elements.credentials.innerHTML = credentialField('projectToken', '项目兼容令牌', true);
    else if (auth.authType === 'BASIC') elements.credentials.innerHTML = credentialField('username', '账号', false) + credentialField('password', '密码', true);
    else if (auth.authType === 'API_KEY') elements.credentials.innerHTML = credentialField('apiKey', 'API Key（' + escapeMarkup(auth.parameterName || 'X-Rule-Api-Key') + '）', true);
    else if (auth.authType === 'HMAC_SHA256') elements.credentials.innerHTML = credentialField('accessKey', 'Access Key', false) + credentialField('hmacSecret', 'HMAC Secret', true);
    else elements.credentials.innerHTML = credentialField('accessToken', 'Bearer Token', true);
    rememberCredentialFields();
  }
  function parseRows(value) {
    return text(value).split(/\\r?\\n/).map(function (line) {
      var separator = line.indexOf('=');
      return separator < 0 ? null : { name: line.slice(0, separator).trim(), value: line.slice(separator + 1).trim() };
    }).filter(function (row) { return row && row.name; });
  }
  function shellQuote(value) { return "'" + text(value).split("'").join(String.fromCharCode(39, 34, 39, 34, 39)) + "'"; }
  async function copyText(value) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      try {
        await navigator.clipboard.writeText(value);
        return;
      } catch (error) {
        // file:// 页面或浏览器权限策略可能拒绝 Clipboard API，继续尝试兼容方案。
      }
    }
    var textarea = document.createElement('textarea');
    textarea.value = value;
    textarea.setAttribute('readonly', '');
    textarea.style.position = 'fixed';
    textarea.style.opacity = '0';
    document.body.appendChild(textarea);
    textarea.select();
    var copied = document.execCommand('copy');
    document.body.removeChild(textarea);
    if (!copied) throw new Error('当前浏览器不允许访问剪贴板，请手动复制');
  }
  function curlCommand(request) {
    var command = 'curl -X ' + request.method + ' ' + shellQuote(request.url.toString());
    request.headers.forEach(function (value, name) { command += ' \\\n  -H ' + shellQuote(name + ': ' + value); });
    if (state.bodyType === 'form-data') {
      state.formRows.forEach(function (row) {
        if (!row.enabled || !row.name) return;
        var value = row.type === 'FILE' ? '@' + (row.file ? row.file.name : 'path/to/file') : text(row.value);
        command += ' \\\n  -F ' + shellQuote(row.name + '=' + value);
      });
    } else if (state.bodyType !== 'none') {
      command += ' \\\n  --data-binary ' + shellQuote(request.prepared.body);
    }
    return command;
  }
  function connectionHelp(message, error) {
    elements.connectionHelp.textContent = message;
    elements.connectionHelp.parentElement.classList.toggle('is-error', Boolean(error));
  }
  function networkFailureMessage(error) {
    var detail = error && error.message ? ': ' + error.message : '';
    var advice = location.protocol === 'file:'
      ? ' 当前文档通过 file:// 打开，目标服务需要允许 Origin: null；也可以复制 cURL 到目标网络执行。'
      : ' 请检查目标地址、防火墙、TLS 证书和 CORS；也可以复制 cURL 到目标网络执行。';
    return '网络请求失败' + detail + '。' + advice;
  }
  function validateFormFiles() {
    var totalSize = state.formRows.reduce(function (size, row) {
      return size + (row.enabled && row.type === 'FILE' && row.file ? row.file.size : 0);
    }, 0);
    if (totalSize > 4 * 1024 * 1024) throw new Error('form-data 文件总大小不能超过 4 MB');
  }
  function buildFormData() {
    validateFormFiles();
    var formData = new FormData();
    state.formRows.forEach(function (row) {
      if (!row.enabled || !row.name) return;
      if (row.type === 'FILE') { if (row.file) formData.append(row.name, row.file, row.file.name); }
      else formData.append(row.name, text(row.value));
    });
    return formData;
  }
  function bytesToHex(value) { return Array.from(new Uint8Array(value)).map(function (item) { return item.toString(16).padStart(2, '0'); }).join(''); }
  async function applyAuthentication(auth, url, headers, method, signingBody) {
    if (!auth) return;
    if (auth.authType === 'LEGACY_TOKEN') headers.set('X-Rule-Token', inputValue('projectToken'));
    else if (auth.authType === 'BASIC') headers.set('Authorization', 'Basic ' + btoa(unescape(encodeURIComponent(inputValue('username') + ':' + inputValue('password')))));
    else if (auth.authType === 'API_KEY') {
      var keyName = auth.parameterName || 'X-Rule-Api-Key';
      if (auth.placement === 'QUERY') url.searchParams.set(keyName, inputValue('apiKey'));
      else headers.set(keyName, inputValue('apiKey'));
    } else if (auth.authType === 'HMAC_SHA256') {
      if (!window.crypto || !window.crypto.subtle) throw new Error('当前浏览器环境不支持安全的 HMAC 计算');
      var encoder = new TextEncoder();
      var timestamp = String(Math.floor(Date.now() / 1000));
      var nonceBytes = new Uint8Array(16);
      window.crypto.getRandomValues(nonceBytes);
      var nonce = bytesToHex(nonceBytes);
      var bodyBytes = typeof signingBody === 'string' ? encoder.encode(signingBody) : signingBody;
      var bodyHash = bytesToHex(await window.crypto.subtle.digest('SHA-256', bodyBytes));
      var rawQuery = url.search.length > 1 ? url.search.slice(1) : '';
      var canonical = method + '\\n' + url.pathname + '\\n' + rawQuery + '\\n' + bodyHash + '\\n' + timestamp + '\\n' + nonce;
      var key = await window.crypto.subtle.importKey('raw', encoder.encode(inputValue('hmacSecret')), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
      var signature = bytesToHex(await window.crypto.subtle.sign('HMAC', key, encoder.encode(canonical)));
      headers.set('X-Rule-Access-Key', inputValue('accessKey'));
      headers.set('X-Rule-Timestamp', timestamp);
      headers.set('X-Rule-Nonce', nonce);
      headers.set('X-Rule-Signature', signature);
    } else headers.set('Authorization', 'Bearer ' + inputValue('accessToken'));
  }
  async function prepareBody(headers, auth, url) {
    if (state.bodyType === 'none') return { body: undefined, signingBody: new Uint8Array(0) };
    if (state.bodyType === 'form-data') {
      headers.delete('Content-Type');
      var formData = buildFormData();
      if (auth && auth.authType === 'HMAC_SHA256') {
        var preparedRequest = new Request(url.toString(), { method: 'POST', body: formData });
        var buffer = await preparedRequest.arrayBuffer();
        headers.set('Content-Type', preparedRequest.headers.get('Content-Type'));
        return { body: buffer, signingBody: new Uint8Array(buffer) };
      }
      return { body: formData, signingBody: new Uint8Array(0) };
    }
    if (window.ApiDocEditors.validate('runner-body')) throw new Error('请求 Body 不是有效 JSON');
    var jsonBody = window.ApiDocEditors.get('runner-body');
    headers.set('Content-Type', 'application/json');
    return { body: jsonBody, signingBody: jsonBody };
  }
  async function prepareRequest() {
    var rule = currentEndpoint();
    var op = currentOperation();
    if (!op && !rule) throw new Error('当前没有可调用的接口');
    if (op?.idName && !byId('runner-identifier').value.trim()) throw new Error('请填写 ' + op.idName);
    var url = endpointUrl(elements.baseUrl.value, endpointPath(rule));
    var auth = currentAuth();
    if (op && !op.idName) {
      var serviceHeaders = new Headers();
      var empty = { body: undefined, signingBody: new Uint8Array(0) };
      if (op.id === 'issueProjectToken') {
        if (!auth) throw new Error('请选择项目基础凭据');
        await applyAuthentication(auth, url, serviceHeaders, op.method, empty.signingBody);
      }
      return { method: op.method, operation: op, rule: rule, url: url, headers: serviceHeaders, auth: auth, prepared: empty };
    }
    var headerError = window.ApiDocEditors.validate('runner-headers');
    if (headerError) throw new Error(headerError);
    var headers = new Headers();
    parseRows(window.ApiDocEditors.get('runner-headers')).forEach(function (row) { headers.set(row.name, row.value); });
    var prepared = await prepareBody(headers, auth, url);
    var method = op ? op.method : 'POST';
    await applyAuthentication(auth, url, headers, method, prepared.signingBody);
    return { method: method, operation: op, rule: rule, url: url, headers: headers, auth: auth, prepared: prepared };
  }
  function showState(message, kind) { elements.status.className = kind ? 'status ' + kind : 'runner-empty'; elements.status.textContent = message; }
  async function copyCurl() {
    try {
      var request = await prepareRequest();
      if (request.auth && request.auth.authType === 'HMAC_SHA256' && state.bodyType === 'form-data') throw new Error('HMAC-SHA256 的 form-data 依赖 multipart 边界，无法直接复用浏览器签名，请使用 Shell 示例');
      await copyText(curlCommand(request));
      connectionHelp('cURL 已复制，可在能访问目标服务的终端或网关环境执行。');
      showState('cURL 已复制', 'success');
    } catch (error) { showState(error.message || '复制 cURL 失败', 'danger'); }
  }
  function clearResponseBody() {
    state.responseText = '';
    elements.responseBody.textContent = '—';
    byId('runner-preview-note').hidden = true;
  }
  function displayResponse(raw, envelope) {
    // 大型追踪报文只挂载有限的纯文本。全量高亮会创建数十万个 span，清空时也会阻塞下一次发送。
    var limit = 32768;
    var formatted = raw;
    if (raw.length <= limit && envelope !== undefined) formatted = JSON.stringify(envelope, null, 2);
    var large = formatted.length > limit;
    state.responseText = large ? raw : formatted;
    var note = byId('runner-preview-note');
    note.hidden = !large;
    if (large) {
      note.textContent = '大报文仅预览前 ' + Math.min(raw.length, limit) + ' 个字符。点击「复制响应」获取完整原文。';
      elements.responseBody.textContent = raw.slice(0, limit);
    } else if (envelope !== undefined) {
      elements.responseBody.innerHTML = window.ApiDocEditors.highlightJson(formatted);
    } else elements.responseBody.textContent = raw || '（空响应）';
  }
  async function copyResponse() {
    var body = state.responseText;
    if (!body || body === '—') { showState('暂无可复制的响应', 'warning'); return; }
    try {
      await copyText(body);
      showState('响应已复制', 'success');
    } catch (error) { showState(error.message || '复制响应失败', 'danger'); }
  }
  async function sendRequest() {
    if (state.controller) return;
    var controller = new AbortController();
    state.controller = controller;
    state.abortReason = '';
    state.timeoutMs = Math.min(180000, Math.max(1000, Number(elements.timeout.value) || 30000));
    var started = performance.now();
    var timer = setTimeout(function () { state.abortReason = 'timeout'; controller.abort(); }, state.timeoutMs);
    var sending = false;
    elements.send.disabled = true;
    elements.cancel.disabled = false;
    elements.responseMeta.textContent = '';
    elements.responseHeaders.textContent = '—';
    clearResponseBody();
    showState('正在准备请求…', 'warning');
    try {
      var request = await prepareRequest();
      if (controller.signal.aborted) throw new DOMException('Request aborted', 'AbortError');
      var requestOptions = { method: request.method, headers: request.headers, mode: 'cors', credentials: 'omit', signal: controller.signal };
      if (request.prepared.body !== undefined) requestOptions.body = request.prepared.body;
      if (!request.operation && currentEndpoint() === request.rule) traceValue = '';
      sending = true;
      showState('请求发送中…', 'warning');
      connectionHelp('正在请求 ' + request.url.origin + '，请保持当前页面打开。');
      var response = await fetch(request.url.toString(), requestOptions);
      var responseText = await response.text();
      if (controller.signal.aborted) throw new DOMException('Request aborted', 'AbortError');
      var envelope;
      try { envelope = JSON.parse(responseText); } catch { /* 非 JSON 响应按纯文本预览。 */ }
      var data = envelope && envelope.data;
      var trace = (data && (data.experimentTraceId || data.traceId)) || (envelope && envelope.traceId) || response.headers.get('X-Trace-Id');
      if (trace && !request.operation && currentEndpoint() === request.rule) traceValue = text(trace);
      var headerLines = [];
      response.headers.forEach(function (value, name) { headerLines.push(name + ': ' + value); });
      elements.responseHeaders.textContent = headerLines.join('\\n') || '—';
      displayResponse(responseText, envelope);
      var duration = Math.round(performance.now() - started);
      elements.responseMeta.innerHTML = '<span class="badge">HTTP ' + response.status + '</span><span class="badge">' + duration + ' ms</span>';
      if (request.operation?.id === 'checkReadiness') {
        var ready = response.status === 200 && envelope?.status === 'UP';
        var message = ready ? '服务已就绪' : envelope?.status ? '服务未就绪' : '未收到健康检查结果，请核对内网地址';
        showState(message, ready ? 'success' : 'danger');
        connectionHelp(message, !ready);
      } else if (response.status === 202) {
        showState('已受理，结果尚未就绪', 'warning');
        connectionHelp('请切换到查询执行状态，使用原订单根追踪号。');
      } else if (response.status === 409 || response.status === 504) {
        showState('请核对原订单状态', 'warning');
        connectionHelp('请结合 detail 与原订单状态处理执行中、冲突或超时。');
      } else {
        var ok = response.ok && (!envelope || envelope.success !== false);
        showState(ok ? '请求完成' : '服务端返回错误', ok ? 'success' : 'danger');
        connectionHelp(ok ? '请求已完成，响应内容保留在当前页面。' : '请根据 HTTP 状态和响应内容排查。', !ok);
      }
    } catch (error) {
      if (controller.signal.aborted) {
        if (!state.abortReason) return;
        var abortMessage = state.abortReason === 'timeout' ? '请求超时' : '请求已取消';
        showState(abortMessage, 'danger');
        connectionHelp(currentOperation() && !currentOperation().idName ? abortMessage : abortMessage + '。服务端可能仍在执行，请先查询原订单状态。');
      }
      else if (!sending) showState(error.message || '请求参数不正确', 'danger');
      else { showState(networkFailureMessage(error), 'danger'); connectionHelp(networkFailureMessage(error), true); }
    } finally {
      clearTimeout(timer);
      state.controller = null;
      elements.send.disabled = elements.entry.value === 'issueProjectToken' && !currentAuth();
      elements.cancel.disabled = true;
    }
  }
  function setBodyType(type) {
    state.bodyType = type;
    document.querySelectorAll('[data-body-type]').forEach(function (button) { button.classList.toggle('active', button.getAttribute('data-body-type') === type); });
    document.querySelectorAll('[data-body-panel]').forEach(function (panel) { panel.classList.toggle('active', panel.getAttribute('data-body-panel') === type); });
  }
  var opener;
  function setRunnerOpen(open) {
    document.body.classList.toggle('runner-collapsed', !open);
    document.body.classList.toggle('runner-expanded', open);
    byId('online-runner').classList.toggle('open', open);
    if (open) {
      byId('online-runner').scrollTop = 0;
      byId('runner-close').focus({ preventScroll: true });
    } else {
      var target = opener?.getClientRects().length ? opener : document.querySelector('.endpoint-panel.active [data-debug-entry], .nav-link.active');
      target?.focus({ preventScroll: true });
    }
  }
  function openFor(button) {
    opener = button;
    var value = button.closest('[data-endpoint-value]')?.dataset.endpointValue;
    if (value && elements.endpoint.value !== value) {
      elements.endpoint.value = value;
      elements.endpoint.dispatchEvent(new Event('change'));
    }
    var entry = button.dataset.debugEntry;
    if (elements.entry.value !== entry) {
      elements.entry.value = entry;
      renderEndpoint();
    }
    if (entry === 'issueProjectToken') elements.credentials.closest('details').open = true;
    if (!currentOperation()) document.querySelector('[data-runner-tab="body"]').click();
    setRunnerOpen(true);
  }
  function initialize() {
    elements = { baseUrl: byId('runner-base-url'), endpoint: byId('runner-endpoint'), auth: byId('runner-auth'), entry: byId('runner-entry'), authSummary: byId('runner-auth-summary'), credentials: byId('runner-credentials'), path: byId('runner-path'), timeout: byId('runner-timeout'), send: byId('runner-send'), cancel: byId('runner-cancel'), copyCurl: byId('runner-copy-curl'), copyResponse: byId('runner-copy-response'), usePageOrigin: byId('runner-use-page-origin'), connectionState: byId('runner-connection-state'), connectionHelp: byId('runner-connection-help'), formRows: byId('runner-form-data-rows'), formAdd: byId('runner-form-data-add'), status: byId('runner-status'), responseMeta: byId('runner-response-meta'), responseHeaders: byId('runner-response-headers'), responseBody: byId('runner-response-body') };
    elements.endpoint.innerHTML = endpoints.map(function (rule) {
      var title = rule.title || (rule.experimentName || rule.ruleName || rule.ruleCode) + ' · ' + (rule.experimentCode || rule.ruleCode);
      return '<option value="' + escapeMarkup(rule.id || rule.ruleCode) + '">' + escapeMarkup(title) + '</option>';
    }).join('');
    elements.auth.innerHTML = runnerAuths.length ? runnerAuths.map(function (auth, index) { return '<option value="' + index + '">' + escapeMarkup(auth.authName || auth.authType) + '</option>'; }).join('') : '<option value="-1">未配置鉴权</option>';
    [elements.endpoint, elements.entry, elements.auth].forEach(styleSelect);
    var first = business[0] || services[0];
    elements.endpoint.value = first.id || first.ruleCode;
    state.endpointId = elements.endpoint.value;
    elements.entry.value = defaultEntry(first);
    renderEndpoint();
    var canUsePageOrigin = location.protocol === 'http:' || location.protocol === 'https:';
    elements.usePageOrigin.hidden = !canUsePageOrigin && location.protocol !== 'file:';
    if (location.protocol === 'file:') elements.usePageOrigin.textContent = '本地联调';
    elements.endpoint.addEventListener('change', function () {
      state.endpointId = elements.endpoint.value;
      elements.entry.value = defaultEntry(currentEndpoint());
      if (!currentOperation()?.idName) { traceValue = ''; callValue = ''; }
      renderEndpoint();
    });
    byId('runner-identifier').addEventListener('input', function () {
      if (currentOperation()?.idName === 'callId') callValue = this.value; else traceValue = this.value;
      elements.path.textContent = endpointPath(currentEndpoint());
    });
    elements.auth.addEventListener('change', renderCredentials);
    elements.entry.addEventListener('change', function () {
      if (currentOperation()?.idName && elements.endpoint.value !== elements.entry.value) {
        elements.endpoint.value = elements.entry.value;
        elements.endpoint.dispatchEvent(new Event('change', { bubbles: true }));
      } else renderEndpoint();
    });
    elements.send.addEventListener('click', sendRequest);
    elements.copyCurl.addEventListener('click', copyCurl);
    elements.copyResponse.addEventListener('click', copyResponse);
    document.querySelectorAll('.content pre > code').forEach(function (code) {
      var pre = code.parentElement;
      var container = document.createElement('div');
      container.className = 'sample-code';
      var copy = document.createElement('button');
      copy.type = 'button';
      copy.className = 'sample-copy';
      copy.textContent = '复制代码';
      copy.setAttribute('aria-live', 'polite');
      pre.replaceWith(container);
      container.append(copy, pre);
      var timer;
      copy.addEventListener('click', async function () {
        try { await copyText(code.textContent); copy.textContent = '已复制'; }
        catch { copy.textContent = '请手动复制'; }
        clearTimeout(timer);
        timer = setTimeout(function () { copy.textContent = '复制代码'; }, 1800);
      });
    });
    elements.usePageOrigin.addEventListener('click', function () {
      elements.baseUrl.value = canUsePageOrigin ? location.origin : 'http://localhost:9090';
      connectionHelp(canUsePageOrigin ? '已填入当前页面域名，如有网关前缀请补充路径。' : '已填入本地开发地址。请确认前端已启动并核对端口。');
    });
    elements.cancel.addEventListener('click', function () { if (state.controller) { state.abortReason = 'manual'; state.controller.abort(); } });
    elements.formAdd.addEventListener('click', function () { state.formRows.push(newFormRow()); renderFormRows(); });
    elements.formRows.addEventListener('input', function (event) {
      var rowElement = event.target.closest('[data-form-row]');
      if (!rowElement) return;
      var row = state.formRows.find(function (item) { return item.id === Number(rowElement.getAttribute('data-form-row')); });
      var field = event.target.getAttribute('data-form-field');
      if (!row || !field) return;
      if (field === 'enabled') row.enabled = event.target.checked;
      else if (field === 'file') row.file = event.target.files && event.target.files[0] ? event.target.files[0] : null;
      else row[field] = event.target.value;
    });
    elements.formRows.addEventListener('change', function (event) {
      if (event.target.getAttribute('data-form-field') !== 'type') return;
      var rowElement = event.target.closest('[data-form-row]');
      var row = state.formRows.find(function (item) { return item.id === Number(rowElement.getAttribute('data-form-row')); });
      if (row) { row.type = event.target.value; row.file = null; renderFormRows(); }
    });
    elements.formRows.addEventListener('click', function (event) {
      var button = event.target.closest('[data-form-row-delete]');
      if (!button) return;
      state.formRows = state.formRows.filter(function (row) { return row.id !== Number(button.getAttribute('data-form-row-delete')); });
      renderFormRows();
    });
    document.querySelectorAll('[data-body-type]').forEach(function (button) { button.addEventListener('click', function () { setBodyType(button.getAttribute('data-body-type')); }); });
    document.querySelectorAll('[data-debug-entry]').forEach(function (button) {
      button.addEventListener('click', function () { openFor(button); });
    });
    byId('runner-close').addEventListener('click', function () { setRunnerOpen(false); });
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', initialize); else initialize();
}());`
}
