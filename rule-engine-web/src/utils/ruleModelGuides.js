// 新建规则的场景选型与助手讲解共用，避免示例和验证建议不一致。
export const ruleModelGuides = {
  TABLE: {
    short: '逐行判断', scenario: '按条件逐行给出处理结果', purpose: '逐行定义条件和对应的处理结果。',
    example: '未满 18 岁拒绝，符合准入条件则通过。', check: '单行命中、多行命中、未命中及边界值。',
  },
  TREE: {
    short: '逐层分支', scenario: '按客户情况逐层分支', purpose: '沿不同分支逐层判断。',
    example: '先判断新老客户，再分别看收入和逾期情况。', check: '逐条验证分支、缺失输入和最终落点。',
  },
  FLOW: {
    short: '多步编排', scenario: '串联多个步骤或子规则', purpose: '编排多个判断、动作和子规则调用。',
    example: '先检查准入，再调用评分规则，按分数分流。', check: '分支汇合、提前终止和子规则失败。',
  },
  RULE_SET: {
    short: '独立规则', scenario: '集中管理多条独立判断', purpose: '组合独立规则，设置命中后是否继续。',
    example: '集中管理多个拒绝条件，首条命中即停止。', check: '首条、多条、无命中和后续执行顺序。',
  },
  CROSS: {
    short: '双维查值', scenario: '按两个条件查结果', purpose: '按行列条件查找交叉格的结果。',
    example: '用客户等级和逾期次数确定授信额度。', check: '区间端点、重叠、空白格和区间外输入。',
  },
  SCORE: {
    short: '加权计分', scenario: '逐项打分后定级', purpose: '各项得分按权重累加，再按总分定级。',
    example: '结合年龄、收入和负债计算风险等级。', check: '单项得分、权重、缺失值及等级边界。',
  },
  CROSS_ADV: {
    short: '多层查值', scenario: '按多层行列条件查结果', purpose: '按多层行列条件组合查值。',
    example: '按客群、期限和风险等级匹配定价。', check: '维度边界、未覆盖组合和默认结果。',
  },
  SCORE_ADV: {
    short: '分段计分', scenario: '组合多个维度分段计分', purpose: '按维度分段计分，再组合得分。',
    example: '先按收入分档，再结合负债区间给分。', check: '分段边界、缺失值和各维度得分贡献。',
  },
  SCRIPT: {
    short: '自定义逻辑', scenario: '直接编写脚本', purpose: '直接编写 QL 脚本表达决策逻辑。',
    example: '通过变量选择器插入引用，编写自定义判断。', check: '正常、边界及异常路径，另核对动态引用。',
  },
}
