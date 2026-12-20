<script setup>
import { openMap,parkId } from '@/utils/park'
/**
 * 拍照识景结果卡。
 *
 * <p>和 ToolCard 一样是「对话里的结果卡」：边框、圆角、阴影都沿用同一套观感，
 * 但信息层级刻意压低 —— 游客先看照片和景点名，再看讲解，卡片不抢正文注意力。
 */
import { computed } from 'vue'

const props = defineProps({
  photo: { type: Object, required: true },
})

const emit = defineEmits(['guide'])

const loading = computed(() => props.photo?.status === 'loading')
const recognized = computed(() => props.photo?.recognized === true)


const tags = computed(() => (Array.isArray(props.photo?.tags) ? props.photo.tags : []))
const highlights = computed(() => (Array.isArray(props.photo?.highlights) ? props.photo.highlights : []))

const photoAlt = computed(() => (
  recognized.value && props.photo?.spotName ? `拍摄的${props.photo.spotName}` : '拍摄的照片'
))

function openGuide() {
  if (props.photo?.spotName) emit('guide', props.photo.spotName)
}
</script>

<template>
  <article class="photo-card" :class="{ 'is-loading': loading, 'is-failed': !loading && !recognized }">
    <div class="photo-frame">
      <img v-if="photo.imageUrl" class="photo-img" :src="photo.imageUrl" :alt="photoAlt" />
      <div v-else class="photo-placeholder" aria-hidden="true">📷</div>

      <span v-if="loading" class="photo-status" role="status">
        <span class="status-dot" aria-hidden="true"></span>
        正在识别…
      </span>
      <span v-else-if="!recognized" class="photo-status is-muted">没认出来</span>
    </div>

    <template v-if="recognized && !loading">
      <div class="photo-head">
        <div class="spot-line">
          <h3 class="spot-name">{{ photo.spotName }}</h3>
          <span v-if="photo.area" class="spot-area">{{ photo.area }}</span>
        </div>
        <div class="photo-badges">
          <span class="badge confidence">演示匹配</span>
        </div>
      </div>

      <div v-if="tags.length" class="tag-row">
        <span v-for="tag in tags" :key="tag" class="tag">{{ tag }}</span>
      </div>

      <p v-if="photo.summary" class="summary">{{ photo.summary }}</p>

      <ul v-if="highlights.length" class="highlights">
        <li v-for="(item, index) in highlights" :key="index">{{ item }}</li>
      </ul>

      <p v-if="photo.tip" class="tip">
        <span class="tip-icon" aria-hidden="true">💡</span>{{ photo.tip }}
      </p>

      <div class="photo-actions">
        <button v-if="parkId(photo.spotName)>=0" class="guide-btn" @click="openMap($router,[photo.spotName])">地图位置</button>
        <button class="guide-btn" type="button" @click="openGuide">让导游讲讲这里</button>
      </div>
    </template>
  </article>
</template>

<style scoped>
.photo-card {
  width: 100%;
  margin: 0 0 12px;
  border: 1px solid var(--color-line);
  border-radius: 14px;
  background: var(--color-surface);
  box-shadow: var(--shadow-2);
  overflow: hidden;
  animation: photo-card-in var(--dur-base) var(--ease-out);
}

@keyframes photo-card-in {
  from { opacity: 0; transform: translateY(6px) scale(0.985); }
  to   { opacity: 1; transform: translateY(0) scale(1); }
}

.photo-frame {
  position: relative;
  padding: 10px 10px 0;
}

.photo-img,
.photo-placeholder {
  display: block;
  width: 100%;
  height: 180px;
  border-radius: 12px;
  background: var(--color-bg-tint);
}

.photo-img {
  object-fit: cover;
}

.photo-placeholder {
  display: grid;
  place-items: center;
  font-size: 30px;
}

.photo-status {
  position: absolute;
  left: 22px;
  bottom: 12px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  border-radius: var(--radius-full);
  background: var(--color-surface);
  box-shadow: var(--shadow-1);
  color: var(--color-ink-soft);
  font-size: var(--text-xs);
  line-height: 1.5;
}

.photo-status.is-muted {
  background: var(--color-bg-tint);
  box-shadow: none;
  color: var(--color-muted-text);
}

.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-brand);
  animation: status-pulse 1.2s ease-in-out infinite;
}

@keyframes status-pulse {
  0%, 100% { opacity: 0.35; transform: scale(0.85); }
  50%      { opacity: 1;    transform: scale(1.1); }
}

.photo-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 12px 14px 0;
}

.spot-line {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}

.spot-name {
  margin: 0;
  font-size: var(--text-lg);
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: 0.01em;
  color: var(--color-ink);
}

.spot-area {
  font-size: var(--text-xs);
  color: var(--color-muted-text);
}

.photo-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.badge {
  padding: 2px 9px;
  border-radius: var(--radius-full);
  font-size: 11px;
  line-height: 1.6;
  white-space: nowrap;
}

.badge.confidence {
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
}

.tag-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 10px 14px 0;
}

.tag {
  padding: 2px 9px;
  border-radius: var(--radius-full);
  background: var(--color-brand-soft);
  color: var(--color-brand);
  font-size: 11px;
  line-height: 1.6;
}

.summary {
  margin: 10px 14px 0;
  font-size: var(--text-sm);
  line-height: 1.75;
  color: var(--color-ink-soft);
}

.highlights {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 10px 14px 0;
  padding-left: 18px;
  font-size: var(--text-sm);
  line-height: 1.7;
  color: var(--color-ink-soft);
}

.highlights li::marker {
  color: var(--color-brand);
}

.tip {
  margin: 10px 14px 0;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
  font-size: var(--text-xs);
  line-height: 1.65;
}

.tip-icon {
  margin-right: 4px;
}

.photo-actions {
  flex-wrap:wrap;gap:6px;
  padding: 10px 14px 14px;
}

.guide-btn {
  position: relative;
  width: 100%;
  min-height: 40px;
  padding: 9px 18px;
  border: none;
  border-radius: var(--radius-full);
  background: var(--color-brand);
  color: #fff;
  font-family: var(--font-body);
  font-size: var(--text-sm);
  cursor: pointer;
  transition: background var(--dur-fast) ease-out,
              transform var(--dur-fast) ease-out;
  -webkit-tap-highlight-color: transparent;
}

/* 视觉高度保持 40px，命中区补到 44px（和 ToolCard 的按钮一致） */
.guide-btn::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 100%;
  height: 44px;
  min-width: 44px;
  transform: translate(-50%, -50%);
}

.guide-btn:hover {
  background: var(--color-brand-hover);
  transform: translateY(-1px);
}

.guide-btn:focus-visible {
  outline: 2px solid var(--color-brand);
  outline-offset: 2px;
}
</style>
