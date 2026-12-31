<script setup lang="ts">
/**
 * SCRIPT 注册表 shell: 侧边栏 + 子列表.
 *
 * 子列表: SQL 注册 / python 脚本注册 (后续新增列表只需加 nav 项 + 子路由, 不引入字典).
 */
import { computed } from 'vue';
import { RouterLink, RouterView, useRoute } from 'vue-router';
import { isAdmin } from '../utils/auth';

const route = useRoute();
const admin = isAdmin();
const taskConfig = '/script-registry/long-task-config';
const teamConfig = '/script-registry/team-config';
const inTaskConfig = computed(() => route.path === taskConfig || route.path === teamConfig);

const nav = [
  { to: '/script-registry', label: 'SQL 注册' },
  { to: '/script-registry/python', label: 'python 脚本注册' },
  { to: '/script-registry/skills', label: 'Skill 配置' },
  { to: admin ? taskConfig : teamConfig, label: admin ? '长任务配置' : '长任务（团队配置）' },
  { to: '/script-registry/tool-routing', label: '工具路由' },
  { to: '/script-registry/overlap', label: '重叠检测' },
  { to: '/script-registry/dimension-alias', label: '维度同义词' },
  { to: '/script-registry/dimension-key', label: '维度键字典' },
  { to: '/script-registry/iform', label: 'Python 脚本分析配置' },
  { to: '/script-registry/qform', label: 'Python 脚本问数配置' },
];
</script>

<template>
  <div class="script-shell">
    <aside class="nav">
      <div class="logo">配置广场</div>
      <RouterLink v-for="n in nav" :key="n.to" :to="n.to" class="nav-item"
        :class="{ active: n.to === taskConfig && inTaskConfig }">
        <span>{{ n.label }}</span>
      </RouterLink>
    </aside>
    <main class="content">
      <nav v-if="admin && inTaskConfig" class="task-tabs" aria-label="长任务配置导航">
        <RouterLink :to="taskConfig">报告类型配置</RouterLink>
        <RouterLink :to="teamConfig">团队配置</RouterLink>
      </nav>
      <RouterView />
    </main>
  </div>
</template>

<style scoped>
.script-shell { display: flex; height: 100%; }
.nav { width: 200px; background: #0f172a; color: #cbd5e1; padding: 12px; display: flex; flex-direction: column; gap: 4px; flex-shrink: 0; }
.logo { font-weight: bold; color: #fff; margin-bottom: 12px; }
.nav-item { padding: 8px 10px; border-radius: 6px; text-decoration: none; color: #cbd5e1; display: flex; align-items: center; justify-content: space-between; }
.nav-item.router-link-exact-active, .nav-item.active { background: #3b82f6; color: #fff; }
.task-tabs { display: flex; gap: 4px; margin-bottom: 16px; border-bottom: 1px solid #dbe3ef; }
.task-tabs a { padding: 10px 18px; color: #475569; text-decoration: none; border-bottom: 3px solid transparent; }
.task-tabs a.router-link-exact-active { color: #2563eb; border-bottom-color: currentColor; font-weight: 600; }
.content { flex: 1; padding: 16px; background: #f1f5f9; overflow: auto; }
</style>

