import test from 'node:test'
import assert from 'node:assert/strict'

import * as ux from '../public/app/ux.js'

const XSS_PAYLOADS = [
  '<script>window.__xss = 1</script>',
  '<img src=x onerror=alert(1)>',
  '<svg/onload=alert(1)>',
  '"><img src=x onerror="alert(1)">',
  "https://example.com/?a=1\"onerror=\"alert(1)",
  "https://example.com/?a=1'onclick='alert(1)",
  'https://example.com/path"><script>alert(1)</script>',
  'javascript:alert(1)',
  'data:text/html,<script>alert(1)</script>',
]

/**
 * 解析 HTML 片段中的所有开始标签，断言不存在可执行标签、事件处理器属性或危险协议。
 */
function assertNoExecutableMarkup(html, contextLabel) {
  const tagRegex = /<\s*([a-zA-Z0-9:-]+)([^>]*)>/g
  const allowedTags = new Set(['a', 'div', 'span', 'button', 'mark', 'br'])
  for (const match of html.matchAll(tagRegex)) {
    const tag = match[1].toLowerCase()
    const attrs = match[2] || ''
    assert.ok(
      allowedTags.has(tag),
      `[${contextLabel}] 检测到未授权/可执行标签 <${tag}>，完整输出：${html}`,
    )
    assert.ok(
      !/\son[a-z]+\s*=/i.test(attrs),
      `[${contextLabel}] 检测到内联事件处理器属性：${attrs}`,
    )
    assert.ok(
      !/\b(?:javascript|vbscript|data)\s*:/i.test(attrs),
      `[${contextLabel}] 检测到危险协议属性：${attrs}`,
    )
    if (tag === 'a') {
      const hrefMatch = /\bhref="([^"]*)"/.exec(attrs)
      assert.ok(hrefMatch, `[${contextLabel}] <a> 缺少双引号 href 属性：${attrs}`)
      const href = hrefMatch[1]
      assert.match(href, /^https?:\/\//i, `[${contextLabel}] <a> href 必须为 http/https：${href}`)
      assert.ok(
        !/&(quot|lt|gt|#39);/i.test(href),
        `[${contextLabel}] <a> href 吞入了转义 HTML 实体（潜在属性/链接注入）：${href}`,
      )
      assert.ok(
        !/[<>"'`]/.test(href),
        `[${contextLabel}] <a> href 含危险字符：${href}`,
      )
      assert.ok(attrs.includes('rel="noopener noreferrer"'), `[${contextLabel}] <a> 缺少安全 rel`)
    }
  }
}

test('XSS 专项：escapeHtml 与 renderSafeRichText 防御消息正文/群公告/链接预览/转发内容注入', () => {
  assert.equal(typeof ux.escapeHtml, 'function', 'ux.js 必须导出统一 escapeHtml')
  assert.equal(typeof ux.renderSafeRichText, 'function', 'ux.js 必须导出统一 renderSafeRichText')

  for (const payload of XSS_PAYLOADS) {
    // 1. 消息正文
    const msgHtml = `<div class="msg-text">${ux.renderSafeRichText(payload)}</div>`
    assertNoExecutableMarkup(msgHtml, `message:${payload}`)

    // 2. 全站/群公告横幅
    const annHtml = `<div class="site-announcement-banner"><span>${ux.escapeHtml(payload)}</span></div>`
    assertNoExecutableMarkup(annHtml, `announcement:${payload}`)

    // 3. 转发与引用摘要
    const fwdHtml = `<div class="msg-quote">引用：${ux.escapeHtml(payload)}</div>`
    assertNoExecutableMarkup(fwdHtml, `forward:${payload}`)

    // 4. 链接预览文本
    const previewHtml = `<div class="msg-preview">${ux.renderSafeRichText(`查看链接 ${payload} 详情`)}</div>`
    assertNoExecutableMarkup(previewHtml, `link-preview:${payload}`)

    // 5. 个人主页与好友详情社交资料字段（地区 / 职业 / 标签 / 签名 / 简介 / 个人网站）
    const safeUrl = ux.sanitizeExternalUrl(payload)
    const socialHtml = `<div class="profile-bio"><span>${ux.escapeHtml(payload)}</span>${safeUrl ? `<a href="${ux.escapeHtml(safeUrl)}" rel="noopener noreferrer">外链</a>` : ''}</div>`
    assertNoExecutableMarkup(socialHtml, `social-profile:${payload}`)
  }
})

test('XSS 专项：linkifyEscapedText 不得吞入 &quot;/&lt;/&gt;/&#39; 实体且能兜底未转义输入', () => {
  // 经过 escapeHtml 的 URL 紧跟恶意属性，href 必须在实体之前终止
  const escapedInput =
    'https://example.com/?q=1&quot;&gt;&lt;img src=x onerror=alert(1)&gt;'
  const linked = ux.linkifyEscapedText(escapedInput)
  assertNoExecutableMarkup(linked, 'escaped-url-with-entities')
  assert.ok(
    linked.includes('href="https://example.com/?q=1"'),
    `URL 应在实体前截断，实际输出：${linked}`,
  )

  // 即使调用方漏调 escapeHtml 直接传入裸 XSS，也绝不能产出可执行节点
  const rawAttack = 'https://example.com/?a="onerror="alert(1)<script>alert(2)</script>'
  const safeFromRaw = ux.linkifyEscapedText(rawAttack)
  assertNoExecutableMarkup(safeFromRaw, 'raw-untrusted-call')
  assert.ok(!safeFromRaw.includes('<script>'), `裸 <script> 未被阻止：${safeFromRaw}`)
})

test('XSS 专项：javascript: 伪协议与普通正常链接分别拒绝与放行', () => {
  const jsLink = ux.renderSafeRichText('点击 javascript:alert(1) 试试')
  assert.ok(!jsLink.includes('<a '), 'javascript: 不得被识别为链接')
  assertNoExecutableMarkup(jsLink, 'javascript-uri')

  const okLink = ux.renderSafeRichText('访问 https://openchat.example/docs?v=1&lang=zh 查看')
  assertNoExecutableMarkup(okLink, 'valid-https-link')
  assert.ok(
    okLink.includes('href="https://openchat.example/docs?v=1&amp;lang=zh"'),
    `合法带 & 查询参数的 https 链接应正常保留，实际：${okLink}`,
  )
})
