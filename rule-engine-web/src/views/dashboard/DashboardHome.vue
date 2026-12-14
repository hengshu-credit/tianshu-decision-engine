<template>
  <div class="uiue-list-page dashboard-page">
    <dismissible-guidance guide-id="dashboard.intro" label="数据看板提示" class="dashboard-heading">
      <div class="dashboard-heading-line">
        <span class="hint-title">数据看板</span>
        <span class="dashboard-heading-divider" aria-hidden="true" />
        <span
          class="hint-text"
          title="基于执行、外数、名单、数据库与账单日志自动聚合，仅展示当前用户有权限的模块。"
        >基于执行、外数、名单、数据库与账单日志自动聚合，仅展示当前用户有权限的模块。</span>
      </div>
    </dismissible-guidance>

    <div class="uiue-search-container uiue-filter-toolbar dashboard-filters">
      <el-form
        class="dashboard-filter-form"
        :inline="true"
        size="small"
        @keyup.enter="refreshAll"
      >
        <el-form-item label="项目">
          <project-resource-select
            v-model="filters.projectId"
            clearable
            filterable
            placeholder="全部有权限项目"
            style="width: 190px"
          />
        </el-form-item>
        <el-form-item label="规则编码">
          <remote-filter-select
            v-model:value="filters.ruleCode"
            :fetch-options="fetchRuleCodeOptions"
            option-label-key="ruleCode"
            option-value-key="ruleCode"
            allow-free-input
            placeholder="全部规则编码"
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="规则名称">
          <remote-filter-select
            v-model:value="filters.ruleName"
            :fetch-options="fetchRuleNameOptions"
            option-label-key="ruleName"
            option-value-key="ruleName"
            allow-free-input
            placeholder="全部规则名称"
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="统计时间">
          <el-date-picker
            v-model="dateRange"
            :shortcuts="dateShortcuts"
            type="datetimerange"
            value-format="YYYY-MM-DD HH:mm:ss"
            range-separator="至"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            style="width: 360px"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="refreshAll">查询</el-button>
          <el-button @click="resetFilters">重置</el-button>
        </el-form-item>
      </el-form>
      <el-button
        class="dashboard-settings-button"
        size="small"
        @click="$router.push('/dashboard/settings')"
      >看板设置</el-button>
    </div>

    <el-alert
      v-if="rangeError"
      :title="rangeError"
      type="warning"
      :closable="false"
      show-icon
    />

    <p v-if="appliedFilters" class="dashboard-basis" data-testid="dashboard-basis" role="status">
      当前数据 · {{ appliedFilters.projectId ? '项目 #' + appliedFilters.projectId : '授权项目范围' }} ·
      {{ [appliedFilters.ruleCode, appliedFilters.ruleName].filter(Boolean).join(' / ') || '全部规则' }} ·
      {{ appliedFilters.startTime }} 至 {{ appliedFilters.endTime }}
      <strong v-if="filtersChanged">筛选已修改，点击查询后统一刷新</strong>
    </p>
    <div class="dashboard-sections">
      <dashboard-section
        title="进件与决策"
        description="按所选项目、规则和时间范围统计；同一项目优先按请求编号、其次按 Trace ID 去重，保留最新一条。通过率=通过数/进件数，人审率=人审数/进件数；未分类记录也计入进件数。"
        :loading="sections.applications.loading"
        :error="sections.applications.error"
        @retry="loadApplications"
      >
        <template v-if="applications.visible !== false">
          <div v-if="mappingWarnings.length" class="dashboard-warning">
            <el-alert title="进件指标提示" type="warning" :closable="false" show-icon>
              <ul>
                <li v-for="item in mappingWarnings" :key="item.message">{{ item.fields.join('、') }}：{{ item.message }}</li>
              </ul>
            </el-alert>
          </div>
          <div class="dashboard-metrics">
            <metric-card label="进件数" :value="number(summary.applicationCount)" />
            <metric-card label="通过数" :value="number(summary.passCount)" tone="success" />
            <metric-card label="人审数" :value="number(summary.reviewCount)" tone="warning" />
            <metric-card label="拒绝数" :value="number(summary.rejectCount)" tone="danger" />
            <metric-card label="人审率" :value="percent(summary.reviewRate)" tone="warning" />
            <metric-card label="通过率" :value="percent(summary.passRate)" tone="success" />
            <metric-card label="进件设备数" :value="number(summary.deviceCount)" />
            <metric-card label="未分类数" :value="number(summary.unclassifiedCount)" tone="muted" />
          </div>
          <div class="dashboard-chart-grid">
            <div v-if="hasDistributionData" class="dashboard-distribution-grid">
              <chart-card title="期数占比" :note="distributionNote(applications.periods)">
                <dashboard-chart
                  aria-label="期数占比柱状图"
                  :empty="emptyDistribution(applications.periods)"
                  :option="periodOption"
                />
              </chart-card>
              <chart-card title="金额占比" :note="distributionNote(applications.amounts)">
                <dashboard-chart
                  aria-label="金额占比柱状图"
                  :empty="emptyDistribution(applications.amounts)"
                  :option="amountOption"
                />
              </chart-card>
            </div>
            <div class="dashboard-map-layout">
              <chart-card class="dashboard-map-side dashboard-map-side--left" title="地区进件数" note="进件数、占比与累计占比">
                <dashboard-chart
                  aria-label="地区进件数统计"
                  height="clamp(420px, 62vh, 700px)"
                  :empty="!regionStats.length"
                  empty-description="暂无有效行政区进件坐标"
                  :option="regionalApplicationOption"
                />
              </chart-card>
              <chart-card class="dashboard-chart-card--wide dashboard-map-center" title="行政区进件分布地图">
              <div class="dashboard-map-toolbar">
                <div class="dashboard-map-filters">
                  <el-select
                    :model-value="mapCountry"
                    aria-label="地图国家或地区"
                    placeholder="全球国家／地区"
                    filterable
                    size="small"
                    @visible-change="open => open && loadMapCatalog()"
                    :loading="catalogLoading && !mapCatalog"
                    @change="changeMapCountry"
                  >
                    <el-option label="全球国家／地区" value="" />
                    <el-option
                      v-for="country in mapCountryOptions"
                      :key="country.code"
                      :label="country.name"
                      :value="country.code"
                    />
                  </el-select>
                  <el-select
                    v-if="mapCountry"
                    :model-value="mapLevel"
                    aria-label="地图行政层级"
                    size="small"
                    @change="changeMapLevel"
                  >
                    <el-option
                      v-for="layer in mapLayerOptions"
                      :key="layer.level"
                      :label="layer.label || adminLevelLabels[layer.level]"
                      :value="layer.level"
                    />
                  </el-select>
                  <el-select-v2
                    v-if="mapCountry && mapLevel !== 'ADM0' && !focusedLeaf"
                    :model-value="null"
                    :options="mapRegionOptions"
                    :disabled="mapLoading || !!mapError"
                    filterable
                    size="small"
                    aria-label="选择行政区"
                    :placeholder="nextMapLayer ? '选择区域下钻' : '选择区域定位'"
                    @change="openMapCountry"
                  />
                </div>
                <div v-if="mapCountry" class="dashboard-map-navigation">
                  <el-button size="small" @click="changeMapCountry('')">返回全球</el-button>
                  <el-button
                    v-if="mapRegionPath.length"
                    size="small"
                    @click="drillUpMap"
                  >返回上一级</el-button>
                </div>
                <el-button
                  class="dashboard-map-reset"
                  data-testid="dashboard-map-reset"
                  size="small"
                  title="返回全球并恢复已设置的初始视角"
                  @click="resetMapView"
                >恢复视角</el-button>
              </div>
              <div v-if="mapCatalogError" class="dashboard-map-error">
                <el-alert :title="mapCatalogError" type="warning" :closable="false" show-icon />
                <el-button size="small" @click="loadMapCatalog">重试目录</el-button>
              </div>
              <div v-if="mapError" class="dashboard-map-error">
                <el-alert :title="mapError" type="warning" :closable="false" show-icon />
                <el-button size="small" @click="loadMap()">重试地图</el-button>
              </div>
              <dashboard-heatmap
                ref="heatmap"
                :key="mapViewVersion"
                aria-label="进件地图热力图"
                :boundaries="mapGeoJson"
                :world="mapCountry ? worldMapData : null"
                :country="mapCountry"
                :location-path="mapLocationPath"
                :geo="applications.geo"
                :data-status="sections.applications.error ? '进件数据加载失败' : sections.applications.loading ? '正在加载进件数据' : ''"
                :query-note="geoNote"
                :source="mapSource"
                @country-click="changeMapCountry"
                :regions="regionStats"
                :points="mapPoints"
                :palette="mapPalette"
                :empty="!mapReady"
                :empty-description="mapError || (mapCountry && mapCountry !== 'CHN' ? '行政区边界正在加载' : '本地地图正在加载')"
                :view="mapCamera"
                @region-click="openMapCountry"
              />
              </chart-card>
              <chart-card class="dashboard-map-side dashboard-map-side--right" title="地区引擎通过 / 拒绝" note="通过率、拒绝率均按地区总进件数计算">
                <dashboard-chart
                  aria-label="地区引擎通过拒绝统计"
                  height="clamp(420px, 62vh, 700px)"
                  :empty="!regionStats.length"
                  empty-description="暂无有效行政区决策坐标"
                  :option="regionalDecisionOption"
                />
              </chart-card>
            </div>
          </div>
        </template>
        <el-empty v-else description="无规则查看权限，进件分析已隐藏" />
      </dashboard-section>

      <dashboard-section
        title="数据资源与调用"
        description="查询时效基于运行调用日志；外数只统计实际向供应商发起的 API 请求。"
        :loading="sections.operations.loading"
        :error="sections.operations.error"
        @retry="loadOperations"
      >
        <div v-if="hasOperations" class="dashboard-operation-grid">
          <chart-card v-if="operations.ruleExecution && operations.ruleExecution.visible" title="规则执行耗时分布" :note="timingNote(operations.ruleExecution.timing)">
            <dashboard-chart
              aria-label="规则执行耗时分布"
              :empty="!sampleCount(operations.ruleExecution.timing)"
              :option="timingOption(operations.ruleExecution.timing)"
            />
          </chart-card>
          <resource-card
            v-if="operations.database && operations.database.visible"
            title="数据库数据源"
            :count="operations.database.resourceCount"
            count-label="数据源个数"
            :calls="operations.database.calls"
          />
          <chart-card v-if="operations.lists && operations.lists.visible" title="名单分类个数和占比" :note="timingNote(operations.lists.calls && operations.lists.calls.timing)">
            <div class="dashboard-inline-metric">名单库 <strong>{{ number(operations.lists.libraryCount) }}</strong> 个</div>
            <dashboard-chart
              aria-label="名单分类占比"
              :empty="emptyDistribution(operations.lists.categories)"
              :option="listCategoryOption"
            />
          </chart-card>
          <resource-card
            v-if="operations.datasource && operations.datasource.visible"
            title="上游数据源 API"
            :count="operations.datasource.resourceCount"
            count-label="API 个数"
            :calls="operations.datasource.calls"
            show-found
          />
          <resource-card
            v-if="operations.downstreamRules && operations.downstreamRules.visible"
            title="下游项目规则"
            :count="operations.downstreamRules.count"
            count-label="规则个数"
          />
          <chart-card v-if="operations.billing && operations.billing.visible" title="账单调用查得情况" note="计费总额按币种分别展示，不跨币种相加。">
            <div v-if="operations.datasource && operations.datasource.visible" class="dashboard-billing-summary">
              <span>请求数 <strong>{{ number(operations.datasource.calls.requestCount) }}</strong></span>
              <span>查得数 <strong>{{ number(operations.datasource.calls.foundCount) }}</strong></span>
              <span>查得率 <strong>{{ percent(operations.datasource.calls.foundRate) }}</strong></span>
            </div>
            <div class="billing-amounts">
              <div v-for="item in operations.billing.amounts" :key="item.currency">
                <span>{{ item.currency }}</span>
                <strong>{{ money(item.amount) }}</strong>
              </div>
              <el-empty v-if="!operations.billing.amounts.length" description="暂无计费记录" :image-size="48" />
            </div>
          </chart-card>
        </div>
        <el-empty v-else-if="sections.operations.loaded" description="无相关模块查看权限" />
      </dashboard-section>

      <dashboard-section
        title="规则命中与审批"
        description="规则集按命中次数排序取前 10；审批分布固定展示六种生命周期状态。"
        :loading="sections.governance.loading"
        :error="sections.governance.error"
        @retry="loadGovernance"
      >
        <div v-if="hasGovernance" class="dashboard-chart-grid">
          <chart-card v-if="governance.ruleSetHits && governance.ruleSetHits.visible" title="规则集命中规则 TOP" note="执行次数 / 命中次数 / 命中率">
            <el-alert v-if="ruleSetCoverageHint(governance.ruleSetHits.coverage)"
              :title="ruleSetCoverageHint(governance.ruleSetHits.coverage)" type="warning" :closable="false" show-icon
              data-testid="rule-set-coverage" />
            <dashboard-chart
              aria-label="规则集命中规则 TOP"
              :empty="!governance.ruleSetHits.items.length"
              :option="ruleSetOption"
            />
          </chart-card>
          <chart-card v-if="governance.approvals && governance.approvals.visible" title="规则审批情况分布" :note="`审批总数 ${number(governance.approvals.totalCount)}`">
            <dashboard-chart
              aria-label="规则审批情况分布"
              :empty="!governance.approvals.totalCount"
              :option="approvalOption"
            />
          </chart-card>
        </div>
        <el-empty v-else-if="sections.governance.loaded" description="无规则或审批查看权限" />
      </dashboard-section>
    </div>
  </div>
</template>

<script>
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import { markRaw } from 'vue'
import { ElSelectV2 } from 'element-plus/es/components/select-v2/index.mjs'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import { ruleSetCoverageHint } from '@/utils/ruleSetStatistics'
import {
  getDashboardApplications,
  getDashboardGovernance,
  getDashboardOperations
} from '@/api/dashboard'
import { listDefinitions, listProjectDefinitions } from '@/api/definition'
import {
  distributionBarOption,
  distributionPieOption,
  createDashboardPalette,
  regionalApplicationOption,
  regionalDecisionOption,
  ruleSetHitOption
} from '@/charts/dashboardCharts'
import DashboardHeatmap from '@/components/dashboard/DashboardHeatmap.vue'
import DashboardChart from '@/components/dashboard/DashboardChart.vue'
import ChartCard from '@/components/dashboard/DashboardChartCard.vue'
import MetricCard from '@/components/dashboard/DashboardMetricCard.vue'
import ResourceCard from '@/components/dashboard/DashboardResourceCard.vue'
import DashboardSection from '@/components/dashboard/DashboardSection.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import {
  ADMIN_LEVEL_LABELS,
  CHINA_MAP_BOUNDS,
  dashboardCountryBounds,
  dashboardCountryOptions,
  dashboardMapView,
  dashboardRegionActivity,
  dashboardRegionNames,
  dashboardWorldCountries,
  filterDashboardRegionFeatures,
  normalizeChileRegionNames,
  prepareDashboardWorld,
  prioritizeChinaBoundary
} from '@/utils/dashboardMapLayers'
import {
  dashboardQuickRange,
  defaultDashboardFilters,
  readDashboardMapView,
  readDashboardFilters,
  validateDashboardRange,
  writeDashboardFilters
} from '@/utils/dashboardFilters'

const mapAssetUrl = url => import.meta.env.TIANSHU_MAP_ASSETS?.[url] || url

export default {
  name: 'DashboardHome',
  components: { DismissibleGuidance, ProjectResourceSelect,
    ElSelectV2,
    DashboardChart,
    DashboardHeatmap,
    DashboardSection,
    RemoteFilterSelect,
    MetricCard,
    ChartCard,
    ResourceCard
  },
  data() {
    const filters = readDashboardFilters(window.sessionStorage)
    const mapView = readDashboardMapView(window.sessionStorage)
    return {
      filters,
      appliedFilters: null,
      dateRange: [filters.startTime, filters.endTime],
      dateShortcuts: [
        { text: '今天', value: () => dashboardQuickRange(1) },
        { text: '近7天', value: () => dashboardQuickRange(7) },
        { text: '近30天', value: () => dashboardQuickRange(30) }
      ],
      rangeError: '',
      mapReady: false,
      mapLoading: false,
      mapError: '',
      mapCatalogError: '',
      mapCatalog: null,
      catalogLoading: false,
      mapCountry: '',
      mapLevel: 'ADM0',
      mapRegionPath: [],
      mapRegionNames: {},
      mapGeoJson: null,
      mapFeatureIndex: {},
      worldMapData: null,
      worldCountries: {},
      worldCountryBounds: {},
      adminLevelLabels: ADMIN_LEVEL_LABELS,
      mapView,
      mapViewVersion: 0,
      themeVersion: 0,
      sections: {
        applications: { loading: false, loaded: false, error: '', data: {} },
        operations: { loading: false, loaded: false, error: '', data: {} },
        governance: { loading: false, loaded: false, error: '', data: {} }
      }
    }
  },
  computed: {
    filtersChanged() {
      if (!this.appliedFilters) return false
      const current = this.queryParams()
      return this.dateRange?.[0] !== this.appliedFilters.startTime || this.dateRange?.[1] !== this.appliedFilters.endTime ||
        Object.keys(current).some(key => current[key] !== this.appliedFilters[key])
    },
    applications() { return this.sections.applications.data || {} },
    summary() { return this.applications.summary || {} },
    mappingWarnings() {
      const groups = new Map()
      for (const issue of this.applications.mappingIssues || []) {
        const message = issue.message || '请检查该指标的字段映射'
        const field = issue.metricLabel || issue.metricField || '指标'
        if (!groups.has(message)) groups.set(message, new Set())
        groups.get(message).add(field)
      }
      return Array.from(groups, ([message, fields]) => ({ message, fields: [...fields] }))
    },
    operations() { return this.sections.operations.data || {} },
    governance() { return this.sections.governance.data || {} },
    hasOperations() {
      return ['ruleExecution', 'database', 'lists', 'datasource',
        'downstreamRules', 'billing'].some(key => this.operations[key] && this.operations[key].visible)
    },
    hasDistributionData() {
      return ['periods', 'amounts'].some(key =>
        !this.emptyDistribution(this.applications[key])
      )
    },
    hasGovernance() {
      return Boolean(
        (this.governance.ruleSetHits && this.governance.ruleSetHits.visible) ||
        (this.governance.approvals && this.governance.approvals.visible)
      )
    },
    periodOption() {
      void this.themeVersion
      return distributionBarOption((this.applications.periods || {}).items || [])
    },
    amountOption() {
      void this.themeVersion
      return distributionBarOption((this.applications.amounts || {}).items || [])
    },
    mapActivity() {
      return dashboardRegionActivity(this.mapGeoJson, this.applications.geo?.points)
    },
    regionStats() { return this.mapActivity.regions },
    regionalApplicationOption() {
      void this.themeVersion
      return regionalApplicationOption(this.regionStats)
    },
    regionalDecisionOption() {
      void this.themeVersion
      return regionalDecisionOption(this.regionStats)
    },
    mapPalette() {
      void this.themeVersion
      return createDashboardPalette()
    },
    mapPoints() {
      return this.mapActivity.points
    },
    countryBoundary() {
      const feature = this.worldMapData?.features.find(item => item.properties.worldKey === this.mapCountry)
      if (!feature) return null
      return { ...feature, properties: { ...feature.properties, shapeID: this.mapCountry, shapeName: feature.properties.NAME_ZH } }
    },
    mapCamera() {
      if (!this.mapCountry) return { center: [this.mapView.longitude, this.mapView.latitude], zoom: this.mapView.zoom }
      const parent = this.mapRegionPath.at(-1)
      if (parent) return dashboardMapView({ features: [parent.feature] })
      const bounds = this.mapCountry === 'CHN' ? CHINA_MAP_BOUNDS : this.worldCountryBounds[this.mapCountry]
      return bounds ? dashboardMapView(null, bounds) : dashboardMapView(this.mapGeoJson)
    },
    focusedLeaf() {
      return this.mapRegionPath.at(-1)?.level === this.mapLevel
    },
    mapRegionOptions() {
      return Object.entries(this.mapFeatureIndex).map(([value, { properties }]) => {
        const parent = !this.mapRegionPath.length && [properties.province, properties.city?.trim()].filter(Boolean).join(' / ')
        return { value, label: parent ? `${properties.shapeName}（${parent}）` : properties.shapeName }
      })
    },
    mapLocationPath() {
      const country = this.mapCountryOptions.find(item => item.code === this.mapCountry)
      return [country?.name, ...this.mapRegionPath.map(region => region.name)].filter(Boolean)
    },
    mapSource() {
      const level = this.mapLoading || this.mapError ? this.mapRegionPath.at(-1)?.level || 'ADM0' : this.mapLevel
      if (this.mapCountry === 'CHN') {
        const detailed = ['ADM2', 'ADM3'].includes(level)
        const taiwan = level === 'ADM3' && (!this.mapRegionPath.length || this.mapRegionPath.some(region => String(region.feature.properties.shapeID).startsWith('15671')))
        const note = taiwan ? '市县：天地图来源整理数据；台湾省保留已有市县边界' : '市县：天地图来源整理数据'
        return { label: 'DataV GeoAtlas', url: 'https://datav.aliyun.com/portal/school/atlas/area_selector', note: detailed ? note : '' }
      }
      const layer = this.mapLayerOptions.find(item => item.level === level)
      if (layer?.year && !(level === 'ADM0' && this.countryBoundary)) {
        return { label: 'geoBoundaries', url: 'https://www.geoboundaries.org', note: layer.year + ' · CC BY 4.0' }
      }
      return null
    },
    mapCountryOptions() {
      return dashboardCountryOptions(this.mapCatalog, this.worldCountries)
    },
    mapLayerOptions() {
      return this.mapCountryOptions.find(country => country.code === this.mapCountry)?.layers || []
    },
    mapLayer() {
      return this.mapLayerOptions.find(layer => layer.level === this.mapLevel)
    },
    nextMapLayer() {
      const index = this.mapLayerOptions.findIndex(layer => layer.level === this.mapLevel)
      return index >= 0 ? this.mapLayerOptions[index + 1] || null : null
    },
    listCategoryOption() {
      void this.themeVersion
      return distributionPieOption((this.operations.lists && this.operations.lists.categories
        ? this.operations.lists.categories.items : []) || [])
    },
    ruleSetOption() {
      void this.themeVersion
      return ruleSetHitOption(
        ((this.governance.ruleSetHits || {}).items || [])
      )
    },
    approvalOption() {
      void this.themeVersion
      return distributionPieOption(((this.governance.approvals || {}).statuses || []))
    },
    geoNote() {
      const geo = this.applications.geo || {}
      const counts = `合法记录 ${this.number(geo.validCount)}，排除 ${this.number(geo.excludedCount)}`
      return this.mapReady && !(geo.points || []).length
        ? `${counts} · 暂无合法经纬度记录`
        : counts
    }
  },
  mounted() {
    window.addEventListener('tianshu-theme-change', this.handleThemeChange)
    this.loadMap()
    this.refreshAll()
  },
  beforeUnmount() {
    this.mapLoadController?.abort()
    this.mapLoadController = null
    window.removeEventListener('tianshu-theme-change', this.handleThemeChange)
  },
  methods: {
    ruleSetCoverageHint,
    resetMapView() {
      this.mapView = readDashboardMapView(window.sessionStorage)
      if (this.$refs.heatmap?.error) this.mapViewVersion += 1
      return this.changeMapCountry('')
    },
    showMap(geoJson) {
      const regions = this.mapCountry ? geoJson.features.filter(feature => !feature.properties?.mapRole) : []
      this.mapRegionNames = regions.length ? dashboardRegionNames(geoJson) : {}
      this.mapFeatureIndex = markRaw(Object.fromEntries(regions.map(feature => [feature.properties.shapeID, feature])))
      this.mapGeoJson = markRaw(geoJson)
      this.mapReady = true
    },
    async loadMap(chooseCountryLevel = false) {
      this.mapLoadController?.abort()
      const controller = new AbortController()
      this.mapLoadController = controller
      const timeout = window.setTimeout(() => controller.abort(), 45000)
      const country = this.mapCountry
      const parent = this.mapRegionPath.at(-1)
      const focus = parent?.feature || this.countryBoundary
      this.mapLoading = true
      this.mapError = ''
      try {
        // 先用已选边界居中；在线子边界加载失败时仍能查看当前区域和进件。
        if (focus) this.showMap({ type: 'FeatureCollection', features: [focus] })
        else if (country || !this.worldMapData) {
          this.mapReady = false
          this.mapGeoJson = null
        }
        if (!country) {
          const world = await this.loadWorldMap()
          if (this.mapLoadController === controller) this.showMap(world)
          return
        }
        if (chooseCountryLevel) {
          if (country !== 'CHN' && !this.mapCatalog) await this.loadMapCatalog()
          if (this.mapLoadController !== controller) return
          const layers = this.mapLayerOptions
          this.mapLevel = (layers.find(layer => layer.level !== 'ADM0') || layers[0])?.level || 'ADM0'
        }
        if (parent?.level === this.mapLevel || (this.mapLevel === 'ADM0' && focus)) return
        const layer = this.mapLayer
        if (!layer?.url) throw new Error('当前层级缺少边界')
        const scopedChinaLayer = country === 'CHN' && parent && ['ADM2', 'ADM3'].includes(this.mapLevel)
        const url = scopedChinaLayer
          ? `/maps/dashboard-china-${this.mapLevel}-${parent.feature.properties.shapeID}.json`
          : layer.url
        const response = await fetch(mapAssetUrl(url), { signal: controller.signal })
        if (!response.ok) throw new Error('地图资源加载失败')
        let geoJson = await response.json()
        if (this.mapLoadController !== controller) return
        if (country === 'CHL' && layer.level === 'ADM1') geoJson = normalizeChileRegionNames(geoJson)
        if (country !== 'CHN') {
          if (!this.chinaLandGeometry) {
            const chinaResponse = await fetch(mapAssetUrl('/maps/dashboard-china-land.geojson'), { signal: controller.signal })
            if (!chinaResponse.ok) throw new Error('中国边界校验数据加载失败')
            this.chinaLandGeometry = markRaw((await chinaResponse.json()).features[0].geometry)
          }
          geoJson = prioritizeChinaBoundary(geoJson, this.chinaLandGeometry)
        }
        if (this.mapLoadController !== controller) return
        if (parent && country !== 'CHN') geoJson = filterDashboardRegionFeatures(geoJson, parent.feature)
        if (!geoJson.features.length) {
          this.mapError = '当前区域暂无该层级的边界数据。'
          return
        }
        this.showMap(geoJson)
      } catch {
        if (this.mapLoadController !== controller) return
        this.mapError = country ? '行政区边界加载失败，可重试或返回全球。' : '本地地图加载失败，请重试。'
      } finally {
        window.clearTimeout(timeout)
        if (this.mapLoadController === controller) this.mapLoading = false
      }
    },
    loadMapCatalog() {
      if (this.catalogRequest) return this.catalogRequest
      if (this.mapCatalog && this.worldMapData) return Promise.resolve()
      this.catalogLoading = true
      this.mapCatalogError = ''
      const loadCountries = async () => {
        if (this.mapCatalog) return
        const response = await fetch(mapAssetUrl('/maps/dashboard-boundaries.json'), { signal: AbortSignal.timeout(45000) })
        if (!response.ok) throw new Error('目录加载失败')
        this.mapCatalog = markRaw(await response.json())
      }
      // 两者并行，目录一旦可用即可选择；世界地图与全球视图共用同一个请求。
      this.catalogRequest = Promise.all([loadCountries(), this.loadWorldMap()]).catch(() => {
        this.mapCatalogError = '行政区目录加载失败，仍可点击全球底图定位国家和地区。'
      }).finally(() => { this.catalogLoading = false; this.catalogRequest = null })
      return this.catalogRequest
    },
    loadWorldMap() {
      if (this.worldMapData) return Promise.resolve(this.worldMapData)
      if (!this.worldRequest) {
        this.worldRequest = fetch(mapAssetUrl('/maps/dashboard-world.geojson'), { signal: AbortSignal.timeout(45000) }).then(async response => {
          if (!response.ok) throw new Error('全球地图加载失败')
          const geoJson = markRaw(prepareDashboardWorld(await response.json()))
          this.worldCountries = dashboardWorldCountries(geoJson)
          this.worldCountryBounds = dashboardCountryBounds(geoJson)
          this.worldMapData = geoJson
          return geoJson
        }).finally(() => { this.worldRequest = null })
      }
      return this.worldRequest
    },
    changeMapCountry(country) {
      this.mapCountry = country
      this.mapRegionPath = []
      this.mapLevel = 'ADM0'
      return this.loadMap(true)
    },
    changeMapLevel(level) {
      this.mapRegionPath = []
      this.mapLevel = level
      return this.loadMap()
    },
    drillUpMap() {
      const parent = this.mapRegionPath.at(-1)
      if (!parent) return this.changeMapCountry('')
      this.mapRegionPath = this.mapRegionPath.slice(0, -1)
      this.mapLevel = parent.level
      return this.loadMap()
    },
    openMapCountry(name) {
      if (!this.mapCountry) {
        const country = this.worldCountries[name]
        if (country) return this.changeMapCountry(country)
        return
      }
      if (this.mapLoading || this.mapError) return
      const feature = this.mapFeatureIndex[name]
      if (!feature) return
      const next = this.nextMapLayer
      if (!next && (this.mapLevel === 'ADM0' || this.mapRegionPath.at(-1)?.feature === feature)) {
        this.$refs.heatmap?.recenter?.()
        return
      }
      this.mapRegionPath = [...this.mapRegionPath, { level: this.mapLevel, name: this.mapRegionNames[name], feature }]
      if (next) this.mapLevel = next.level
      return this.loadMap()
    },
    queryParams() {
      return {
        projectId: this.filters.projectId,
        ruleCode: (this.filters.ruleCode || '').trim(),
        ruleName: (this.filters.ruleName || '').trim(),
        startTime: this.filters.startTime,
        endTime: this.filters.endTime
      }
    },
    syncDateRange() {
      if (!Array.isArray(this.dateRange) || this.dateRange.length !== 2 || !this.dateRange.every(Boolean)) {
        this.rangeError = '请选择完整的统计时间'
        return false
      }
      this.filters.startTime = this.dateRange[0]
      this.filters.endTime = this.dateRange[1]
      const result = validateDashboardRange(
        this.filters.startTime, this.filters.endTime
      )
      this.rangeError = result.message
      return result.valid
    },
    refreshAll() {
      if (!this.syncDateRange()) return Promise.resolve()
      this.filters.ruleCode = (this.filters.ruleCode || '').trim()
      this.filters.ruleName = (this.filters.ruleName || '').trim()
      if (this.appliedFilters && this.filtersChanged) {
        for (const section of Object.values(this.sections)) section.data = {}
      }
      this.appliedFilters = this.queryParams()
      writeDashboardFilters(window.sessionStorage, this.filters)
      return Promise.allSettled([
        this.loadApplications(),
        this.loadOperations(),
        this.loadGovernance()
      ])
    },
    loadApplications() {
      return this.loadSection('applications', getDashboardApplications)
    },
    loadOperations() {
      return this.loadSection('operations', getDashboardOperations)
    },
    loadGovernance() {
      return this.loadSection('governance', getDashboardGovernance)
    },
    async loadSection(key, loader) {
      const section = this.sections[key]
      const requestId = (section.requestId || 0) + 1
      section.requestId = requestId
      section.loading = true
      section.error = ''
      try {
        const response = await loader({ ...(this.appliedFilters || this.queryParams()) })
        if (section.requestId !== requestId) return
        section.data = response.data || {}
        section.loaded = true
      } catch (error) {
        if (section.requestId === requestId) section.error = error.message || '加载失败'
      } finally {
        if (section.requestId === requestId) section.loading = false
      }
    },
    resetFilters() {
      this.filters = defaultDashboardFilters()
      this.dateRange = [this.filters.startTime, this.filters.endTime]
      return this.refreshAll()
    },
    fetchRuleCodeOptions({ query, pageNum, pageSize }) {
      const params = {
        pageNum,
        pageSize,
        ruleCode: query || '',
        ruleName: this.filters.ruleName || ''
      }
      return this.filters.projectId
        ? listProjectDefinitions(this.filters.projectId, { ...params, includeFields: false })
        : listDefinitions(params)
    },
    fetchRuleNameOptions({ query, pageNum, pageSize }) {
      const params = {
        pageNum,
        pageSize,
        ruleCode: this.filters.ruleCode || '',
        ruleName: query || ''
      }
      return this.filters.projectId
        ? listProjectDefinitions(this.filters.projectId, { ...params, includeFields: false })
        : listDefinitions(params)
    },
    handleThemeChange() { this.themeVersion += 1 },
    projectLabel(project) {
      return `${project.projectName || project.projectCode}（${project.projectCode}）`
    },
    number(value) { return Number(value || 0).toLocaleString('zh-CN') },
    money(value) { return Number(value || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 6 }) },
    percent(value) { return `${(Number(value || 0) * 100).toFixed(2)}%` },
    sampleCount(timing) { return Number((timing || {}).sampleCount || 0) },
    timingNote(timing) {
      const value = timing || {}
      return `平均 ${Number(value.avgMs || 0).toFixed(2)} ms · P95 ${Number(value.p95Ms || 0).toFixed(2)} ms · P99 ${Number(value.p99Ms || 0).toFixed(2)} ms`
    },
    timingOption(timing) {
      void this.themeVersion
      return distributionBarOption(((timing || {}).distribution || {}).items || [])
    },
    emptyDistribution(distribution) {
      return !distribution || !Number(distribution.validCount || 0)
    },
    distributionNote(distribution) {
      const value = distribution || {}
      return `有效 ${this.number(value.validCount)}，排除 ${this.number(value.excludedCount)}`
    }
  }
}
</script>

<style scoped>
.dashboard-page {
  display: grid;
  align-content: start;
  gap: 16px;
}

.dashboard-heading { margin-bottom: 0; }

.dashboard-heading-line {
  display: flex;
  align-items: center;
  min-width: 0;
  white-space: nowrap;
}

.dashboard-heading-line .hint-title {
  color: var(--tianshu-info-text);
  flex: 0 0 auto;
  font-size: 14px;
  font-weight: 600;
}

.dashboard-heading-divider {
  flex: 0 0 auto;
  width: 1px;
  height: 14px;
  margin: 0 12px;
  background: var(--tianshu-info-border);
}

.dashboard-heading-line .hint-text {
  min-width: 0;
  overflow: hidden;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
  text-overflow: ellipsis;
}

.dashboard-basis {
  margin: 0 0 12px;
  line-height: 1.6;
  font-size: 12px;
  color: var(--tianshu-text-secondary);
  overflow-wrap: anywhere;
}
.dashboard-basis strong { margin-left: 8px; color: var(--el-color-primary); }
.dashboard-filters {
  display: flex;
  align-items: flex-start;
  gap: 16px;
  padding-bottom: 10px;
  margin-bottom: 0;
}

.dashboard-filter-form {
  display: flex;
  flex: 1 1 auto;
  flex-wrap: wrap;
  min-width: 0;
  row-gap: 8px;
}

:deep(.dashboard-filter-form .el-form-item) {
  margin-bottom: 0;
}

.dashboard-settings-button {
  flex: 0 0 auto;
  margin-left: auto;
}

.dashboard-sections {
  display: grid;
  gap: 18px;
}

.dashboard-warning {
  margin-bottom: 14px;
}

.dashboard-metrics {
  display: grid;
  grid-template-columns: repeat(4, minmax(150px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

:deep(.dashboard-metric) {
  display: grid;
  gap: 8px;
  min-height: 88px;
  padding: 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 12px;
  background: var(--tianshu-bg-subtle);
}

:deep(.dashboard-metric span) {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

:deep(.dashboard-metric strong) {
  color: var(--el-color-primary);
  font-size: 25px;
  line-height: 1;
}

:deep(.dashboard-metric[data-tone="success"] strong) { color: var(--el-color-success); }
:deep(.dashboard-metric[data-tone="warning"] strong) { color: var(--el-color-warning); }
:deep(.dashboard-metric[data-tone="danger"] strong) { color: var(--el-color-danger); }
:deep(.dashboard-metric[data-tone="muted"] strong) { color: var(--el-text-color-secondary); }

.dashboard-chart-grid,
.dashboard-operation-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.dashboard-distribution-grid {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.dashboard-map-layout {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.8fr) minmax(0, 1fr);
  gap: 14px;
  align-items: stretch;
}

.dashboard-operation-grid {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}

:deep(.dashboard-chart-card) {
  min-width: 0;
  padding: 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 12px;
  background: var(--tianshu-bg-subtle);
}

:deep(.dashboard-chart-card header) {
  margin-bottom: 8px;
}

:deep(.dashboard-chart-card h3) {
  margin: 0;
  color: var(--el-text-color-primary);
  font-size: 15px;
}

:deep(.dashboard-chart-card header p) {
  margin: 5px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.dashboard-chart-card--wide {
  grid-column: 1 / -1;
}

.dashboard-map-layout .dashboard-chart-card--wide {
  grid-column: auto;
}

.dashboard-map-side,
.dashboard-map-center {
  min-width: 0;
}

.dashboard-map-side :deep(.dashboard-chart-shell),
.dashboard-map-center :deep(.dashboard-chart-shell) {
  min-height: 420px;
}

.dashboard-map-center { container: map-controls / inline-size; }
.dashboard-map-toolbar, .dashboard-map-filters, .dashboard-map-navigation {
  display: flex;
  align-items: center;
  gap: 6px;
}
.dashboard-map-toolbar { margin-bottom: 12px; }
.dashboard-map-filters { flex: 1; min-width: 0; }
.dashboard-map-filters > .el-select, .dashboard-map-filters > .el-select-v2 {
  flex: 1;
  min-width: 0;
  max-width: 210px;
}
.dashboard-map-toolbar .el-button { margin-left: 0; padding-inline: 8px; }
.dashboard-map-toolbar .dashboard-map-reset { margin-left: auto; }

@container map-controls (max-width: 500px) {
  .dashboard-map-toolbar { flex-wrap: wrap; }
  .dashboard-map-navigation { order: 1; flex-basis: 100%; }
}

.dashboard-map-error {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

:deep(.dashboard-resource-count) {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  padding: 18px 0;
  color: var(--el-text-color-secondary);
}

:deep(.dashboard-resource-count strong) {
  color: var(--el-color-primary);
  font-size: 28px;
}

:deep(.dashboard-resource-stats) {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

:deep(.dashboard-resource-stats span) {
  display: flex;
  justify-content: space-between;
  gap: 8px;
}

:deep(.dashboard-resource-stats b) { color: var(--el-text-color-primary); }

.dashboard-inline-metric {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.dashboard-inline-metric strong { color: var(--el-color-primary); font-size: 20px; }

.billing-amounts {
  display: grid;
  gap: 10px;
  padding-top: 16px;
}

.dashboard-billing-summary {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  margin-top: 14px;
}

.dashboard-billing-summary span {
  display: grid;
  gap: 5px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.dashboard-billing-summary strong {
  color: var(--el-text-color-primary);
  font-size: 18px;
}

.billing-amounts > div {
  display: flex;
  justify-content: space-between;
  padding: 12px;
  border-radius: 8px;
  background: var(--el-bg-color);
}

.billing-amounts strong { color: var(--el-color-primary); }

.dashboard-chart-grid { container-type: inline-size; }
@container (max-width: 1100px) {
  .dashboard-map-layout { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .dashboard-map-center { grid-column: 1 / -1 !important; grid-row: 1; }
}
@container (max-width: 620px) {
  .dashboard-map-layout { grid-template-columns: minmax(0, 1fr); }
}
@media (max-width: 1200px) {
  .dashboard-metrics { grid-template-columns: repeat(2, minmax(150px, 1fr)); }
  .dashboard-operation-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }

}

@media (max-width: 760px) {
  .dashboard-metrics,
  .dashboard-chart-grid,
  .dashboard-operation-grid,
  .dashboard-distribution-grid,
  .dashboard-map-layout { grid-template-columns: 1fr; }
  .dashboard-chart-card--wide { grid-column: auto; }
  .dashboard-map-center { grid-column: auto !important; }
}
</style>
