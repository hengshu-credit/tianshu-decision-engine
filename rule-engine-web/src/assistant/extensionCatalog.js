export const protocols = {
  'openai-completions': 'OpenAI Chat Completions',
  'openai-responses': 'OpenAI Responses',
  'anthropic-messages': 'Anthropic Messages',
}
export const presets = [
  { name: '自定义', url: '' },
  { name: 'DeepSeek', url: 'https://api.deepseek.com', efforts: ['off', 'low', 'high', 'max'] },
  { name: 'OpenAI', url: 'https://api.openai.com/v1' },
  { name: 'Anthropic', url: 'https://api.anthropic.com/v1', api: 'anthropic-messages' },
  { name: 'OpenRouter', url: 'https://openrouter.ai/api/v1' },
  { name: '通义千问', url: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
  { name: '硅基流动', url: 'https://api.siliconflow.cn/v1' },
].map((p) => ({ api: 'openai-completions', ...p }))

// 随天枢交付的市场条目与用户导入的 Skill 共用预览、安装、权限和运行流程。
export const market = [
  {
    name: 'billing-audit',
    title: '账单核对',
    description: '按供应商、请求次数和计费口径对账',
    guide:
      '从可见的账单和调用明细提取计费期间、供应商和去重口径。按供应商汇总计费笔数与金额，列出重复收费、重试和缺失请求的核对步骤。缺失单价时不要估算金额。',
  },
  {
    name: 'input-quality',
    title: '入参质量检查',
    description: '检查字段缺失、类型与空值分布',
    guide:
      '根据附件按字段输出缺失数、非空比例、类型冲突和可能影响的分支。抽样数据注明样本量。不要回显个人原始数据。',
  },
  {
    name: 'rule-stability',
    title: '规则稳定性评估',
    description: '对比观察期和基准期的命中变化',
    guide:
      '先对齐基准期和观察期的版本、分母和样本条件，再输出命中率与变化百分点。区分分群结构变化及规则效果变化。样本不足时说明限制。',
  },
  {
    name: 'lineage-check',
    title: '依赖关系梳理',
    description: '梳理规则依赖与下游验证清单',
    guide:
      '按资源类型和稳定 ID 整理上游变量、模型及下游引用，区分已确认引用与动态脚本推测，给出受影响项目及逐项验证计划。',
  },
]
