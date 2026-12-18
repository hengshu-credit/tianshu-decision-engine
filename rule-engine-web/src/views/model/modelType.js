import { PYTHON_PACKAGE } from '@/utils/pythonModel'

const MODEL_TYPE_LABELS = {
  LR: 'LR（逻辑回归）',
  XGBOOST: 'XGBoost',
  LIGHTGBM: 'LightGBM',
  CATBOOST: 'CatBoost',
  RANDOM_FOREST: 'RandomForest',
  NEURAL_NET: 'NeuralNet（神经网络）',
  SVM: 'SVM',
  CLASSIFICATION: '分类',
  REGRESSION: '回归',
  CLUSTERING: '聚类',
  TREE: '决策树',
  MINING: '集成模型',
  GLM: '广义线性模型',
  NAIVE_BAYES: '朴素贝叶斯',
  PYTHON: 'Python 模型',
  ML: '通用模型',
}

export function modelTypeLabel(type, format) {
  // 兼容尚未重新发布的旧草稿和历史版本。
  if (format === PYTHON_PACKAGE) return MODEL_TYPE_LABELS.PYTHON
  return MODEL_TYPE_LABELS[type] || type || '—'
}
