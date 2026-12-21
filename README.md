# MusicSync（局域网手机 → 电脑单向音乐对账同步）

单 APK 方案，无需在电脑端安装任何客户端软件。手机端启动内嵌 HTTPS 服务后，电脑使用 Chrome / Edge 桌面版浏览器直接通过 File System Access API 读写本地音乐目录，完成差异比对与流式同步。

> **直接下载安装**：前往本仓库 [Releases](https://github.com/Sansana50/MusicSync/releases) 页面下载最新 `MusicSync-v1.1.0.apk` 安装到 Android 手机即可使用。

---

## 核心特性

- **单 APK 零电脑端安装（路线 A）**：手机端内嵌 NanoHTTPD HTTPS 服务与网页控制台，电脑端浏览器直连即用。
- **自动深浅色与双版动态图标**：
  - 手机端与网页端均自动跟随系统切换 **白天 / 暗黑模式**；
  - 全新「同步双弧 + 音符」矢量图标内置白天/暗黑双版配色与 Android 13+ `<monochrome>` 单色图层，网页端顶栏 Logo 与浏览器标签页 Favicon 亦实时随系统主题切换。
- **精准对账与防误删**：
  - 手机端与电脑端共享同一套音频扩展名白名单，避免把电脑里的封面、歌词、`desktop.ini` 误判为多余文件；
  - 可选勾选 **包含歌词/封面等附属文件（`.lrc/.jpg/.png/.cue/.m3u8`）**；
  - 支持 **精确校验（1MiB 头尾 SHA-256 指纹）**，按每批 30 首分批比对并显示实时进度；
  - 自动合并 Windows NTFS 大小写差异，自动检测并可选替换 Windows 非法文件名字符（`: * ? " < > |` 等）。
- **大文件流式传输与大曲库优化**：
  - 服务端分块流式输出并支持 `Range`，Socket 读超时 45 秒，500MB+ 无损专辑也不飙升手机内存；
  - 网页端采用 `createWritable()` 流式落盘、按行局部 DOM 更新、字节级进度条 + 150ms 节流 + 实时网速与 ETA，支持随时 **中止同步**、单项重试与 **一键重试全部失败项**。
- **安全与锁屏保活**：
  - 随机 6 位配对码（常量时间比对，连错 5 次锁定 30 秒，连错 10 次自动轮换新配对码）；
  - 严格相对路径 + `canonicalPath` 二次校验防穿越，目录遍历防循环符号链接；
  - 反向删除/覆盖手机文件默认关闭；删除文件前弹窗列出完整清单二次确认；
  - `dataSync` 前台服务 + `WifiLock` + `PARTIAL_WAKE_LOCK` + 网络变化自动刷新 IP + 电池优化白名单快捷引导。

---

## 路线选择与第 0 步验证结果

本项目采用 **【路线 A：纯 APK（唯一交付物）】**。

在可行性验证中，使用 `keytool` 生成 10 年期自签 PKCS12 证书并在局域网 IP 启动 HTTPS 服务，随后用桌面端 Chromium 内核浏览器（Microsoft Edge）访问并在证书告警页点击“高级 → 继续前往（不安全）”，实测：
- `window.isSecureContext === true`
- `typeof window.showDirectoryPicker === 'function'`

浏览器在放行自签证书后依然保留安全上下文与 `showDirectoryPicker` 接口，因此无需额外交付电脑端 Python 客户端。

### 依赖选型说明
- **AndroidX (`core-ktx`, `appcompat`, `activity-ktx`)**：基础界面、DayNight 深浅色主题、权限与前台服务兼容，无需 Google Play 服务。
- **`kotlinx-coroutines-android`**：将目录遍历与 1MiB 指纹计算放到 `Dispatchers.IO`，避免阻塞主线程。
- **`org.nanohttpd:nanohttpd:2.3.1`**：轻量单 JAR 内嵌 HTTPS 服务端，支持 `makeSecure` 与流式分块输出。

---

## 从源码构建

### 1. 生成本地自签证书（克隆仓库后首次必做）
为避免公开私钥，仓库不包含 `keystore.p12`。请在项目根目录执行以下命令生成 10 年期自签证书到 `app/src/main/assets/keystore.p12`：

```bash
keytool -genkeypair -alias musicsync -keyalg RSA -keysize 2048 -validity 3650 \
  -storetype PKCS12 -keystore app/src/main/assets/keystore.p12 \
  -storepass musicsync -keypass musicsync \
  -dname "CN=MusicSync, O=LocalSync, C=CN" -noprompt
```

### 2. 编译调试版 APK

```powershell
# Windows PowerShell
.\gradlew.bat assembleDebug
```

```bash
# Linux / macOS
./gradlew assembleDebug
```

构建产物位于：`app/build/outputs/apk/debug/app-debug.apk`。

---

## 安装与使用步骤

1. **安装与授权**：
   - 安装 APK 到 Android 8.0（API 26）及以上手机；
   - **Android 11+**：按引导开启 **所有文件访问权限（`MANAGE_EXTERNAL_STORAGE`）**；
   - **Android 10 及以下**：授予存储读写权限；
   - **Android 13+**：允许通知权限；建议点击 **电池优化白名单** 提升锁屏保活稳定性。
2. **手机端启动服务**：
   - 确认音乐目录（默认 `/storage/emulated/0/Music`，会自动记住上次路径）与端口（默认 `8080`）；
   - 点击 **启动同步服务**，获取局域网地址（`https://192.168.x.x:8080`）与随机 **6 位配对码**，可分别一键复制网址和配对码。
3. **电脑浏览器连接与对账**：
   - 用 **Chrome 或 Edge 桌面版** 打开手机显示的 `https://手机IP:端口`；
   - 证书提示页点 **高级 → 继续前往（不安全）**；
   - 输入 6 位配对码解锁 → 点击 **选择电脑音乐文件夹** 并授予读写权限；
   - 点击 4 张统计卡片（新增 / 冲突 / 电脑多余 / 相同）或使用搜索框筛选，逐项选择处理方式后点击 **开始执行**。

---

## 常见问题排查

- **电脑打不开 `https://手机IP:端口`**：
  1. 确认手机和电脑连接在**同一个 WiFi / 局域网**下；
  2. 检查路由器是否开启了 **AP 隔离（客户端隔离）**，若开启请关闭；
  3. 检查 Windows 防火墙是否拦截局域网访问；
  4. 确认手机端服务已启动且未误用 `127.0.0.1`。
- **提示“请用 Chrome 或 Edge 桌面版打开”**：
  - Firefox、Safari 及手机端浏览器通常不支持 `window.showDirectoryPicker`；
  - 必须使用 `https://` 访问并放行自签证书，不能使用 `http://`。
- **锁屏后传输中断**：
  - 点击 App 内的 **电池优化白名单** 按钮放行后台运行。

---

## 验收清单

- [x] `./gradlew assembleDebug` 一次通过（0 错误、0 警告）
- [x] 证书错误页面下 `showDirectoryPicker` 确实可用（第 0 步实测 `isSecureContext === true` 且 `typeof showDirectoryPicker === 'function'`）
- [x] 请求 `../../etc/hosts` 等穿越路径返回 400（已通过 `PathSecurity` 全部 10 项字节码用例校验）
- [x] 网页端脚本经 `node --check` 语法检查通过
- [ ] 手机端真机安装、500MB 单文件流式传输与锁屏 5 分钟保活（待真机实测）
