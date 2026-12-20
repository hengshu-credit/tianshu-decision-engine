<template>
  <section v-if="allowed()" class="ts-ai-chat" :class="{ 'is-full': full }">
    <header class="ts-chat-head">
      <div class="title">
        <TianshuAiLogo class="ts-chat-icon" />天枢助手
        <span v-if="full && (!s.messages.length || showBrowser)" class="ts-chat-subtitle">场景清单</span>
      </div>
      <div class="actions">
        <button
          v-if="s.messages.length"
          class="ts-head-link"
          type="button"
          :title="browserLabel"
          @click="showBrowser = !showBrowser"
        >
          <app-icon :name="showBrowser ? 'ChatLineSquare' : 'Grid'" />
          <span>{{ browserLabel }}</span>
        </button>
        <button class="ts-new" type="button" title="新建会话" :disabled="busy" @click="clear">
          <app-icon name="Plus" /><span>新建会话</span>
        </button>
        <button type="button" title="搜索历史会话" aria-label="搜索历史会话" @click="s.dialog = 'search'">
          <app-icon name="Search" />
        </button>
        <button type="button" title="助手设置" aria-label="助手设置" @click="s.dialog = 'settings'">
          <app-icon name="Setting" />
        </button>
        <button
          type="button"
          title="右侧工作区"
          aria-label="右侧工作区"
          :aria-pressed="rightSidebarVisible"
          @click="toggleRightSidebar()"
        >
          <app-icon name="FolderOpened" />
        </button>
        <button
          v-if="!full"
          type="button"
          title="在工作台打开"
          aria-label="在工作台打开"
          @click="router.push('/ai')"
        >
          <app-icon name="FullScreen" />
        </button>
        <button v-if="!full" type="button" title="关闭助手" aria-label="关闭助手" @click="emit('close')">
          <app-icon name="Close" />
        </button>
        <button v-else-if="s.source" type="button" title="返回业务页侧栏" aria-label="返回业务页侧栏" @click="returnToSide">
          <app-icon name="Switch" />
        </button>
      </div>
    </header>
    <div class="ts-chat-body">
      <slot name="history" :clear="clear" :resume="resume" :locked="busy || s.officePending" />
      <div class="ts-chat-content-shell">
        <div
          ref="chatContent"
          class="ts-chat-content"
          @pointerdown="clearAnchorNavigation"
          @scroll.passive="syncThreadPosition"
        >
        <div v-if="!full && s.messages.length && !showBrowser" class="ts-location">
          <app-icon name="Location" />{{ s.source?.title }}
        </div>
        <ScenarioBrowser
          v-if="!s.messages.length || showBrowser"
          :key="s.conversation"
          :compact="!full"
          :title="s.source?.title?.split(' · ')[0]"
          :detail="s.source?.pageTitle"
          :position="s.source?.position"
          :name="s.source?.name"
          :path="s.source?.path"
          :selected="s.refs.at(-1)"
          @choose="askQuestion"
        />
        <div v-else class="ts-conversation-stage">
          <div class="ts-thread-shell">
            <div class="thread" aria-live="polite">
              <div class="ts-thread-content">
                <article
                  v-for="(m, i) in s.messages"
                  :key="i"
                  :data-message-index="i"
                >
            <div v-if="!m.local && editingMessage !== m" class="ts-user-turn">
              <div class="user-msg">
                {{ m.text
                }}<small v-if="m.names.length || m.labels.length">{{
                  [...m.names, ...m.labels].join(' · ')
                }}</small>
              </div>
              <div class="ts-user-actions" aria-label="问题操作">
                <button
                  type="button"
                  class="ts-user-action"
                  :aria-label="'复制问题 ' + m.text"
                  title="复制问题"
                  @click="copyAnchor(m.text)"
                >
                  <app-icon name="CopyDocument" aria-hidden="true" />
                </button>
                <button
                  type="button"
                  class="ts-user-action"
                  :aria-label="'编辑问题 ' + m.text"
                  title="编辑问题"
                  :disabled="busy || s.archived || m.pending"
                  @click="startEdit(m)"
                >
                  <app-icon name="Edit" aria-hidden="true" />
                </button>
                <div v-if="messageVersionCount(m) > 1" class="ts-version-switch" aria-label="问题版本">
                  <button
                    type="button"
                    class="ts-version-arrow"
                    :aria-label="'上一版本，第 ' + messageVersionIndex(m) + ' 个版本'"
                    :disabled="busy || messageVersionIndex(m) === 0"
                    @click="changeMessageVersion(m, -1)"
                  >
                    <app-icon name="ArrowLeft" aria-hidden="true" />
                  </button>
                  <span>{{ messageVersionIndex(m) + 1 }} / {{ messageVersionCount(m) }}</span>
                  <button
                    type="button"
                    class="ts-version-arrow"
                    :aria-label="'下一版本，第 ' + (messageVersionIndex(m) + 2) + ' 个版本'"
                    :disabled="busy || messageVersionIndex(m) >= messageVersionCount(m) - 1"
                    @click="changeMessageVersion(m, 1)"
                  >
                    <app-icon name="ArrowRight" aria-hidden="true" />
                  </button>
                </div>
              </div>
            </div>
            <div v-if="editingMessage === m" class="ts-inline-editor" role="group" aria-label="编辑已提交的问题">
              <div v-if="s.files.length" class="ts-inline-files" aria-label="编辑中的附件">
                <el-tag
                  v-for="(file, index) in s.files"
                  :key="file.name"
                  closable
                  class="ts-inline-file-tag"
                  :title="file.location || file.name"
                  @close="remove(index)"
                >
                  <img
                    v-if="filePreviewUrl(file)"
                    class="ts-compose-file-preview"
                    :src="filePreviewUrl(file)"
                    alt=""
                    aria-hidden="true"
                  />
                  <app-icon v-else name="Document" />{{ file.sftp ? 'SFTP · ' : '' }}{{ file.name }}
                </el-tag>
              </div>
              <div class="ts-inline-editor-body">
                <textarea
                  ref="editInput"
                  v-model="s.text"
                  aria-label="编辑 AI 消息"
                  maxlength="16000"
                  rows="3"
                  placeholder="修改问题后重新发送"
                  @input="syncAtToken"
                  @paste="handlePaste"
                  @keydown="keydown"
                />
              </div>
              <div class="ts-inline-editor-actions">
                <input
                  ref="editFilePicker"
                  type="file"
                  multiple
                  hidden
                  aria-label="选择编辑附件"
                  :accept="attachmentFormats"
                  @change="uploadEdit"
                />
                <el-dropdown trigger="click" :disabled="busy || s.officePending" @command="selectEditFileSource">
                  <el-button link title="为修改后的问题添加附件">
                    <app-icon name="Paperclip" />上传文件<app-icon name="ArrowDown" />
                  </el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="local">本地文件</el-dropdown-item>
                      <el-dropdown-item v-if="canRead" command="sftp">SFTP 文件</el-dropdown-item>
                      <el-dropdown-item command="conversation">会话文件</el-dropdown-item>
                      <el-dropdown-item command="office">Office / PDF</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <span class="ts-inline-editor-hint">修改后将重新请求回答</span>
                <div class="ts-inline-editor-buttons">
                  <el-button @click="cancelEdit">取消</el-button>
                  <el-button type="primary" :loading="authorizing" :disabled="busy || !s.text.trim()" @click="submit">
                    <app-icon v-if="!authorizing" name="Promotion" aria-hidden="true" />发送
                  </el-button>
                </div>
              </div>
            </div>
            <strong class="ts-answer-title"><TianshuAiLogo :animated="m.pending" />{{ m.model }}</strong>
            <template v-if="m.answer && !m.local">
              <details v-if="s.settings.summary && !m.historical" class="meta" :open="s.settings.expanded">
                <summary>分析依据</summary>
                <div>
                  {{
                    [
                      m.context && (m.context.type === 'RULE' ? '规则 ' : '模型 ') + m.context.id,
                      ...m.labels,
                      ...m.names,
                    ]
                      .filter(Boolean)
                      .join(' · ') || '本次输入及当前会话'
                  }}
                </div>
              </details>
              <details v-if="s.settings.steps && !m.historical" class="meta" :open="s.settings.expanded">
                <summary>
                  {{ m.unchanged ? '未压缩 · 已保留原对话' : '执行完成 · ' + m.steps.length + ' 步' }}
                </summary>
                <div v-for="step in m.steps" :key="step">{{ step }}</div>
                <small>{{ m.status }}</small>
              </details>
            </template>
            <div v-else-if="!m.local" :class="{ failure: m.failed }" class="meta" role="status">
              {{ m.status }}<template v-if="m.pending"> · {{ elapsed }} 秒</template>
              <el-button v-if="m.failed && !s.archived" link :disabled="busy" @click="startEdit(m)"
                >重新编辑</el-button
              >
            </div>
            <button
              v-if="!m.local && !m.historical && (m.pending || m.trace?.length)"
              type="button"
              class="ts-trace-link"
              :aria-expanded="traceVisible(m)"
              @click="toggleTrace(m)"
            >
              <app-icon name="Operation" aria-hidden="true" />查看 Harness 执行轨迹 · {{ m.trace?.length || 0 }} 个事件
            </button>
            <HarnessTraceLive
              v-if="!m.local && !m.historical && (m.pending || m.trace?.length) && traceVisible(m)"
              :trace="m.trace"
              :pending="m.pending"
            />
            <div v-if="m.partial" class="answer ts-stream-text">{{ m.partial }}</div>
            <RichReply v-else-if="m.answer" class="answer" :text="m.answer" />
            <WorkspaceAction
              v-if="m.workspaceAction && !m.historical"
              :action="m.workspaceAction"
              :enabled="canExecute(s, m.workspaceAction.task.kind)"
              :busy="busy || s.officePending"
              :archived="s.archived"
              @run="executeWorkspace(s, m)"
              @cancel="Object.assign(m.workspaceAction, { started: true, error: '已取消' })"
              @quote="follow(m, $event)"
            />
            <div v-if="m.engineAction && !canRunAction(m.engineAction)" class="notice">
              当前模式或工具权限不允许此操作。
            </div>
            <EngineAction
              v-else-if="m.engineAction && !m.historical && !s.archived"
              :key="s.conversation + ':' + i"
              :action="m.engineAction"
              @append="updateAction(m, $event)"
              @follow="follow(m, $event)"
            />
            <ChangeJournal
              v-if="m.historical && m.changes?.length"
              :changes="m.changes"
              :turn-id="m.turnId"
              @update="m.changes = $event"
            />
            <div
              v-for="(file, index) in m.files"
              :key="index"
              class="actions ts-delivery ts-context-target"
              @contextmenu.prevent="openFileContextMenu($event, file)"
            >
              <button
                type="button"
                class="ts-office-file"
                :disabled="busy"
                :title="'右键选择文件操作：' + file.name"
                @click="workspace.open(file)"
              >
                <app-icon name="Document" />
                <span>{{ file.name }}
                  <small>{{ fileStatus(file) || (file.generated ? 'AI 生成' : file.sftp ? 'SFTP 引用' : '上传文件') }}</small>
                </span>
              </button>
            </div>
            <template v-if="m.answer">
              <el-button
                v-for="target in m.targets"
                :key="target.key"
                size="small"
                link
                type="primary"
                @click="locate(target)"
                >定位{{ target.label }}</el-button
              >
            </template>
            <el-button
              v-if="m.answer && m.context"
              size="small"
              link
              type="primary"
              @click="openSource(m.context)"
              >查看引用来源</el-button
            >
                </article>
              </div>
            </div>
          </div>
      </div>
        <div v-if="s.archived" class="compose actions">
          <span>此会话已归档，恢复后可继续提问。</span>
          <el-button type="primary" :disabled="busy" @click="restoreCurrent">恢复会话</el-button>
          <el-button @click="s.dialog = 'archive'">查看归档聊天</el-button>
        </div>
        <div
          v-else
          ref="compose"
          class="compose"
          :style="composerResized && composerHeight ? { '--ts-compose-height': composerHeight + 'px' } : undefined"
        >
          <div
            v-if="threadNavigationVisible"
            class="ts-thread-nav"
            :class="{ 'is-attention': threadLoadingVisible || !threadAtBottom, 'is-loading': threadLoadingVisible }"
            role="status"
            aria-label="会话滚动位置"
          >
            <button
              type="button"
              class="ts-thread-jump"
              :class="{ 'is-loading': threadLoadingVisible }"
              :aria-label="threadJumpLabel"
              :title="threadJumpLabel"
              @click="jumpThread(threadJumpTarget)"
            >
              <span v-if="threadLoadingVisible" class="ts-thread-loader" aria-hidden="true"><span></span></span>
              <app-icon v-else :name="threadJumpTarget === 'bottom' ? 'ArrowDown' : 'ArrowUp'" aria-hidden="true" />
              <span class="ts-thread-jump-label">{{ threadJumpLabel }}</span>
            </button>
          </div>
          <div v-if="atCandidates.length" class="commands ts-file-references" role="listbox" aria-label="文件引用">
            <button
              v-for="(candidate, index) in atCandidates"
              :key="candidate.path"
              type="button"
              :class="{ active: index === atCursor }"
              role="option"
              :aria-selected="index === atCursor"
              @mousedown.prevent
              @click="selectAtCandidate(candidate)"
            >
              <b><app-icon :name="candidate.kind === 'directory' ? 'Folder' : 'Document'" />@{{ candidate.path }}</b>
              <span>{{ candidate.label }}</span>
            </button>
          </div>
          <div v-else-if="matches.length" class="commands" role="listbox" aria-label="快捷命令">
            <button
              v-for="([cmd, desc], i) in matches"
              :key="cmd"
              type="button"
              :class="{ active: i === cursor }"
              role="option"
              :aria-selected="i === cursor"
              @mousedown.prevent
              @click="selectCommand(cmd)"
            >
              <b>{{ cmd }}</b
              >{{ desc }}
            </button>
          </div>
          <div v-if="s.loaded && !s.models.length" class="notice">
            暂无可用模型，请在右上角助手设置中添加模型供应商。
          </div>
          <div
            v-if="composerHeight"
            class="ts-compose-resizer"
            role="separator"
            tabindex="0"
            aria-orientation="horizontal"
            aria-label="调整输入框高度"
            :aria-valuemin="composerMinHeight"
            :aria-valuemax="composerMaxHeight"
            :aria-valuenow="composerHeight"
            title="拖动调整输入框高度，双击恢复最低高度"
            @pointerdown.prevent="startComposerResize"
            @lostpointercapture="finishComposerResize"
            @keydown.up.prevent="setComposerHeight(composerHeight + 32)"
            @keydown.down.prevent="setComposerHeight(composerHeight - 32)"
            @keydown.home.prevent="setComposerHeight(composerMinHeight)"
            @keydown.end.prevent="setComposerHeight(composerMaxHeight)"
            @dblclick="setComposerHeight(composerMinHeight)"
          ><span aria-hidden="true"></span></div>
          <div class="ts-composer-box">
            <div v-if="s.tool" class="tool-form">
              <div class="actions">
                <strong>调用 {{ selectedTool?.label || s.tool }}</strong>
                <el-button v-if="selectedTool?.engine" link :disabled="busy" @click="inspectOnly"
                  >在本页查看</el-button
                >
                <el-button link @click="s.tool = ''">移除</el-button>
              </div>
              <small v-if="selectedTool?.url">{{ selectedTool.url }}</small>
              <el-input v-model="s.args" type="textarea" :rows="2" placeholder="工具参数 JSON" />
              <el-input
                v-if="selectedTool?.auth === 'bearer'"
                type="password"
                v-model="bearer"
                autocomplete="off"
                placeholder="本次调用的 Bearer Token"
              />
              <template v-if="selectedTool?.oauth">
                <el-input v-model="clientId" placeholder="OAuth 公共客户端 ID" />
                <el-input v-model="scope" placeholder="Scope（空格分隔）" />
                <small>回调地址 {{ redirect }}</small>
                <el-button @click="discover" size="small">发现授权服务</el-button>
                <small v-if="metadata">签发方 {{ metadata.issuer }}，发送时将打开授权窗口</small>
              </template>
            </div>
            <div v-if="!editingMessage" class="actions tags ts-compose-selection" :class="{ 'has-selection': hasComposerSelection }">
              <el-tag v-if="s.receipt" closable @close="s.receipt = null"
                >{{ s.receipt.workspace ? '工具' : '引擎' }}回执 · {{ s.receipt.title }}</el-tag
              >
              <el-tag
                v-for="id in links"
                :key="id"
                :closable="!busy"
                @close="s.text = s.text.replaceAll(conversationLink(id), '')"
              >
                引用会话 · {{ sessionTitle(id) }}
              </el-tag>
              <el-tag
                v-for="(file, i) in s.files"
                :key="file.name"
                :closable="!s.controller"
                @close="remove(i)"
                class="ts-compose-file-tag"
                :title="file.location || file.name"
              >
                <button
                  type="button"
                  class="ts-file-view"
                  :aria-label="'预览 ' + file.name"
                  @click="workspace.open(file)"
                >
                  <img
                    v-if="filePreviewUrl(file)"
                    class="ts-compose-file-preview"
                    :src="filePreviewUrl(file)"
                    alt=""
                    aria-hidden="true"
                  />
                  <app-icon v-else name="View" />
                  <span>{{ file.sftp ? 'SFTP · ' : '' }}{{ file.name }}</span>
                </button>
              </el-tag>
              <button
                v-if="s.refs.length > 1"
                class="ts-ref-count"
                type="button"
                :disabled="busy"
                @click="s.refs = []"
                title="清空全部引用"
              >
                {{ s.refs.length }} 个元素 · 清空
              </button>
              <button
                v-for="(ref, i) in s.refs"
                :key="ref.key"
                class="ts-selected"
                type="button"
                :disabled="busy"
                :title="ref.label + (ref.tag ? ' · ' + ref.tag : '')"
                :aria-label="'移除引用 ' + ref.label"
                @click="s.refs.splice(i, 1)"
              >
                <app-icon name="Aim" /><span
                  >{{ ref.label }}{{ ref.tag ? ' · ' + ref.tag + ' ' + (i + 1) : '' }}</span
                ><app-icon name="Close" />
              </button>
              <el-tag v-if="skillLabel" closable @close="removeSkill"
                >{{ s.skill ? 'Skill' : '自动匹配' }} · {{ skillLabel }}</el-tag
              >
            </div>
            <div class="actions quick">
              <input
                ref="filePicker"
                type="file"
                multiple
                hidden
                @change="upload"
                aria-label="选择本地附件"
                :accept="attachmentFormats"
              />
              <el-dropdown trigger="click" :disabled="busy || Boolean(editingMessage) || s.officePending" @command="selectFileSource">
                <el-button link :title="canWrite ? '支持本地、剪贴板、SFTP、会话文件和 Office/PDF' : '支持本地和剪贴板文件，仅用于本次会话'">
                  <app-icon name="Paperclip" />上传文件<app-icon name="ArrowDown" />
                </el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="local">本地文件</el-dropdown-item>
                    <el-dropdown-item v-if="canRead" command="sftp">SFTP 文件</el-dropdown-item>
                    <el-dropdown-item command="conversation">会话文件</el-dropdown-item>
                    <el-dropdown-item command="office">Office / PDF</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
              <button
                v-for="kind in availableWorkspace" :key="kind" type="button"
                  :disabled="busy || Boolean(editingMessage) || (kind === 'terminal' && readOnly)" :aria-pressed="s.workspaceTool === kind"
                :title="kind === 'terminal' && readOnly ? '只读和计划模式下不可用' : workspaceLabels[kind]"
                @click="selectWorkspace(kind)"
              >{{ kind === 'browser' ? '浏览器' : '终端' }}</button>
              <div class="ts-picker-actions">
                <button
                  type="button"
                  aria-label="点选元素"
                  :title="s.source ? '在' + s.source.title + '中点选' : '选择业务页并点选'"
                  :disabled="busy || Boolean(editingMessage)"
                  @click="pick"
                >
                  <svg
                    viewBox="0 0 20 20"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.6"
                    stroke-linejoin="round"
                    aria-hidden="true"
                  >
                    <path stroke-dasharray="2 2" d="M3 17V3h14v11" />
                    <path d="M8 8l2 9 2.25-4.75L17 10zM12.5 12.5 18 18" /></svg
                  >点选元素
                </button>
                <button
                  v-if="s.source"
                  type="button"
                  title="更换点选页面"
                  aria-label="更换点选页面"
                  :disabled="busy || Boolean(editingMessage)"
                  @click="mode = '选择天枢页面'"
                >
                  <app-icon name="ArrowDown" />
                </button>
              </div>
              <button
                type="button"
                class="ts-page-toggle"
                aria-label="引用页面"
                :disabled="busy || Boolean(editingMessage)"
                :aria-pressed="s.page"
                :title="referenceHint"
                @click="mode = '引用页面'"
              >
                <app-icon :name="s.page ? 'CircleCheckFilled' : 'Connection'" />
                <span>{{ s.page ? '已引用 · ' + s.referencedPage?.title : '引用页面' }}</span>
                <app-icon name="ArrowDown" />
              </button>
            </div>
            <div class="editor">
              <textarea
                :value="editingMessage ? '' : s.text"
                ref="input"
                aria-label="输入 AI 消息"
                :disabled="Boolean(editingMessage)"
                maxlength="16000"
                rows="2"
                :placeholder="
                  s.settings.enter
                    ? '输入问题或 / 命令，Shift + Enter 换行'
                    : '输入问题或 / 命令，Ctrl + Enter 发送'
                "
                @input="updateComposerText"
                @paste="handlePaste"
                @keydown="keydown"
              />
              <div class="actions ts-editor-actions">
                <PermissionMenu ref="permissions" v-model="s.permissionMode" :disabled="busy || Boolean(editingMessage) || s.officePending" />
                <div class="ts-send-group">
                  <button
                    type="button"
                    class="ts-network-toggle"
                    role="switch"
                    aria-label="智能搜索"
                    :aria-checked="s.networkAccess"
                    :disabled="busy || Boolean(editingMessage) || !networkAvailable"
                    :title="networkTitle"
                    @click="setNetworkAccess(!s.networkAccess)"
                  >
                    <app-icon name="Search" class="ts-network-icon" aria-hidden="true" />
                    智能搜索
                  </button>
                  <ModelControls
                    ref="modelControls"
                    :models="s.models"
                    :model-key="s.model"
                    :effort="s.effort"
                    :disabled="busy || Boolean(editingMessage) || s.loading"
                    @model="changeModel(s, $event)"
                    @effort="s.effort = $event"
                  />
                  <el-button v-if="s.controller" class="send" type="danger"
                    :disabled="s.controller.signal.aborted" @click="stop(s)"
                    ><app-icon name="VideoPause" aria-hidden="true" /><span>停止</span></el-button
                  >
                  <template v-else>
                    <el-button
                      class="send"
                      type="primary"
                      :aria-label="editingMessage ? '发送新问题' : '发送'"
                      :loading="authorizing"
                      :disabled="Boolean(editingMessage) || s.loading || !s.text.trim()"
                      @click="submit"
                      ><app-icon v-if="!authorizing" name="Promotion" aria-hidden="true" /><span v-if="!editingMessage">发送</span></el-button
                    >
                  </template>
                </div>
              </div>
            </div>
          </div>
        </div>
        </div>
        <nav
          v-if="conversationAnchors.length && !showBrowser"
          ref="conversationOutline"
          class="ts-conversation-outline"
          aria-label="本次对话目录"
        >
          <div class="ts-outline-title">本次对话</div>
          <el-tooltip
            v-for="anchor in conversationAnchors"
            :key="anchor.index"
            placement="right-start"
            :visible="hoveredAnchorIndex === anchor.index"
            :manual="true"
            :persistent="true"
            effect="light"
          >
            <template #content>
              <div
                class="ts-outline-tooltip"
                @mouseenter="keepAnchorTooltip"
                @mouseleave="scheduleHideAnchorTooltip"
              >
                <div class="ts-outline-tooltip-text">{{ anchor.text }}</div>
                <button type="button" class="ts-outline-copy" @click.stop="copyAnchor(anchor.text)">
                  <app-icon name="CopyDocument" aria-hidden="true" />复制问题
                </button>
              </div>
            </template>
            <button
              type="button"
              class="ts-conversation-anchor"
              :class="{ active: activeConversationIndex === anchor.index }"
              :aria-label="anchor.preview"
              @mouseenter="showAnchorTooltip(anchor.index)"
              @mouseleave="scheduleHideAnchorTooltip"
              @focus="showAnchorTooltip(anchor.index)"
              @blur="scheduleHideAnchorTooltip"
              @click="jumpToMessage(anchor.index)"
            >
              <span class="ts-outline-anchor-label">{{ anchor.preview }}</span>
            </button>
          </el-tooltip>
        </nav>
      </div>
      <AiRightSidebar
        v-if="rightSidebarVisible"
        :active-tab="rightSidebarTab"
        :messages="s.messages"
        :files="s.files"
        :project-id="rightSidebarProjectId"
        :width="rightSidebarWidth"
        :can-read-builtin="canReadBuiltin"
        :can-read-external="canReadExternal"
        :busy="busy || s.officePending"
        @close="rightSidebarTab = ''"
        @tab="rightSidebarTab = $event"
        @resize="setRightSidebarWidth"
        @open-file="openRightSidebarFile"
        @context-file="openRightSidebarFileContext"
      />
    </div>
    <AiPreferences :busy="busy || s.officePending" @new="clear" @resume="resume" @refresh="reload" />
    <AiContextMenu
      :model-value="fileContextMenu"
      @close="fileContextMenu = null"
      @select="selectFileContext"
    />
    <ConversationFiles ref="workspace" :busy="busy" :can-write="canWrite && !s.archived" @office="office.openFile($event)" />
    <OfficeWorkspace
      ref="office"
      :can-read="canRead"
      :can-write="canWrite"
      @compose="input?.focus()"
      @sftp="sftpMode = 'office'"
    />
    <AiSftpPicker
      v-if="canRead && sftpMode"
      :office="sftpMode === 'office'"
      :existing="s.files"
      :builtin="canReadBuiltin"
      :external="canReadExternal"
      @cancel="sftpMode = ''"
      @select="addSelected"
    />
    <el-dialog
      v-model="dialog"
      :title="mode"
      width="580px"
      class="resizable-config-dialog ts-ai-dialog"
      append-to-body
    >
      <template v-if="mode === '选择天枢页面' || mode === '引用页面'">
        <p v-if="mode === '引用页面'">点击标签引用页面，无需跳转。普通页面只引用名称，规则和模型详情会附上已授权的对象信息。</p>
        <template v-else>
          <p>选择页面后点击要引用的元素，按 Esc 取消。要引用节点或连线，请先在天枢打开对应设计器。</p>
          <p v-if="s.refs.length">切换业务页会移除上一页点选的元素。</p>
        </template>
        <template v-for="section in pickPages" :key="section.title">
          <h4 v-if="section.items.length">{{ section.title }}</h4>
          <div class="ts-page-options ts-page-tabs" role="group" :aria-label="section.title">
            <button
              v-for="item in section.items"
              :key="item.fullPath"
              type="button"
              :title="item.title"
              :aria-pressed="mode === '引用页面' ? s.referencedPage?.fullPath === item.fullPath : undefined"
              @click="mode === '引用页面' ? referencePage(item) : selectPage(item.fullPath)"
            >
              <app-icon :name="item.icon || 'Document'" /><span>{{ item.title }}</span>
            </button>
          </div>
        </template>
      </template>
      <template v-else-if="mode === '技能库'">
        <input class="ts-kit-search" type="search" v-model="toolQuery" placeholder="搜索技能和业务场景" />
        <div class="ts-page-options">
          <button
            v-for="skill in matchingSkills"
            :key="skill.key"
            :title="skill.description"
            @click="selectSkill(skill)"
          >
            <app-icon name="MagicStick" />{{ skill.name }}
          </button>
        </div>
        <template v-if="s.settings.skills">
          <p>可在助手设置安装技能，也可从本地或 SFTP 添加 SKILL.md 后选择。</p>
          <el-button v-for="file in skillFiles" :key="file.name" @click="selectSkill(file)">{{
            file.name
          }}</el-button>
        </template>
      </template>
      <template v-else-if="mode === 'MCP服务'">
        <p>选择已配置的 MCP 服务和工具，选中后会附加到下一条消息。</p>
        <template v-for="entry in mcpEntries" :key="entry.id">
          <h4>{{ entry.name }}</h4>
          <div class="ts-page-options">
            <button
              v-for="tool in entry.tools"
              :key="tool.id"
              type="button"
              :title="tool.tool"
              @click="selectMcpTool(tool)"
            >
              <app-icon name="Connection" />{{ tool.tool }}
            </button>
          </div>
        </template>
        <p v-if="!mcpEntries.length">暂无已启用的 MCP 服务，请先在助手设置中添加并启用。</p>
      </template>
      <template v-else>
        <p>服务器浏览器和隔离终端需单独授权。可选择工具后输入任务，也可在命令后直接填写网址或脚本。</p>
        <p v-for="[cmd, desc] in commands" :key="cmd">
          <b>{{ cmd }}</b> · {{ desc }}
        </p>
      </template>
      <template #footer>
        <el-button v-if="mode === '引用页面' && s.page" @click="referencePage(null)">移除引用</el-button>
        <el-button @click="mode = ''">关闭</el-button>
      </template>
    </el-dialog>
  </section>
</template>
<script setup>
import { computed, defineAsyncComponent, ref, nextTick, onMounted, watch, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  attachmentFormats,
  attachmentError,
  clipboardAttachments,
  clipboardFileItems,
  normalizeAttachments,
} from './attachments'
import AiSftpPicker from './AiSftpPicker.vue'
import { useStore } from 'vuex'
import TianshuAiLogo from '@/components/common/TianshuAiLogo.vue'
import ModelControls from './ModelControls.vue'
import PermissionMenu from './PermissionMenu.vue'
import AiPreferences from './AiPreferences.vue'
import AiContextMenu from './AiContextMenu.vue'
import OfficeWorkspace from './OfficeWorkspace.vue'
import ConversationFiles from './ConversationFiles.vue'
import HarnessTraceLive from './HarnessTraceLive.vue'
import ChangeJournal from './ChangeJournal.vue'
import AiRightSidebar from './AiRightSidebar.vue'
import {
  conversationLink,
  canAttach,
  downloadFile,
  exportConversation,
  fileStatus,
  linkedIds,
  messageInputFiles,
} from './conversationFiles'
import ScenarioBrowser from './ScenarioBrowser.vue'
import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { filterMenus, hasPermission } from '@/security/permissionState'
import {
  allowed,
  assistant,
  captureApproval,
  skillChoices,
  suggestedSkill,
  changeModel,
  modelLabel,
  commands,
  contextFor,
  executeWorkspace,
  randomId,
  prepareWorkspace,
  locateReference,
  send,
  stop,
  loadOptions,
  closeConversation,
  archiveConversation,
  switchConversation,
  messageVersionCount,
  messageVersionIndex,
  switchMessageVersion,
  persistVersionState,
} from './session'
import { discoverOAuth, oauthToken } from './oauth.js'
import { listSessions, markSessionRun, savePreferences } from './sessions'
import { engineService, mcpRequest } from './mcp.js'
import { automatic, canUseTool } from './engineGuide'
import { browserOrigins, canExecute, externalNetworkAvailable, workspaceLabels } from './workspaceTools'
import WorkspaceAction from './WorkspaceAction.vue'
const EngineAction = defineAsyncComponent(() => import('./EngineAction.vue'))
import './assistant.css'
const RichReply = defineAsyncComponent(() => import('./RichReply.vue'))
const props = defineProps({ full: Boolean })
const emit = defineEmits(['close'])
const store = useStore()
const showBrowser = ref(false)
const rightSidebarTab = ref('')
const rightSidebarVisible = computed(() => Boolean(rightSidebarTab.value))
const rightSidebarWidth = computed(() => Math.min(720, Math.max(300, Number(s.settings.rightSidebarWidth) || 360)))
const browserLabel = computed(() => (showBrowser.value ? '返回对话' : props.full ? '场景清单' : '推荐问题'))
const modelControls = ref()
const permissions = ref()
const office = ref()
const workspace = ref()
const s = assistant()
const links = computed(() => linkedIds(s.text))
const sessionTitle = (id) => listSessions(s, '', null).find((r) => r.id === id)?.title || '待验证'
const elapsed = ref(0)
watch(
  () => s.controller,
  (controller, _, cleanup) => {
    if (!controller) return
    const update = () => {
      elapsed.value = Math.max(
        0,
        Math.floor((Date.now() - (s.messages.at(-1)?.startedAt || Date.now())) / 1000),
      )
    }
    update()
    const timer = setInterval(update, 1000)
    cleanup(() => clearInterval(timer))
  },
  { immediate: true },
)
const route = useRoute(),
  router = useRouter()
const rightSidebarProjectId = computed(() => {
  const value = route.query?.projectId || route.params?.projectId || route.query?.project
  return /^[1-9]\d*$/.test(String(value || '')) ? String(value) : null
})
function toggleRightSidebar(tab = 'files') {
  rightSidebarTab.value = rightSidebarVisible.value ? '' : tab
}
function setRightSidebarWidth(width) {
  s.settings.rightSidebarWidth = Math.min(720, Math.max(300, Math.round(width)))
  savePreferences(s)
}
const context = computed(() => s.referencedPage ? s.referencedPage.context : props.full ? s.source?.context : contextFor(route))
const referenceHint = computed(() => {
  if (context.value?.revisionId) return '将引用已保存的规则修订。'
  if (context.value) return '将引用当前' + (context.value.type === 'RULE' ? '规则' : '模型') + '的基本信息。'
  return '仅引用页面名称和点选的标签。'
})
const pickPages = computed(() => {
  const open = (store.getters['workspaceTabs/tabs'] || []).flatMap((tab) => {
    if (tab.name === 'AiWorkbench') return []
    const target = router.resolve(tab.fullPath)
    if (target.name === 'AiWorkbench' || target.matched.length < 2 || !hasPermission(target.meta.permission)) return []
    const id = target.params.id || target.params.experimentId
    return [{ fullPath: tab.fullPath, title: tab.detailTitle || tab.title + (id ? ' #' + id : '') }]
  })
  const menus = filterMenus(SIDEBAR_MENUS).filter(
    (item) => item.index !== '/ai' && !open.some((tab) => tab.fullPath === item.index),
  )
  return [
    { title: '已打开的页签', items: open },
    { title: '常用页面', items: menus.map((m) => ({ fullPath: m.index, title: m.label, icon: m.icon })) },
  ]
})
const canReadBuiltin = computed(() => s.sftpRead && hasPermission('builtin-sftp:download'))
const canReadExternal = computed(
  () => s.sftpExternalRead && hasPermission('sftp:view') && hasPermission('sftp:download'),
)
const canRead = computed(() => canReadBuiltin.value || canReadExternal.value)
const readOnly = computed(() => s.permissionMode === 'read-only' || s.planning)
const availableWorkspace = computed(() => [
  ...(browserOrigins(s).length ? ['browser'] : []),
  ...(s.workspace?.terminal ? ['terminal'] : []),
])
const networkAvailable = computed(() => externalNetworkAvailable(s))
const networkTitle = computed(() => networkAvailable.value
  ? (s.networkAccess ? '允许访问已配置的外部网页来源' : '关闭外网，仅访问本机或受限来源')
  : '管理员未配置可访问的外部网页来源')
watch(() => s.planning, (locked) => { if (locked) s.workspaceTool = '' })
function setNetworkAccess(value) {
  if (busy.value) return
  if (value && !networkAvailable.value) return ElMessage.info('当前账户没有可访问的外部网页来源')
  s.networkAccess = Boolean(value)
  if (!s.networkAccess && s.workspaceTool === 'browser' && !browserOrigins(s).length) s.workspaceTool = ''
  ElMessage.success(s.networkAccess ? '智能搜索已开启，本轮允许联网查询。' : '智能搜索已关闭，本轮不访问外部网络。')
}
function selectWorkspace(kind) {
  if (!canExecute(s, kind)) return ElMessage.warning('请检查工具授权和当前模式')
  if (s.tool || s.skill) return ElMessage.warning('请先移除当前工具或技能')
  s.workspaceTool = s.workspaceTool === kind ? '' : kind
  ElMessage.success(s.workspaceTool ? workspaceLabels[kind] + '已开启，可在页面提示中查看范围。' : workspaceLabels[kind] + '已关闭。')
  input.value?.focus()
}
const canWrite = computed(() => !readOnly.value && s.sftpWrite && hasPermission('builtin-sftp:upload', { scope: 'GLOBAL' }))
const chatContent = ref()
const compose = ref()
const composerHeight = ref(0)
const composerMinHeight = ref(0)
const composerResized = ref(false)
const composerResize = ref(null)
const input = ref(),
  filePicker = ref(),
  editInput = ref(),
  editFilePicker = ref()
const editingMessage = ref(null)
const editBackup = ref(null)
const threadAtBottom = ref(true)
const threadScrollTop = ref(0)
const threadScrollDirection = ref('down')
const anchorNavigationTarget = ref(null)
const activeConversationIndex = ref(null)
const hoveredAnchorIndex = ref(null)
let anchorTooltipTimer
const sftpMode = ref(''),
  mode = ref(''),
  cursor = ref(0)
const dialog = computed({
  get: () => Boolean(mode.value),
  set: (v) => {
    if (!v) mode.value = ''
  },
})
const authorizing = computed(() => s.authorizing)
const metadata = ref(),
  scope = ref(''),
  clientId = ref('')
const redirect = new URL('ai-oauth-callback.html', window.location.href).href
const enabledTools = computed(() => s.tools.filter((t) => canUseTool(s, t)))
const canRunAction = (action) => enabledTools.value.some((t) => t.engine && t.tool === action.tool)
const selectedTool = computed(() => enabledTools.value.find((t) => t.id === s.tool))
const bearer = ref('')
const librarySkills = computed(() => skillChoices(s))
const mcpEntries = computed(() =>
  s.entries
    .filter((entry) => entry.kind === 'mcp' && entry.enabled)
    .map((entry) => ({
      ...entry,
      tools: (Array.isArray(entry.tools) ? entry.tools : [])
        .map((name) => enabledTools.value.find((tool) => tool.id === 'client:' + entry.id + ':' + name))
        .filter(Boolean),
    }))
    .filter((entry) => entry.tools.length),
)
const skillLabel = computed(
  () => librarySkills.value.find((skill) => skill.key === (s.skill || suggestedSkill(s)))?.name || s.skill,
)
const hasComposerSelection = computed(() =>
  Boolean(s.receipt || links.value.length || s.files.length || s.refs.length || skillLabel.value),
)
const skillFiles = computed(() => s.files.filter((f) => f.name.toLowerCase().endsWith('.md')))
const busy = computed(() => Boolean(s.engineBusy || s.controller || authorizing.value || s.historyPending))
const previewUrls = new Map()
function previewableImage(file) {
  return /^image\/(png|jpe?g)$/i.test(file?.file?.type || '') || /\.(png|jpe?g)$/i.test(file?.name || '')
}
function filePreviewUrl(file) {
  if (!file?.file || !previewableImage(file)) return ''
  if (!previewUrls.has(file.file)) previewUrls.set(file.file, URL.createObjectURL(file.file))
  return previewUrls.get(file.file)
}
function clearPreviewUrls() {
  for (const url of previewUrls.values()) URL.revokeObjectURL(url)
  previewUrls.clear()
}
const fileContextMenu = ref(null)
function fileIsImage(file) {
  return /^image\/(png|jpe?g)$/i.test(file?.file?.type || '') || /\.(png|jpe?g)$/i.test(file?.name || '')
}
function fileMenuItems(file) {
  const items = [{ key: 'open', label: '打开文件', icon: 'Document' }]
  if (file?.file && fileIsImage(file)) {
    items.push(
      { key: 'copy-image', label: '复制图像', icon: 'CopyDocument' },
      { key: 'download', label: '下载副本', icon: 'Download' },
      { key: 'new-tab', label: '在新标签页中打开图像', icon: 'Link' },
    )
  } else if (file?.file) {
    items.push(
      { key: 'download', label: '下载副本', icon: 'Download' },
      ...(file.binary ? [] : [{ key: 'copy-content', label: '复制文件内容', icon: 'CopyDocument' }]),
    )
  }
  if (file?.file && !s.archived && canAttach(file.name)) items.push({ key: 'attach', label: '添加到聊天', icon: 'Plus' })
  if (file?.generated && file?.file && canWrite.value && !s.archived)
    items.push({ key: 'save', label: '另存到 SFTP', icon: 'FolderOpened' })
  items.push({ separator: true, key: 'separator' }, { key: 'folder', label: '打开文件位置', icon: 'FolderOpened' })
  return items
}
function openFileContextMenu(event, file) {
  if (busy.value || !file) return
  const rect = event.currentTarget?.getBoundingClientRect?.()
  fileContextMenu.value = {
    title: file.name,
    file,
    x: event.clientX || rect?.left || 8,
    y: event.clientY || rect?.bottom || 8,
    items: fileMenuItems(file),
  }
}
async function copyFileImage(file) {
  if (!file?.file || !navigator.clipboard?.write || typeof ClipboardItem === 'undefined')
    return ElMessage.warning('当前浏览器不支持复制图像')
  try {
    await navigator.clipboard.write([new ClipboardItem({ [file.file.type || 'image/png']: file.file })])
    ElMessage.success('图像已复制')
  } catch {
    ElMessage.warning('复制图像失败，请下载后操作')
  }
}
async function copyFileContent(file) {
  if (!file?.file) return
  try {
    await navigator.clipboard.writeText(await file.file.text())
    ElMessage.success('文件内容已复制')
  } catch {
    ElMessage.warning('复制失败，请打开文件后手动复制')
  }
}
function addFileToChat(file) {
  if (s.files.includes(file)) return ElMessage.success('文件已添加到聊天')
  const [normalized] = normalizeAttachments([file], s.files.map((item) => item.name))
  const problem = attachmentError([...s.files, normalized])
  if (problem) return ElMessage.warning(problem)
  s.files.push(normalized)
  ElMessage.success('文件已添加到聊天')
}
function openRightSidebarFile(file) {
  workspace.value?.open(file)
}
function openRightSidebarFileContext(payload) {
  if (!payload?.file) return
  openFileContextMenu(payload.event, payload.file)
}
function openFileInNewTab(file) {
  if (!file?.file) return
  const url = URL.createObjectURL(file.file)
  const target = window.open(url, '_blank', 'noopener,noreferrer')
  if (!target) ElMessage.warning('浏览器阻止了新标签页，请允许弹窗后重试')
  setTimeout(() => URL.revokeObjectURL(url), 60000)
}
async function selectFileContext(key) {
  const file = fileContextMenu.value?.file
  fileContextMenu.value = null
  if (!file) return
  if (key === 'open') return workspace.value?.open(file)
  if (key === 'folder') return workspace.value?.folder(file)
  if (key === 'download') return file.file ? downloadFile(file.name, file.file) : workspace.value?.open(file)
  if (key === 'save') return workspace.value?.saveCopy(file)
  if (key === 'attach') return addFileToChat(file)
  if (key === 'copy-image') return copyFileImage(file)
  if (key === 'copy-content') return copyFileContent(file)
  if (key === 'new-tab') return openFileInNewTab(file)
}
const conversationAnchors = computed(() =>
  s.messages
    .map((message, index) => {
      if (message.local) return null
      const text = String(message.text || '本轮对话').trim() || '本轮对话'
      const preview = text.replace(/\s+/g, ' ').slice(0, 28) + (text.replace(/\s+/g, ' ').length > 28 ? '…' : '')
      return { index, text, preview }
    })
    .filter(Boolean),
)
const threadNavigationVisible = computed(() => s.messages.length > 0 && !showBrowser.value)
const threadJumpTarget = computed(() => (threadScrollDirection.value === 'up' ? 'top' : 'bottom'))
const threadJumpLabel = computed(() => (threadJumpTarget.value === 'top' ? '跳到最顶部' : '跳到最底部'))
const threadLoadingVisible = computed(() => busy.value && !threadAtBottom.value)
const atToken = ref(null)
const atCursor = ref(0)
function mentionPath(file) {
  const ref = file.sftp
  if (!ref?.path) return null
  if (ref.source === 'ENGINE')
    return ref.projectId == null ? '/' + ref.path : '/project/' + ref.projectId + '/' + ref.path
  return '/sftp/' + ref.source + '/' + ref.path
}
const atCandidates = computed(() => {
  if (!atToken.value) return []
  const query = atToken.value.query.toLowerCase()
  const candidates = []
  if (canReadBuiltin.value) candidates.push({ path: '/ai/', label: '个人 SFTP', kind: 'directory' })
  const seen = new Set(candidates.map((item) => item.path))
  for (const file of [...s.files, ...s.messages.flatMap((message) => message.files || [])]) {
    const path = mentionPath(file)
    if (!path || seen.has(path)) continue
    seen.add(path)
    candidates.push({ path, label: file.location || file.name, kind: 'file' })
  }
  return candidates.filter((candidate) => !query || candidate.path.toLowerCase().includes(query)).slice(0, 8)
})
const composerMaxHeight = computed(() => {
  const available = chatContent.value?.clientHeight || (typeof window === 'undefined' ? 720 : window.innerHeight)
  return Math.max(composerMinHeight.value, Math.min(720, Math.round(available * 0.8)))
})
const toolQuery = ref('')
watch(mode, () => {
  toolQuery.value = ''
})
const matchesText = (...parts) => parts.join(' ').toLowerCase().includes(toolQuery.value.trim().toLowerCase())
const matchingSkills = computed(() =>
  librarySkills.value.filter((t) => matchesText(t.name, t.description, ...(t.keywords || []))),
)
async function returnToSide() {
  if (s.source && !(await router.push(s.source.fullPath)) && s === assistant() && allowed()) s.drawer = true
}
function selectPage(path) {
  mode.value = ''
  s.pickTarget = path
}
function referencePage(item) {
  if (item && !pickPages.value.some((section) => section.items.some((p) => p.fullPath === item.fullPath))) return
  s.referencedPage = item ? { ...item, context: contextFor(router.resolve(item.fullPath)) } : null
  s.page = Boolean(item)
  mode.value = ''
}
function pick() {
  if (s.source) selectPage(s.source.fullPath)
  else mode.value = '选择天枢页面'
}
function askQuestion(question) {
  if (busy.value) return
  showBrowser.value = false
  const draft = s.text.trimEnd()
  if (draft === question || draft.endsWith('\n' + question)) return input.value?.focus()
  const previous =
    lastQuestion && draft.endsWith(lastQuestion) ? draft.slice(0, -lastQuestion.length).trimEnd() : draft
  choose(previous ? previous + '\n' + question : question)
  lastQuestion = question
}
let lastQuestion = ''
const selecting = ref(false)
let savedDraft = ''
const matches = computed(() => {
  if (!selecting.value && !s.text.startsWith('/')) return []
  return commands.filter(
    ([cmd]) =>
      (selecting.value || (cmd.startsWith(s.text) && (cmd !== s.text || cmd === '/mcp'))) &&
      (cmd !== '/skill' || s.settings.skills || librarySkills.value.length) &&
      (!['/browser', '/terminal'].includes(cmd) || canExecute(s, cmd.slice(1))) &&
      (cmd !== '/sftp' || canRead.value),
  )
})
function selectCommand(cmd) {
  const draft = selecting.value ? savedDraft : ''
  selecting.value = false
  choose(cmd)
  if (
    ['/model', '/effort', '/skill', '/sftp', '/attach', '/mcp', '/help', '/office', '/permission', '/browser', '/terminal'].includes(cmd)
  ) {
    submit()
    s.text = draft
  }
}
function closeCommands(e) {
  if (!compose.value?.contains(e.target)) {
    selecting.value = false
    atToken.value = null
    if (s.text === '/' && e.type === 'pointerdown') s.text = ''
  }
}
function syncAtToken() {
  const position = input.value?.selectionStart ?? s.text.length
  const before = s.text.slice(0, position)
  const match = /(?:^|\s)@(?:"([^"]*)|([^\s]*))$/.exec(before)
  if (!match) {
    atToken.value = null
    atCursor.value = 0
    return
  }
  const prefix = match[0].startsWith('@') ? 0 : 1
  atToken.value = {
    start: position - match[0].length + prefix,
    end: position,
    query: match[1] ?? match[2],
  }
  atCursor.value = Math.min(atCursor.value, Math.max(0, atCandidates.value.length - 1))
}
function updateComposerText(event) {
  if (editingMessage.value) return
  s.text = event.target.value
  syncAtToken()
}
function selectAtCandidate(candidate) {
  const token = atToken.value
  if (!token) return
  const text = '@' + candidate.path
  s.text = s.text.slice(0, token.start) + text + s.text.slice(token.end)
  nextTick(() => {
    input.value?.focus()
    const position = token.start + text.length
    input.value?.setSelectionRange(position, position)
    syncAtToken()
  })
}
function setComposerHeight(height) {
  if (!composerMinHeight.value) return
  composerResized.value = true
  composerHeight.value = Math.min(
    composerMaxHeight.value,
    Math.max(composerMinHeight.value, Math.round(height)),
  )
}
function startComposerResize(event) {
  if (event.button !== 0 || event.isPrimary === false || !composerHeight.value || composerResize.value) return
  const currentHeight = Math.ceil(compose.value?.getBoundingClientRect().height || composerHeight.value)
  composerResized.value = true
  composerHeight.value = currentHeight
  event.currentTarget.setPointerCapture?.(event.pointerId)
  composerResize.value = { id: event.pointerId, top: event.clientY, height: currentHeight, target: event.currentTarget }
  window.addEventListener('pointermove', resizeComposer, { passive: false })
  window.addEventListener('pointerup', finishComposerResize)
  window.addEventListener('pointercancel', finishComposerResize)
  window.addEventListener('blur', finishComposerResize)
}
function resizeComposer(event) {
  if (composerResize.value?.id !== event.pointerId) return
  event.preventDefault?.()
  setComposerHeight(composerResize.value.height + composerResize.value.top - event.clientY)
}
function finishComposerResize(event) {
  const active = composerResize.value
  if (!active || (event?.pointerId != null && event.pointerId !== active.id)) return
  composerResize.value = null
  window.removeEventListener('pointermove', resizeComposer)
  window.removeEventListener('pointerup', finishComposerResize)
  window.removeEventListener('pointercancel', finishComposerResize)
  window.removeEventListener('blur', finishComposerResize)
  if (active.target?.hasPointerCapture?.(active.id)) active.target.releasePointerCapture?.(active.id)
}
function syncThreadPosition() {
  const panel = chatContent.value
  if (!panel) return
  const atTop = panel.scrollTop <= 32
  const atBottom = panel.scrollHeight - panel.scrollTop - panel.clientHeight <= 32
  if (atTop) threadScrollDirection.value = 'down'
  else if (atBottom) threadScrollDirection.value = 'up'
  else if (panel.scrollTop > threadScrollTop.value + 1) threadScrollDirection.value = 'down'
  else if (panel.scrollTop < threadScrollTop.value - 1) threadScrollDirection.value = 'up'
  threadScrollTop.value = panel.scrollTop
  threadAtBottom.value = atBottom
  if (!conversationAnchors.value.length) {
    activeConversationIndex.value = null
    return
  }
  if (anchorNavigationTarget.value != null) {
    activeConversationIndex.value = anchorNavigationTarget.value
    return
  }
  if (atBottom) {
    activeConversationIndex.value = conversationAnchors.value.at(-1).index
    return
  }
  const panelTop = panel.getBoundingClientRect().top
  let active = conversationAnchors.value[0].index
  for (const anchor of conversationAnchors.value) {
    const article = panel.querySelector(`[data-message-index="${anchor.index}"]`)
    if (!article || article.getBoundingClientRect().top - panelTop > 56) break
    active = anchor.index
  }
  activeConversationIndex.value = active
}
function jumpToMessage(index) {
  const panel = chatContent.value
  const article = panel?.querySelector(`[data-message-index="${index}"]`)
  if (!panel || !article) return
  hideAnchorTooltip()
  anchorNavigationTarget.value = index
  activeConversationIndex.value = index
  const panelRect = panel.getBoundingClientRect()
  const articleRect = article.getBoundingClientRect()
  const targetTop = panel.scrollTop + articleRect.top - panelRect.top - panel.clientHeight * 0.28
  panel.scrollTo({ top: Math.max(0, targetTop), behavior: 'auto' })
  syncThreadPosition()
}
function clearAnchorNavigation() {
  anchorNavigationTarget.value = null
}
function showAnchorTooltip(index) {
  clearTimeout(anchorTooltipTimer)
  hoveredAnchorIndex.value = index
}
function keepAnchorTooltip() {
  clearTimeout(anchorTooltipTimer)
}
function scheduleHideAnchorTooltip() {
  clearTimeout(anchorTooltipTimer)
  anchorTooltipTimer = setTimeout(() => {
    hoveredAnchorIndex.value = null
  }, 120)
}
function hideAnchorTooltip() {
  clearTimeout(anchorTooltipTimer)
  hoveredAnchorIndex.value = null
}
function cloneFiles(files) {
  return (Array.isArray(files) ? files : []).map((file) => ({
    ...file,
    sftp: file.sftp ? { ...file.sftp } : file.sftp,
  }))
}
function composerSnapshot() {
  return {
    text: s.text,
    files: cloneFiles(s.files),
    refs: s.refs.map((ref) => ({ ...ref })),
    skill: s.skill,
    skipSkill: s.skipSkill,
    receipt: s.receipt,
    tool: s.tool,
    workspaceTool: s.workspaceTool,
    args: s.args,
    page: s.page,
    referencedPage: s.referencedPage,
  }
}
function restoreComposer(snapshot) {
  if (!snapshot) return
  Object.assign(s, {
    text: snapshot.text,
    files: cloneFiles(snapshot.files),
    refs: snapshot.refs.map((ref) => ({ ...ref })),
    skill: snapshot.skill,
    skipSkill: snapshot.skipSkill,
    receipt: snapshot.receipt,
    tool: snapshot.tool,
    workspaceTool: snapshot.workspaceTool,
    args: snapshot.args,
    page: snapshot.page,
    referencedPage: snapshot.referencedPage,
  })
}
function firstElement(value) {
  return Array.isArray(value) ? value[0] : value
}
function cancelEdit(restore = true) {
  if (restore) restoreComposer(editBackup.value)
  editingMessage.value = null
  editBackup.value = null
  nextTick(() => input.value?.focus({ preventScroll: true }))
}
function startEdit(message) {
  if (!message || message.local || message.pending || busy.value || s.archived) return
  if (editingMessage.value) cancelEdit()
  editBackup.value = composerSnapshot()
  editingMessage.value = message
  s.text = message.text || ''
  s.files = cloneFiles(message.inputFiles || messageInputFiles(message.files))
  s.refs = []
  s.skill = ''
  s.skipSkill = false
  s.receipt = null
  s.tool = ''
  s.workspaceTool = ''
  s.args = '{}'
  s.page = false
  s.referencedPage = null
  nextTick(() => {
    const index = s.messages.indexOf(message)
    const article = chatContent.value?.querySelector(`[data-message-index="${index}"]`)
    article?.scrollIntoView?.({ block: 'center', behavior: 'auto' })
    const editor = firstElement(editInput.value)
    editor?.focus?.({ preventScroll: true })
    editor?.setSelectionRange?.(s.text.length, s.text.length)
  })
}
function changeMessageVersion(message, delta) {
  if (busy.value || editingMessage.value) return
  const next = messageVersionIndex(message) + delta
  if (switchMessageVersion(s, message, next)) {
    persistVersionState(s)
    nextTick(syncThreadPosition)
  }
}
async function copyAnchor(text) {
  try {
    if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(text)
    else {
      const input = document.createElement('textarea')
      input.value = text
      input.setAttribute('readonly', '')
      input.style.position = 'fixed'
      input.style.opacity = '0'
      document.body.appendChild(input)
      input.select()
      document.execCommand('copy')
      input.remove()
    }
    ElMessage.success('问题已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选择问题文本')
  }
}
function jumpThread(position) {
  const panel = chatContent.value
  if (!panel) return
  clearAnchorNavigation()
  threadScrollDirection.value = position === 'top' ? 'down' : 'up'
  panel.scrollTo({ top: position === 'top' ? 0 : panel.scrollHeight, behavior: 'auto' })
  syncThreadPosition()
}
function measureComposer() {
  if (!compose.value || composerMinHeight.value) return
  const height = Math.ceil(compose.value.getBoundingClientRect().height)
  composerMinHeight.value = height
  composerHeight.value = height
}
function reload() {
  return loadOptions(s).catch(() => {})
}
onMounted(() => {
  document.addEventListener('pointerdown', closeCommands, true)
  if (!s.loaded) reload()
  if (chatContent.value) chatContent.value.scrollTop = chatContent.value.scrollHeight
  nextTick(() => {
    measureComposer()
    syncThreadPosition()
  })
})
watch(
  () => s.text,
  () => {
    cursor.value = 0
    selecting.value = false
    nextTick(syncAtToken)
  },
)
watch(
  () => [s.messages.length, s.messages.at(-1)?.status, s.messages.at(-1)?.partial],
  async () => {
    const panel = chatContent.value
    const follow = !panel || panel.scrollHeight - panel.scrollTop - panel.clientHeight < 64
    await nextTick()
    if (follow && chatContent.value) chatContent.value.scrollTop = chatContent.value.scrollHeight
    syncThreadPosition()
  },
)
watch(
  () => s.tool,
  () => {
    metadata.value = null
    bearer.value = ''
    clientId.value = selectedTool.value?.clientId || ''
    scope.value = selectedTool.value?.scope || ''
  },
  { immediate: true },
)
const lifetime = new AbortController()
onBeforeUnmount(() => {
  finishComposerResize()
  document.removeEventListener('pointerdown', closeCommands, true)
  clearTimeout(anchorTooltipTimer)
  clearPreviewUrls()
  lifetime.abort()
})
function localAction(packet) {
  const tool = s.tools.find((t) => t.engine && t.tool === packet.tool)
  if (!tool) return
  showBrowser.value = false
  s.messages.push({
    text: tool.label,
    local: true,
    model: '天枢 · 操作助手',
    names: [],
    labels: [],
    targets: [],
    status: '待核对',
      engineAction: { ...packet, turnId: packet.turnId || randomId() },
  })
}
function updateAction(message, { next, ...patch }) {
  Object.assign(message.engineAction, patch)
  if (next) localAction(next)
}
function follow(message, receipt) {
  if (s.tool || s.receipt) return ElMessage.warning('请先移除当前工具或回执')
  s.receipt = receipt
  if (!s.text.trim())
    s.text =
      '根据这份' + (receipt.workspace ? '工具' : '天枢') + '回执分析实际结果、异常和下一步。' +
      (message.local ? message.text : '原问题：' + message.text)
  input.value?.focus()
}
function traceVisible(message) {
  return message.traceOpen !== false
}
function toggleTrace(message) {
  message.traceOpen = traceVisible(message) ? false : true
}
function inspectOnly() {
  try {
    localAction({ tool: selectedTool.value.tool, args: JSON.parse(s.args) })
    s.tool = ''
  } catch {
    ElMessage.warning('请填写有效的 JSON 参数')
  }
}
async function discover() {
  try {
    const tool = selectedTool.value
    const info = await discoverOAuth(tool.url, AbortSignal.any([lifetime.signal, AbortSignal.timeout(15000)]))
    if (tool === selectedTool.value) metadata.value = info
  } catch (e) {
    ElMessage.error(e.message)
  }
}
function clear() {
  if (busy.value || s.officePending) return
  cancelEdit()
  closeConversation(s)
  if (s.settings.model && s.models.some((m) => m.key === s.settings.model)) {
    s.model = s.settings.model
    s.effort = s.settings.effort
  }
}
function resume(id) {
  if (!busy.value && !s.officePending) switchConversation(s, id)
}
async function restoreCurrent() {
  try {
    await archiveConversation(s, s.conversation, false)
  } catch {
    ElMessage.error('恢复失败，请刷新后重试')
  }
}
watch(
  () => s.conversation,
  async () => {
    editingMessage.value = null
    editBackup.value = null
    sftpMode.value = ''
    showBrowser.value = false
    selecting.value = false
    lastQuestion = ''
    cursor.value = 0
    metadata.value = null
    clientId.value = ''
    scope.value = ''
    composerResized.value = false
    threadAtBottom.value = true
    threadScrollDirection.value = 'down'
    clearAnchorNavigation()
    activeConversationIndex.value = null
    hoveredAnchorIndex.value = null
    await nextTick()
    if (chatContent.value) chatContent.value.scrollTop = chatContent.value.scrollHeight
    syncThreadPosition()
    input.value?.focus({ preventScroll: true })
  },
)
async function locate(target) {
  try {
    await locateReference(router, target)
    s.drawer = false
  } catch (error) {
    ElMessage.warning(error.message)
  }
}
async function openSource(source) {
  const model = source.type === 'MODEL'
  if (!hasPermission(model ? 'model:view' : 'rule:view')) return ElMessage.warning('当前账户无权查看该资源')
  const result = await router.push({
    name: model ? 'ModelDetail' : 'RuleDetail',
    params: { id: source.id },
    query: model ? {} : { focus: 'lifecycle' },
  })
  if (!result) s.drawer = false
}
function openModelMenu(kind) {
  if (!s.models.length) return ElMessage.info('暂无可用模型')
  if (kind === 'effort' && !(s.models.find((m) => m.key === s.model)?.efforts?.length > 1))
    return ElMessage.info('当前模型使用固定思考配置')
  modelControls.value?.show(kind)
}
function remove(i) {
  if (s.skill === s.files[i].name) s.skill = ''
  s.files.splice(i, 1)
}
function add(items) {
  const before = new Set(s.files)
  const normalized = normalizeAttachments(items, s.files.map((file) => file.name))
  const all = [...s.files, ...normalized]
  const error = attachmentError(all)
  if (error) {
    ElMessage.warning(error)
    return 0
  }
  const pdfs = normalized.filter((item) => /\.pdf$/i.test(item.name))
  s.files = all.filter((item) => !/\.pdf$/i.test(item.name))
  mode.value = ''
  if (pdfs.length) office.value.attached(pdfs[0])
  return s.files.filter((file) => !before.has(file)).length
}
function upload(event) {
  add(Array.from(event.target.files, (file) => ({ name: file.name, size: file.size, file })))
  event.target.value = ''
}
function uploadEdit(event) {
  add(Array.from(event.target.files, (file) => ({ name: file.name, size: file.size, file })))
  event.target.value = ''
}
async function handlePaste(event) {
  if (busy.value || s.officePending || !clipboardFileItems(event.clipboardData).length) return
  event.preventDefault()
  const result = await clipboardAttachments(event.clipboardData, s.files.map((file) => file.name))
  if (assistant() !== s || !allowed()) return
  if (result.rejected.length)
    ElMessage.warning('未能粘贴：' + result.rejected.join('、') + '。支持 PNG/JPEG、文本、XLSX、DOCX、PPTX 和 PDF。')
  if (!result.files.length) return
  const count = add(result.files)
  if (count) ElMessage.success(`已粘贴 ${count} 个附件，可继续输入问题后发送`)
}
function selectFileSource(source) {
  if (busy.value || s.officePending) return
  if (source === 'local') return filePicker.value?.click()
  if (source === 'sftp') return files()
  if (source === 'conversation') return workspace.value?.folder()
  if (source === 'office') return office.value?.show()
}
function selectEditFileSource(source) {
  if (busy.value || s.officePending) return
  if (source === 'local') return firstElement(editFilePicker.value)?.click()
  return selectFileSource(source)
}
function files() {
  if (canRead.value && !busy.value && !s.officePending) sftpMode.value = 'chat'
}
function addSelected(items) {
  const forOffice = sftpMode.value === 'office'
  sftpMode.value = ''
  if (busy.value || !allowed() || assistant() !== s || !canRead.value) return
  if (forOffice) return office.value.attached(items[0])
  add(items)
}
function parseAtSftpPath(raw) {
  const value = raw.replace(/^\/+/, '')
  let source = 'ENGINE'
  let projectId = null
  let path = ''
  const uri = /^sftp:\/\/(ENGINE|[1-9][0-9]*)\/(.+)$/.exec(value)
  if (uri) {
    source = uri[1]
    path = uri[2]
    if (source === 'ENGINE') {
      const project = /^project\/([1-9][0-9]*)\/(.+)$/.exec(path)
      if (project) {
        projectId = Number(project[1])
        path = project[2]
      }
    }
  } else {
    const personal = /^ai\/(.+)$/.exec(value)
    const project = /^project\/([1-9][0-9]*)\/(.+)$/.exec(value)
    const external = /^sftp\/([1-9][0-9]*)\/(.+)$/.exec(value)
    if (personal) path = 'ai/' + personal[1]
    else if (project) {
      projectId = Number(project[1])
      path = project[2]
    } else if (external) {
      source = external[1]
      path = external[2]
    } else return null
  }
  const parts = path.split('/')
  if (!path || parts.some((part) => !part || part === '.' || part === '..'))
    throw Error('文件引用路径不能包含空目录、. 或 ..')
  if (source === 'ENGINE' && projectId == null && !path.startsWith('ai/'))
    throw Error('个人 SFTP 路径必须以 /ai/ 开头')
  if (source === 'ENGINE' && projectId != null && (!s.sftpRead || !hasPermission('builtin-sftp:download', { scope: 'PROJECT', projectId })))
    throw Error('当前账户没有该项目 SFTP 的读取权限')
  if (source === 'ENGINE' && projectId == null && !canReadBuiltin.value)
    throw Error('引用个人 SFTP 文件需要先开通内置 SFTP 读取权限')
  if (source !== 'ENGINE' && !canReadExternal.value)
    throw Error('引用外部 SFTP 文件需要先开通外部 SFTP 读取权限')
  const location = source === 'ENGINE'
    ? projectId == null ? '个人目录 /' + path : '项目 #' + projectId + ' /' + path
    : '数据源 #' + source + ' /' + path
  return { source, projectId, path, location, name: parts.at(-1) }
}
function prepareAtFileReferences() {
  const paths = [...s.text.matchAll(/(?:^|\s)@(?:"([^"]+)"|((?:\/)?(?:ai|project\/[1-9][0-9]*|sftp\/[1-9][0-9]*)\/[^\s"'<>]+|sftp:\/\/(?:ENGINE|[1-9][0-9]*)\/[^\s"'<>]+))/g)]
    .map((match) => (match[1] ?? match[2]).replace(/[，。,；;）)\]}]+$/g, ''))
    .filter(Boolean)
  for (const raw of new Set(paths)) {
    const reference = parseAtSftpPath(raw)
    if (!reference) continue
    if (s.files.some((file) => file.sftp?.source === reference.source && file.sftp?.projectId === reference.projectId && file.sftp.path === reference.path)) continue
    if (s.files.some((file) => !file.sftp && file.name === reference.name)) continue
    s.files.push({
      name: reference.name,
      size: 1,
      location: reference.location,
      sftp: { source: reference.source, projectId: reference.projectId, path: reference.path },
    })
  }
}
function selectSkill(file) {
  if (s.workspaceTool) return ElMessage.warning('请先移除当前工作区工具')
  s.skill = file.key || file.name
  mode.value = ''
}
function removeSkill() {
  s.skill = ''
  s.skipSkill = true
}
function skills() {
  mode.value = '技能库'
}
function mcp() {
  mode.value = 'MCP服务'
}
function selectMcpTool(tool) {
  if (busy.value || !tool) return
  if (s.skill) return ElMessage.warning('请先移除当前技能')
  s.tool = tool.id
  s.args = '{}'
  mode.value = ''
  input.value?.focus()
}
function choose(cmd) {
  s.text = cmd
  input.value?.focus()
}
function keydown(e) {
  if (e.isComposing) return
  if (atCandidates.value.length && ['ArrowDown', 'ArrowUp'].includes(e.key)) {
    e.preventDefault()
    atCursor.value =
      (atCursor.value + (e.key === 'ArrowDown' ? 1 : -1) + atCandidates.value.length) % atCandidates.value.length
    document.querySelectorAll('.ts-ai-chat .ts-file-references button')[atCursor.value]?.scrollIntoView({ block: 'nearest' })
    return
  }
  if (atCandidates.value.length && e.key === 'Tab') {
    e.preventDefault()
    selectAtCandidate(atCandidates.value[atCursor.value])
    return
  }
  if (atCandidates.value.length && e.key === 'Escape') {
    atToken.value = null
    e.preventDefault()
    e.stopPropagation()
    return
  }
  if (matches.value.length && ['ArrowDown', 'ArrowUp'].includes(e.key)) {
    e.preventDefault()
    cursor.value =
      (cursor.value + (e.key === 'ArrowDown' ? 1 : -1) + matches.value.length) % matches.value.length
    const options = document.querySelectorAll('.ts-ai-chat .commands button')
    options[cursor.value]?.scrollIntoView({ block: 'nearest' })
    return
  }
  if (e.key === 'Escape' && matches.value.length) {
    if (selecting.value) selecting.value = false
    else s.text = ''
    e.preventDefault()
    e.stopPropagation()
    return
  }
  if (
    (e.key === 'Enter' &&
      !e.shiftKey &&
      (s.settings.enter || e.ctrlKey || e.metaKey || matches.value.length)) ||
    (e.key === 'Tab' && matches.value.length)
  ) {
    e.preventDefault()
    if (matches.value.length && (selecting.value || !commands.some(([cmd]) => cmd === s.text)))
      selectCommand(matches.value[cursor.value]?.[0] || matches.value[0][0])
    else if (e.key === 'Enter') submit()
  }
}
async function submit() {
  const cmd = s.text.trim()
  if (cmd === '/status') {
    s.text = ''
    const last = s.messages.at(-1)
    return ElMessage.info(
      [modelLabel(s), last?.status || '尚未运行', last?.pending && elapsed.value + ' 秒']
        .filter(Boolean)
        .join(' · '),
    )
  }
  if (cmd === '/stop') {
    s.text = ''
    return stop(s)
  }
  if (!cmd || authorizing.value || s.loading || s.officePending) return
  if (s.controller || s.engineBusy || s.historyPending || s.archived) return
  const direct = cmd.match(/^\/(browser|terminal)\s+([\s\S]+)$/)
  if (direct) {
    if (s.files.length || s.refs.length || s.page || s.skill || s.tool || s.receipt)
      return ElMessage.warning('直接执行命令不携带附件、引用、技能或其他工具')
    try {
      prepareWorkspace(s, direct[1], direct[2])
      showBrowser.value = false
      ElMessage.success(workspaceLabels[direct[1]] + '已开启，可在页面提示中查看授权范围。')
    } catch (e) {
      ElMessage.warning(e.message || '请核对目标和工具授权')
    }
    return
  }
  const local = {
    '/browser': () => selectWorkspace('browser'),
    '/terminal': () => selectWorkspace('terminal'),
    '/help': () => {
      mode.value = '快捷命令'
    },
    '/new': clear,
    '/clear': clear,
    '/model': () => openModelMenu('model'),
    '/effort': () => openModelMenu('effort'),
    '/office': () => office.value.show(),
    '/files': () => workspace.value.folder(),
    '/history': () => {
      s.dialog = 'search'
    },
    '/archive': () => {
      s.dialog = 'archive'
    },
    '/export': () => {
      if (!s.messages.length) return ElMessage.info('当前会话还没有消息')
      exportConversation(listSessions(s).find((row) => row.id === s.conversation))
    },
    '/link': async () => {
      if (!s.persisted) return ElMessage.info('当前会话尚无已保存的历史记录')
      try {
        await navigator.clipboard.writeText(conversationLink(s.conversation))
        ElMessage.success('会话链接已复制')
      } catch {
        s.actionId = s.conversation
        s.dialog = 'actions'
      }
    },
    '/sftp': files,
    '/attach': () => filePicker.value.click(),
    '/skill': skills,
    '/mcp': mcp,
    '/permission': () => permissions.value?.open(),
  }
  if (Object.hasOwn(local, cmd)) {
    if (cmd === '/skill' && !s.settings.skills && !librarySkills.value.length)
      return ElMessage.info('请先在助手设置中开启技能')
    if (cmd === '/sftp' && !canRead.value) return ElMessage.warning('当前账户没有 SFTP 读取权限')
    s.text = ''
    await local[cmd]()
    return
  }
  if (/^\/(permission|权限)\s/.test(cmd)) return ElMessage.warning('请在左下角选择授权模式')
  if (cmd.startsWith('/') && (s.files.length || s.skill || s.tool || s.refs.length || s.page))
    return ElMessage.warning('DSH 命令请单独发送')
  try {
    prepareAtFileReferences()
  } catch (error) {
    return ElMessage.warning(error.message)
  }
  const authorization = new AbortController()
  try {
    if (s.receipt && (s.tool || cmd.startsWith('/'))) return ElMessage.warning('请先移除回执或单独分析回执')
    if (!s.model) return ElMessage.warning('请先选择对话模型')
    let token = '',
      clientTool,
      evidence
    s.authorization = authorization
    if (links.value.length && !automatic(s)) {
      if (links.value.includes(s.conversation)) throw Error('不能引用当前会话自身')
      if (links.value.length > 6) throw Error('每次最多引用 6 个会话')
      const verify = captureApproval(s, context.value)
      await ElMessageBox.confirm(
        '将向 ' + modelLabel(s) + ' 发送以下会话的全部已保存问答：' + links.value.map(sessionTitle).join('、'),
        '确认引用会话',
        { confirmButtonText: '引用并发送', cancelButtonText: '取消' },
      )
      if (authorization.signal.aborted) return
      verify(context.value)
    }
    if (s.tool || s.skill) {
      if (s.tool && !selectedTool.value) throw Error('工具授权已失效')
      const verify = captureApproval(s, context.value)
      if (authorization.signal.aborted) return
      verify(context.value)
      if (selectedTool.value?.oauth) {
        token = await oauthToken(
          metadata.value,
          { url: selectedTool.value.url, clientId: clientId.value, scope: scope.value },
          redirect,
          AbortSignal.any([authorization.signal, AbortSignal.timeout(180000)]),
        )
        if (authorization.signal.aborted) return
        verify(context.value)
      }
      const tool = selectedTool.value
      if (tool?.client || tool?.engine) {
        const args = JSON.parse(s.args)
        if (!args || Array.isArray(args) || typeof args !== 'object') throw Error('工具参数应为 JSON 对象')
        const result = await mcpRequest(
          tool.engine ? engineService : tool,
          token || bearer.value,
          AbortSignal.any([authorization.signal, AbortSignal.timeout(30000)]),
          { name: tool.tool, args, onStart: () => markSessionRun(s) },
        )
        token = ''
        bearer.value = ''
        if (authorization.signal.aborted) return
        verify(context.value)
        clientTool = tool.label
        evidence = JSON.stringify({ tool: tool.tool, result })
      }
    }
    showBrowser.value = false
    s.authorization = null
    const edited = editingMessage.value
    const request = send(s, context.value, token, clientTool, evidence, edited)
    if (edited?.pending) cancelEdit(false)
    await request
  } catch (e) {
    if (!['cancel', 'close'].includes(e)) ElMessage.error(e.message || '请求失败')
  } finally {
    if (s.authorization === authorization) s.authorization = null
  }
}
</script>
