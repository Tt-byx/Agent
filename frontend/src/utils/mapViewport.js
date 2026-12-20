import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { width, height } from './park'

const clamp = (v,min,max)=>Math.max(min,Math.min(max,v))
export function useMapViewport(stage){
  const w=ref(0), h=ref(0), x=ref(0), y=ref(0), zoom=ref(1)
  // 小屏略微压缩纵向留白，所有图层共用同一坐标变换。
  const scale=computed(()=>Math.max(w.value/width,h.value/height*.91)*zoom.value)
  const sy=computed(()=>Math.max(h.value/height,w.value/width*.78)*zoom.value)
  const pixels=computed(()=>({width:width*scale.value+'px',height:height*sy.value+'px',
    transform:'translate3d('+x.value+'px,'+y.value+'px,0)'}))
  function pan(left,top){
    x.value=clamp(left,w.value-width*scale.value,0)
    y.value=clamp(top,h.value-height*sy.value,0)
  }
  function center(px=width/2,py=height/2){
    pan(w.value/2-px*scale.value,h.value/2-py*sy.value)
  }
  function magnify(factor,cx=w.value/2,cy=h.value/2){
    const old=zoom.value
    zoom.value=clamp(old*factor,1,4)
    pan(cx-(cx-x.value)*zoom.value/old,cy-(cy-y.value)*zoom.value/old)
  }
  function reset(){zoom.value=1;center()}
  const pointers=new Map()
  let moved=false,origin
  function gesture(){
    const [a,b]=pointers.values()
    return b ? [(a.x+b.x)/2,(a.y+b.y)/2,Math.hypot(a.x-b.x,a.y-b.y)] : [a.x,a.y,0]
  }
  function down(e){
    if(e.button!==0)return
    if(!pointers.size){moved=false;origin=[e.clientX,e.clientY]}
    else moved=true
    e.target.setPointerCapture(e.pointerId)
    pointers.set(e.pointerId,{x:e.clientX,y:e.clientY})
  }
  function move(e){
    if(!pointers.has(e.pointerId))return
    const [ox,oy,od]=gesture()
    pointers.set(e.pointerId,{x:e.clientX,y:e.clientY})
    if(!moved && Math.hypot(e.clientX-origin[0],e.clientY-origin[1])<5)return
    moved=true
    const [nx,ny,nd]=gesture()
    const rect=stage.value.getBoundingClientRect()
    if(od>0 && nd>0)magnify(nd/od,ox-rect.left,oy-rect.top)
    pan(x.value+nx-ox,y.value+ny-oy)
  }
  function end(e){pointers.delete(e.pointerId)}
  function click(e){if(moved && e.detail){e.stopPropagation();e.preventDefault()}}
  function wheel(e){
    const rect=stage.value.getBoundingClientRect()
    magnify(Math.exp(-e.deltaY/450),e.clientX-rect.left,e.clientY-rect.top)
  }
  let observer
  onMounted(()=>{
    observer=new ResizeObserver(([entry])=>{
      const previous=scale.value
      const px=previous?(w.value/2-x.value)/previous:width/2
      const py=previous?(h.value/2-y.value)/sy.value:height/2
      w.value=entry.contentRect.width
      h.value=entry.contentRect.height
      center(px,py)
    })
    observer.observe(stage.value)
  })
  onBeforeUnmount(()=>observer?.disconnect())
  return {pixels,zoom,scale,center,magnify,reset,down,move,end,click,wheel}
}

