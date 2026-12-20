/**
 * 极轻量的 Markdown 子集渲染。
 *
 * 为什么不引 marked + DOMPurify：
 *   我们要渲染的内容只有「加粗、短列表、换行、行内代码」四种，
 *   整套渲染器 + 消毒库约 15 KB gzip，而游客端首屏预算是 200 KB。
 *   而且第三方渲染器必须配消毒库才敢用 v-html —— 多一个依赖就多一份版本风险。
 *
 * 安全做法：**先整体转义 HTML，再只把白名单标记替换成标签**。
 * 模型就算原样吐出 `&lt;img src=x onerror=alert(1)&gt;`，转义后也只会显示成文字。
 */

function escapeHtml(text) {
  return String(text)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

/** 行内：**加粗** 与 `代码`（在已转义的文本上做，避免二次注入） */
function inline(text) {
  return text
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/`([^`]+)`/g, '<code>$1</code>')
}

/**
 * 把一段纯文本渲染成安全的 HTML。
 * 支持：# 小标题（渲染成加粗行）、- / • 列表、**加粗**、`代码`、换行。
 */
export function renderMarkdown(raw) {
  if (!raw) return ''
  const escaped = escapeHtml(raw)
  const lines = escaped.split(/\r?\n/)

  const out = []
  let inList = false
  const closeList = () => {
    if (inList) {
      out.push('</ul>')
      inList = false
    }
  }

  for (const line of lines) {
    const trimmed = line.trim()
    if (!trimmed) {
      closeList()
      continue
    }
    const listItem = trimmed.match(/^[-•]\s+(.*)$/)
    if (listItem) {
      if (!inList) {
        out.push('<ul>')
        inList = true
      }
      out.push(`<li>${inline(listItem[1])}</li>`)
      continue
    }
    closeList()
    const heading = trimmed.match(/^#{1,4}\s+(.*)$/)
    if (heading) {
      out.push(`<p class="md-h">${inline(heading[1])}</p>`)
      continue
    }
    out.push(`<p>${inline(trimmed)}</p>`)
  }
  closeList()
  return out.join('')
}