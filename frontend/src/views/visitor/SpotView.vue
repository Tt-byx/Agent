<script setup>
import { openMap } from '@/utils/park'
import { useItinerary } from '@/stores/itinerary'
import { places } from '@/utils/places'
import { serverNow } from '@/utils/serverTime'
const trip = useItinerary()
const showKey = s => dateOf.value+' '+s.time+' '+s.name
import { computed, onMounted, ref } from 'vue'
import { getSpotShows } from '@/api/spot'

/**
 * 探索页提供游园清单和演出计划。
 *   1. **场次来自后端唯一数据源**（GET /api/spot/shows）。此前前端写死一份、
 *      后端工具写死另一份，两边时间对不上 ——「今天/明天切换」也只是换了句说明文字，
 *      列表根本没变，是会被现场戳穿的功能性缺陷。
 *   2. 网络失败时用本地兜底表，保证这一页不会开天窗（演示现场没网也要能看）。
 */
const OPEN_HOURS = '07:30 – 17:30'
const LAST_ENTRY = '16:30'

/** 兜底场次：与后端 spot-schedule.yml 对齐；只在接口失败时使用 */
const FALLBACK = {
  weekday: [
    { time: '10:00', name: '九龙灌浴', note: '约 20 分钟，建议提前 10 分钟占位' },
    { time: '11:30', name: '九龙灌浴', note: '约 20 分钟' },
    { time: '14:30', name: '《吉祥愿》', note: '约 30 分钟，梵宫圣坛' },
    { time: '14:45', name: '九龙灌浴', note: '约 20 分钟' },
    { time: '16:00', name: '《吉祥愿》', note: '约 30 分钟，梵宫圣坛' },
    { time: '16:45', name: '九龙灌浴', note: '约 20 分钟' },
  ],
  weekendExtra: [
    { time: '13:00', name: '九龙灌浴', note: '约 20 分钟，周末加场' },
    { time: '11:00', name: '《吉祥愿》', note: '周末加场，梵宫圣坛' },
  ],
}

const day = ref('today')
const cache = ref({})
const loading = ref(false)

function localDate(offset = 0) {
  return new Date(serverNow() + (8 + offset*24)*3600000).toISOString().slice(0,10)
}

const dateOf = computed(() => localDate(day.value === 'today' ? 0 : 1))

function isWeekend(dateStr) {
  const d = new Date(`${dateStr}T12:00:00`)
  return d.getDay() === 0 || d.getDay() === 6
}

function fallbackFor(dateStr) {
  const list = [...FALLBACK.weekday]
  if (isWeekend(dateStr)) list.push(...FALLBACK.weekendExtra)
  return list.sort((a, b) => a.time.localeCompare(b.time))
}

async function load(dateStr) {
  if (cache.value[dateStr]) return
  loading.value = true
  try {
    const data = await getSpotShows(dateStr)
    if (!Array.isArray(data?.shows)) throw new Error('场次不可用')
    const shows = data.shows
      .map(s => s.status === 'OFF' ? { ...s, note: '当天不演出' } : s)
    cache.value = { ...cache.value, [dateStr]: { shows, label: data.updatedAt ? '更新于 ' + data.updatedAt.slice(11,16) : '演出计划' } }
  } catch {
    // 后端不可用：用本地兜底，页面照常展示
    cache.value = { ...cache.value, [dateStr]: { shows: fallbackFor(dateStr), label: '参考时间表' } }
  } finally {
    loading.value = false
  }
}

onMounted(() => load(dateOf.value))

function pick(next) {
  day.value = next
  load(dateOf.value)
}

const shows = computed(() => cache.value[dateOf.value]?.shows || [])
const dayLabel = computed(() => (day.value === 'today' ? '今天' : '明天'))
const weekdayLabel = computed(() => '日一二三四五六'[new Date(`${dateOf.value}T12:00:00`).getDay()])

/** 同一天型（平日→平日）场次本来就一样；把原因说出来，免得观众以为切换又没生效 */
const dayNote = computed(() => (isWeekend(dateOf.value)
  ? '周末加场（13:00 九龙灌浴、11:00《吉祥愿》）已包含在上面。'
  : '平日场次固定；周六日会加开 13:00 九龙灌浴与 11:00《吉祥愿》。'))
</script>

<template>
  <div class="page">
    <header class="page-head">
      <div>
        <p class="eyebrow">灵山胜境 · {{ dayLabel }}（{{ dateOf }} 周{{ weekdayLabel }}）</p>
        <h1 class="title">探索灵山</h1>
      </div>
      <!-- 绿点必须配文字：只有一个会呼吸的圆点，观众只会问「这代表什么」 -->
      <span class="live-tag">{{ cache[dateOf]?.label || '查询中' }}</span>
    </header>

    <div class="page-scroll">
      <button class="park-link" @click="openMap($router)">灵山地图 <span>查看园内步行路线　›</span></button>
      <h2>想去哪里？<button class="add" @click="$router.replace('/orders')">行程 {{ trip.items.length }} ›</button></h2>
      <div class="places">
        <button v-for="place in places" :key="place.name" @click="trip.toggle(place.name)" :aria-pressed="trip.items.includes(place.name)">
          <img :src="place.image" alt=""/>
          <span>{{ place.name }} <b>{{ trip.items.includes(place.name) ? '✓ 已加入' : '＋ 加入' }}</b></span>
        </button>
      </div>
      <a class="amap" href="https://uri.amap.com/search?keyword=无锡灵山胜境&city=无锡&view=map&src=lingshan&callnative=0" rel="noreferrer" target="_blank">前往景区 · 高德地图　↗</a>
      <section class="hours-card">
        <div class="hours-row">
          <span class="hours-label">开放时间</span>
          <strong>{{ OPEN_HOURS }}</strong>
        </div>
        <div class="hours-row">
          <span class="hours-label">停止入园</span>
          <strong>{{ LAST_ENTRY }}</strong>
        </div>
      </section>

      <h2>演出时间</h2>
      <div class="segmented" role="tablist">
        <button
          class="seg"
          :class="{ active: day === 'today' }"
          type="button"
          role="tab"
          :aria-selected="day === 'today'"
          @click="pick('today')"
        >今天</button>
        <button
          class="seg"
          :class="{ active: day === 'tomorrow' }"
          type="button"
          role="tab"
          :aria-selected="day === 'tomorrow'"
          @click="pick('tomorrow')"
        >明天</button>
      </div>

      <section v-if="shows.length" class="timeline">
        <article v-for="s in shows" :key="s.time + s.name" class="show-row">
          <time class="show-time">{{ s.time }}</time>
          <span class="show-line" aria-hidden="true"></span>
          <div class="show-body">
            <button v-if="s.status !== 'OFF'" class="add" @click="trip.toggle(showKey(s))">
              {{ trip.items.includes(showKey(s)) ? '移出行程' : '＋ 行程' }}
            </button>
            <button class="show-map" @click="openMap($router,[s.name])">{{ s.name }} <small>地图 ›</small></button>
            <p v-if="s.note">{{ s.note }}</p>
          </div>
        </article>
      </section>
      <p v-else class="empty">
        {{ loading ? '正在获取场次…' : '当天暂无演出。' }}
      </p>

      <p v-if="cache[dateOf]?.label === '参考时间表'" class="day-note">{{ dayNote }}</p>

      <p class="note">
        {{ dayLabel }}的场次如上。演出以现场公告为准，遇恶劣天气可能临时调整 ——
        入园后也可以直接问导游「下一场几点」。
      </p>
    </div>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--color-bg);
}

.page-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-shrink: 0;
  padding: calc(10px + env(safe-area-inset-top)) 16px 10px;
  border-bottom: 1px solid var(--color-line);
  background: var(--color-surface);
}

.eyebrow {
  margin: 0;
  font-size: 10px;
  letter-spacing: 0.08em;
  color: var(--color-muted-text);
}

.title {
  margin: 2px 0 0;
  font-size: 19px;
  font-weight: 600;
  color: var(--color-ink);
}

.live-tag {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--color-muted-text);
}

.live-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #07c160;
  box-shadow: 0 0 0 4px rgba(7, 193, 96, 0.16);
  animation: pulse 2.4s ease-in-out infinite;
}

@keyframes pulse {
  0%, 100% { box-shadow: 0 0 0 3px rgba(7, 193, 96, 0.12); }
  50% { box-shadow: 0 0 0 6px rgba(7, 193, 96, 0.06); }
}

.page-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 14px 24px;
}

.hours-card {
  display: grid;
  gap: 8px;
  padding: 14px 15px;
  border: 1px solid var(--color-line);
  border-radius: 14px;
  background: linear-gradient(135deg, #F3F8F4, var(--color-surface));
}

.hours-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  font-size: 13px;
}

.hours-label {
  color: var(--color-muted-text);
}

.hours-row strong {
  color: var(--color-ink);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.segmented {
  display: flex;
  gap: 4px;
  margin: 16px 0 14px;
  padding: 4px;
  border-radius: 999px;
  background: var(--color-bg-tint);
}

.seg {
  position: relative;
  flex: 1;
  height: 40px;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--color-muted-text);
  font-family: var(--font-body);
  font-size: 13px;
  cursor: pointer;
  transition: all 180ms ease-out;
}

.seg::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 100%;
  height: 44px;
  transform: translate(-50%, -50%);
}

.seg.active {
  background: var(--color-surface);
  color: var(--color-brand);
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(20, 34, 28, 0.12);
}

.timeline {
  display: flex;
  flex-direction: column;
}

.show-row {
  display: grid;
  grid-template-columns: 46px 14px 1fr;
  align-items: start;
  gap: 8px;
  padding: 11px 0;
  border-bottom: 1px solid var(--color-line);
}

.show-row:last-child {
  border-bottom: none;
}

.show-time {
  font-size: 13px;
  font-weight: 600;
  color: var(--color-brand);
  font-variant-numeric: tabular-nums;
  letter-spacing: 0.02em;
}

.show-line {
  justify-self: center;
  width: 1px;
  height: 100%;
  min-height: 26px;
  background: var(--color-line-strong);
}

.show-body {
  min-width: 0;
}

.show-body strong {
  font-size: 13.5px;
  color: var(--color-ink);
  line-height: 1.5;
}

.show-body p {
  margin: 3px 0 0;
  font-size: 11.5px;
  color: var(--color-muted-text);
}

.empty {
  margin: 24px 0;
  font-size: 12.5px;
  color: var(--color-muted-text);
  text-align: center;
}

.day-note {
  margin: 12px 0 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--color-muted-text);
}

.note {
  margin: 18px 0 0;
  padding: 11px 13px;
  border-radius: 12px;
  background: var(--color-brand-soft);
  color: var(--color-ink-soft);
  font-size: 11.5px;
  line-height: 1.7;
}
h2 {font:600 18px/42px var(--font-display);margin:0 0 8px}
.places{display:grid;grid-template-columns:1fr 1fr;gap:12px;margin-bottom:18px}
.places button,.add{background:none;border:0;color:var(--color-brand);cursor:pointer;padding:0}
.places button{text-align:left;font-size:14px;min-width:0}
.places img{width:100%;height:100px;object-fit:cover;border-radius:12px;display:block;margin-bottom:8px}
.places b{font-size:12px;font-weight:400;float:right}
.add{float:right;font-size:13px;min-height:40px;padding:0 4px}
.show-body{flex:1}
.amap{display:block;color:var(--color-brand);text-decoration:none;font-size:14px;padding:14px 0;margin-bottom:10px;border-top:1px solid var(--color-line)}
.park-link{display:flex;align-items:center;justify-content:space-between;width:100%;height:74px;padding:0 16px;margin-bottom:12px;background:linear-gradient(90deg,#101114bf,#10111440),url('/scenery/park-map.webp') center 48% / cover;color:white;border:none;border-radius:12px;font-size:18px;font-weight:600;cursor:pointer}
.park-link span{font-size:13px}
.show-map{background:none;border:none;font-weight:600;font-size:15px;color:var(--color-ink);cursor:pointer;padding:4px 0}
.show-map small{font-weight:400;color:var(--color-muted-text)}
</style>