<script setup>
import { Camera } from '@element-plus/icons-vue'
// 单行输入，随文字增高。
import { ref, nextTick, watch } from 'vue'

const emit = defineEmits(['sendText', 'stop', 'photo'])

const props = defineProps({
  loading: { type: Boolean, default: false },
  streaming: { type: Boolean, default: false },
})

const inputText = ref('')
const ta = ref(null)
const fileInput = ref(null)
const compressing = ref(false)

/** 打开系统相册/相机。每次先清空 value，保证连续选同一张图也能触发 change。 */
function openPhotoPicker() {
  if (props.loading || compressing.value) return
  const el = fileInput.value
  if (!el) return
  el.value = ''
  el.click()
}

function readFileAsDataURL(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(reader.result)
    reader.onerror = () => reject(reader.error || new Error('读取图片失败'))
    reader.readAsDataURL(file)
  })
}

function loadImage(src) {
  return new Promise((resolve, reject) => {
    const img = new Image()
    img.onload = () => resolve(img)
    img.onerror = () => reject(new Error('解码图片失败'))
    img.src = src
  })
}

/**
 * 手机原图通常 3~8MB，直接上传在景区弱网下要等很久。
 * 这里统一缩到最长边 1024、JPEG 0.8；任何一步失败都回退原文件，
 * 宁可慢一点，也不能因为压缩失败让用户拍的照片发不出去。
 */
async function compressImage(file) {
  if (!file || !file.type?.startsWith('image/')) return file

  const dataUrl = await readFileAsDataURL(file)
  const img = await loadImage(dataUrl)
  const width = img.naturalWidth || img.width
  const height = img.naturalHeight || img.height
  if (!width || !height) return file

  const scale = Math.min(1, 1024 / Math.max(width, height))
  const targetWidth = Math.max(1, Math.round(width * scale))
  const targetHeight = Math.max(1, Math.round(height * scale))

  const canvas = document.createElement('canvas')
  canvas.width = targetWidth
  canvas.height = targetHeight
  const ctx = canvas.getContext('2d')
  if (!ctx) return file

  // PNG 透明区域转 JPEG 会变黑，先铺一层白底
  ctx.fillStyle = '#FFFFFF'
  ctx.fillRect(0, 0, targetWidth, targetHeight)
  ctx.drawImage(img, 0, 0, targetWidth, targetHeight)

  const blob = await new Promise((resolve) => {
    canvas.toBlob(resolve, 'image/jpeg', 0.8)
  })
  if (!blob) return file

  const baseName = (file.name || 'photo').replace(/\.[^.]+$/, '') || 'photo'
  return new File([blob], `${baseName}.jpg`, {
    type: 'image/jpeg',
    lastModified: Date.now(),
  })
}

async function handleFileChange(event) {
  const file = event.target?.files?.[0]
  if (event.target) event.target.value = ''
  if (!file) return

  compressing.value = true
  let output = file
  try {
    output = await compressImage(file)
  } catch {
    output = file
  } finally {
    compressing.value = false
  }
  emit('photo', output)
}

/** 随内容自动增高：先归零再按 scrollHeight 撑开，避免删除文字后高度不回落 */
async function autoGrow() {
  await nextTick()
  const el = ta.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = Math.min(el.scrollHeight, 128) + 'px'
}

watch(inputText, autoGrow)

function handleSend() {
  const text = inputText.value.trim()
  if (!text || props.loading) return
  emit('sendText', text)
  inputText.value = ''
  nextTick(autoGrow)
}

function handleStop() {
  emit('stop')
}

function handleKeydown(e) {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault()
    handleSend()
  }
}

/**
 * 2026-12-09：删掉语音按钮，改成快捷指令芯片（见 ChatView）。
 *
 * 原因不是「不想做」，而是演示环境里它一定失败：MuMu 跑的是安卓 Chrome，
 * 国内访问不到 Google 的语音服务，webkitSpeechRecognition 会直接报 network。
 * 留一个按下去没反应的按钮，比没有这个按钮更伤体验。
 * 真要做语音，正确路径是服务端 ASR（录音上传转写）或小程序的原生录音接口。
 */
defineExpose({ openPhotoPicker })
</script>

<template>
  <div class="composer" :class="{ 'is-busy': loading }">
    <div class="composer-main">
      <!-- 拍照识景：视觉只有 28px，但 ::after 把命中区补到 44×44 -->
      <button
        class="btn-photo"
        type="button"
        aria-label="拍照识景"
        :disabled="loading || compressing"
        @click="openPhotoPicker"
      >
        <Camera style="width:22px" aria-hidden="true" />
      </button>

      <textarea
        ref="ta"
        v-model="inputText"
        class="composer-input"
        rows="1"
        placeholder="问导游，或说说你的计划"
        :disabled="loading"
        @keydown="handleKeydown"
      ></textarea>
    </div>

    <!-- 系统相册/相机入口：隐藏但可被按钮触发 -->
    <input
      ref="fileInput"
      class="file-input"
      type="file"
      accept="image/*"

      tabindex="-1"
      aria-hidden="true"
      @change="handleFileChange"
    />

    <div class="composer-bar">


      <div class="composer-actions">
        <!-- 流式输出中：给一个明确的「停下」入口，而不是让用户干等 -->
        <button
          v-if="streaming"
          class="btn-stop"
          type="button"
          @click="handleStop"
        >
          <span class="stop-square" aria-hidden="true"></span>
          停止
        </button>



        <button
          class="btn-send"
          type="button"
          :disabled="!inputText.trim() || loading"
          aria-label="发送"
          @click="handleSend"
        >
          <svg viewBox="0 0 24 24" width="18" height="18" fill="none" aria-hidden="true">
            <path d="M12 19V5M12 5l-6 6M12 5l6 6" stroke="currentColor"
                  stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>
          </svg>
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.composer {
  position: relative;
  display: flex;
  align-items: center;
  padding: 6px 8px;
  background: var(--color-surface);
  border: 1px solid var(--color-line-strong);
  border-radius: var(--radius-xl);
  box-shadow:none;
  transition: border-color var(--dur-fast) ease-out,
              box-shadow var(--dur-fast) ease-out;
}

.composer-main {
  display: flex;
  align-items: flex-start;
  gap: 2px;
}

.btn-photo {
  position: relative;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  margin: 1px 2px 0 0;
  padding: 0;
  border: none;
  border-radius: var(--radius-full);
  background: transparent;
  font-size: 17px;
  line-height: 1;
  cursor: pointer;
  transition: background var(--dur-fast) ease-out,
              transform var(--dur-fast) ease-out;
  -webkit-tap-highlight-color: transparent;
}

/* 视觉尺寸小巧，命中区 44×44（iOS HIG / WCAG 2.2） */
.btn-photo::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.btn-photo:hover:not(:disabled) {
  background: var(--color-bg-tint);
}

.btn-photo:active:not(:disabled) {
  transform: scale(0.94);
}

.btn-photo:disabled {
  opacity: 0.45;
  cursor: default;
}

.btn-photo:focus-visible {
  outline: 2px solid var(--color-brand);
  outline-offset: 2px;
}

/* 隐藏文件输入：不能用 display:none，某些 WebView 会拒绝 programmatic click */
.file-input {
  position: absolute;
  width: 1px;
  height: 1px;
  margin: -1px;
  padding: 0;
  border: 0;
  overflow: hidden;
  clip: rect(0 0 0 0);
  white-space: nowrap;
  opacity: 0;
}

.composer:focus-within {
  border-color: var(--color-brand);
  box-shadow: 0 0 0 3px var(--color-brand-glow), var(--shadow-1);
}

.composer.is-busy {
  background: var(--color-bg-tint);
}

.composer-input {
  flex: 1;
  min-width: 0;
  width: 100%;
  max-height: 200px;
  padding: 2px 2px 6px;
  border: none;
  background: transparent;
  font-family: var(--font-body);
  font-size: var(--text-base);
  line-height: 1.7;
  color: var(--color-ink);
  resize: none;
  outline: none;
  overflow-y: auto;
}

.composer-input::placeholder {
  color: var(--color-muted-text);
}

.composer-input:disabled {
  cursor: not-allowed;
}

.composer-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding-top: 2px;
}



.composer-actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-shrink: 0;
  /* 提示文案在移动端隐藏后，操作按钮仍然靠右 */
  margin-left: auto;
}

/* 发送：圆形实心，只在有内容时可用 —— 空心/灰色表示「还不能发」 */
.btn-send {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border: none;
  border-radius: var(--radius-full);
  background: var(--color-brand);
  color: #fff;
  cursor: pointer;
  transition: background var(--dur-fast) ease-out,
              transform var(--dur-fast) ease-out;
}

.btn-send:hover:not(:disabled) {
  background: var(--color-brand-hover);
  transform: translateY(-1px);
}

.btn-send:disabled {
  background: var(--color-line-strong);
  color: var(--color-muted-text);
  cursor: not-allowed;
}

.btn-send:focus-visible {
  outline: 2px solid var(--color-brand);
  outline-offset: 2px;
}

/* 停止：文字 + 一个小方块，比纯图标更容易理解 */
.btn-stop {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 34px;
  padding: 0 12px;
  border: 1px solid var(--color-line-strong);
  border-radius: var(--radius-full);
  background: var(--color-surface);
  font-family: var(--font-body);
  font-size: var(--text-xs);
  color: var(--color-ink-soft);
  cursor: pointer;
  transition: border-color var(--dur-fast) ease-out,
              color var(--dur-fast) ease-out;
}

.btn-stop:hover {
  border-color: var(--color-ink-soft);
  color: var(--color-ink);
}

.stop-square {
  width: 8px;
  height: 8px;
  border-radius: 2px;
  background: currentColor;
}

@media (max-width: 640px) {


  /* iOS 在 font-size < 16px 的输入框聚焦时会自动放大页面，这里必须 16px */
  .composer-input { font-size: 16px; }

  .composer {
    padding: 10px 12px 8px;
    border-radius: var(--radius-lg);
  }
}

.composer-main {flex:1;min-width:0;align-items:center;gap:6px}
.composer-bar {margin:0;padding:0;flex:none}
.is-busy .btn-send {display:none}
.composer-input {min-width:0;max-height:128px;font-size:16px;line-height:24px;padding:5px 0}
.btn-photo {color:var(--color-brand)}
.composer {border-radius:12px}
</style>
