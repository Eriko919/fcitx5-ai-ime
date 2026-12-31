# Fcitx5-AI 语境感知输入法（类 Gboard 二次开发版）说明指南

本项目基于 `fcitx5-android` 二次开发，在**零侵入 C++ 拼音/词库/联想内核与原生 Material You 动态主题**的前提下，新增了类 Gboard 行内语境翻译引擎与按需屏幕上下文感知系统。

## 一、 新增与改动文件清单

### 新增核心模块 (`app/src/main/java/org/fcitx/fcitx5/android/ai/`)
- `AiTranslationModels.kt`：目标语言、敬语/语气预设（自动随境/商务敬语/礼貌丁宁/熟人简体/网聊轻松）、屏幕对话气泡与备选结构。
- `AiSecureConfig.kt`：基于 Android 硬件级 `AndroidKeyStore (AES/GCM/NoPadding)` 的 API Key 加密存储与隐私黑名单管理。
- `SessionContextStore.kt`：纯内存 LRU 会话短期记忆（按 `包名 + 窗口标题` 隔离，保持同一聊天内日语自称与敬语前后一致）及一键撤回栈。
- `HighContextPromptBuilder.kt`：针对日语高语境（ウチ/ソト关系、主语省略、禁生硬 `あなた`、语脉衔接）定制的双段式输出协议（主译文流式上屏 + `---ALT---` 语气备选胶囊）与本地 PII 脱敏。
- `OpenAiCompatibleClient.kt`：零第三方依赖的 `HttpURLConnection` SSE 流式客户端，同时支持纯文本与多模态 `image_url`（WebP Base64）视觉请求。
- `ContextAccessibilityService.kt`：零后台轮询的按需读屏服务。优先使用 `AccessibilityNodeInfo` + `getBoundsInScreen` 空间几何算法区分左右敌我聊天气泡；遇到游戏/图片/自绘无文本界面时，在 Android 11+ (API 30) 自动降级调用 `takeScreenshot()` 裁剪键盘上方半屏压缩为轻量 WebP 直传多模态 API。
- `InlineTranslateInterceptor.kt` & `GboardTranslateBarComponent.kt`：类 Gboard 行内翻译条 UI（位于 `KawaiiBar` 候选栏正下方，打草稿时完整保留顶部中文拼音候选与词组联想；按回车触发流式上屏并弹出语气微调胶囊与 `↶ 撤回改写`）。
- `ui/main/settings/ai/AiTranslateSettingsFragment.kt`：设置页（内置 Gemini / OpenAI / DeepSeek / OpenRouter 预设模板、一键连通性测试、人设配置、无障碍开关指引与隐私黑名单）。

### 最小化织入点（仅 8 处轻量挂载）
- `FcitxInputMethodService.kt`：挂载 `inlineTranslateInterceptor`，在行内翻译开启时拦截预编辑、上屏、退格与回车键。
- `InputView.kt` / `KawaiiBarComponent.kt` / `IdleUi.kt` / `ButtonsBarUi.kt`：在顶栏放置 `✨` 快捷开关并在 `KawaiiBar` 下方挂载 `GboardTranslateBarComponent`。
- `MainFragment.kt` / `SettingsRoute.kt` / `AppUtil.kt`：挂载「AI 语境翻译」设置路由。
- `AndroidManifest.xml` / `res/xml/context_accessibility_service.xml` / `strings.xml`：声明 `INTERNET` 权限与按需无障碍服务。

---

## 二、 编译出包方式（任选其一）

### 方式 A：推荐——零本地环境云端一键打包（GitHub Actions，约 6 分钟拿 APK）
由于 `fcitx5-android` 底层含 C++ NDK 与 CMake 子模块，若不想在 Windows 本地安装 10GB+ 的 Android Studio + NDK + MSYS2：
1. 在 GitHub 新建一个私有或公开仓库，将本目录推送上去（注意拉取完整子模块，云端 Action 会自动执行 `submodules: recursive`）：
   ```powershell
   git remote set-url origin https://github.com/<你的用户名>/<你的仓库名>.git
   git add -A
   git commit -m "feat: add Gboard-style contextual AI translation & screen reader"
   git push -u origin main
   ```
2. 打开 GitHub 仓库的 **Actions** 标签页，运行 **Build AI Contextual IME APK**，构建完成后下载 `fcitx5-ai-ime-debug-apk` 即可直接安装到手机使用！

### 方式 B：Windows 本地 Android Studio 编译
1. 开启 Windows「开发者模式」并执行 `git config --global core.symlinks true`，随后拉取 C++ 预编译子模块：
   ```powershell
   git submodule update --init --recursive
   ```
2. 安装 [MSYS2](https://www.msys2.org/)，在 **MSYS2 UCRT64** 终端安装构建依赖并将 `C:\msys64\ucrt64\bin` 加入系统 `PATH`：
   ```bash
   pacman -S mingw-w64-ucrt-x86_64-extra-cmake-modules mingw-w64-ucrt-x86_64-gettext
   ```
3. 用 **Android Studio** 打开本工程，在 SDK Manager 中勾选安装 `NDK` 与 `CMake`，点击 **Run / Build APK** 即可。
