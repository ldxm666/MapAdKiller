<div align="center">

# MapAdKiller

**高德、百度、腾讯地图的广告精简、导航实况与界面定制。**

[![Version](https://img.shields.io/badge/version-2.4.4.1-2ea44f?style=flat-square)](https://github.com/ldxm666/MapAdKiller/releases/tag/v2.4.4.1)
[![libxposed](https://img.shields.io/badge/libxposed-API%20102-0969da?style=flat-square)](https://github.com/libxposed/api)
[![License](https://img.shields.io/badge/license-GPL--3.0--or--later-blue?style=flat-square)](LICENSE)
[![Telegram 交流群](https://img.shields.io/badge/Telegram-交流群-26A5E4?style=flat-square)](https://t.me/MapAdkiller)
[![Telegram 通知频道](https://img.shields.io/badge/Telegram-通知频道-0A84C1?style=flat-square)](https://t.me/MapAdkillerr)

</div>

**[v2.4.4.1 正式版（全量修复）](https://github.com/ldxm666/MapAdKiller/releases/tag/v2.4.4.1)** · [LSPosed 模块仓库](https://github.com/Xposed-Modules-Repo/io.github.ldxm666.mapadkiller/releases/tag/24410-2.4.4.1) · [更新记录](CHANGELOG.md) · [验证记录](docs/VALIDATION-2.4.4.md)

> **v2.4.4.1 已全面修复并通过真机实测：** 修复高德国内/高德 Play 内置版启动提示「检测到当前版本出现错误」、百度 22.4.0 内置版启动退出（SIG 9）及 EGL 兼容问题、腾讯 11.9.0 工具栏设置入口与定位键重叠，并恢复 Root 版 HyperOS 3 超级岛 SystemUI 钩子。高德国内、高德 Play 四分包、百度、腾讯四套免 Root 内置版与通用模块均已在小米 13 Pro（HyperOS 3 / Android 16）完成真机安装与启动验证。

## 先选安装方式

| 我的情况 | 下载与使用 |
| --- | --- |
| 已用 LSPosed 等支持 API 102 的框架 | 安装 [通用模块](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/Mapadkiller-lsp-v2.4.4.1.apk)，搭配原版地图。Android 8.0 起可用；开启 HyperOS 3 原生超级岛自定义卡片需额外勾选「系统界面」。 |
| 免 Root，想装完整内置版 | 直接下载对应地图的 `v2.4.4.1` 免 Root 内置版（支持同签名从 `v2.4.x` 覆盖安装，热更新引导壳与全量修复已内置）。 |
| 已用带「热更新」页的内置版（`24400–24409`） | 下载 [热更新文件](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/Mapadkiller-payload-v2.4.4.1.apk)，在地图内选「热更新 → 导入热更新文件」。校验后地图会重启，中断当前导航。 |

| 适配基线 | 高德国内 (`17.06.0.2020`) | 高德 Play (`17.06.0.2022`) | 百度 (`22.4.0`) | 腾讯 (`11.9.0`) |
| --- | --- | --- | --- | --- |
| 免 Root 内置版 | [Amap-2.4.4.1](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/Amap-2.4.4.1-nonroot-embedded.apk) | [Amap-Play-2.4.4.1.apks](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/Amap-Play-2.4.4.1-nonroot-embedded.apks) | [Baidu-2.4.4.1](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/Baidu-2.4.4.1-nonroot-embedded.apk) | [Tencent-2.4.4.1](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/Tencent-2.4.4.1-nonroot-embedded.apk) |
| 官方原版（配模块） | [17.06.0.2020](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/amap-17.06.0.2020-official.apk) | [17.06.0.2022](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/amap-play-17.06.0.2022-official.apks) | [22.4.0](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/baidu-22.4.0-official.apk) | [11.9.0](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/tencent-11.9.0-official.apk) |

- 使用**模块版**时，在框架中启用模块，勾选所用地图并重开地图。在模块首页设置实况，在「配置」页分别管理三款地图。普通去广功能无需勾选「系统界面」；如需小米 HyperOS 3 / ColorOS 原生超级岛自定义展开卡，需勾选 `com.android.systemui` 并重启系统界面。从 `2.3.6` 或更早版本升级前请备份配置，旧签名无法覆盖安装。
- **内置版**与原版签名不同。卸载会清除本地数据，换装前请备份。高德两版共用包名，只能选一个。`.apks` 需要成套安装（如 SAI / MT 管理器 / `adb install-multiple`），不能只装 `base.apk`。请勿给内置版重复启用外部模块。
- **热更新文件**只供已有兼容内置版（`24400–24409`）导入，不能独立安装。`2.4.3` 及更早的内置版没有引导壳，`24410` 完整包已含本次全部修复。

## 导航实况

打开模块首页的「实况活动通知」，或内置面板的「超级岛」。允许地图发送通知，选择「自动适配」后发送测试通知。默认的「接力卡片」会在有换乘或转向信息时提示下一步，也可以切换到「多段进度条」。

![Android 实况示意图，地铁 2 号线剩 3 站，在人民公园站下车后换乘 101 路](docs/images/2.4.4/relay.png)

**超级岛通道说明：**
- **Root + LSPosed（勾选 `com.android.systemui`）**：在小米 13 Pro（HyperOS 3 / Android 16）实测通过，「接力（小米 14-2）」与「深午夜蓝 5 段卡（自定义展开卡）」均通过系统焦点通知渲染（`onAuthSuccess`）。
- **免 Root 内置版**：受国行 HyperOS 云端签名白名单限制，请选择「自动适配」走 Android 16 原生实况（`PROMOTED_ONGOING`），高德国内、高德 Play、百度、腾讯四端均已在小米 13 Pro 实测获系统确认上岛。

## 地图内设置

内置版可从悬浮球进入。关掉悬浮球后，腾讯 v2.4.4.1 可从右上角工具栏左侧的圆形「净化设置」按钮重新进入（已实机验证无遮挡）；高德入口在右上角「＋ → 净化设置」；百度入口在右侧工具栏「净化」。「悬浮窗」只调整地图内的入口和设置面板。上下两图均为自绘示意，实际显示由设备和系统决定。

![内置版设置示意图，悬浮窗页调节悬浮球和面板，超级岛页选择平台与样式](docs/images/2.4.4/panel.png)

| 地图 | 2.4.4 新增的独立开关 |
| --- | --- |
| 高德 | 首页「超划算商品卡」和「帮忙确认地点任务卡」。如工具缺失，可在设置中重新抓取官方数据。 |
| 百度 | 首页搜索框快捷入口、搜索页分类图标、底部「点我说话」。 |
| 腾讯 | 主页兴趣点细分地铁、公交站、停车场、充电站等。未单独修改的子项沿用旧分类选择。 |

更改后台或推送设置可能影响行程提醒。账号、支付和厂商服务取决于地图及系统，重签内置版尤其需要留意。请停车后再调试导航。

## Star 趋势

<div align="center">

[![Star History Chart](https://api.star-history.com/svg?repos=ldxm666/MapAdKiller&type=Date)](https://star-history.com/#ldxm666/MapAdKiller&Date)

</div>

## 构建与反馈

[构建说明](BUILD.md) · [源码包](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/MapAdKiller-2.4.4.1-source.zip) · [SHA-256 校验清单](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4.1/SHA256SUMS.txt) · [问题反馈](https://github.com/ldxm666/MapAdKiller/issues) · [通知频道](https://t.me/MapAdkillerr) · [交流群](https://t.me/MapAdkiller)

反馈时请附地图和系统版本、安装方式、所选平台与复现步骤。分享日志前请移除账号、位置和订单等个人信息。

感谢 libxposed、LSPosed、LSPatch 和 Kotlin 社区。项目代码使用 [GPL-3.0-or-later](LICENSE) 许可证。地图应用、数据与商标归各自权利人所有。
