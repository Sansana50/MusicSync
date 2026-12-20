# MusicSync（局域网手机 → 电脑单向对账同步）

单 APK 方案，无需在电脑端安装任何客户端软件。手机端启动内嵌 HTTPS 服务后，电脑使用 Chrome / Edge 桌面版浏览器直接通过 File System Access API 读写本地音乐目录，完成差异比对与流式同步。

---

## 路线选择与第 0 步验证结果

本项目最终采用 **【路线 A：纯 APK（唯一交付物）】**。

在第 0 步可行性验证中，我们使用 `keytool` 生成 10 年期自签 PKCS12 证书并在局域网 IP（例如 `https://192.168.x.x:18443`）启动 HTTPS 服务，随后使用桌面端 Chromium 内核浏览器（Microsoft Edge）访问该地址并在证书告警页点击“高级 → 继续前往（不安全）”。实测控制台返回值如下：
- `window.isSecureContext === true`
- `typeof window.showDirectoryPicker === 'function'`

由于浏览器在放行自签证书后依然保留了安全上下文与 `showDirectoryPicker` 接口，因此无需退回 Python 客户端方案（路线 B）。

### 依赖选型说明
- **AndroidX (`core-ktx`, `appcompat`, `activity-ktx`)**：提供基础界面、权限回调与前台服务兼容支持，体积小且无需 Google Play 服务。
- **`kotlinx-coroutines-android`**：将手机端目录遍历与 1MiB 头尾指纹计算放到 `Dispatchers.IO`，避免阻塞主线程。
- **`org.nanohttpd:nanohttpd:2.3.1`**：轻量级单 JAR 内嵌 HTTP/HTTPS 服务端，支持 `makeSecure` 加载自签 PKCS12 证书，并通过 `InputStream` 分块流式返回大文件与 `Range` 分片响应，内存占用极低。

---

## 构建命令

> **首次构建前请先生成自签证书**（仓库已通过 `.gitignore` 排除 `keystore.p12`）：
>
> ```powershell
> keytool -genkeypair -v -keystore app\src\main\assets\keystore.p12 `
>   -storetype PKCS12 -alias musicsync -keyalg RSA -keysize 2048 -validity 3650 `
>   -storepass musicsync -keypass musicsync -dname "CN=MusicSync"
> ```

在 `MusicSync` 目录下执行：

```powershell
# Windows PowerShell（如使用内置 JDK 17 与 SDK）
$env:JAVA_HOME = "..\jdk17\jdk-17.0.21.1+2"
.\gradlew.bat assembleDebug
```

```bash
# Linux / macOS
./gradlew assembleDebug
```

构建产物位于：`app/build/outputs/apk/debug/app-debug.apk`。

> **注意**：若在其他电脑使用 Android Studio 打开本工程，Android Studio 会自动更新 `local.properties` 中的 `sdk.dir`。

---

## 安装与授权步骤

1. 将 `app/build/outputs/apk/debug/app-debug.apk` 传到 Android 手机并安装（允许安装未知来源应用）。
2. 首次打开 App 时：
   - **Android 11 及以上**：会自动跳转到系统设置“所有文件访问权限（`MANAGE_EXTERNAL_STORAGE`）”页面，请找到 **MusicSync** 并开启授权；
   - **Android 10 及以下**：请在弹窗中授予存储读写权限；
   - **Android 13 及以上**：请允许通知权限，以便前台服务在通知栏常驻显示。

---

## 使用步骤

1. **手机端启动服务**：
   - 确认手机端“音乐目录”路径（默认 `/storage/emulated/0/Music`，可手动修改）与端口（默认 `8080`）；
   - 点击 **启动服务**，界面会显示局域网访问地址（如 `https://192.168.x.x:8080`）及本次随机生成的 **6 位配对码**；
   - 如需允许电脑端反向删除或覆盖手机文件，可勾选“允许网页端删除/覆盖手机文件”（默认关闭）。
2. **电脑端浏览器连接**：
   - 使用 **Chrome 或 Edge 桌面版** 打开手机端显示的 `https://手机IP:端口`；
   - 浏览器提示“你的连接不是专用连接”时，点击 **高级 → 继续前往（不安全）**；
   - 输入手机端显示的 6 位配对码并点击 **连接解锁**。
3. **目录比对与同步**：
   - 点击 **选择电脑音乐文件夹并比对**，在系统弹窗中选择电脑目标目录并授予读写权限；
   - 查看差异清单：
     - **新增**：手机有、电脑没有（默认建议“复制到电脑”）；
     - **冲突**：两端都有但大小不同（可选“手机覆盖电脑”或“跳过”；若手机端开启了反向权限也可选“电脑覆盖手机”）；
     - **电脑多余**：电脑有、手机没有（可选“保留”或“删除电脑文件”，删除前会弹窗列出清单二次确认）；
     - **相同**：两端大小一致，默认跳过；点击 **精确校验（1MiB 头尾指纹）** 可进一步比对内容指纹；
   - 点击 **开始执行所选操作**，网页端按顺序逐个流式写入电脑，失败项可单独点击 **重试**。

---

## 常见问题排查

- **电脑打不开 `https://手机IP:端口`**：
  1. 确认手机和电脑连接在**同一个 WiFi / 局域网**下；
  2. 检查路由器是否开启了 **AP 隔离（客户端隔离）**，若开启请关闭；
  3. 若电脑作为热点或有防火墙拦截，请检查 Windows 防火墙放行出站/局域网访问；
  4. 确认手机端服务已启动，且没有使用 `127.0.0.1`。
- **提示“请用 Chrome 或 Edge 桌面版打开”**：
  - Firefox、Safari 及手机端浏览器通常不支持 `window.showDirectoryPicker`；
  - 必须使用 `https://` 访问并点击“高级 → 继续前往”，不能使用 `http://`。
- **锁屏后传输中断**：
  - 请在手机系统电池优化设置中将 **MusicSync** 设为“不限制 / 允许后台运行”，避免系统强杀前台服务。

---

## 验收清单

- [x] `./gradlew assembleDebug` 一次通过（已在本机验证通过，产物 `app/build/outputs/apk/debug/app-debug.apk`）
- [x] 证书错误页面下 `showDirectoryPicker` 确实可用（已通过第 0 步实测 `isSecureContext === true` 且 `typeof showDirectoryPicker === 'function'`）
- [ ] 手机端能选目录、启动服务、显示可访问地址（待真机安装实测）
- [ ] 电脑 Chrome/Edge 打开地址、输入配对码后能看到差异清单（待真机联调实测）
- [ ] 新增文件按原目录结构流式写入电脑，进度逐项更新（待真机联调实测）
- [ ] 冲突项选“手机覆盖电脑”或“跳过”结果正确（待真机联调实测）
- [ ] “电脑多余”项可选删除，且有二次确认（待真机联调实测）
- [ ] 传一个 500MB 单文件时手机内存不飙升（服务端采用 `FileInputStream` + `BoundedFileInputStream` 分块流式写出，待真机压测）
- [ ] 锁屏 5 分钟后服务仍在线（已使用 `dataSync` 前台服务 + `WifiLock` + `PARTIAL_WAKE_LOCK`，待真机实测）
- [ ] 请求 `../../etc/hosts` 这类路径返回 400，而不是读到文件（已在 `PathSecurity.resolveSafeRelativeFile` 实现段校验与 `canonicalPath` 二次校验，待真机/接口实测）
