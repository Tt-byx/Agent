import { defineStore } from 'pinia'
import { ref, watch } from 'vue'

// 当前标签页的草稿，不保存账号、订单或对话。
export const useItinerary = defineStore('itinerary', () => {
  const key = 'scenic.trip.v1'
  const items = ref([])
  const saved = ref(null)
  try {
    const plan = JSON.parse(sessionStorage.getItem(key+'.plan'))
    if (Array.isArray(plan?.request?.stops) && Array.isArray(plan.visits)) saved.value = plan
  } catch { /* 允许禁用浏览器存储 */ }
  watch(saved, value => {
    try { sessionStorage.setItem(key+'.plan',JSON.stringify(value)) } catch { /* 仅在内存保留 */ }
  },{flush:'sync'})
  try {
    const saved = JSON.parse(sessionStorage.getItem(key))
    if (Array.isArray(saved)) items.value = saved.filter(item => typeof item === 'string')
  } catch { /* 无存储权限时只在内存中编辑 */ }
  watch(items, value => {
    try { sessionStorage.setItem(key, JSON.stringify(value)) } catch { /* 同上 */ }
  }, { deep:true, flush:'sync' })
  function toggle(name) {
    const index = items.value.indexOf(name)
    if (index < 0) items.value.push(name)
    else items.value.splice(index, 1)
  }
  function moveUp(i) {
    if (i > 0 && i < items.value.length) items.value.splice(i-1, 0, items.value.splice(i, 1)[0])
  }
  return { items, saved, toggle, moveUp }
})
