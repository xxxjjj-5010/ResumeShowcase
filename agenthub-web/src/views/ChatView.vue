<script setup>
import { computed, ref } from 'vue'
import { streamChat, ask, ChatEvent } from '../api/chat.js'
import { ApiError, Fault } from '../api/http.js'
import { session, makeSessionId } from '../store.js'
import StepTimeline from '../components/StepTimeline.vue'

/**
 * 对话页：把一次 ReAct 推理的**全过程**渲染出来。
 *
 * <p>三种结果口径必须分开显示，否则会被读成"同一个东西"：
 * ① 正常完成（有 step、有答案）；② **缓存命中**（`cacheHit=true`，rounds/steps 都是 0 和空）；
 * ③ 失败（走 `error` 事件，带 code 与责任方）。
 * 第 ② 种最容易被误读成 bug —— "一个没有任何推理过程的答案"看起来像坏了，
 * 而它恰恰是唯一被设计来省掉全部开销的那条路径。所以答案区必须打出醒目徽章。
 */

const question = ref('差旅报销制度里，住宿费的报销上限是多少？')
const streaming = ref(true)
const running = ref(false)
const events = ref([])
const answer = ref(null)
const error = ref(null)
const controller = ref(null)

const PRESETS = [
  { label: '差旅报销（命中知识库）', text: '差旅报销制度里，住宿费的报销上限是多少？' },
  { label: '多跳：接口限流', text: '开放接口的限流规范和鉴权规范分别是怎么规定的？' },
  { label: '库外拒答', text: '请告诉我今天北京的天气和明天的股价。' },
  { label: '跨租户串号测试', text: '年假有几天？' },
]

const canSend = computed(() => !running.value && question.value.trim().length > 0)

function reset() {
  events.value = []
  answer.value = null
  error.value = null
}

function onEvent({ event, data }) {
  if (event === ChatEvent.ROUND) {
    events.value.push({ kind: 'round', round: data.round })
  } else if (event === ChatEvent.STEP) {
    events.value.push({ kind: 'step', ...data })
  } else if (event === ChatEvent.FINISH) {
    events.value.push({ kind: 'finish', reason: data.reason, rounds: data.rounds })
  }
  // done / error 在返回值与 onError 里处理，避免"同一个答案推两遍"
}

async function send() {
  if (!canSend.value) return
  reset()
  running.value = true
  controller.value = new AbortController()
  const payload = {
    tenantId: session.tenantId,
    userId: session.userId,
    sessionId: session.sessionId,
    question: question.value.trim(),
  }

  try {
    if (streaming.value) {
      const result = await streamChat({
        ...payload,
        onEvent,
        onError: (e) => { error.value = e },
        signal: controller.value.signal,
      })
      if (result.done) answer.value = result.done
      if (result.error && !error.value) error.value = result.error
    } else {
      answer.value = await ask(payload)
    }
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e && e.message || e) })
  } finally {
    running.value = false
    controller.value = null
  }
}

function stop() {
  controller.value?.abort()
}

function newSession() {
  session.sessionId = makeSessionId()
  reset()
}

const faultLabel = { caller: '调用方责任', system: '系统内部', thirdParty: '第三方依赖', unknown: '未知' }
</script>

<template>
  <div class="grid-2">
    <!-- 左：提问 -->
    <section class="panel">
      <h2>提问</h2>

      <!--
        ★ #26-1 加的"这是什么"自述块。
        起因很直接：2026-10-10 实测，**连作者本人打开这个站点都先撞到一个 404 或一堆 JSON** ——
        因为本地 mvn package 不带前端、而首页又没有任何自述。一个"打开就不知道这是什么"的
        控制台，等于把前面所有的工作藏起来。所以这里用最少的话回答三个问题：
        它是什么、它能演示哪几件事、这些数字有什么口径。
        ⚠️ 刻意**不**做成营销文案：三条要点全部是**可复现**的动作与**有出处**的数字。
      -->
      <p class="hint" style="margin-bottom:10px">
        <strong>这是什么</strong>：一套企业知识库问答的 <strong>ReAct 智能体</strong>控制台 ——
        后端把一次推理拆成 <code>思考 → 调工具 → 读证据 → 作答</code> 逐步推回来，这个页面把全过程画出来。
      </p>
      <ul class="hint" style="margin:0 0 12px 18px;padding:0">
        <li><strong>对话</strong>：看推理链路（含工具失败 / 重复调用 / 观察被截断这些真实异常路径）</li>
        <li><strong>知识库</strong>：语料可增删改，改完检索立刻生效；页首强制显示语料在内存还是库里</li>
        <li><strong>语义缓存</strong>：相似度阈值 0.85（<em>实测标定</em>，负样本 301 组零假阳性）</li>
        <li>右下角可切<strong>租户</strong>：tenant-a 与 tenant-b 的语料互相看不到（隔离是逐条断言过的）</li>
      </ul>

      <p class="hint">
        走 <code>POST /api/chat/stream</code>（SSE 流式），服务器把
        <code>round → step… → finish → done</code> 逐步推回来。
      </p>

      <div class="row" style="margin-bottom:10px">
        <button
          v-for="p in PRESETS"
          :key="p.label"
          type="button"
          data-test="preset"
          @click="question = p.text"
        >{{ p.label }}</button>
      </div>

      <label class="field" style="margin-bottom:10px">
        问题（≤2000 字）
        <textarea v-model="question" data-test="question" rows="3" maxlength="2000"
                  placeholder="问一个知识库里的问题…"></textarea>
      </label>

      <div class="row">
        <button class="primary" data-test="send" :disabled="!canSend" @click="send">
          <span v-if="running"><span class="spinner"></span> 推理中…</span>
          <span v-else>发送</span>
        </button>
        <button v-if="running" data-test="stop" @click="stop">停止</button>
        <label style="display:flex;gap:6px;align-items:center;font-size:13px;color:var(--text-dim)">
          <input type="checkbox" v-model="streaming" /> 流式（否则走 <code>/ask</code>）
        </label>
        <button data-test="new-session" @click="newSession">新会话</button>
      </div>
    </section>

    <!-- 右：结果 -->
    <section class="panel">
      <h2>结果</h2>
      <p class="hint">租户 <code>{{ session.tenantId }}</code> · 会话 <code>{{ session.sessionId }}</code></p>

      <!-- 失败 -->
      <div v-if="error" class="banner danger" data-test="error" style="margin-bottom:12px">
        <strong>失败：{{ error.display || error.message }}</strong>
        <div class="hint" style="margin:6px 0 0">
          错误码 <code data-test="error-code">{{ error.code }}</code>
          · 责任方 {{ faultLabel[error.fault] || error.fault }}
          <template v-if="error.retryable"> · 可重试</template>
          <template v-else> · 重试无意义，请修改输入</template>
          <template v-if="error.traceId"> · traceId <code>{{ error.traceId }}</code></template>
        </div>
      </div>

      <!-- 答案 -->
      <template v-if="answer">
        <div class="row" style="margin-bottom:8px">
          <span class="tag" :class="answer.cacheHit ? 'warn' : 'ok'" data-test="answer-source">
            {{ answer.cacheHit ? '语义缓存命中' : '真实推理' }}
          </span>
          <span v-if="answer.cacheHit" class="tag neutral">
            相似度 {{ answer.cacheSimilarity }}
          </span>
          <span class="tag neutral">reason {{ answer.reason }}</span>
          <span class="tag neutral">{{ answer.rounds }} 轮 / {{ answer.steps }} 步</span>
          <span class="tag neutral">{{ answer.elapsedMillis }} ms</span>
        </div>
        <p v-if="answer.cacheHit" class="hint">
          缓存命中时 <code>rounds=0</code>、<code>steps=0</code> —— 这是设计如此，不是没跑推理。
        </p>
        <div class="answer" data-test="answer">{{ answer.answer }}</div>
        <p class="hint" style="margin-top:8px">
          traceId <code data-test="trace-id">{{ answer.traceId }}</code>
        </p>
      </template>

      <!-- 轨迹 -->
      <div v-if="events.length" style="margin-top:12px">
        <h2 style="font-size:13px">推理轨迹</h2>
        <StepTimeline :events="events" />
      </div>

      <div v-if="!answer && !error && !events.length" class="empty">
        还没有结果 —— 左边提问后这里会逐条冒出推理步骤。
      </div>
    </section>
  </div>
</template>
