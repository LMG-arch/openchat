/**
 * 可重复执行的桌面客户端 Edge/Chrome CDP 端到端实测脚本（D-A-546 / BLOCKER-2）。
 *
 * 用法：
 *   node web/console/tests/e2e-desktop-cdp.mjs --url http://127.0.0.1:18080
 *
 * 可选环境变量：
 *   OPENCHAT_E2E_URL      目标 openchat 服务基址（默认 http://127.0.0.1:18080）
 *   OPENCHAT_E2E_BROWSER  浏览器可执行文件路径（默认自动探测 Edge / Chrome）
 *   OPENCHAT_E2E_CDP_PORT 无头 CDP 调试端口（默认 19222）
 */

import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'

function parseArgs(argv) {
  const out = {
    url: process.env.OPENCHAT_E2E_URL || 'http://127.0.0.1:18080',
    secondUrl: process.env.OPENCHAT_E2E_SECOND_URL || '',
    browser: process.env.OPENCHAT_E2E_BROWSER || '',
    cdpPort: Number(process.env.OPENCHAT_E2E_CDP_PORT || 19222),
  }
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--url' && argv[i + 1]) out.url = argv[++i]
    else if (argv[i] === '--second-url' && argv[i + 1]) out.secondUrl = argv[++i]
    else if (argv[i] === '--browser' && argv[i + 1]) out.browser = argv[++i]
    else if (argv[i] === '--cdp-port' && argv[i + 1]) out.cdpPort = Number(argv[++i])
  }
  return out
}

function findBrowser(explicitPath) {
  const candidates = [
    explicitPath,
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    '/usr/bin/microsoft-edge',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium-browser',
    '/usr/bin/chromium',
  ].filter(Boolean)
  for (const p of candidates) {
    if (fs.existsSync(p)) return p
  }
  throw new Error('未找到可用的 Edge/Chrome 浏览器，请通过 --browser 或 OPENCHAT_E2E_BROWSER 指定路径')
}

async function waitForJson(url, timeoutMs = 15000) {
  const deadline = Date.now() + timeoutMs
  let lastErr = null
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url)
      if (res.ok) return await res.json()
    } catch (err) {
      lastErr = err
    }
    await new Promise((r) => setTimeout(r, 250))
  }
  throw new Error(`等待 ${url} 超时：${lastErr?.message || '无响应'}`)
}

class CdpClient {
  constructor(ws) {
    this.ws = ws
    this.nextId = 1
    this.pending = new Map()
    this.events = []
    ws.addEventListener('message', (ev) => {
      const msg = JSON.parse(String(ev.data))
      if (msg.id && this.pending.has(msg.id)) {
        const { resolve, reject } = this.pending.get(msg.id)
        this.pending.delete(msg.id)
        if (msg.error) reject(new Error(msg.error.message || JSON.stringify(msg.error)))
        else resolve(msg.result)
      } else if (msg.method) {
        this.events.push(msg)
      }
    })
  }

  send(method, params = {}) {
    const id = this.nextId++
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ id, method, params }))
    })
  }

  async evalJs(expression) {
    const res = await this.send('Runtime.evaluate', {
      expression,
      awaitPromise: true,
      returnByValue: true,
    })
    if (res.exceptionDetails) {
      throw new Error(`页面脚本异常：${res.exceptionDetails.text}`)
    }
    return res.result?.value
  }
}

async function main() {
  const opts = parseArgs(process.argv.slice(2))
  const baseUrl = opts.url.replace(/\/$/, '')
  const browserPath = findBrowser(opts.browser)

  // 1. 先检查目标 openchat 服务可达
  const metaRes = await fetch(`${baseUrl}/api/server/v1/metadata`, {
    headers: { 'X-Openchat-Api-Version': 'v1' },
  })
  assert.equal(metaRes.status, 200, `目标服务元数据不可达：HTTP ${metaRes.status}`)

  const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'openchat-e2e-cdp-'))
  const proc = spawn(
    browserPath,
    [
      '--headless=new',
      '--disable-gpu',
      '--no-first-run',
      '--no-default-browser-check',
      `--remote-debugging-port=${opts.cdpPort}`,
      `--user-data-dir=${userDataDir}`,
      '--window-size=1280,820',
      'about:blank',
    ],
    { stdio: 'ignore' },
  )

  let ws = null
  try {
    const targets = await waitForJson(`http://127.0.0.1:${opts.cdpPort}/json/list`)
    const pageTarget = targets.find((t) => t.type === 'page') || targets[0]
    assert.ok(pageTarget?.webSocketDebuggerUrl, '未获取到 CDP page target')

    ws = new WebSocket(pageTarget.webSocketDebuggerUrl)
    await new Promise((resolve, reject) => {
      ws.addEventListener('open', resolve, { once: true })
      ws.addEventListener('error', reject, { once: true })
    })

    const cdp = new CdpClient(ws)
    await cdp.send('Page.enable')
    await cdp.send('Runtime.enable')
    await cdp.send('Network.enable')

    const appUrl = `${baseUrl}/console/app/`
    await cdp.send('Page.navigate', { url: appUrl })
    await new Promise((r) => setTimeout(r, 1500))

    // 验证页面正确渲染登录/工作台且零未捕获异常
    const appLoaded = await cdp.evalJs(`Boolean(document.getElementById('app')?.innerHTML.trim())`)
    assert.equal(appLoaded, true, '桌面端 #app 未渲染')

    // 真实浏览器内实测注册 + 发含 XSS 载荷消息（通过同源 API + 界面渲染验证不执行）
    const suffix = Date.now().toString(36)
    const xssPayload = 'E2E测试 <img src=x onerror="window.__xssTriggered=1"> https://example.com/?a=1"><script>window.__xssTriggered=2</script>'
    const verdict = await cdp.evalJs(`(async () => {
      const { desktopApi } = await import('/console/app/api.js')
      const { renderSafeRichText } = await import('/console/app/ux.js')
      const u1 = await desktopApi.register({ displayName: 'E2E甲', username: 'e2ea_${suffix}', password: 'password123' })
      const u2 = await desktopApi.register({ displayName: 'E2E乙', username: 'e2eb_${suffix}', password: 'password123' })
      const u3 = await desktopApi.register({ displayName: 'E2E丙', username: 'e2ec_${suffix}', password: 'password123' })
      const t1 = u1.device_session.access_token
      const t2 = u2.device_session.access_token
      const t3 = u3.device_session.access_token
      await desktopApi.updateProfile(t2, { signature: '乙的个性签名', bio: '乙的个人简介' })
      await desktopApi.updateAccountStatus(t2, 'online')
      const req = await desktopApi.sendRelationRequest(t1, { recipientAccountId: u2.account_id, message: 'e2e' })
      await desktopApi.acceptRelationRequest(t2, req.request_id)
      // 用递增短号添加 u3 为好友（且暂不发任何消息，用于实测通讯录点发消息直跳新建私聊页）
      const p3 = await desktopApi.getProfile(t3)
      const req3 = await desktopApi.sendRelationRequest(t1, { recipientAccountId: p3.account_no, message: 'short-no' })
      await desktopApi.acceptRelationRequest(t3, req3.request_id)
      const msg = await desktopApi.sendDirectMessage(t1, { toAccountId: u2.account_id, content: ${JSON.stringify(xssPayload)} })

      const box = document.createElement('div')
      box.innerHTML = renderSafeRichText(msg.content)
      document.body.appendChild(box)
      await new Promise((r) => setTimeout(r, 150))
      const scripts = box.querySelectorAll('script, img, svg, iframe').length
      const triggered = Boolean(window.__xssTriggered)
      box.remove()

      // 真实通过桌面 UI 登录并验证登录账号展示与设置页 Agent 凭证签发/调用/吊销闭环
      document.getElementById('f-user').value = 'e2ea_${suffix}'
      document.getElementById('f-pass').value = 'password123'
      document.getElementById('auth-form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('rail-user-label')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const railUser = document.getElementById('rail-user-label')?.textContent?.trim() || ''
      const paneAcc = document.getElementById('pane-current-account')?.textContent?.trim() || ''

      document.querySelector('.rail-btn[data-nav="settings"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('settings-login-username')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const settingsProfileFormRemoved = !document.getElementById('btn-save-profile') && !document.getElementById('prof-name')
      const settingsUser = document.getElementById('settings-login-username')?.textContent?.trim() || ''
      const settingsAccountNo = document.getElementById('settings-account-no')?.textContent?.trim() || ''
      document.querySelector('.settings-nav-btn[data-settings-tab="agent"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('btn-issue-agent-cred')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.getElementById('btn-issue-agent-cred')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('issued-agent-token-value')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const issuedToken = document.getElementById('issued-agent-token-value')?.textContent?.trim() || ''
      const agentRes = await fetch('/api/agent/v1/accounts/me/profile', {
        headers: {
          Authorization: 'Bearer ' + issuedToken,
          'X-Openchat-Api-Version': 'v1',
        },
      })
      const agentStatus = agentRes.status
      const agentPatchRes = await fetch('/api/agent/v1/accounts/me/profile', {
        method: 'PATCH',
        headers: {
          Authorization: 'Bearer ' + issuedToken,
          'X-Openchat-Api-Version': 'v1',
          'X-Openchat-Idempotency-Key': 'e2e-agent-patch-${suffix}',
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({
          region: '杭州',
          occupation: 'AI 代理',
          tags: ['自动测试'],
          birthday: '2000-06-15',
        }),
      })
      const agentPatchStatus = agentPatchRes.status
      const agentPatchJson = await agentPatchRes.json().catch(() => ({}))
      const agentPatchedRegion = agentPatchJson?.data?.region || ''
      const agentPatchedTag = agentPatchJson?.data?.tags?.[0] || ''
      document.querySelector('.btn-revoke-agent-cred')?.click()
      await new Promise((r) => setTimeout(r, 600))
      const afterRevokeRes = await fetch('/api/agent/v1/accounts/me/profile', {
        headers: {
          Authorization: 'Bearer ' + issuedToken,
          'X-Openchat-Api-Version': 'v1',
        },
      })

      // 朋友圈全闭环实测（D-A-553）：他人点赞/评论提醒+红点、点赞人展示、点赞防跳顶、刷新与切号切回持久保留
      const postedMoments = []
      for (let i = 1; i <= 6; i++) {
        const m = await desktopApi.publishMoment(t1, {
          content: 'E2E动态第' + i + '条 ' + '内容填充用于撑出滚动条 '.repeat(6),
        })
        postedMoments.push(m)
      }
      const latestMomentId = postedMoments[postedMoments.length - 1].moment_id
      const lowerMomentId = postedMoments[0].moment_id

      // 等待至少一轮后台轮询把 6 条动态写入基准（此时仍停留在设置页，尚未切到朋友圈）
      await new Promise((r) => setTimeout(r, 4000))

      // 由好友 u2（E2E乙）给最新动态点赞并发表评论
      await desktopApi.likeMoment(t2, latestMomentId)
      const bCommentText = 'E2E乙的持久化评论_' + '${suffix}'
      await desktopApi.commentMoment(t2, { momentId: latestMomentId, content: bCommentText })

      // 等待后台 3.5 秒轮询检测到他人点赞与评论并点亮左栏朋友圈红点及窗口标题
      let badgeBeforeEnter = ''
      let titleBeforeEnter = ''
      for (let i = 0; i < 60; i++) {
        const b = document.querySelector('.rail-btn[data-nav="moments"] .rail-badge')
        if (b && Number(b.textContent.trim()) >= 2) {
          badgeBeforeEnter = b.textContent.trim()
          titleBeforeEnter = document.title
          break
        }
        await new Promise((r) => setTimeout(r, 150))
      }

      // 进入朋友圈：不得悄无声息清零！必须出现顶部常驻未读提醒横幅 #moment-unread-banner 与点赞人名单
      document.querySelector('.rail-btn[data-nav="moments"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.querySelector('.moment-likes-bar') && document.getElementById('moment-unread-banner')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const bannerOnEnter = document.getElementById('moment-unread-banner')?.textContent?.trim() || ''
      // 点击标为已读后，横幅应消失且左栏红点清零
      document.getElementById('btn-mark-moment-alerts-read')?.click()
      for (let i = 0; i < 30; i++) {
        if (!document.getElementById('moment-unread-banner')) break
        await new Promise((r) => setTimeout(r, 80))
      }
      const badgeAfterMarkRead = document.querySelector('.rail-btn[data-nav="moments"] .rail-badge')?.textContent?.trim() || ''

      // 在朋友圈页内验证「取消点赞 -> 重新点赞」二次提醒：等待 1.2s 确保产生新的 created_at
      await desktopApi.unlikeMoment(t2, latestMomentId)
      await new Promise((r) => setTimeout(r, 1200))
      await desktopApi.likeMoment(t2, latestMomentId)
      let bannerAfterRelike = ''
      for (let i = 0; i < 80; i++) {
        const b = document.getElementById('moment-unread-banner')
        if (b && b.textContent.includes('E2E乙')) {
          bannerAfterRelike = b.textContent.trim()
          break
        }
        await new Promise((r) => setTimeout(r, 150))
      }
      // 点击查看详情打开互动消息箱弹窗，校验包含 E2E乙，再一键标为已读清零关闭
      document.getElementById('btn-view-moment-alerts')?.click()
      for (let i = 0; i < 30; i++) {
        if (document.getElementById('moment-inbox-modal')) break
        await new Promise((r) => setTimeout(r, 80))
      }
      const inboxText = document.getElementById('moment-inbox-modal')?.textContent?.trim() || ''
      document.getElementById('btn-inbox-mark-all')?.click()
      await new Promise((r) => setTimeout(r, 150))
      const badgeAfterInboxMark = document.querySelector('.rail-btn[data-nav="moments"] .rail-badge')?.textContent?.trim() || ''

      const firstLikesBarText = document.querySelector('.moment-likes-bar')?.textContent?.trim() || ''
      const momentsPageText = document.querySelector('.page-scroll')?.textContent || ''

      // 向下滚动朋友圈后，点击靠下动态的点赞按钮，验证 .page-scroll.scrollTop 不跳回顶部
      const scroller = document.querySelector('.page-scroll')
      let scrollBefore = 0
      let scrollAfter = 0
      if (scroller) {
        scroller.scrollTop = Math.min(360, Math.max(200, scroller.scrollHeight - scroller.clientHeight))
        scrollBefore = scroller.scrollTop
      }
      const lowerLikeBtn = document.querySelector('.btn-toggle-like[data-mom-id="' + lowerMomentId + '"]')
      const lowerLikeBtnFound = Boolean(lowerLikeBtn)
      lowerLikeBtn?.click()
      for (let i = 0; i < 40; i++) {
        const btnNow = document.querySelector('.btn-toggle-like[data-mom-id="' + lowerMomentId + '"]')
        if (btnNow && btnNow.textContent.includes('已赞')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)))
      const lowerBtnRightAfterClick = document.querySelector('.btn-toggle-like[data-mom-id="' + lowerMomentId + '"]')?.textContent?.trim() || ''
      scrollAfter = document.querySelector('.page-scroll')?.scrollTop || 0

      // D-A-554 实测：通讯录短号、好友完整详情、以及通讯录点发消息直跳对话页（含从未聊过天的新好友）
      document.querySelector('.rail-btn[data-nav="contacts"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('contacts-my-account-no')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const contactsMyNo = document.getElementById('contacts-my-account-no')?.textContent?.trim() || ''
      // 打开 u2 的好友详细信息
      document.querySelector('.btn-friend-detail[data-peer-id="' + u2.account_id + '"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('friend-detail-modal')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const fdAccountNo = document.getElementById('fd-account-no')?.textContent?.trim() || ''
      const fdSig = document.getElementById('fd-signature')?.textContent?.trim() || ''
      const fdBio = document.getElementById('fd-bio')?.textContent?.trim() || ''
      document.getElementById('btn-fd-close')?.click()
      await new Promise((r) => setTimeout(r, 120))

      // 对从未发过消息的新好友 u3（E2E丙）直接点击「发消息」：不得弹弹窗，必须直接跳对话页面并可首条直发
      document.querySelector('.btn-dm-friend[data-peer-id="' + u3.account_id + '"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('chat-pane-title')?.textContent?.includes('E2E丙')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const modalHiddenOnDirectJump = document.getElementById('modal-root')?.classList.contains('hidden') ?? false
      const directJumpTitle = document.getElementById('chat-pane-title')?.textContent?.trim() || ''
      const firstDirectText = '直跳新会话首条消息_' + '${suffix}'
      const chatInputEl = document.getElementById('chat-input')
      if (chatInputEl) {
        chatInputEl.value = firstDirectText
        chatInputEl.dispatchEvent(new Event('input', { bubbles: true }))
      }
      document.getElementById('btn-send-msg')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('chat-scroll')?.textContent?.includes(firstDirectText)) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const directFirstMsgRendered = document.getElementById('chat-scroll')?.textContent?.includes(firstDirectText) || false

      // D-A-555 实测：进入独立个人主页 -> 编辑社交资料（性别/生日星座/所在地/职业/外链/标签）-> 保存展示
      document.querySelector('.rail-btn[data-nav="profile"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('btn-home-edit-profile')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.getElementById('btn-home-edit-profile')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('edit-profile-modal')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const setFieldVal = (id, v) => {
        const el = document.getElementById(id)
        if (el) {
          el.value = v
          el.dispatchEvent(new Event('change', { bubbles: true }))
        }
      }
      setFieldVal('prof-gender', 'female')
      setFieldVal('prof-birthday', '1999-12-07')
      setFieldVal('prof-region', '上海')
      setFieldVal('prof-occupation', '研发')
      setFieldVal('prof-website', 'https://openchat.example.com')
      setFieldVal('ep-tag-input', '摄影')
      document.getElementById('ep-tag-add')?.click()
      document.getElementById('btn-save-profile')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('modal-root')?.classList.contains('hidden') && document.getElementById('profile-home-zodiac')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const homeZodiac = document.getElementById('profile-home-zodiac')?.textContent?.trim() || ''
      const homeRegion = document.getElementById('profile-home-region')?.textContent?.trim() || ''
      const homeOccupation = document.getElementById('profile-home-occupation')?.textContent?.trim() || ''
      const homeTags = document.getElementById('profile-home-tags')?.textContent?.trim() || ''
      const homeWebsite = document.getElementById('profile-home-website')?.getAttribute('href') || ''

      // 切换账号登录 u2 后验证好友封面式主页可完整展示 u1 社交资料，再切回 u1 验证点赞评论持久保留
      document.querySelector('.rail-btn[data-nav="settings"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.querySelector('.settings-nav-btn[data-settings-tab="account"]')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.querySelector('.settings-nav-btn[data-settings-tab="account"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('btn-add-another-acc')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.getElementById('btn-add-another-acc')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('f-user')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.getElementById('f-user').value = 'e2eb_${suffix}'
      document.getElementById('f-pass').value = 'password123'
      document.getElementById('auth-form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('rail-user-label')?.textContent?.trim() === 'E2E乙') break
        await new Promise((r) => setTimeout(r, 100))
      }
      // u2 在通讯录查看 u1 的封面式好友详情，验证社交资料跨账号真实同步展示
      document.querySelector('.rail-btn[data-nav="contacts"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.querySelector('.btn-friend-detail[data-peer-id="' + u1.account_id + '"]')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.querySelector('.btn-friend-detail[data-peer-id="' + u1.account_id + '"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('friend-detail-modal')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const peerZodiac = document.getElementById('fd-zodiac')?.textContent?.trim() || ''
      const peerRegion = document.getElementById('fd-region')?.textContent?.trim() || ''
      const peerOccupation = document.getElementById('fd-occupation')?.textContent?.trim() || ''
      const peerTags = document.getElementById('fd-tags')?.textContent?.trim() || ''
      const peerWebsite = document.getElementById('fd-website')?.getAttribute('href') || ''
      document.getElementById('btn-fd-close')?.click()
      await new Promise((r) => setTimeout(r, 120))

      // 从 u2 设置页切回 u1
      document.querySelector('.rail-btn[data-nav="settings"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.querySelector('.settings-nav-btn[data-settings-tab="account"]')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.querySelector('.settings-nav-btn[data-settings-tab="account"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.querySelector('.btn-switch-acc[data-acc-id="' + u1.account_id + '"]')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.querySelector('.btn-switch-acc[data-acc-id="' + u1.account_id + '"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.getElementById('rail-user-label')?.textContent?.trim() === 'E2E甲') break
        await new Promise((r) => setTimeout(r, 100))
      }
      document.querySelector('.rail-btn[data-nav="moments"]')?.click()
      for (let i = 0; i < 40; i++) {
        if (document.querySelector('.btn-toggle-like[data-mom-id="' + lowerMomentId + '"]')) break
        await new Promise((r) => setTimeout(r, 100))
      }
      const lowerBtnAfterSwitch = document.querySelector('.btn-toggle-like[data-mom-id="' + lowerMomentId + '"]')?.textContent?.trim() || ''
      const allLikesTextAfterSwitch = Array.from(document.querySelectorAll('.moment-likes-bar')).map((el) => el.textContent.trim()).join(' | ')
      const momentsTextAfterSwitch = document.querySelector('.page-scroll')?.textContent || ''

      return {
        msgId: msg.message_id,
        scripts,
        triggered,
        expectedUser: 'e2ea_${suffix}',
        railUser,
        paneAcc,
        settingsProfileFormRemoved,
        settingsUser,
        settingsAccountNo,
        contactsMyNo,
        fdAccountNo,
        fdSig,
        fdBio,
        homeZodiac,
        homeRegion,
        homeOccupation,
        homeTags,
        homeWebsite,
        peerZodiac,
        peerRegion,
        peerOccupation,
        peerTags,
        peerWebsite,
        modalHiddenOnDirectJump,
        directJumpTitle,
        directFirstMsgRendered,
        issuedTokenLen: issuedToken.length,
        agentStatus,
        agentPatchStatus,
        agentPatchedRegion,
        agentPatchedTag,
        afterRevokeStatus: afterRevokeRes.status,
        badgeBeforeEnter,
        titleBeforeEnter,
        bannerOnEnter,
        badgeAfterMarkRead,
        bannerAfterRelike,
        inboxHasActor: inboxText.includes('E2E乙'),
        badgeAfterInboxMark,
        firstLikesBarText,
        hasCommentOnMoments: momentsPageText.includes(bCommentText),
        lowerLikeBtnFound,
        lowerBtnRightAfterClick,
        scrollBefore,
        scrollAfter,
        lowerBtnAfterSwitch,
        allLikesTextAfterSwitch,
        hasCommentAfterSwitch: momentsTextAfterSwitch.includes(bCommentText),
      }
    })()`)

    assert.ok(verdict.msgId, '端到端发送消息失败')
    assert.equal(verdict.scripts, 0, '真实浏览器 DOM 中不得产生 script/img/svg/iframe 节点')
    assert.equal(verdict.triggered, false, '真实浏览器中不得触发 XSS 脚本执行')
    assert.equal(verdict.railUser, 'E2E甲', `左栏头像下方必须显示当前账号昵称 E2E甲 而非登录账号，实际：${verdict.railUser}`)
    assert.ok(verdict.paneAcc.includes(verdict.expectedUser), '消息列表顶栏必须显示当前登录用户名')
    assert.equal(verdict.settingsProfileFormRemoved, true, '设置页不得再嵌入个人资料表单（必须与个人主页彻底分离）')
    assert.equal(verdict.settingsUser, verdict.expectedUser, '设置页必须显示当前登录用户名')
    assert.match(verdict.settingsAccountNo, /^\d{2,}$/, `设置页账号 ID 必须为从 01 递增的短编号，实际：${verdict.settingsAccountNo}`)
    assert.equal(verdict.contactsMyNo, verdict.settingsAccountNo, '通讯录名片与设置页账号短编号必须一致')
    assert.match(verdict.fdAccountNo, /^\d{2,}$/, `好友详情弹窗必须展示对方递增短编号，实际：${verdict.fdAccountNo}`)
    assert.equal(verdict.fdSig, '乙的个性签名', `好友详情必须展示对方个性签名，实际：${verdict.fdSig}`)
    assert.equal(verdict.fdBio, '乙的个人简介', `好友详情必须展示对方个人简介，实际：${verdict.fdBio}`)
    assert.ok(verdict.homeZodiac.includes('射手座'), `个人主页必须展示自动计算的星座 射手座，实际：${verdict.homeZodiac}`)
    assert.ok(verdict.homeRegion.includes('上海'), `个人主页必须展示所在地 上海，实际：${verdict.homeRegion}`)
    assert.ok(verdict.homeOccupation.includes('研发'), `个人主页必须展示职业 研发，实际：${verdict.homeOccupation}`)
    assert.ok(verdict.homeTags.includes('摄影'), `个人主页必须展示兴趣标签 摄影，实际：${verdict.homeTags}`)
    assert.ok(verdict.homeWebsite.startsWith('https://openchat.example.com'), `个人主页外链必须正确展示，实际：${verdict.homeWebsite}`)
    assert.ok(verdict.peerZodiac.includes('射手座'), `好友详情封面主页必须展示对方星座 射手座，实际：${verdict.peerZodiac}`)
    assert.ok(verdict.peerRegion.includes('上海'), `好友详情封面主页必须展示对方所在地 上海，实际：${verdict.peerRegion}`)
    assert.ok(verdict.peerOccupation.includes('研发'), `好友详情封面主页必须展示对方职业 研发，实际：${verdict.peerOccupation}`)
    assert.ok(verdict.peerTags.includes('摄影'), `好友详情封面主页必须展示对方标签 摄影，实际：${verdict.peerTags}`)
    assert.ok(verdict.peerWebsite.startsWith('https://openchat.example.com'), `好友详情封面主页必须展示对方外链，实际：${verdict.peerWebsite}`)
    assert.equal(verdict.modalHiddenOnDirectJump, true, '通讯录点击发消息不得弹窗，必须直接跳转到对话页')
    assert.ok(verdict.directJumpTitle.includes('E2E丙'), `通讯录点发消息后对话页标题必须为对方昵称 E2E丙，实际：${verdict.directJumpTitle}`)
    assert.equal(verdict.directFirstMsgRendered, true, '直跳新建私聊页后发送首条消息必须自动建会话并展示')
    assert.ok(verdict.issuedTokenLen >= 16, '设置页点击签发必须展示一次性 Agent 凭证明文')
    assert.equal(verdict.agentStatus, 200, '设置页签发的 Agent 凭证必须可立即调用 /api/agent/v1/*')
    assert.equal(verdict.agentPatchStatus, 200, 'Agent 凭证调用 PATCH /api/agent/v1/accounts/me/profile 修改扩展资料必须返回 200')
    assert.equal(verdict.agentPatchedRegion, '杭州', `Agent 修改 region 必须生效，实际：${verdict.agentPatchedRegion}`)
    assert.equal(verdict.agentPatchedTag, '自动测试', `Agent 修改 tags 必须生效，实际：${verdict.agentPatchedTag}`)
    assert.equal(verdict.afterRevokeStatus, 401, '设置页点击吊销后 Agent 凭证必须立即失效')
    assert.ok(Number(verdict.badgeBeforeEnter) >= 2, `他人点赞与评论后左栏朋友圈必须出现未读红点(>=2)，实际：${verdict.badgeBeforeEnter}`)
    assert.ok(/^\(\d+\)/.test(verdict.titleBeforeEnter), `收到未读点赞/评论时窗口标题必须显示计数，实际：${verdict.titleBeforeEnter}`)
    assert.ok(verdict.bannerOnEnter.includes('E2E乙'), `进入朋友圈后顶部常驻提醒横幅必须显示 E2E乙，实际：${verdict.bannerOnEnter}`)
    assert.equal(verdict.badgeAfterMarkRead, '', '点击标为已读后朋友圈红点必须清零')
    assert.ok(verdict.bannerAfterRelike.includes('E2E乙'), `取消点赞后重新点赞必须再次在顶部弹出提醒横幅，实际：${verdict.bannerAfterRelike}`)
    assert.equal(verdict.inboxHasActor, true, '互动消息箱弹窗必须列出 E2E乙 的点赞记录')
    assert.equal(verdict.badgeAfterInboxMark, '', '在互动消息箱全部标为已读后红点必须清零')
    assert.ok(verdict.firstLikesBarText.includes('E2E乙'), `动态下方点赞栏必须显示点赞人 E2E乙，实际：${verdict.firstLikesBarText}`)
    assert.equal(verdict.hasCommentOnMoments, true, '动态下方必须展示持久化的评论正文')
    assert.equal(verdict.lowerLikeBtnFound, true, '必须真实定位并点击下方动态的点赞按钮')
    assert.ok(verdict.lowerBtnRightAfterClick.includes('已赞'), `点赞后按钮必须切换为已赞，实际：${verdict.lowerBtnRightAfterClick}`)
    assert.ok(verdict.scrollBefore >= 100, `测试前提：朋友圈滚动条应已下滚(>=100)，实际：${verdict.scrollBefore}`)
    assert.ok(verdict.scrollAfter >= 80, `点赞后朋友圈页面不得跳回最顶部，scrollBefore=${verdict.scrollBefore} scrollAfter=${verdict.scrollAfter}`)
    assert.ok(verdict.lowerBtnAfterSwitch.includes('已赞'), `切号再切回后点赞状态必须持久保留，实际：${verdict.lowerBtnAfterSwitch}`)
    assert.ok(verdict.allLikesTextAfterSwitch.includes('E2E甲') && verdict.allLikesTextAfterSwitch.includes('E2E乙'), `切号再切回后点赞人列表必须持久保留，实际：${verdict.allLikesTextAfterSwitch}`)
    assert.equal(verdict.hasCommentAfterSwitch, true, '切号再切回后评论必须持久保留')

    let multiServerResult = null
    if (opts.secondUrl) {
      const secondBaseUrl = opts.secondUrl.replace(/\/$/, '')
      const meta2Res = await fetch(`${secondBaseUrl}/api/server/v1/metadata`, {
        headers: { 'X-Openchat-Api-Version': 'v1' },
      })
      assert.equal(meta2Res.status, 200, `第二台隔离服元数据不可达：HTTP ${meta2Res.status}`)

      const multiVerdict = await cdp.evalJs(`(async () => {
        document.getElementById('btn-rail-switch-server')?.click()
        for (let i = 0; i < 40; i++) {
          if (document.getElementById('srv-url-input')) break
          await new Promise((r) => setTimeout(r, 100))
        }
        const urlInput = document.getElementById('srv-url-input')
        const nameInput = document.getElementById('srv-name-input')
        urlInput.value = ${JSON.stringify(secondBaseUrl)}
        nameInput.value = '二号星语服'
        document.getElementById('btn-add-server')?.click()

        // 切至第二台服后，应进入隔离登录页且不出现第一台服的任何账号
        for (let i = 0; i < 60; i++) {
          if (document.getElementById('auth-server-pill') && document.getElementById('tab-register')) break
          await new Promise((r) => setTimeout(r, 100))
        }
        const remotePillText = document.getElementById('auth-server-pill')?.textContent?.trim() || ''
        const remoteSavedCount = document.querySelectorAll('.saved-acc-btn').length
        const remoteAuthConsoleHref = document.getElementById('btn-auth-open-console')?.getAttribute('href') || ''

        // 在第二台服注册新账号并登录
        document.getElementById('tab-register')?.click()
        for (let i = 0; i < 20; i++) {
          if (document.getElementById('f-display')) break
          await new Promise((r) => setTimeout(r, 100))
        }
        document.getElementById('f-display').value = '远端星友'
        document.getElementById('f-user').value = 'e2eremote_${suffix}'
        document.getElementById('f-pass').value = 'password123'
        document.getElementById('auth-form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
        for (let i = 0; i < 50; i++) {
          if (document.getElementById('rail-user-label')?.textContent?.trim() === '远端星友') break
          await new Promise((r) => setTimeout(r, 100))
        }
        const remoteRailUser = document.getElementById('rail-user-label')?.textContent?.trim() || ''
        const remoteRailConsoleHref = document.getElementById('btn-rail-open-console')?.getAttribute('href') || ''

        // 从左栏切回本机默认服，自动恢复 E2E甲 登录会话
        document.getElementById('btn-rail-switch-server')?.click()
        for (let i = 0; i < 40; i++) {
          if (document.querySelector('.btn-switch-server[data-srv-key="local"]')) break
          await new Promise((r) => setTimeout(r, 100))
        }
        document.querySelector('.btn-switch-server[data-srv-key="local"]')?.click()
        for (let i = 0; i < 60; i++) {
          if (document.getElementById('rail-user-label')?.textContent?.trim() === 'E2E甲') break
          await new Promise((r) => setTimeout(r, 100))
        }
        const backLocalRailUser = document.getElementById('rail-user-label')?.textContent?.trim() || ''
        const backLocalConsoleHref = document.getElementById('btn-rail-open-console')?.getAttribute('href') || ''
        return {
          remotePillText,
          remoteSavedCount,
          remoteAuthConsoleHref,
          remoteRailUser,
          remoteRailConsoleHref,
          backLocalRailUser,
          backLocalConsoleHref,
        }
      })()`)

      assert.ok(multiVerdict.remotePillText.includes(secondBaseUrl), `切换后登录页应显示第二台服务器地址，实际：${multiVerdict.remotePillText}`)
      assert.equal(multiVerdict.remoteSavedCount, 0, '切到新服务器后不得带出旧服务器的已保存账号')
      assert.equal(multiVerdict.remoteAuthConsoleHref, `${secondBaseUrl}/console/`, '登录页控制中心链接必须指向当前选中的第二台服')
      assert.equal(multiVerdict.remoteRailUser, '远端星友', `第二台服注册登录后左栏用户名不符，实际：${multiVerdict.remoteRailUser}`)
      assert.equal(multiVerdict.remoteRailConsoleHref, `${secondBaseUrl}/console/`, '左栏控制台按钮必须随服务器动态指向对应控制中心')
      assert.equal(multiVerdict.backLocalRailUser, 'E2E甲', '切回本机服务器后应自动恢复原账号会话')
      assert.equal(multiVerdict.backLocalConsoleHref, '/console/', '切回本机服务器后左栏控制台链接应恢复为 /console/')

      // 验证从桌面端控制中心按钮导航进入 Web 控制中心，再通过同窗口按钮切回桌面端
      await cdp.send('Page.navigate', { url: `${baseUrl}/console/` })
      let consoleReady = false
      for (let i = 0; i < 50; i++) {
        consoleReady = await cdp.evalJs(`Boolean(document.querySelector('.quick-app-primary'))`)
        if (consoleReady) break
        await new Promise((r) => setTimeout(r, 100))
      }
      assert.equal(consoleReady, true, 'Web 控制中心未渲染「切换到星语桌面端」按钮')
      const consoleBackHref = await cdp.evalJs(`document.querySelector('.quick-app-primary')?.getAttribute('href') || ''`)
      assert.equal(consoleBackHref, '/console/app/')
      await cdp.evalJs(`document.querySelector('.quick-app-primary')?.click()`)
      let returnedUser = ''
      for (let i = 0; i < 50; i++) {
        returnedUser = await cdp.evalJs(`document.getElementById('rail-user-label')?.textContent?.trim() || ''`)
        if (returnedUser === 'E2E甲') break
        await new Promise((r) => setTimeout(r, 100))
      }
      assert.equal(returnedUser, 'E2E甲', `从 Web 控制中心切回桌面端后必须恢复会话，实际：${returnedUser}`)
      multiServerResult = { ...multiVerdict, consoleBackHref, returnedUser }
    }

    // 验证 360×780 安卓手机窄屏视口：底栏精简为 <= 6 项、单屏列表↔对话切换、顶栏单行及控制中心响应式零溢出
    await cdp.send('Emulation.setDeviceMetricsOverride', {
      width: 360,
      height: 780,
      deviceScaleFactor: 2,
      mobile: true,
    })
    await new Promise((r) => setTimeout(r, 250))
    const mobileVerdict = await cdp.evalJs(`(async () => {
      document.querySelector('.rail-btn[data-nav="chats"]')?.click()
      for (let i = 0; i < 30; i++) {
        if (document.getElementById('btn-mobile-switch-server')) break
        await new Promise((r) => setTimeout(r, 80))
      }
      const rail = document.querySelector('.nav-rail')
      const railRect = rail?.getBoundingClientRect()
      const allRailBtns = Array.from(document.querySelectorAll('.nav-rail .rail-btn'))
      const visibleRailBtns = allRailBtns.filter((el) => getComputedStyle(el).display !== 'none')
      const maxBtnOverflow = visibleRailBtns.reduce((acc, el) => Math.max(acc, el.scrollWidth - el.clientWidth), 0)
      const wrappedBtn = visibleRailBtns.some((el) => {
        const span = el.querySelector('span:not(.rail-badge)')
        return span ? span.getBoundingClientRect().height > 20 : false
      })
      const switchRailHidden = getComputedStyle(document.getElementById('btn-rail-switch-server')).display === 'none'
      const consoleRailHidden = getComputedStyle(document.getElementById('btn-rail-open-console')).display === 'none'
      const mobileTopBtn = document.getElementById('btn-mobile-switch-server')
      const mobileTopVisible = mobileTopBtn ? getComputedStyle(mobileTopBtn).display !== 'none' : false
      mobileTopBtn?.click()
      for (let i = 0; i < 30; i++) {
        if (document.getElementById('srv-url-input')) break
        await new Promise((r) => setTimeout(r, 80))
      }
      const mobileModalOpened = Boolean(document.getElementById('srv-url-input'))
      document.getElementById('btn-srv-modal-close')?.click()
      await new Promise((r) => setTimeout(r, 80))

      // 点击会话进入手机全屏对话态，验证列表/底栏隐藏、返回按钮与单行顶栏高度
      const firstConv = document.querySelector('.list-item.conv-item')
      firstConv?.click()
      for (let i = 0; i < 30; i++) {
        if (document.querySelector('.content-area.mobile-chat-open') && document.getElementById('btn-mobile-chat-back')) break
        await new Promise((r) => setTimeout(r, 80))
      }
      const chatEntered = Boolean(document.querySelector('.content-area.mobile-chat-open'))
      const listHiddenInChat = getComputedStyle(document.getElementById('chat-list-pane')).display === 'none'
      const railHiddenInChat = getComputedStyle(document.querySelector('.nav-rail')).display === 'none'
      const backBtn = document.getElementById('btn-mobile-chat-back')
      const backBtnVisible = backBtn ? getComputedStyle(backBtn).display !== 'none' : false
      const chatHeaderHeight = Math.round(document.querySelector('#chat-main-pane .pane-header')?.getBoundingClientRect().height || 0)

      // 点击返回恢复会话列表与底栏
      backBtn?.click()
      for (let i = 0; i < 30; i++) {
        if (!document.querySelector('.content-area.mobile-chat-open') && getComputedStyle(document.querySelector('.nav-rail')).display !== 'none') break
        await new Promise((r) => setTimeout(r, 80))
      }
      const chatExited = !document.querySelector('.content-area.mobile-chat-open')
      const listRestoredAfterBack = getComputedStyle(document.getElementById('chat-list-pane')).display !== 'none'

      // 验证个人主页与设置页在 360px 窄屏无水平溢出
      document.querySelector('.rail-btn[data-nav="profile"]')?.click()
      await new Promise((r) => setTimeout(r, 120))
      const profileScrollWidth = document.documentElement.scrollWidth

      document.querySelector('.rail-btn[data-nav="settings"]')?.click()
      await new Promise((r) => setTimeout(r, 120))
      const settingsScrollWidth = document.documentElement.scrollWidth

      return {
        railHeight: Math.round(railRect?.height || 0),
        visibleRailCount: visibleRailBtns.length,
        maxBtnOverflow,
        wrappedBtn,
        switchRailHidden,
        consoleRailHidden,
        mobileTopVisible,
        mobileModalOpened,
        chatEntered,
        listHiddenInChat,
        railHiddenInChat,
        backBtnVisible,
        chatHeaderHeight,
        chatExited,
        listRestoredAfterBack,
        profileScrollWidth,
        settingsScrollWidth,
      }
    })()`)

    // 同时在 360×780 下校验 Web 管理控制中心 /console/ 响应式布局无水平溢出
    await cdp.send('Page.navigate', { url: `${baseUrl}/console/` })
    let mobileConsoleReady = false
    for (let i = 0; i < 40; i++) {
      mobileConsoleReady = await cdp.evalJs(`Boolean(document.querySelector('.shell, .topbar, main, h1'))`)
      if (mobileConsoleReady) break
      await new Promise((r) => setTimeout(r, 80))
    }
    const mobileConsoleScrollWidth = await cdp.evalJs(`document.documentElement.scrollWidth`)
    await cdp.send('Emulation.clearDeviceMetricsOverride')

    assert.ok(mobileVerdict.visibleRailCount <= 6, `手机底栏可见按钮数应 <= 6，实际：${mobileVerdict.visibleRailCount}`)
    assert.ok(mobileVerdict.railHeight > 0 && mobileVerdict.railHeight <= 68, `手机底栏高度应 <= 68px，实际：${mobileVerdict.railHeight}`)
    assert.ok(mobileVerdict.maxBtnOverflow <= 1, `手机底栏按钮文字不得水平溢出，maxOverflow=${mobileVerdict.maxBtnOverflow}`)
    assert.equal(mobileVerdict.wrappedBtn, false, '手机底栏按钮文字不得折行拥挤')
    assert.equal(mobileVerdict.switchRailHidden, true, '桌面端左栏「服务器」按钮在手机端必须隐藏以免拥挤')
    assert.equal(mobileVerdict.consoleRailHidden, true, '桌面端左栏「控制台」按钮在手机端必须隐藏以免拥挤')
    assert.equal(mobileVerdict.mobileTopVisible, true, '手机端会话顶栏切服入口按钮必须可见')
    assert.equal(mobileVerdict.mobileModalOpened, true, '手机端点击顶栏切服按钮必须打开切换服务器弹窗')
    assert.equal(mobileVerdict.chatEntered, true, '手机端点击会话必须进入全屏对话态')
    assert.equal(mobileVerdict.listHiddenInChat, true, '手机端进入对话后列表区应隐藏')
    assert.equal(mobileVerdict.railHiddenInChat, true, '手机端进入对话后底栏应隐藏')
    assert.equal(mobileVerdict.backBtnVisible, true, '手机端对话顶栏返回按钮必须可见')
    assert.ok(mobileVerdict.chatHeaderHeight > 0 && mobileVerdict.chatHeaderHeight <= 76, `手机端对话顶栏高度应 <= 76px，实际：${mobileVerdict.chatHeaderHeight}`)
    assert.equal(mobileVerdict.chatExited, true, '点击返回按钮后应退出全屏对话态')
    assert.equal(mobileVerdict.listRestoredAfterBack, true, '返回后会话列表应恢复可见')
    assert.ok(mobileVerdict.profileScrollWidth <= 362, `个人主页 360px 视口不得水平溢出，scrollWidth=${mobileVerdict.profileScrollWidth}`)
    assert.ok(mobileVerdict.settingsScrollWidth <= 362, `设置页 360px 视口不得水平溢出，scrollWidth=${mobileVerdict.settingsScrollWidth}`)
    assert.equal(mobileConsoleReady, true, '手机端访问 /console/ 页面必须正常渲染')
    assert.ok(mobileConsoleScrollWidth <= 362, `控制中心 360px 视口不得水平溢出，scrollWidth=${mobileConsoleScrollWidth}`)

    const pageExceptions = cdp.events.filter((e) => e.method === 'Runtime.exceptionThrown')
    assert.equal(pageExceptions.length, 0, `页面抛出异常：${JSON.stringify(pageExceptions)}`)

    console.log(JSON.stringify({ ok: true, url: appUrl, secondUrl: opts.secondUrl || null, ...verdict, multiServerResult, mobileVerdict, xssBlocked: true }))
  } finally {
    try { ws?.close() } catch {}
    try { proc.kill() } catch {}
    try { fs.rmSync(userDataDir, { recursive: true, force: true }) } catch {}
  }
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
