<script setup>
import { computed } from 'vue'
import { useHashRoute, routes } from './router.js'
import OverviewPage from './pages/OverviewPage.vue'
import AccountsPage from './pages/AccountsPage.vue'
import RegistrationConfigPage from './pages/RegistrationConfigPage.vue'
import ServerSettingsPage from './pages/ServerSettingsPage.vue'
import AdminRolesPage from './pages/AdminRolesPage.vue'
import ModerationPage from './pages/ModerationPage.vue'

const pages = {
  overview: OverviewPage,
  accounts: AccountsPage,
  registration: RegistrationConfigPage,
  settings: ServerSettingsPage,
  admins: AdminRolesPage,
  moderation: ModerationPage,
}

const active = useHashRoute()
const activePage = computed(() => routes.find((r) => r.hash === active.value).page)
</script>

<template>
  <div class="layout">
    <aside class="sidebar">
      <h1 class="brand">星语</h1>
      <p class="brand-sub">openchat 统一 Web 平台</p>
      <nav class="nav">
        <a
          v-for="r in routes"
          :key="r.hash"
          :href="r.hash"
          :class="{ active: r.hash === active }"
        >{{ r.label }}</a>
      </nav>
      <p class="sidebar-note">
        仅接入契约已登记的接口（白名单硬门禁）；
        未接入的页面诚实说明依赖的待登记能力，不做伪接口。
      </p>
    </aside>
    <main class="content">
      <component :is="pages[activePage]" />
    </main>
  </div>
</template>

<style>
* { box-sizing: border-box; }
body { margin: 0; font-family: "Segoe UI", "Microsoft YaHei", sans-serif; background: #f4f6f9; color: #24303f; }
.layout { display: flex; min-height: 100vh; }
.sidebar { width: 240px; background: #1f2a38; color: #d7e0ea; padding: 20px 16px; flex-shrink: 0; }
.brand { font-size: 22px; margin: 0 0 4px; color: #ffffff; }
.brand-sub { font-size: 12px; margin: 0 0 24px; opacity: 0.75; }
.nav { display: flex; flex-direction: column; gap: 4px; }
.nav a { display: block; padding: 9px 12px; border-radius: 6px; color: #d7e0ea; text-decoration: none; font-size: 14px; }
.nav a:hover { background: rgba(255, 255, 255, 0.08); }
.nav a.active { background: #3b82c4; color: #ffffff; }
.sidebar-note { margin-top: 28px; font-size: 11px; line-height: 1.6; opacity: 0.6; }
.content { flex: 1; min-width: 0; padding: 28px 36px; max-width: 1200px; }
h2 { font-size: 20px; margin: 0 0 16px; }
.card { background: #ffffff; border: 1px solid #dfe5ec; border-radius: 8px; padding: 18px 20px; margin-bottom: 16px; }
.card h3 { margin: 0 0 10px; font-size: 15px; }
.kv { display: grid; grid-template-columns: 200px 1fr; row-gap: 6px; column-gap: 12px; font-size: 14px; }
.kv .k { color: #5a6b7f; }
.kv .v { word-break: break-all; }
.state-error { border-left: 4px solid #c0392b; padding: 10px 14px; background: #fdf0ee; font-size: 14px; }
.state-pending { border-left: 4px solid #b8860b; padding: 10px 14px; background: #fdf9ec; font-size: 14px; line-height: 1.7; }
.state-ok { border-left: 4px solid #2e8b57; padding: 10px 14px; background: #eef8f2; font-size: 14px; }
code { background: #eef1f5; border-radius: 4px; padding: 1px 5px; font-size: 13px; }
.retry-row { margin-top: 12px; display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.retry-row button { background: #3b82c4; color: #fff; border: 0; border-radius: 6px; padding: 7px 18px; font-size: 14px; cursor: pointer; }
.retry-row button:hover { background: #2f6ea6; }
.retry-hint { font-size: 12px; color: #5a6b7f; }
</style>
