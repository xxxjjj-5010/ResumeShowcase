<script setup>
/**
 * 推理轨迹时间线。
 *
 * <h2>为什么要把"模型在想什么 / 调了哪个工具 / 拿回了什么"都画出来</h2>
 * 一次多步任务可能跑十几秒。只显示最终答案的话，用户分不清"在思考"和"卡死"；
 * 而把每一步摊开之后，用户能**看见它在查什么**（可信度上升），能在跑偏时提前停掉。
 * 这是后端 `SseProgressListener` 刻意往前端推 step 事件的原因，前端必须把它兑现出来。
 *
 * <p>三处必须显式渲染、否则等于没推：
 * ① `succeeded=false` 的失败（藏起来会让"答得不对"变成"不知道为什么不对"）；
 * ② `degraded` 降级（换了别的工具实现，结果可信度不同）；
 * ③ `observationTruncated`（后端只推了前 600 字，界面要说清楚，否则用户以为看到的是全文）。
 */
defineProps({
  events: { type: Array, required: true },
})
</script>

<template>
  <ol class="timeline" data-test="timeline">
    <li
      v-for="(evt, i) in events"
      :key="i"
      class="tl-item"
      :class="evt.kind === 'round' ? 'round' : (evt.succeeded === false ? 'fail' : (evt.degraded ? 'degraded' : 'ok'))"
      :data-kind="evt.kind"
    >
      <!-- 轮次开始 -->
      <template v-if="evt.kind === 'round'">
        <div class="tl-head">
          <span class="tag primary">第 {{ evt.round }} 轮</span>
          <span class="hint" style="margin:0">模型开始推理</span>
        </div>
      </template>

      <!-- 一步工具调用 -->
      <template v-else-if="evt.kind === 'step'">
        <div class="tl-head">
          <span class="tag neutral">第 {{ evt.round }} 轮</span>
          <span class="tag primary">{{ evt.capability || '（无能力）' }}</span>
          <span class="mono">{{ evt.toolName || '—' }}</span>
          <span v-if="evt.succeeded" class="tag ok">成功</span>
          <span v-else class="tag danger">失败</span>
          <span v-if="evt.degraded" class="tag warn" title="降级到了其它实现">降级</span>
          <span v-if="evt.repeatDetected" class="tag warn" title="检测到重复调用">重复</span>
          <span v-if="evt.latencyMillis != null" class="hint" style="margin:0">{{ evt.latencyMillis }} ms</span>
        </div>
        <p v-if="evt.thought" class="tl-thought">💭 {{ evt.thought }}</p>
        <dl class="tl-kv">
          <template v-if="evt.args">
            <dt>入参</dt><dd class="mono">{{ evt.args }}</dd>
          </template>
          <template v-if="evt.failure">
            <dt>失败原因</dt><dd style="color:var(--danger)">{{ evt.failure }}</dd>
          </template>
          <template v-if="evt.observation">
            <dt>
              观察
              <span v-if="evt.observationTruncated" class="tag warn" title="后端只推前 600 字">已截断</span>
            </dt>
            <dd>{{ evt.observation }}</dd>
          </template>
        </dl>
      </template>

      <!-- 循环结束 -->
      <template v-else-if="evt.kind === 'finish'">
        <div class="tl-head">
          <span class="tag ok">推理结束</span>
          <span class="hint" style="margin:0">终止原因 <code>{{ evt.reason }}</code>，共 {{ evt.rounds }} 轮</span>
        </div>
      </template>
    </li>
  </ol>
</template>
