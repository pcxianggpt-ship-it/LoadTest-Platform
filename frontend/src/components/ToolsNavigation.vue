<script setup lang="ts">
import { ref, watch } from "vue";
import { useRoute } from "vue-router";

defineEmits<{ navigate: [] }>();
const route = useRoute();
const open = ref(false);
const dataOpen = ref(false);

watch(() => route.path, (path) => {
  if (path.startsWith("/tools")) {
    open.value = true;
    if (route.name !== "parameter-files") dataOpen.value = true;
  }
}, { immediate: true });
</script>

<template>
  <div class="tools-nav">
    <button type="button" class="nav-item" :aria-expanded="open" @click="open = !open">
      <svg class="nav-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <path d="M9 3h6M10 3v7l-5 8a2 2 0 0 0 2 3h10a2 2 0 0 0 2-3l-5-8V3M8 15h8" />
      </svg>
      辅助工具
    </button>
    <div v-show="open" class="tool-children">
      <button type="button" class="nav-item" :aria-expanded="dataOpen" @click="dataOpen = !dataOpen">数据预埋</button>
      <div v-show="dataOpen" class="tool-leaves">
        <router-link to="/tools/generation" class="nav-item" :class="{ 'is-active': route.path.startsWith('/tools/generation') }"
          @click="$emit('navigate')">数据配置</router-link>
        <router-link to="/tools/cases" class="nav-item" :class="{ 'is-active': route.path.startsWith('/tools/cases') }" @click="$emit('navigate')">案例库</router-link>
      </div>
      <router-link to="/tools/parameters" class="nav-item" active-class="is-active" @click="$emit('navigate')">参数化文件</router-link>
    </div>
  </div>
</template>

<style scoped>
.tools-nav button { width: 100%; cursor: pointer; background-color: transparent; font-family: inherit; }
.tools-nav button:hover { background: var(--skin-nav-hover-surface); }
.tools-nav button::after { content: ""; width: 6px; height: 6px; margin: 0 6px 0 auto; border: solid currentColor; border-width: 0 1.5px 1.5px 0; transform: rotate(-45deg); }
.tools-nav button[aria-expanded="true"] { color: var(--skin-sidebar-ink); }
.tools-nav button[aria-expanded="true"]::after { transform: rotate(45deg); }
.tool-children { margin-left: 28px; }
.tool-children .nav-item { min-height: 36px; padding-block: 7px; }
.tool-leaves { margin: 2px 0 2px 14px; border-left: 1px solid var(--skin-sidebar-border); padding-left: 9px; }
</style>
