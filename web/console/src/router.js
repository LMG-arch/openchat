import { getCurrentInstance, onUnmounted, ref } from 'vue'

// 骨架导航（计划书 T-P1-10 五页）：总览 / 账号与凭证 / 自助注册配置 / 服务器设置 / 管理员与角色。
// 规格 1499 行最小导航集合的其余项（开放接口凭证 / 中继 / 备份恢复 / 日志与用量）
// 随对应 T 任务登记接口后加入，不在骨架阶段预造；内容审核与举报已在 T-P6-09 接入。
export const routes = [
  { hash: '#/overview', label: '总览', page: 'overview' },
  { hash: '#/accounts', label: '账号与凭证', page: 'accounts' },
  { hash: '#/groups', label: '群组管理', page: 'groups' },
  { hash: '#/registration', label: '自助注册配置', page: 'registration' },
  { hash: '#/settings', label: '服务器设置', page: 'settings' },
  { hash: '#/admins', label: '管理员与角色', page: 'admins' },
  // 内容审核与举报（T-P6-09 / H17 / FG-17）：接 /api/admin/v1 已登记的管理面接口
  { hash: '#/moderation', label: '内容审核与举报', page: 'moderation' },
]

function currentHash() {
  const hash = window.location.hash
  return routes.some((r) => r.hash === hash) ? hash : routes[0].hash
}

export function useHashRoute() {
  const active = ref(currentHash())
  const onHashChange = () => {
    active.value = currentHash()
  }
  window.addEventListener('hashchange', onHashChange)
  if (getCurrentInstance()) {
    onUnmounted(() => {
      window.removeEventListener('hashchange', onHashChange)
    })
  }
  return active
}
