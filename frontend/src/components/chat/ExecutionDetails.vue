<script setup>
import { computed } from 'vue'
import { toolLabel } from '@/utils/toolLabels'
const props = defineProps({ message: { type:Object, required:true } })
const events = computed(() => props.message.execution)
const count = kind => events.value.filter(e => e.kind === kind).length
const sources = computed(() => [...new Set(events.value.flatMap(e => e.kind === 'rag' ? e.titles || [] : []))])
</script>

<template>
  <details>
    <summary>执行详情 · {{ count('cache') ? '命中缓存' : count('model')+' 次模型响应 · '+count('tool')+' 次工具调用' }}
      <span v-if="message.elapsed != null"> · {{ (message.elapsed/1000).toFixed(2) }} 秒</span>
    </summary>
    <p v-for="(e,i) in events" :key="i">
      <template v-if="e.kind === 'selection'">可用工具 {{ e.total }} 项，本轮选用 {{ e.selected }} 项</template>
      <template v-else-if="e.kind === 'cache'">复用已有答案</template>
      <template v-else-if="e.kind === 'model'">第 {{ e.step }} 步 · 模型响应 {{ e.ms }} ms <span v-if="e.tokens != null"> · {{ e.tokens }} tokens</span></template>
      <template v-else-if="e.kind === 'tool'">{{ toolLabel(e.name) }} · {{ e.ms }} ms {{ e.failed ? ' · 执行失败' : '' }}</template>
      <template v-else-if="e.kind === 'rag'">检索 {{ e.retrieved }} 段，选取 {{ e.injected }} 段</template>
    </p>
  </details>
  <p v-if="sources.length" class="sources">检索资料 · {{ sources.join('、') }}</p>
</template>
<style scoped>
details,.sources {font-size:13px;line-height:1.7;color:var(--color-muted-text);overflow-wrap:anywhere}
summary {cursor:pointer;color:var(--color-brand);padding:10px 0}
p {margin:0 0 5px}
</style>