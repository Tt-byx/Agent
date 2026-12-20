<script setup>
import { ElConfigProvider } from 'element-plus'
// 2026-11-03 修复：Element Plus 默认是**英文** locale。
// 显式引入中文包才能统一内置文案（删除确认框的 OK/Cancel、分页器的 Total、日期选择器的英文月份等）。
// 改为按需引入后，locale 不再通过 app.use(ElementPlus, { locale }) 注入，而是由 ElConfigProvider 提供。
import zhCn from 'element-plus/es/locale/lang/zh-cn'
</script>

<template>
  <el-config-provider :locale="zhCn">
    <router-view />
  </el-config-provider>
</template>
