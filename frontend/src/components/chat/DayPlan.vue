<script setup>
import { planMap } from '@/utils/park'
import { computed, ref } from 'vue'
import { useItinerary } from '@/stores/itinerary'
import { useChatStore } from '@/stores/chat'
import { serverNow } from '@/utils/serverTime'
import { useRouter } from 'vue-router'
import request from '@/api/request'

const props = defineProps({ initial:Object, items:Array })
const trip = useItinerary()
const chat = useChatStore()
const router = useRouter()
const dateAt = offset => new Date(serverNow()+(8+24*offset)*3600000).toISOString().slice(0,10)
const dates = new Set()
const stops = (props.items || []).map(item => {
  const match = item.match(/^(\d{4}-\d\d-\d\d) (\d\d:\d\d) (.+)$/)
  if (!match) return item
  dates.add(match[1])
  return match[3].replace(/[《》]/g,'')+'@'+match[2]
})
const plan = ref(props.initial || null)
const form = ref(props.initial?.request || {
  date:[...dates][0] || dateAt(1),start:'09:00',end:'16:00',people:2,slow:false,rain:false,lunch:false,stops
})
const editing = ref(!plan.value)
const previous = ref(null)
const busy = ref(false)
const error = ref('')
const add = ref('')
const choices = ['九龙灌浴','吉祥愿','灵山梵宫','五印坛城','灵山大佛','祥符禅寺','五智门','天下第一掌']
const available = computed(() => choices.filter(n => !form.value.stops.some(s=>s.split('@')[0]===n)))
const meal = computed(()=>plan.value?.visits.find(v=>v.name==='灵山素食馆'))
function begin() {
  error.value = ''
  form.value = {...plan.value.request, stops:[...plan.value.request.stops]}
  editing.value=true
}
async function calculate() {
  if (busy.value) return
  error.value=''
  busy.value=true
  try {
    const result = await request.post('/api/spot/plan', form.value, { timeout:12000 })
    if (!result?.request || !Array.isArray(result.visits)) throw new Error('暂时无法计算，请重试')
    previous.value=plan.value
    plan.value=result
    editing.value=false
    if (props.items) trip.saved=result
  } catch(e) { error.value=e.response?.data?.message || e.message }
  finally { busy.value=false }
}
function undo() {
  plan.value=previous.value
  previous.value=null
  if (props.items) trip.saved=plan.value
}
function save() {
  trip.saved=plan.value
  router.replace('/orders')
}
function book() {
  const r=plan.value.request
  chat.sendTextMessage('仅预览灵山素食馆预约，'+r.date+' '+meal.value.start+'，'+r.people+' 位，先不要确认。')
  router.replace('/chat')
}
</script>

<template>
<section class="plan">
  <form v-if="editing" @submit.prevent="calculate">
    <strong>{{ plan ? '调整行程' : '安排一天的游览' }}</strong>
    <p v-if="dates.size>1" class="warning">清单有多个日期，以下场次会统一按所选日期重新核对。</p>
    <fieldset :disabled="busy">
      <div class="grid">
        <label>游园日期<input type="date" v-model="form.date" :min="dateAt(0)" required></label>
        <label>同行人数<input v-model.number="form.people" type="number" min="1" max="20" required></label>
        <label>入园<input type="time" v-model="form.start" required></label>
        <label>最晚离园<input type="time" v-model="form.end" required></label>
      </div>
      <div class="prefs">
        <label><input type="checkbox" v-model="form.slow">慢行少走</label>
        <label><input type="checkbox" v-model="form.rain">雨天</label>
        <label><input type="checkbox" v-model="form.lunch">素食午餐</label>
      </div>
      <div class="prefs">
        <button type="button" v-for="(s,i) in form.stops" :key="s" @click="form.stops.splice(i,1)">{{ s }} ×</button>
        <select v-if="available.length && form.stops.length<7" aria-label="添加一站" v-model="add" @change="form.stops.push(add);add=''">
          <option disabled value="">＋ 添加一站</option>
          <option v-for="s in available" :key="s">{{ s }}</option>
        </select>
      </div>
      <p>按场次和步行时间优化顺序，最多 7 站。规划不会下单。</p>
      <p v-if="error" role="alert" class="warning">{{ error }}</p>
      <button class="primary">{{ busy ? '核对场次和路线…' : '计算行程' }}</button>
      <button v-if="plan" type="button" @click="editing=false">保留原计划</button>
    </fieldset>
  </form>
  <template v-else-if="plan">
    <strong>{{ plan.request.date }} · {{ plan.request.people }} 人</strong>
    <p>{{ plan.request.start }} 入园 · 最晚 {{ plan.request.end }} 离园 {{ plan.request.slow?' · 慢行':'' }}{{ plan.request.rain?' · 雨天':'' }}</p>
    <div v-for="v in plan.visits" :key="v.name" class="visit">
      <time>{{ v.start }}</time>
      <div><b>{{ v.name.split('@')[0] }}</b>　至 {{ v.end }}
        <p>步行约 {{ v.walk }} 分钟 · {{ v.note }}</p>
      </div>
    </div>
    <b v-if="plan.visits.length">{{ plan.exit }} 返回出口 · 含返程步行约 {{ plan.walking }} 分钟</b>
    <p class="warning" v-for="w in plan.warnings" :key="w">{{ w }}</p>
    <p>按导览图估时，路线与开放情况请以现场为准。修改计划不会更改订单。</p>
    <div class="prefs">
      <button v-if="plan.visits.length" @click="planMap(router,plan)">地图看行程</button>
      <button @click="begin">调整行程</button>
      <button v-if="previous" @click="undo">恢复上一版</button>
      <button v-if="!items" @click="save">存到行程</button>
      <button v-if="meal" :disabled="chat.loading" @click="book">预览午餐预约</button>
    </div>
  </template>
</section>
</template>
<style scoped>
.plan{margin:12px 0 18px;border:1px solid var(--color-line-strong);border-radius:12px;padding:15px;font-size:14px;line-height:1.55;color:var(--color-ink)}
strong{font-size:17px}
fieldset{border:0;padding:0;margin:0;min-width:0}
.grid{display:grid;grid-template-columns:minmax(0,1.3fr) minmax(0,1fr);gap:10px;margin:14px 0}
.grid label,p{font-size:12px;color:var(--color-muted-text)}
.grid input,button,select{background:var(--color-bg-tint);border:none;border-radius:8px;min-height:42px;color:inherit;padding:6px 9px;font:inherit}
.grid input{display:block;box-sizing:border-box;width:100%;min-width:0;font-size:16px;color:var(--color-ink)}
.prefs{display:flex;flex-wrap:wrap;align-items:center;gap:6px;margin-top:9px}
.prefs label{display:flex;gap:4px;align-items:center;height:40px;font-size:13px;accent-color:var(--color-brand)}
.primary{background:var(--color-brand);color:white;width:100%;margin:4px 0 8px}
button{cursor:pointer}
.visit{display:flex;gap:16px;border-top:1px solid var(--color-line);padding:12px 0 6px}
time{font-weight:600;font-variant-numeric:tabular-nums}
p{margin:5px 0 10px}
.warning{color:#924512}
</style>