import scrollbarStyles from '../../styles/scrollbars.scss?inline'

export const apiDocStyles = `
${scrollbarStyles}
:root{--doc-code-font:ui-monospace,SFMono-Regular,Consolas,"Liberation Mono",monospace,var(--tianshu-font-family);--brand:#2639e9;--brand-strong:#1729c7;--brand-soft:#eef2ff;--bg:#f6f8fb;--surface:#fff;--surface-soft:#f9fafb;--text:#172033;--muted:#667085;--border:#dfe5ef;--danger:#b42318;--danger-soft:#fef3f2;--success:#067647;--success-soft:#ecfdf3;--warning:#b54708;--warning-soft:#fffaeb;--code:#111827;--runner:#11131b;--runner-border:#252938;--nav-width:min(256px,20vw);--runner-width:min(440px,40vw);--resize-width:8px;--s1:4px;--s2:8px;--s3:12px;--s4:16px;--s5:24px;--s6:32px;--shadow:0 2px 8px rgba(17,24,39,.025)}
*{box-sizing:border-box;border-radius:0}input[type="search"]{appearance:none}input::file-selector-button{border-radius:0}html{scroll-behavior:smooth}body{margin:0;background:var(--bg);color:var(--text);font:14px/1.65 var(--tianshu-font-family);font-variation-settings:var(--tianshu-font-variation)}.app{display:grid;grid-template-columns:var(--nav-width) var(--resize-width) minmax(620px,1fr) var(--resize-width) var(--runner-width);min-height:100vh}.nav{position:sticky;top:0;height:100vh;overflow:auto;background:var(--surface);padding:var(--s5) var(--s4)}.brand{display:flex;align-items:center;gap:var(--s3);padding:0 var(--s2) var(--s5)}.brand svg{width:132px;max-height:42px}.project-title{font-weight:700;font-size:16px}.project-code,.muted{color:var(--muted)}.nav-group{margin-top:var(--s4)}.nav-title{padding:var(--s2);color:var(--muted);font-size:12px;font-weight:700;text-transform:uppercase}.resize-handle{position:sticky;top:0;z-index:20;height:100vh;border-left:1px solid var(--border);border-right:1px solid transparent;background:transparent;cursor:col-resize;touch-action:none}.resize-handle:hover,.is-resizing .resize-handle{border-color:var(--brand-text,var(--brand));background:var(--brand-soft)}.is-resizing{cursor:col-resize;user-select:none}.content{min-width:0;padding:var(--s5) var(--s6)}.panel{scroll-margin-top:var(--s5);margin-bottom:var(--s5);padding:var(--s5);background:var(--surface);border:1px solid var(--border);box-shadow:var(--shadow)}.panel h1,.panel h2,.panel h3{margin:0 0 var(--s3);line-height:1.3}.panel h1{font-size:26px}.panel h2{font-size:20px}.panel h3{font-size:16px}.lead{margin:0 0 var(--s4);color:var(--muted)}.notice{margin:var(--s4) 0;padding:var(--s3) var(--s4);border:1px solid var(--border);background:var(--warning-soft);color:var(--warning)}.overview-actions{display:flex;align-items:center;gap:var(--s3);flex-wrap:wrap;margin-top:var(--s4)}.overview-actions .button{padding:8px var(--s4)}.endpoint-panel{display:none}.endpoint-panel.active{display:block}.endpoint-head{display:flex;align-items:center;gap:var(--s3);flex-wrap:wrap}.method{display:inline-flex;padding:2px var(--s2);background:var(--success-soft);color:var(--success);font-weight:800}.path{font:600 14px/1.5 var(--doc-code-font)}.badge{display:inline-flex;padding:2px var(--s2);background:var(--surface-soft);color:var(--muted);font-size:12px}.tabs{display:flex;gap:var(--s1);overflow:auto;margin:var(--s4) 0 var(--s3);border-bottom:1px solid var(--border)}.tab{appearance:none;border:0;border-bottom:2px solid transparent;background:transparent;padding:var(--s2) var(--s3);color:var(--muted);cursor:pointer;white-space:nowrap}.tab.active{border-color:var(--brand-text,var(--brand));color:var(--brand-text,var(--brand));font-weight:700}.tab-panel{display:none}.tab-panel.active{display:block}table{width:100%;border-collapse:collapse}th,td{padding:var(--s2);text-align:left;vertical-align:middle}th{white-space:nowrap;font-size:12px}td{font-size:13px}code,pre{font-family:var(--doc-code-font)}code{word-break:break-word}pre{overflow:auto;margin:var(--s3) 0;padding:var(--s4);background:var(--code);color:var(--text);line-height:1.55}.empty{padding:var(--s6);border:1px dashed var(--border);color:var(--muted);text-align:center}.status{display:inline-flex;align-items:center;gap:var(--s1);padding:2px var(--s2);font-size:12px}.status.success{background:var(--success-soft);color:var(--success)}.status.danger{background:var(--danger-soft);color:var(--danger)}.status.warning{background:var(--warning-soft);color:var(--warning)}.runner{position:sticky;top:0;height:100vh;overflow:auto;background:var(--runner);color:var(--text);padding:0}.runner h2,.runner h3{margin-top:0}.runner label{display:block;margin:var(--s3) 0 var(--s1);color:var(--muted);font-size:12px}.runner input,.runner select,.runner textarea{width:100%;border:1px solid var(--border);background:var(--surface);color:var(--text);padding:10px var(--s3);font:inherit}.runner textarea{min-height:180px;resize:vertical;font-family:var(--doc-code-font)}.runner-row{display:grid;grid-template-columns:1fr auto;gap:var(--s2)}.runner-actions{display:flex;gap:var(--s2);margin:var(--s4) 0}.button{appearance:none;border:1px solid transparent;padding:10px var(--s4);font-weight:700;cursor:pointer}.button.primary{background:#7564e8;color:#fff}.button.secondary{border-color:var(--border);background:var(--surface);color:var(--text)}.button:disabled{cursor:not-allowed;opacity:.5}.response-meta{display:flex;gap:var(--s2);flex-wrap:wrap;margin:var(--s3) 0}.runner-response pre{max-height:360px}.runner-toggle{display:none;flex:none;margin-left:auto;padding:5px 14px;font-size:13px;line-height:20px}.sr-only{position:absolute;width:1px;height:1px;padding:0;margin:-1px;overflow:hidden;clip:rect(0,0,0,0);white-space:nowrap;border:0}
.runner-heading{display:flex;align-items:flex-start;justify-content:space-between;gap:var(--s3);padding:var(--s4) var(--s4) var(--s2)}.runner-heading h2{margin:0}.runner-heading p{margin:var(--s1) 0 0;color:var(--muted);font-size:12px}.runner-config-grid{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:var(--s2);padding:0 var(--s4) var(--s3)}.runner-config-grid label{margin:0}.runner-config-grid label:first-child{grid-column:1/-1}.runner-request-bar{display:grid;grid-template-columns:auto minmax(0,1fr);align-items:center;gap:var(--s2);padding:var(--s3) var(--s4);border-top:1px solid var(--runner-border);border-bottom:1px solid var(--runner-border);background:var(--surface-soft)}.runner-request-bar code{color:var(--text);overflow-wrap:anywhere}.runner-request-bar .button{padding:8px 10px}.runner-auth-details{margin:var(--s3) var(--s4);border:1px solid var(--runner-border);background:var(--surface-soft)}.runner-auth-details summary{padding:10px var(--s3);cursor:pointer}.runner-auth-details #runner-credentials{padding:0 var(--s3) var(--s3)}.runner-tabs{margin:0 var(--s4)}.runner>.tab-panel{margin:0 var(--s4)}.body-type-tabs{display:flex;gap:var(--s2);padding:var(--s2) 0;border-bottom:1px solid var(--runner-border)}.body-type-tabs button{border:0;background:transparent;color:var(--muted);padding:6px 10px;cursor:pointer}.body-type-tabs button.active{background:var(--brand-soft);color:var(--brand-text,var(--brand))}.body-type-panel{display:none}.body-type-panel.active{display:block}.runner-empty{margin:var(--s3) 0;padding:var(--s5) var(--s3);border:1px dashed var(--border);color:var(--muted);text-align:center}.form-data-table-wrap{overflow:auto;margin:var(--s3) 0}.form-data-table{min-width:760px;border:1px solid var(--runner-border)}.form-data-table th,.form-data-table td{padding:var(--s2);border-color:var(--runner-border);background:var(--surface-soft)}.form-data-table input,.form-data-table select{min-width:96px;padding:7px 8px}.form-data-table input[type="checkbox"]{min-width:0;width:16px}.form-row-delete{border:0;background:transparent;color:var(--danger);font-size:18px;cursor:pointer}.runner-response{margin-top:var(--s4);padding:var(--s4);border-top:1px solid var(--runner-border);background:var(--surface)}.runner-response-title{display:flex;align-items:center;justify-content:space-between;gap:var(--s2)}.runner-response-title h3{margin:0}.runner-response details{margin-top:var(--s3)}.runner-response summary{color:var(--muted);cursor:pointer}.code-editor{margin:var(--s3) 0}.code-editor-toolbar{display:flex;align-items:center;gap:var(--s2);min-height:40px;padding:0 var(--s3);border:1px solid var(--border);border-bottom:0;background:var(--surface-soft)}.code-editor-language{margin-right:auto;color:var(--muted);font:600 11px/1 var(--doc-code-font)}.code-editor-action{border:0;background:transparent;color:var(--muted);font:inherit;cursor:pointer}.code-editor-action:hover{color:var(--brand-text,var(--brand))}.code-editor-frame{display:grid;grid-template-columns:44px minmax(0,1fr);height:calc(var(--editor-rows) * 22px + 24px);min-height:132px;max-height:440px;border:1px solid var(--border);background:var(--code);overflow:hidden}.code-editor-lines{height:100%;margin:0;padding:12px 10px;background:var(--surface-soft);border-right:1px solid var(--border);color:var(--muted);text-align:right;overflow:hidden;user-select:none;white-space:pre;font:13px/22px var(--doc-code-font)}.code-editor-content{position:relative;min-width:0;height:100%;overflow:hidden}.code-editor-highlight,.code-editor-input{position:absolute;inset:0;width:100%;height:100%;margin:0;padding:12px;border:0;white-space:pre;overflow:auto;font:13px/22px var(--doc-code-font);tab-size:2}.code-editor-highlight{pointer-events:none;background:var(--code);color:var(--text)}.code-editor-highlight code{word-break:normal}.code-editor-input{z-index:1;min-height:0;resize:none;background:transparent!important;color:transparent!important;-webkit-text-fill-color:transparent;caret-color:var(--brand-text);outline:0}.code-editor-input::selection{background:color-mix(in srgb,var(--brand-text) 24%,transparent)}.code-editor-error{min-height:22px;padding:3px var(--s3);background:var(--surface-soft);color:var(--muted);font-size:12px}.code-editor-frame:focus-within{border-color:var(--brand-text)}.code-editor.has-error .code-editor-frame{border-color:var(--danger)}.code-editor.has-error .code-editor-error{color:var(--danger);background:var(--danger-soft)}
.code-token-key{color:var(--brand-text)}
.code-token-string{color:var(--success)}
.code-token-number{color:var(--warning)}
.code-token-boolean{color:var(--danger)}
.code-token-null{color:var(--muted)}
.panel pre,.runner-response pre{border:1px solid var(--border);border-left:3px solid var(--brand-text)}
.code-editor-toolbar{background:var(--brand-soft)}
.code-editor-language,.code-editor-action{color:var(--brand-text)}
.code-editor-action:hover{text-decoration:underline}
.nav-method.get,.method.get{color:var(--brand-text);background:var(--brand-soft)}
.runner-config-grid input,.runner-config-grid select{display:block;height:38px;margin-top:var(--s1);padding-block:0}
.runner select{cursor:pointer;accent-color:var(--brand);text-overflow:ellipsis}
.runner select:hover,.runner select:focus{border-color:var(--brand-text)}
.runner select option{font:inherit;background:var(--surface);color:var(--text)}
.runner select option:checked{color:var(--brand-text);background:var(--brand-soft);font-weight:600}
.runner select option:disabled{color:var(--muted);cursor:not-allowed}
.runner .form-data-table select{min-width:96px}
@supports (appearance:base-select){
  .runner select,.runner select::picker(select){appearance:base-select}
  .runner select{display:flex;align-items:center;gap:var(--s2);white-space:nowrap;overflow:hidden}
  .runner select selectedcontent{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
  .runner .runner-config-grid select{display:flex}
  .runner select::picker-icon{flex:none;margin-left:auto;color:var(--muted)}
  .runner select:open::picker-icon{transform:rotate(180deg);color:var(--brand-text)}
  .runner select::picker(select){
    width:anchor-size(width);min-width:0;max-height:min(320px,45dvh);overflow:auto;
    margin-block:var(--s1);padding:var(--s1) 0;border:1px solid var(--border);
    color:var(--text);background:var(--surface);box-shadow:0 6px 20px rgb(0 0 0 / 16%);
    font:inherit;font-variation-settings:inherit;overscroll-behavior:contain
  }
  .runner select option{padding:var(--s2) var(--s3);line-height:1.5;white-space:normal;overflow-wrap:anywhere}
  .runner select option:checked{box-shadow:inset 3px 0 var(--brand-text)}
  .runner select option:focus-visible{outline:1px solid var(--brand-text);outline-offset:-1px}
  .runner select option:enabled:is(:hover,:focus-visible){background:color-mix(in srgb,var(--brand-text) 12%,var(--surface));color:var(--brand-text)}
  .runner select option::checkmark{order:1;margin-left:auto}
}

body{overflow:hidden}
.app{height:100vh;overflow:hidden;grid-template-columns:min(var(--nav-width),20vw) var(--resize-width) minmax(280px,1fr) var(--resize-width) min(var(--runner-width),40vw)}
.nav{height:100vh;max-width:20vw;overflow-x:hidden;overflow-y:auto;overscroll-behavior:contain}
.content{height:100vh;min-width:0;overflow-y:auto;overscroll-behavior:contain}
.runner{height:100vh;max-width:40vw;overflow-y:auto;overscroll-behavior:contain}
.brand{display:block;padding:0 var(--s2) var(--s5)}
.brand-header-title{display:flex;align-items:center;gap:8px}
.brand-logo{display:flex;flex:0 0 40px;width:40px;height:40px}
.brand-logo svg{width:40px;height:40px}
.brand-text{display:flex;min-width:0;flex-direction:column;align-items:flex-start;justify-content:center}
.brand-main-text{color:var(--text);font-size:16px;font-weight:700;line-height:1.4;overflow-wrap:anywhere}
.brand-sub-text{margin-top:2px;color:var(--muted);font-size:12px;line-height:1.5}
.brand-project{display:flex;min-width:0;margin-top:var(--s4);padding-top:var(--s3);border-top:1px solid var(--border);flex-direction:column;gap:2px}
.brand-project strong{overflow:hidden;color:var(--text);font-size:14px;text-overflow:ellipsis;white-space:nowrap}
.brand-project code{overflow:hidden;color:var(--muted);text-overflow:ellipsis;white-space:nowrap}
.code-editor-frame{min-height:132px;max-height:70vh;resize:vertical}
.runner-kicker{margin-bottom:2px;color:var(--muted);font-size:11px;font-weight:700;letter-spacing:.08em;text-transform:uppercase}.runner-heading-actions{display:flex;align-items:center;gap:var(--s2)}.runner-connection-state{border:1px solid var(--border);color:var(--muted)}.runner-connection-bar{display:flex;align-items:flex-start;gap:var(--s2);margin:0 var(--s4) var(--s3);padding:10px var(--s3);border:1px solid var(--border);background:var(--surface-soft);color:var(--muted);font-size:12px;line-height:1.5}.runner-connection-bar.is-error{border-color:var(--danger);background:var(--danger-soft);color:var(--danger)}.runner-connection-dot{flex:0 0 8px;width:8px;height:8px;margin-top:6px;background:#6ee7b7;box-shadow:0 0 0 3px rgba(110,231,183,.12)}.runner-connection-bar.is-error .runner-connection-dot{background:var(--danger);box-shadow:none}.runner-connection-bar #runner-connection-help{flex:1;min-width:0}.runner-connection-bar .button{flex:0 0 auto;padding:5px 8px;font-size:12px}.runner-actions{display:flex;gap:var(--s2);padding:0 var(--s4) var(--s3)}.runner-actions .button{flex:0 0 auto;padding:8px 10px}.runner-actions #runner-send{flex:1}.runner-response-actions{display:flex;align-items:center;gap:var(--s2)}.runner-response-actions .response-meta{margin:0}.runner-response-actions .button{padding:6px 9px;font-size:12px}.runner-base-url-field input{font-family:var(--doc-code-font)}.runner-response-title{align-items:flex-start}.runner-response-title h3{padding-top:6px}@media(max-width:760px){.runner-connection-bar{flex-wrap:wrap}.runner-connection-bar #runner-connection-help{flex-basis:calc(100% - 20px)}.runner-connection-bar .button{margin-left:20px}.runner-actions{flex-wrap:wrap}.runner-actions .button{min-width:calc(50% - var(--s1))}.runner-actions .button:first-child{flex-basis:calc(50% - var(--s1))}}

/* Shared document hierarchy and readable endpoint navigation. */
[hidden]{display:none!important}
a{color:var(--brand-text,var(--brand));text-underline-offset:3px}
button,input,select,textarea{font:inherit;font-variation-settings:inherit}
button:focus-visible,a:focus-visible,input:focus-visible,select:focus-visible,textarea:focus-visible{outline:2px solid var(--brand-text);outline-offset:3px}

.nav{padding:var(--s4) var(--s3)}
.brand{padding-bottom:0}
.nav-items{--row-height:60px;--type-size:36px;--divider:color-mix(in srgb,var(--brand-text) 12%,var(--border));border-top:1px solid var(--divider)}
.nav-link{
  display:flex;align-items:center;gap:var(--s3);width:100%;height:var(--row-height);padding:0 var(--s2);
  border:0;border-bottom:1px solid var(--divider);background:transparent;color:var(--text);
  font:inherit;font-size:13px;text-align:left;text-decoration:none;cursor:pointer
}
.nav-link:hover{background:color-mix(in srgb,var(--brand-text) 5%,var(--surface))}
.nav-link.active{background:var(--brand-soft);color:var(--brand-text);font-weight:600;box-shadow:inset 3px 0 var(--brand-text)}
.nav-link:focus-visible{outline-offset:-2px}
.nav-title{display:flex;align-items:center;justify-content:space-between;letter-spacing:.04em}
.nav-title span{font-weight:400;letter-spacing:normal}
.nav-search{display:block;margin:var(--s1) var(--s1) var(--s3)}
.nav-search input{width:100%;min-width:0;padding:9px 10px;border:1px solid var(--border);background:var(--surface-soft);color:var(--text);font-size:12px}
.nav-type{display:grid;place-items:center;flex:none;width:var(--type-size);height:var(--type-size);background:var(--brand-soft);color:var(--brand-text);border:1px solid color-mix(in srgb,currentColor 22%,transparent)}
.nav-method{background:var(--success-soft);color:var(--success);font:700 11px/1 var(--doc-code-font)}
.nav-endpoint-text{min-width:0;display:flex;flex-direction:column;gap:2px}
.nav-endpoint-text>*{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.nav-endpoint-text code{color:var(--muted);font-size:11px;line-height:1.5}
.guide-icon,.field-toggle svg{flex:none;width:16px;height:16px;fill:none;stroke:currentColor;stroke-width:1.7;stroke-linejoin:round;stroke-linecap:round}
.nav-type .guide-icon{width:18px;height:18px}
.content{padding:var(--s4) clamp(8px,1vw,24px)}
.content>.panel{max-width:1120px;margin:0 auto var(--s4);padding:clamp(12px,1.5vw,24px);scroll-margin-top:var(--s4);overflow-wrap:anywhere}
.panel h1,.endpoint-panel>h2{font-size:22px}
.panel h3{margin-top:var(--s5);font-size:15px}
.panel p{margin:var(--s3) 0;line-height:1.75}
.panel pre{font-size:12px;line-height:1.75}
.sample-code{position:relative;min-width:0;margin:var(--s3) 0}
.sample-code pre{margin:0;padding-top:40px}
.sample-copy{position:absolute;top:var(--s2);right:var(--s2);padding:3px 10px;cursor:pointer;border:1px solid var(--border);background:var(--surface);color:var(--brand-text);font-size:12px}
.sample-copy:hover,.sample-copy:focus-visible{border-color:var(--brand-text);background:var(--brand-soft)}
.runner textarea.code-editor-input.is-plain{color:var(--text)!important;-webkit-text-fill-color:var(--text)}
#runner-preview-note{font-size:12px}
pre code{word-break:normal}
.notice{font-size:13px;line-height:1.8}
.tab{font-size:13px}
.guide-heading,.endpoint-intro{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:var(--s2)}
.guide-heading h1{margin:0}
.guide-tabs{flex-wrap:wrap;margin:var(--s4) 0 var(--s5)}
.guide-tabs a{text-decoration:none;padding:var(--s2)}
#overview h2 code{color:var(--muted);font-size:14px;font-weight:400}
.overview-metrics{display:flex;flex-wrap:wrap;gap:var(--s2) var(--s5);padding:var(--s3) 0;margin-bottom:var(--s4);border-bottom:1px solid var(--border)}
.overview-metrics span{display:flex;align-items:baseline;gap:var(--s2);color:var(--muted);font-size:13px}
.overview-metrics strong{color:var(--text);font-size:18px}
.quick-start{display:grid;gap:var(--s4);padding-left:var(--s5)}
.quick-start li{padding-left:var(--s2)}
.quick-start li::marker{color:var(--brand-text);font-weight:700}
.quick-start strong,.quick-start span{display:block}
.quick-start span{color:var(--muted);font-size:13px;margin-top:var(--s1)}
.overview-actions{padding-top:var(--s3);font-size:13px}
.endpoint-intro{margin-bottom:var(--s2);color:var(--muted);font-size:13px}
.endpoint-intro a,[data-guide-back],[data-field-all]{display:inline-flex;align-items:center;gap:6px;border:0;background:transparent;padding:0;color:var(--brand-text);cursor:pointer;text-decoration:none;white-space:nowrap}
.endpoint-intro a:hover,[data-guide-back]:hover,[data-field-all]:hover{text-decoration:underline;text-underline-offset:3px}
.endpoint-head{padding:10px var(--s3);margin:var(--s3) 0;background:var(--surface-soft);border:1px solid var(--border);flex-wrap:nowrap}
.endpoint-head .path{min-width:0;overflow-wrap:anywhere}
.endpoint-meta{display:flex;gap:var(--s2);flex-wrap:wrap;margin:var(--s3) 0}
.endpoint-meta:empty{display:none}
.open-api-documentation{margin-top:var(--s6);padding-top:var(--s5);border-top:1px solid var(--border);scroll-margin-top:var(--s4)}

/* 文档表格沿用导出主题，隔行色按折叠后可见的行计算。 */
.table-wrap{
  --table-tint:color-mix(in srgb,var(--brand) 32%,var(--brand-text));
  --table-rule:color-mix(in srgb,var(--table-tint) 55%,var(--border));
  overflow:auto;margin:var(--s3) 0 var(--s4);border-block:2px solid var(--table-rule)
}
.table-wrap th,.table-wrap td{padding:6px 10px;line-height:1.55}
.table-wrap th{height:34px;background:color-mix(in srgb,var(--table-tint) 13%,var(--surface));border-bottom:1px solid var(--table-rule);font-weight:600}
.table-wrap td{height:36px;overflow-wrap:anywhere}
.table-wrap .field-required{color:var(--danger);font-weight:700}
.table-wrap tbody tr{background:color-mix(in srgb,var(--table-tint) 2%,var(--surface))}
.table-wrap tbody tr:nth-child(even of :not([hidden])){background:color-mix(in srgb,var(--table-tint) 5%,var(--surface))}
.table-wrap tbody tr:not([hidden]):hover,.table-wrap tbody tr:focus-within{background:color-mix(in srgb,var(--table-tint) 12%,var(--surface))}
.table-wrap td:first-child{min-width:110px}
.field-tree{min-width:540px}
.field-tree tr:has([data-field-toggle]){cursor:pointer}
.field-tree td:nth-child(2),.field-tree td:nth-child(3){white-space:nowrap}
.field-tree td:nth-child(4){min-width:128px}
.field-tree td:last-child{min-width:128px;max-width:240px}
.field-tree th:nth-child(3),.field-tree td:nth-child(3){text-align:center}
[data-field-all]{margin-left:var(--s3);font-size:12px;font-weight:500}
.field-name{display:flex;align-items:center;min-width:192px;padding-left:calc(var(--field-depth) * 24px)}
.field-name code{min-width:72px;color:var(--text)}
.field-toggle,.field-toggle-placeholder{flex:0 0 24px;width:24px;height:24px}
.field-toggle{display:grid;place-items:center;padding:0;border:0;background:transparent;color:var(--text);cursor:pointer}
.field-toggle:hover{background:var(--surface);color:var(--brand-text)}
.field-toggle[aria-expanded="false"] svg{transform:rotate(-90deg)}
.runner-heading{padding:24px 20px 16px}.runner-heading h2{font-size:20px;line-height:1.4}.runner-config-grid{padding:0 20px 16px;gap:12px}.runner-config-grid label:nth-child(2){grid-column:1/-1}.runner input,.runner select{min-width:0;font-size:12px}.runner label{line-height:1.8}.runner-connection-state{white-space:nowrap}.runner-connection-bar{margin:0 20px 16px}.runner-connection-dot{background:var(--muted);box-shadow:none}.runner-request-bar{padding:12px 20px}.runner-request-bar code{font-size:12px}.runner-actions{padding:0 20px;margin:16px 0}.runner-auth-details{margin:16px 20px}.runner-tabs{margin:0 20px}.runner>.tab-panel{margin:0 20px}.runner-response{padding:20px}.runner-response-title{flex-wrap:wrap}.runner-response-actions{flex-wrap:wrap}.runner-response-title h3{font-size:16px}.runner-empty{font-size:12px}.runner-heading-actions .button,.runner-connection-state{display:inline-flex;align-items:center;justify-content:center;height:32px;padding:0 10px;font-size:12px;line-height:1}.runner-auth-details .muted{font-size:12px}.code-editor-language{font-size:11px}.code-editor-action{font-size:12px}.runner textarea.code-editor-input{padding:12px;border:0;font:13px/22px var(--doc-code-font);min-height:0;resize:none}
.runner-collapsed .runner,.runner-collapsed .resize-handle-runner{display:none}.runner-collapsed .runner-toggle{display:block}.runner-expanded .runner-toggle{display:none}
#runner-mock{margin:0 0 var(--s4);padding:var(--s2) var(--s3);border:1px solid var(--border);background:var(--surface-soft)}
#runner-mock>summary{color:var(--brand-text);font-weight:600}
#runner-mock select{margin-top:var(--s1)}
#runner-mock .muted{font-size:12px}
@media(min-width:1001px){.runner-collapsed .app{grid-template-columns:min(var(--nav-width),20vw) var(--resize-width) minmax(280px,1fr)}}
@media(max-width:1000px){.app{grid-template-columns:220px minmax(0,1fr)}.nav{max-width:none}.resize-handle{display:none}.runner{position:fixed;top:0;right:0;z-index:30;width:min(480px,100%);max-width:100%;transform:translateX(100%);visibility:hidden;box-shadow:-12px 0 40px rgba(0,0,0,.15)}.runner.open{transform:none;visibility:visible}.runner-toggle{display:block}}
@media(max-width:760px){
  body{overflow:auto}
  .app{display:block;height:auto;overflow:visible}
  .nav{position:relative;width:100%;height:auto;padding:var(--s3);border-bottom:1px solid var(--border)}
  .brand{display:flex;justify-content:space-between;padding:0 var(--s1)}
  .brand-project{margin:0;padding:0;border:0;text-align:right;font-size:12px}
  .brand-header-title{min-width:0}
  .brand-sub-text{display:none}
  .brand-main-text{font-size:14px}
  .nav-group{display:grid;grid-template-columns:auto minmax(0,1fr);align-items:center;gap:var(--s2);margin-top:var(--s2)}
  .nav-title{gap:var(--s2);padding:var(--s1)}
  .nav-search{margin:0}
  .nav-items{--row-height:48px;--type-size:32px;grid-column:1/-1;max-height:calc(4 * var(--row-height) + 1px);overflow-y:auto;overscroll-behavior:contain}
  .nav-endpoint-text{flex-direction:row;align-items:center;justify-content:space-between;gap:var(--s3);flex:1}
  .nav-endpoint-text code{max-width:48%}
  .content{height:auto;overflow:visible;padding:var(--s2)}
  .content>.panel{margin-bottom:0}
  .endpoint-head{flex-wrap:wrap}
  .endpoint-head .path{flex:1 1 96px;font-size:12px}.endpoint-head{gap:var(--s2);padding:var(--s2)}.runner-toggle{padding-inline:var(--s2)}
  .table-wrap th,.table-wrap td{padding-inline:6px}
  .table-wrap td:first-child{min-width:96px}
  .runner{height:100dvh}

  .runner-heading{flex-wrap:wrap}
  .runner-actions .button,.runner-actions .button:first-child{min-width:0;flex-basis:auto}
  .runner-actions #runner-send{flex:1}
}
@media(prefers-reduced-motion:reduce){html{scroll-behavior:auto}}
`
