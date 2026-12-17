<template>
  <article class="mail-letter">
    <header>
      <strong>{{ mailPreview.title }}</strong>
      <div class="mail-brand">
        <img :src="brand.logoUrl" :alt="brand.systemName" />
        <div>
          <b>{{ brand.systemName }}</b
          ><small>{{ brand.subtitle }}</small>
        </div>
      </div>
    </header>
    <p>尊敬的{{ mailPreview.recipient || '用户' }}：</p>
    <p>{{ mailPreview.text }}</p>
    <template v-if="mailPreview.billing">
      <h3 class="bill-heading">{{ mailPreview.billing.currency }} 账单</h3>
      <div class="bill-scroll" role="region" aria-label="账单明细" tabindex="0">
        <table>
          <thead>
            <tr>
              <th
                v-for="label in ['月份', '产品', '请求次数', '调用次数', '计费次数', '计费单价', '账单费用']"
                :key="label"
                scope="col"
              >
                {{ label }}
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="(row, index) in mailPreview.billing.rows"
              :key="index"
              :class="{ 'bill-total': row.kind === 'total', 'bill-month': row.kind === 'month' }"
            >
              <th scope="row">{{ row.month }}</th>
              <td>{{ row.product }}</td>
              <td>{{ row.requests }}</td>
              <td>{{ row.calls }}</td>
              <td>{{ row.charged }}</td>
              <td>{{ row.price }}</td>
              <td>{{ row.amount }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p class="mail-note">请求次数按各产品的日汇总累加。</p>
      <p v-if="mailPreview.billing.summary" class="billing-info">{{ mailPreview.billing.summary }}</p>
    </template>
    <div v-if="mailPreview.highlight" class="mail-highlight">{{ mailPreview.highlight }}</div>
    <span v-if="mailPreview.action" class="preview-button">{{ mailPreview.action }}</span>
    <p v-if="mailPreview.action" class="mail-note">若非您本人操作，请忽略此邮件。请勿转发验证或重置链接。</p>
    <footer>
      <p>如有任何问题，欢迎随时沟通。</p>
      <div class="mail-signature">
        <p>顺颂商祺！</p>
        <a href="mailto:hscredit@hengshucredit.com">hscredit@hengshucredit.com</a><br />
        <span>上海衡枢真信科技有限公司</span>
      </div>
      <div class="mail-brand-line">
        <span>HENGSHU CREDIT · 鉴真伪，斟信用，衡风险，枢定策</span>
        <a href="https://www.hengshucredit.com" target="_blank" rel="noopener noreferrer">www.hengshucredit.com</a>
      </div>
    </footer>
  </article>
</template>

<script setup>
defineProps({
  brand: { type: Object, required: true },
  mailPreview: { type: Object, required: true },
})
</script>

<style scoped>
.bill-heading {
  margin: 16px 0 6px;
  font-size: inherit;
}
.bill-scroll {
  max-width: 100%;
  overflow-x: auto;
}
.bill-scroll table {
  min-width: 100%;
  border-collapse: collapse;
  white-space: nowrap;
  line-height: 1.5;
}
.bill-scroll th,
.bill-scroll td {
  padding: 5px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.bill-scroll thead {
  background: var(--el-color-primary);
  color: var(--tianshu-brand-foreground);
}
.bill-scroll tbody th,
.bill-scroll tbody td:first-of-type {
  text-align: left;
}
.bill-scroll tbody th {
  font-weight: inherit;
}
.bill-scroll td {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.bill-total,
.bill-month {
  font-weight: bold;
}
.bill-total {
  background: var(--tianshu-primary-soft-bg);
}
.bill-month {
  background: var(--tianshu-bg-soft);
}
.mail-letter {
  min-width: 0;
  overflow-wrap: anywhere;
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-text-primary);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 0;
  padding: 20px;
  font-size: 12px;
  line-height: 1.7;
}
.mail-letter header {
  flex-wrap: wrap;
  display: flex;
  justify-content: space-between;
  gap: 18px;
  align-items: center;
  border-bottom: 2px solid var(--el-color-primary);
  padding-bottom: 6px;
}
.mail-letter header > strong {
  flex: 1 1 200px;
  min-width: 0;
  font-size: 15px;
}
.mail-brand {
  display: flex;
  gap: 8px;
  align-items: center;
  font-size: 12px;
}
.mail-brand small {
  display: block;
  line-height: 1.6;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  margin: 0;
}
.mail-highlight {
  padding: 10px;
  border-left: 3px solid var(--el-color-primary);
  background: var(--tianshu-primary-soft-bg);
}
.mail-note {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.mail-signature {
  border-top: 2px solid var(--el-color-primary);
  padding: 0 0 18px;
  font-size: 12px;
  line-height: 1.7;
}
.mail-brand-line {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  border-top: 1px solid var(--tianshu-border-subtle);
  padding-top: 12px;
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
}
.mail-letter a {
  color: var(--el-color-primary);
}
.preview-button {
  display: block;
  padding: 10px 16px;
  border-radius: 0;
  background: var(--tianshu-brand-background);
  color: var(--tianshu-brand-foreground);
  text-align: center;
  margin-top: 14px;
}
.mail-brand img {
  width: 32px;
  height: 32px;
  object-fit: contain;
}
.mail-letter p {
  margin: 1em 0;
}
.billing-info {
  font-variant-numeric: tabular-nums;
}
</style>
