# ha3d-app

> 🔗 项目介绍主页（功能演示、截图）：<https://sunhuipeng.github.io/ha3d-site/>
> 📦 仓库地址：<https://gitee.com/sunhuip/ha3d-app.git>

Android WebView 空壳：全屏承载 ha-3d-home 展示页，比浏览器 PWA 更可靠，适合手机 / 电视端使用。**访问地址全部在应用内设置页填写，代码里没有写死的预设列表。**

## 一、五个项目的关系

| 项目 | 仓库地址 | 作用 |
|---|---|---|
| **ha-3d-home** | <https://gitee.com/sunhuip/ha-3d-home.git> | 运行时：跑起来的 3D 可视化服务，2D 编辑 + 3D 展示 + HA 全代理，插件与家具的宿主 |
| **ha3d-plugin-studio** | <https://gitee.com/sunhuip/ha3d-plugin-studio.git> | 插件工坊：可视化开发 / 预览插件的编辑器，做设备插件、背景插件、家具项目，做好后一键发布到 home |
| **ha3d-skill** | <https://gitee.com/sunhuip/ha3d-skill.git> | AI 技能包：给 WorkBuddy 用的开发技能，让 AI 按同一套规范产出插件 |
| **ha3d-app**（本项目） | <https://gitee.com/sunhuip/ha3d-app.git> | Android 壳：WebView 承载展示页，提供全屏 / 遥控按键转发 / 服务器地址设置等原生能力 |
| **ha3d-automation** | <https://gitee.com/sunhuip/ha3d-automation.git> | 居控中枢：独立于 HA 原生的自动化执行服务，常驻自动化 + 动作与场景（影子 / 正式版本），经服务端代理供 home 展示与触发 |

典型工作流：在 **studio** 里开发 / 预览插件或家具 → 一键发布到 **home** 安装使用；想让 AI 帮你写插件，给它装 **skill**；手机 / 电视端用 **app** 壳打开 home 展示页；复杂自动化逻辑在 **automation** 里编写验证，发布正式版后在 home 快捷操作里勾选触发。

## 二、能做什么

- 沉浸式全屏展示 ha-3d-home，支持横竖屏与 TV 宽屏；
- **2D / 3D 展示切换**：展示页（2D 模式由 ha-3d-home 实现）在 App 内窄屏下**长按左上角 🏠 房子图标约 500ms** 即可在 2D 平面图与 3D 全景间切换（短按仍是服务器设置），低端机 3D 卡顿时用 2D 更流畅；
- 应用内设置服务器地址（内网地址列表 / 外网地址），按在家 / 外出自动切换、连不上依次探测；
- TV 遥控支持：方向键焦点导航、确认键点击、设置键直达设置页；
- 断网时用本地缓存兜底打开页面，联网后自动恢复；
- 外网穿透场景下支持账号密码登录与扫码授权其他设备登录，切换内外网地址免重登。

## 三、构建与安装

需要 JDK 17 + Android SDK（platform 34 / build-tools 34.0.0）。工程自带 `gradlew`：

```bash
./gradlew -Pcn assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

也可用根目录 npm 脚本（给 VS Code「npm 脚本」面板用，不是 Node 工程，勿 `npm install`）：`npm run apk` 打 debug 包、`npm run apk:install` 通过 adb 安装、`npm run logcat` 看壳层日志。

把 APK 拷到手机，允许安装未知来源应用后点击安装；首次打开进设置页填服务器地址即可。

release 签名凭据放在被 gitignore 的 `local.properties` 和 `app/release.jks`，不入库；换机器前请自行备份。
