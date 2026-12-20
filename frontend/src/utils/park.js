import graph from '../../../backend-java/src/main/resources/park-map.json'

export const { width, height } = graph
export const nodes = graph.nodes.map((n,id) => ({ ...n, id }))
export function parkId(value) {
  const text = String(value ?? '').replace(/^\d{4}-\d\d-\d\d \d\d:\d\d /,'').split('@')[0].replace(/[《》]/g,'').trim()
  return nodes.findIndex(n => n.name === text || n.aliases?.includes(text))
}

// 与 ParkGraph 相同的最短步行时间及平局顺序，本地切换目的地无需二次请求。
const costs = nodes.map(a=>nodes.map(b=>a===b?0:Infinity))
const next = nodes.map(()=>[])
const bends = nodes.map(()=>[])
for (const {from:a,to:b,minutes,via} of graph.edges) {
  costs[a][b]=costs[b][a]=minutes
  next[a][b]=b
  next[b][a]=a
  bends[a][b]=via
  bends[b][a]=[...via].reverse()
}
for(let k=0;k<nodes.length;k++) for(let i=0;i<nodes.length;i++) for(let j=0;j<nodes.length;j++){
  if(costs[i][k]+costs[k][j]<costs[i][j]){
    costs[i][j]=costs[i][k]+costs[k][j]
    next[i][j]=next[i][k]
  }
}
export function walk(from,to) {
  const steps=[nodes[from]]
  const points=[[nodes[from].x,nodes[from].y]]
  for (let a=from; a!==to;) {
    const b=next[a][to]
    steps.push(nodes[b])
    points.push(...bends[a][b],[nodes[b].x,nodes[b].y])
    a=b
  }
  return {minutes:costs[from][to],points,steps}
}

// 地图覆盖在当前 Tab 上，保留原有表单、聊天记录和滚动位置。
export function openMap(router, names = ['九龙灌浴','灵山梵宫'], plan) {
  const ids=names.map(parkId)
  if (ids.some(id=>id<0)) return
  const query = { ...router.currentRoute.value.query, map:ids.join('-') }
  if(plan) {
    query.pace=(plan.request.slow?'s':'')+(plan.request.rain?'r':'')
    query.at=[...plan.visits.map(v=>v.start),plan.exit].join(',')
    query.shows=plan.visits.map(v=>v.name.includes('吉祥愿')?'1':'0').join('')
  }
  return router.push({ query, state:{parkOverlay:true} })
}
export function planMap(router, plan) {
  openMap(router,['游客中心',...plan.visits.map(v=>v.name),'游客中心'],plan)
}

