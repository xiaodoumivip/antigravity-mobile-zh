# Antigravity Mobile 中文汉化模块 (LSPosed)

面向 **Google Antigravity 手机版（`com.google.android.apps.antigravity`）** 的非侵入式简体中文汉化模块，基于 **LSPosed Modern API 102**。

在不修改官方 APK、不破坏 Google 原版签名与 OAuth 登录 / Play Integrity 校验的前提下，实现对 Antigravity 手机版全量 UI 资源与服务端动态用量文案的运行时中文化。

---

## 核心特性

1. **双层无损拦截架构**
   - **Layer 1 — 资源表按名映射**：Hook `Resources.getText` / `getString` / `getQuantityText` / `getQuantityString`，以稳定的 Android 资源项名称（`getResourceEntryName`）匹配翻译并按 `0x7f` 资源 ID 做 O(1) `ConcurrentHashMap` 缓存。即使官方后续发版导致 `R.string` 数值 ID 偏移也能无缝兼容。
   - **Layer 2 — 服务端动态文案与 QuickJS 核心白名单拦截**：针对不走 `R.string` 的服务端下发文案（如用量页 `Gemini models weekly limit remains`、重置倒计时 `Resets in ...`）与内置 QuickJS 引擎（`jetski_core_bundle.qbc`）的权限弹窗文案，在 `StaticLayout.Builder.obtain` / `BoringLayout` 层按严格精确词典 + 锚定正则进行替换，**绝不触碰 `Editable`/`Spannable`、AI 对话正文、代码块或 Markdown 内容**。
2. **完整覆盖 1,500+ 词条**
   - `assets/zh_cn_strings.json`：1,496 条简体中文 UI 词条（覆盖首页、对话、产物与 Diff 审阅、输入框、项目与云端工作区、插件市场、模型与额度、凭据、沙盒、实时对话、设置、登录引导等），全部通过 `%1$s`/`%1$d` 占位符与 ICU MessageFormat 语法校验。
   - `assets/zh_cn_plurals.json`：16 条复数词条。
   - `assets/zh_cn_dynamic.json`：动态用量/限额与 QuickJS 权限提示词库。
3. **支持免重编译热覆盖与热重载**
   - 模块声明 `autoHotReload=true`（LSPosed API 102），升级模块可自动热重载。
   - 支持在手机 `/data/local/tmp/agy_mobile_zh_override.json` 放置自定义 JSON，实时覆盖 `strings`、`plurals` 或 `dynamic` 词条。

---

## 安装与使用

### 环境要求
- Android 14+（与官方 Antigravity 手机版最低系统要求一致）
- 已安装 **LSPosed（支持 Modern Xposed API 102）**

### 使用步骤
1. 从 Releases 下载最新 `AntigravityMobileZh-v*.apk` 并安装到手机。
2. 打开 **LSPosed 管理器 -> 模块 -> 反重力手机版汉化**，开启模块并确认作用域已勾选 **Antigravity（`com.google.android.apps.antigravity`）**。
3. 强行停止并重新打开 Antigravity 即可生效。

---

## 自定义词条热覆盖（可选）

将自定义覆盖文件推送至 `/data/local/tmp/agy_mobile_zh_override.json`（权限 `644`），重启 Antigravity 生效：

```json
{
  "strings": {
    "settings_usage_title": "用量统计"
  },
  "dynamic": {
    "Gemini models weekly limit remains": "Gemini 模型每周限额剩余"
  }
}
```

---

## 本地构建

### 构建依赖
- JDK 17+（设置 `JAVA_HOME` 或加入 `PATH`）
- Android SDK（设置 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT`，需含 `platforms/android-35+` 与 `build-tools/34.x`）
- Python 3.9+

### 构建命令
```bash
python build_apk.py
```

生成的已签名 APK 位于 `bin/AntigravityMobileZh-v1.0.1.apk`。

---
致谢：
本项目认可Linux.do

## 开源协议

[MIT License](LICENSE)
