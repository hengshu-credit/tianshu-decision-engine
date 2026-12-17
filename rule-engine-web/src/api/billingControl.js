import request from './request'
import { parseBillingControl } from '@/utils/metadataResponse'

const base = '/rule/billing/control/'
const config = { transformResponse: [parseBillingControl] }
export const loadBillingCatalog = () => request.get(base + 'catalog', config)
export const loadBillingReport = (section, params) => request.get(base + section, { ...config, params })
export const previewCharge = data => request.post(base + 'preview', data, config)
export const previewStatement = data => request.post(base + 'statement/preview', data, { ...config, timeout: 60000 })
export const sendStatement = data => request.post(base + 'statement/send', data, { ...config, timeout: 60000 })
