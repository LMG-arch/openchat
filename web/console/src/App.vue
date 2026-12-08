<script setup>
import { computed, watch } from 'vue'
import { useHashRoute, routes } from './router.js'
import { useAdminSession } from './composables/useAdminSession.js'
import OverviewPage from './pages/OverviewPage.vue'
import AccountsPage from './pages/AccountsPage.vue'
import GroupsPage from './pages/GroupsPage.vue'
import RegistrationConfigPage from './pages/RegistrationConfigPage.vue'
import ServerSettingsPage from './pages/ServerSettingsPage.vue'
import AdminRolesPage from './pages/AdminRolesPage.vue'
import ModerationPage from './pages/ModerationPage.vue'

const pages = {
  overview: OverviewPage,
  accounts: AccountsPage,
  groups: GroupsPage,
  registration: RegistrationConfigPage,
  settings: ServerSettingsPage,
  admins: AdminRolesPage,
  moderation: ModerationPage,
}

const active = useHashRoute()
const activePage = computed(() => routes.find((r) => r.hash === active.value).page)
const { adminToken, syncAdminTokenFromStorage, logoutAdminSession } = useAdminSession()

watch(active, () => {
  syncAdminTokenFromStorage()
})
</script>

<template>
  <div class="layout">
    <aside class="sidebar">
      <div class="brand-row">
        <div class="brand-logo">语</div>
        <div>
          <h1 class="brand">星语</h1>
          <p class="brand-sub">openchat 控制中心</p>
        </div>
      </div>

      <nav class="nav">
        <a
          v-for="r in routes"
          :key="r.hash"
          :href="r.hash"
          :class="{ active: r.hash === active }"
        >{{ r.label }}</a>
      </nav>

      <div class="sidebar-quick">
        <a class="quick-app-link quick-app-primary" href="/console/app/">
          切换到星语桌面端
        </a>
        <a class="quick-app-link" href="/console/app/" target="_blank" rel="noopener">
          新标签打开桌面端 ↗
        </a>
      </div>

      <div class="sidebar-session">
        <div class="session-indicator">
          <span class="dot" :class="{ on: !!adminToken }"></span>
          <span>{{ adminToken ? '管理员已鉴权' : '未登录管理员' }}</span>
        </div>
        <button
          v-if="adminToken"
          type="button"
          class="btn-logout-mini"
          @click="logoutAdminSession"
        >
          退出管理登录
        </button>
      </div>

      <p class="sidebar-note">
        全量路由严守契约白名单与 H08 独立鉴权；
        前端展示控制实时落盘并经元信息下发至桌面/移动端。
      </p>
    </aside>
    <main class="content">
      <component :is="pages[activePage]" />
    </main>
  </div>
</template>

<style>
* { box-sizing: border-box; }
body { margin: 0; font-family: "Segoe UI", "Microsoft YaHei", sans-serif; background: #f3f6f8; color: #1e293b; }
.layout { display: flex; min-height: 100vh; }
.sidebar {
  width: 248px;
  background: linear-gradient(180deg, #10242c 0%, #16323d 100%);
  color: #dbe7ec;
  padding: 20px 16px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
}
.brand-row { display: flex; align-items: center; gap: 11px; margin-bottom: 22px; }
.brand-logo {
  width: 38px;
  height: 38px;
  border-radius: 10px;
  background: linear-gradient(135deg, #13987f, #18b899);
  color: #fff;
  font-size: 19px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 4px 12px rgba(19, 152, 127, 0.35);
}
.brand { font-size: 20px; margin: 0; color: #ffffff; letter-spacing: 0.4px; }
.brand-sub { font-size: 12px; margin: 2px 0 0; opacity: 0.72; }
.nav { display: flex; flex-direction: column; gap: 4px; }
.nav a {
  display: block;
  padding: 9px 12px;
  border-radius: 8px;
  color: #cfe0e6;
  text-decoration: none;
  font-size: 14px;
  transition: background 0.16s ease, color 0.16s ease;
}
.nav a:hover { background: rgba(255, 255, 255, 0.08); color: #ffffff; }
.nav a.active { background: #13987f; color: #ffffff; font-weight: 600; box-shadow: 0 2px 8px rgba(19, 152, 127, 0.3); }
.sidebar-quick { margin-top: 18px; display: flex; flex-direction: column; gap: 6px; }
.quick-app-link {
  display: block;
  text-align: center;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(19, 152, 127, 0.18);
  border: 1px solid rgba(19, 152, 127, 0.45);
  color: #a9f0df;
  text-decoration: none;
  font-size: 13px;
  font-weight: 500;
}
.quick-app-link.quick-app-primary {
  background: rgba(19, 152, 127, 0.34);
  border-color: rgba(24, 184, 153, 0.72);
  color: #ffffff;
  font-weight: 600;
}
.quick-app-link:hover { background: rgba(19, 152, 127, 0.32); color: #ffffff; }
.sidebar-session {
  margin-top: 14px;
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.05);
  font-size: 12px;
}
.session-indicator { display: flex; align-items: center; gap: 8px; }
.dot { width: 8px; height: 8px; border-radius: 50%; background: #94a3b8; display: inline-block; }
.dot.on { background: #22c55e; box-shadow: 0 0 6px #22c55e; }
.btn-logout-mini {
  margin-top: 8px;
  width: 100%;
  background: rgba(255, 255, 255, 0.1);
  color: #e2e8f0;
  border: 1px solid rgba(255, 255, 255, 0.15);
  border-radius: 6px;
  padding: 5px 8px;
  font-size: 12px;
  cursor: pointer;
}
.btn-logout-mini:hover { background: rgba(239, 68, 68, 0.28); border-color: rgba(239, 68, 68, 0.5); }
.sidebar-note { margin-top: auto; padding-top: 18px; font-size: 11px; line-height: 1.6; opacity: 0.6; }

.content { flex: 1; min-width: 0; padding: 26px 34px; max-width: 1280px; }
h2 { font-size: 21px; margin: 0 0 16px; color: #0f172a; }
.page-header { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 16px; flex-wrap: wrap; }
.page-header h2 { margin: 0; }
.header-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }

.card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 18px 20px;
  margin-bottom: 16px;
  box-shadow: 0 2px 10px rgba(15, 23, 42, 0.03);
}
.card h3 { margin: 0 0 12px; font-size: 15px; color: #0f172a; display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.kv { display: grid; grid-template-columns: 200px 1fr; row-gap: 7px; column-gap: 14px; font-size: 14px; }
.kv .k { color: #5a6b7f; }
.kv .v { word-break: break-all; color: #1e293b; }

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(195px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}
.kpi-card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 14px 16px;
  box-shadow: 0 2px 8px rgba(15, 23, 42, 0.03);
  transition: transform 0.15s ease, border-color 0.15s ease;
}
.kpi-card:hover { border-color: #13987f; transform: translateY(-1px); }
.kpi-label { font-size: 12px; color: #64748b; margin-bottom: 6px; }
.kpi-value { font-size: 24px; font-weight: 700; color: #0f172a; line-height: 1.2; }
.kpi-sub { font-size: 12px; color: #475569; margin-top: 6px; }

.btn-primary {
  background: #13987f;
  color: #ffffff;
  border: 0;
  border-radius: 7px;
  padding: 8px 16px;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  text-decoration: none;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.btn-primary:hover:not(:disabled) { background: #0f7e69; }
.btn-primary:disabled { opacity: 0.55; cursor: not-allowed; }
.btn-secondary {
  background: #f1f5f9;
  color: #334155;
  border: 1px solid #cbd5e1;
  border-radius: 7px;
  padding: 7px 14px;
  font-size: 13px;
  cursor: pointer;
  text-decoration: none;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.btn-secondary:hover:not(:disabled) { background: #e2e8f0; }

.table-wrap { overflow-x: auto; }
.data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.data-table th, .data-table td {
  padding: 9px 10px;
  border-bottom: 1px solid #edf2f7;
  text-align: left;
  vertical-align: middle;
}
.data-table th { color: #526377; font-weight: 600; background: #f8fafc; white-space: nowrap; }
.data-table tr:hover td { background: #f9fbfc; }

.pill {
  display: inline-block;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.pill-green { background: #dcfce7; color: #166534; }
.pill-teal { background: #dff5f0; color: #0f766e; }
.pill-amber { background: #fef3c7; color: #92400e; }
.pill-red { background: #fee2e2; color: #991b1b; }
.pill-slate { background: #e2e8f0; color: #334155; }

.state-error { border-left: 4px solid #c0392b; padding: 10px 14px; background: #fdf0ee; font-size: 14px; border-radius: 6px; }
.state-pending { border-left: 4px solid #b8860b; padding: 10px 14px; background: #fdf9ec; font-size: 14px; line-height: 1.7; border-radius: 6px; }
.state-ok { border-left: 4px solid #13987f; padding: 10px 14px; background: #eef9f6; font-size: 14px; border-radius: 6px; }
code { background: #eef2f6; border-radius: 4px; padding: 1px 6px; font-size: 12.5px; color: #0f172a; }
.retry-row { margin-top: 12px; display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.retry-row button { background: #13987f; color: #fff; border: 0; border-radius: 6px; padding: 7px 18px; font-size: 14px; cursor: pointer; }
.retry-row button:hover { background: #0f7e69; }
.retry-hint { font-size: 12px; color: #5a6b7f; }

@media (max-width: 820px) {
  .layout { flex-direction: column; }
  .sidebar { width: 100%; padding: 12px 14px; }
  .brand-row { margin-bottom: 10px; }
  .nav { flex-direction: row; overflow-x: auto; gap: 6px; padding-bottom: 4px; scrollbar-width: none; }
  .nav::-webkit-scrollbar { display: none; }
  .nav a { white-space: nowrap; flex-shrink: 0; padding: 7px 12px; font-size: 13px; }
  .sidebar-quick { margin-top: 10px; flex-direction: row; }
  .quick-app-link { flex: 1; padding: 7px 8px; font-size: 12px; }
  .sidebar-session { margin-top: 10px; display: flex; align-items: center; justify-content: space-between; gap: 8px; }
  .btn-logout-mini { margin-top: 0; width: auto; }
  .sidebar-note { display: none; }
  .content { padding: 14px 12px 24px; }
  .kv { grid-template-columns: 1fr; row-gap: 4px; }
  .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
}
</style>
