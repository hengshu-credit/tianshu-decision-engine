"""天枢安装和复检共用的离线报告，只收录检查结果，不采集原始环境或容器日志。"""
from contextlib import contextmanager
from datetime import datetime, timezone
from html import escape
import json
from pathlib import Path
import secrets
import sys
import tempfile
import time


class DeploymentReport:
    def __init__(self, action):
        self.action = action
        self.started = datetime.now(timezone.utc)
        self.clock = time.monotonic()
        self.code = 1
        self.services = []
        self.phases = []
        self.degraded = set()
        self.cluster = self.entry = self.release = None
        self.current = None
        self.phase('检查命令与部署环境')

    def phase(self, name):
        self.phases.append({'name': name, 'startMs': round((time.monotonic() - self.clock) * 1000)})

    @contextmanager
    def service(self, name, expected):
        row = {'name': name, 'expected': expected, 'observed': None, 'replicas': [], 'status': '失败'}
        self.services.append(row)
        self.current = None
        try:
            yield
            row['status'] = '降级' if any(r['status'] == '降级' for r in row['replicas']) else '通过'
        finally:
            if self.current:
                self.replica('失败')

    def failed_service(self, name):
        for row in reversed(self.services):
            if row['name'] == name:
                row['status'] = '失败'
                return
        self.services.append({'name': name, 'expected': None, 'observed': None, 'replicas': [], 'status': '失败'})

    def inventory(self, ids):
        row = self.services[-1]
        row['observed'] = len(ids)
        row['replicas'] = [{'id': i[:12], 'status': '未核验', 'components': {}} for i in ids]

    def checking(self, identifier):
        self.current = next(r for r in self.services[-1]['replicas'] if r['id'] == identifier[:12])

    def component(self, name, result):
        if self.current:
            self.current['components'][name] = result

    def replica(self, status):
        self.current['status'] = status
        self.current = None

    def __enter__(self):
        self.directory = Path.cwd() / 'reports'
        if self.directory.is_symlink():
            raise OSError('报告目录不能是符号链接。')
        self.directory.mkdir(mode=0o700, exist_ok=True)
        return self

    def __exit__(self, exc_type, exception, traceback):
        code = 1 if exc_type else self.code
        status = '通过' if code == 0 else '降级' if code == 2 else '失败'
        result = {'schemaVersion': 1, 'action': self.action, 'status': status, 'exitCode': code,
                  'startedAt': self.started.isoformat(), 'durationMs': round((time.monotonic() - self.clock) * 1000),
                  'releaseManifestSha256': self.release, 'entry': self.entry, 'phases': self.phases,
                  'services': self.services, 'degraded': sorted(self.degraded), 'cluster': self.cluster}
        # 不持久化异常原文。外部命令、依赖服务和现场文件路径可能带入凭据或内部地址。
        result['nextStep'] = advice(result)
        stem = 'deployment-' + self.started.strftime('%Y%m%dT%H%M%SZ-') + secrets.token_hex(3)
        try:
            for suffix, data in (('json', json.dumps(result, ensure_ascii=False, indent=2)), ('html', render(result))):
                destination = self.directory / (stem + '.' + suffix)
                with tempfile.NamedTemporaryFile(mode='w', dir=self.directory, encoding='utf-8', delete=False) as file:
                    file.write(data + '\n')
                Path(file.name).replace(destination)
                print('验收报告 ' + str(destination), flush=True)
        except OSError:
            print('验收报告写入失败，请检查 reports 目录权限和磁盘空间。', file=sys.stderr)
            if not exc_type:
                raise


def advice(result):
    if result['status'] == '通过':
        return ('先在本机注册首个超管，备份 .env.server，再配置 HTTPS 入口。' if result['entry']
                else '本次检查范围内的服务已通过。业务吞吐和容灾能力需要单独验收。')
    cluster = result['cluster']
    if cluster and not cluster['passed']:
        return '检查失败节点的 API 端口、就绪状态和延迟，恢复后按相同参数复检。'
    if result['status'] == '降级':
        return '检查降级组件的连通性和凭据。应用已启动，修复后执行 bash install-release.sh verify all。'
    stage = result['phases'][-1]['name']
    if stage == '应用连接与协议预检':
        return '请检查依赖服务、有效配置和 SFTP 指纹。未进入停止旧应用步骤。'
    if stage in ('停止旧应用', '运行指定迁移脚本', '替换应用制品', '启动与逐副本核验'):
        return '先检查当前容器、备份及数据库结构升级日志。请勿假定旧应用或数据库已自动恢复。'
    return '按终端错误检查当前步骤，核对服务配置和日志后重新验收。'


def render(result):
    def text(value):
        if isinstance(value, float):
            return f'{value:.2f}'
        return '—' if value is None else escape(str(value))

    def badge(status):
        tone = {'通过': 'ok', '降级': 'warn', '未核验': 'warn'}.get(status, 'bad')
        return f'<b class="{tone}">{text(status)}</b>'

    rows = []
    for item in result['services']:
        details = []
        for replica in item['replicas']:
            checks = ' · '.join(text(k) + ' ' + text(v) for k, v in replica['components'].items())
            details.append(f'<div><code>{text(replica["id"])}</code> {badge(replica["status"])} {checks}</div>')
        rows.append(f'<tr><th>{text(item["name"])}</th><td>{badge(item["status"])}</td>'
                    f'<td>{text(item["observed"])} / {text(item["expected"])}</td><td>{"".join(details) or "—"}</td></tr>')
    table = ('<h2>服务与副本</h2><div class="scroll"><table><thead><tr><th>服务</th><th>结论</th>'
             '<th>实际 / 期望</th><th>副本与组件探测</th></tr></thead><tbody>' + ''.join(rows) + '</tbody></table></div>') if rows else ''
    cluster = result['cluster']
    if cluster:
        totals = cluster['summary']
        table += (f'<h2>节点入口 {badge("通过" if cluster["passed"] else "失败")}</h2>'
                  f'<p>{text(cluster["scope"])}。每入口并发 {totals["concurrencyPerNode"]}，'
                  f'成功 {totals["success"]}，失败 {totals["failed"]}，未完成 {totals["skipped"]}，'
                  f'吞吐 {text(totals["throughput"])} 次/秒，P95 {text(totals["p95Ms"])} ms。</p>'
                  '<div class="scroll"><table><thead><tr><th>入口</th><th>结论</th><th>存活 / 就绪</th>'
                  '<th>成功 / 失败 / 跳过</th><th>P95 / P99 (ms)</th><th>异常</th></tr></thead><tbody>')
        for node in cluster['nodes']:
            table += (f'<tr><th>{text(node["url"])}</th><td>{badge("通过" if node["passed"] else "失败")}</td>'
                      f'<td>{text(node["liveness"])} / {text(node["readiness"])}</td>'
                      f'<td>{node["success"]} / {node["failed"]} / {node["skipped"]}</td>'
                      f'<td>{text(node["p95Ms"])} / {text(node["p99Ms"])}</td>'
                      f'<td>{text("、".join(node["failures"])) or "—"}</td></tr>')
        table += '</tbody></table></div>'
    phases = '　→　'.join(text(p['name']) for p in result['phases'])
    entry = f'<p>注册入口 <a href="{text(result["entry"])}">{text(result["entry"])}</a></p>' if result['entry'] else ''
    return f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>天枢 · 部署验收报告</title>
<style>
body{{margin:0;background:#f3f6fa;color:#182a43;font:15px/1.7 system-ui,sans-serif}}
main{{max-width:1120px;margin:4vh auto;padding:clamp(16px,4vw,46px);background:white;border-top:5px solid #116c78}}
h1{{font-size:clamp(22px,4vw,32px);margin:.4em 0}}h2{{font-size:18px;margin:28px 0 8px}}
small,footer{{color:#536781}}b{{font-size:14px;padding:3px 9px;border-radius:4px;white-space:nowrap}}
.ok{{background:#ddf6eb;color:#096342}}.warn{{background:#fff2cc;color:#854601}}.bad{{background:#ffebec;color:#a12130}}
.scroll{{overflow:auto}}table{{border-collapse:collapse;width:100%;font-size:14px}}
th,td{{padding:12px 10px;text-align:left;border-bottom:1px solid #dfe7ee}}th{{white-space:nowrap}}thead{{background:#edf3fa}}
td div{{padding:4px 0}}p,footer{{overflow-wrap:anywhere}}footer{{margin-top:24px;font-size:13px}}a{{color:#006678}}
</style><main><small>天枢决策引擎　/　{text(result['action'])}</small>
<h1>部署验收报告　{badge(result['status'])}</h1>
<small>开始时间 {text(result['startedAt'])}　耗时 {result['durationMs']/1000:.2f} 秒　退出码 {result['exitCode']}</small>
<p>{text(result['nextStep'])}</p>{entry}{table}<h2>执行路径</h2><p>{phases}</p>
<footer>本次发布清单 SHA256　{text(result['releaseManifestSha256'])}</footer></main></html>"""
