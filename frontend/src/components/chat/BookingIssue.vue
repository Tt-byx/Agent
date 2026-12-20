<script setup>
import { ref, computed } from 'vue'
import { useChatStore } from '@/stores/chat'
import { newRequestId } from '@/utils/identity'
import { ensureVisitorToken } from '@/api/chat'
import request from '@/api/request'
const props = defineProps({ card:{type:Object,required:true} })
const chat = useChatStore()
const d = computed(() => {
  const data=props.card.data
  if (props.card.type === 'ticket_preview') return {
    kind:'ticket', date:data.visitDate, name:data.visitorType, count:data.count, reason:'预览已到期，请重新查票。'
  }
  if (props.card.type === 'dining_preview') return {
    kind:'dining',date:data.date,name:data.restaurantName,count:data.partySize,time:data.time,
    options:[data.time],reason:'原预览已到期，点击时段重新查询。'
  }
  return data
})
const count = ref(d.value.count)
const date = ref(d.value.date)
const busy = ref(false)
const error = ref('')
const pending = new Map()

async function retry(time) {
  if (busy.value || chat.loading) return
  busy.value=true
  error.value=''
  const key=[date.value,time,count.value].join('/')
  if (!pending.has(key)) pending.set(key,newRequestId().slice(4))
  try {
    const visitorToken=await ensureVisitorToken()
    if (!visitorToken && !localStorage.getItem('token')) throw new Error('连接中断，请稍后再试')
    const next=await request.post('/api/demo/retry-preview',{
      id:pending.get(key), kind:d.value.kind, name:d.value.name, date:date.value, count:count.value, time, visitorToken
    },{timeout:15000})
    if (!next?.type) throw new Error('暂时无法更新，请重试')
    chat.recoverCard(props.card,next)
    pending.clear()
    if (next.type==='booking_issue') error.value='该选项仍不可用，请调整条件'
  } catch(e) { error.value=e.response?.data?.message || e.message || '未能更新，请重试' }
  finally { busy.value=false }
}
</script>

<template>
  <section class="issue">
    <strong>{{ d.name }} · 暂未预订</strong>
    <p>{{ d.date }} {{ d.time }} · {{ d.count }} 人</p>
    <p>{{ d.reason || '原时段未开放或余位不足。选择时段重新查询座位。' }}</p>
    <fieldset :disabled="busy || chat.loading">
      <template v-if="d.kind==='dining'">
        <button v-for="time in d.options" :key="time" @click="retry(time)">{{ time }}</button>
        <button v-if="!d.options.length" @click="retry(d.time)">刷新当日余位</button>
      </template>
      <template v-else>
        <label>日期<input type="date" v-model="date"></label>
        <label>人数<input type="number" min="1" max="20" v-model.number="count"></label>
        <button @click="retry(null)">只重新查票</button>
      </template>
    </fieldset>
    <p role="status">{{ busy ? '正在更新…' : error || '其他预订保持不变，预览有效期不延长。' }}</p>
  </section>
</template>
<style scoped>
.issue{padding:15px;border:1px solid var(--color-line-strong);border-radius:12px;margin-top:10px}
.issue p{font-size:13px;line-height:1.6;margin:6px 0;color:var(--color-muted-text)}
fieldset{padding:0;min-width:0;border:none;display:flex;gap:6px;flex-wrap:wrap;align-items:center}
button,input{padding:8px 10px;border:0;border-radius:8px;min-height:42px;background:var(--color-bg-tint);font-size:15px;color:inherit}
button{cursor:pointer}
label{font-size:13px}
input[type=number]{width:60px}
</style>