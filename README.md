# 智慧中小学TV

面向 **小米电视 3S（MiTV3S / pulpfiction / Android 6.0.1 / API 23 / armeabi-v7a）** 的第三方 Android TV 客户端。它复用了 `basic.smartedu.cn` 网页版使用的公开课程接口和登录态，在旧电视上实现：

当前构建：**v1.3.0**，应用 ID 为 **`com.smartedu.smartedutv`**。

- **扫码登录**：使用国家平台的官方登录页，手机上的“智慧中小学/智慧教育”扫码并确认；
- **浏览课程**：按“学段 → 年级 → 学科 → 版本 → 册次 → 新旧教材”选择教材；课程按官方教材目录树显示为**一级目录 → 二级课程**，可按 OK 键展开/折叠一级目录；
- **原生播放**：直接与网页版相同的媒体接口通信，取得签名播放列表和 AES-128 密钥，在电视的 `VideoView` 中播放，不再依赖老旧的系统 WebView 渲染现代网页。
- **自动更新**：启动时后台检查 GitHub Releases，发现新版本自动下载并校验，随后打开系统安装界面；安装成功后自动启动新版本。主页的“检查更新”按钮可手动触发检查。
- **电视端细节**：播放页顶部课程标题和底部遥控提示显示 5 秒后自动隐藏；应用图标使用国家平台官网的 favicon / 云书本标识（由官方 logo 高清母版生成各密度启动图标）。

## 已在电视上验证

2026-12-25，在 `MiTV3S`（Android 6.0.1，WebView 56，1920×1080）上实际验证：

1. 用手机扫码成功登录（网页版保存的 `UC_SSO_TGC-...-product` 会话 Cookie 生效）；
2. 课程切换：从“小学 / 一年级 / 语文 / 统编版 / 上册 / 新教材”切换到“小学 / 一年级 / 数学 / 苏教版 / 上册 / 新教材、旧教材”等组合，课程数量随教材变化；
3. 打开课程后正常播放（如“图形的认识”总复习、“我和我的幼儿园”）。
4. 一级目录可展开/折叠；播放页顶部标题与底部提示 5 秒后自动隐藏，按遥控器按键时临时重新显示。

> 说明：电视的系统 WebView 56 无法解析网页版 2026 年使用的现代 JavaScript（`Unexpected token ...`），所以网页版的视频区在这台电视上会黑屏。本项目因此把播放链路改成原生 `VideoView` + 本地 HLS 代理。登录页仍是官方旧式登录页，可在 WebView 56 中正常显示。

## 使用

安装：`adb install -r SmartEduTV.apk`

1. 打开 **智慧中小学TV**；
2. 首次点击 **扫码登录**，用手机官方 App 扫描电视上的二维码并确认。登录成功后会自动返回主界面；
3. 点击 **选择课程**，依次选好学段、年级、学科、版本、册次和教材版本；
4. 等目录刷新后，用遥控器方向键选中一级目录按 **OK** 展开/折叠，移到二级课程按 **OK** 播放；
5. 播放中：`OK` 播放/暂停，`←/→` 快退/快进 10 秒，`返回` 退出播放；顶部标题和底部提示 5 秒后自动隐藏，操作时会重新显示。

登录成功后顶部不再显示“已登录”文字，只保留“退出登录”按钮。退出登录会清除 WebView 保存的所有 Cookie。

## 自动更新

- App 启动时在后台检查 GitHub 最新 Release，24 小时内最多自动检查一次；主页的“检查更新”按钮可立即检查。
- 有新版本时自动下载 `SmartEduTV.apk`，校验文件大小、SHA-256、包名和版本号后交给 Android 系统安装器。
- 安装成功后自动启动新版本；如果取消或安装失败，继续使用当前版本。
- Android 系统会要求确认安装（未知来源应用首次安装可能还需要在系统设置中授权），这一步无法由 App 绕过。
- 检查、下载、校验、安装任一环节失败都会静默记录或提示，不会阻塞界面、课程加载和播放。

## 构建

需要 Windows、JDK 17、Android SDK（platform `android-33`，build-tools `34.0.0`）。不需要 Gradle。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 `
  -Sdk 'F:\AndroidSdk' `
  -Jdk 'D:\Program Files\Java\jdk-17.0.1'
```

脚本流程：`aapt2 compile/link` → `javac` → `d8` → `jar` 打包 DEX → `zipalign` → `apksigner`。产物是项目根目录的 `SmartEduTV.apk`。脚本会生成本地调试签名 `keystore/smartedutv-debug.jks`（口令 `android`），仅用于个人侧载，不是生产签名。

## 代码结构

| 文件 | 作用 |
|---|---|
| `app/src/com/smartedu/smartedutv/MainActivity.java` | 电视端目录界面、登录状态、分类选择、一级/二级目录树 |
| `Repo.java` | 课程标签、教材列表、教材课程资源、章节树（`loadLessonGroups`）等公开 API 与磁盘缓存 |
| `LoginActivity.java` | 官方登录页 WebView；注入切换到手机扫码登录 |
| `MediaGateway.java` | SSO → UC Token、`X-ND-AUTH` 签名、资源详情、HLS 密钥交换 |
| `HlsProxyServer.java` | 仅绑定 `127.0.0.1` 的 HLS 桥：带签名请求上游、解密 AES-128 TS、输出本地明文流 |
| `PlayerActivity.java` | `VideoView` 原生播放及相关遥控器按键 |
| `UpdateManager.java` | GitHub Release 检查、APK 下载与校验、调用系统安装器 |
| `UpdateInstallReceiver.java` | 接收安装结果，安装成功后自动启动应用 |

接口说明见 [docs/API.md](docs/API.md)。

## 数据与安全

- 登录在官方登录页完成；App 不接触或保存账号密码。
- 登录 Cookie 保存在 App 自己的 WebView 数据目录；播放时用它向 SSO 换取短期 Token。
- 生成的 m3u8/X-ND-AUTH 及临时解密分片只在本机内存中；本地代理只监听 `127.0.0.1`，`onDestroy` 时关闭。
- 课程浏览内容会缓存到 App 私有目录（`getFilesDir()`），点“刷新数据”会重新下载教材索引。
- 更新包来自本仓库 GitHub Releases，下载后校验文件大小、SHA-256、包名和 versionCode；校验不通过不会交给系统安装器。
- 本项目是个人学习用途的非官方客户端，资源版权归原平台各权利人所有。

## 已知限制

- 只处理“国家课 / 全国课程”中的 `micro_lesson_video` 课程包；不含直播、专题课、电子教材阅读器等其它资源类型。
- HLS 桥目前支持单 AES-128 密钥的 TS 播放列表（本项目实测课程均为此格式）；遇到 SAMPLE-AES、BYTERANGE/MAP 会提示不支持。
- 首次加载需下载约 3,270 条教材索引，耗时取决于家庭网络，之后使用本地缓存。
- 电视遥控器没有触摸；筛选弹窗使用系统 AlertDialog，可用方向键与 OK 键操作。
- 图标源文件：`app/res/raw/favicon_official.ico`（官网 favicon）与 `app/res/raw/logo-new-default.png`（官网 logo）；`mipmap-*/ic_launcher.png` 为生成的启动图标。
- 自动更新使用 Android 系统安装器，安装确认界面无法跳过；Android 8+ 首次使用可能需要在系统设置中允许本应用安装未知应用。

## 开源许可

本项目源代码以 [Apache License 2.0](LICENSE) 开源。`basic.smartedu.cn` 的课程内容、接口、商标及图标等资源版权归原权利人所有，不属于本项目许可证的授权范围。本项目为非官方客户端，仅供学习交流使用。
