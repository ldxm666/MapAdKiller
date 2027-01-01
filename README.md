<div align="center">

# MapAdKiller

**高德、百度、腾讯地图的广告精简、导航实况与界面定制。**

[![Version](https://img.shields.io/badge/version-2.4.4-2ea44f?style=flat-square)](https://github.com/ldxm666/MapAdKiller/releases/tag/v2.4.4)
[![libxposed](https://img.shields.io/badge/libxposed-API%20102-0969da?style=flat-square)](https://github.com/libxposed/api)
[![License](https://img.shields.io/badge/license-GPL--3.0--or--later-blue?style=flat-square)](LICENSE)
[![Telegram 交流群](https://img.shields.io/badge/Telegram-交流群-26A5E4?style=flat-square)](https://t.me/MapAdkiller)
[![Telegram 通知频道](https://img.shields.io/badge/Telegram-通知频道-0A84C1?style=flat-square)](https://t.me/MapAdkillerr)

</div>

**[腾讯内置版 v2.4.4-r1](https://github.com/ldxm666/MapAdKiller/releases/tag/v2.4.4-r1)** · [通用模块与原版地图 v2.4.4](https://github.com/ldxm666/MapAdKiller/releases/tag/v2.4.4) · [LSPosed 模块仓库](https://github.com/Xposed-Modules-Repo/io.github.ldxm666.mapadkiller/releases/tag/24408-2.4.4) · [更新记录](CHANGELOG.md) · [验证记录](docs/VALIDATION-2.4.4.md)

> **请暂停安装高德 Play v2.4.4 内置版。** 已复现「我们检测到当前版本出现错误，请重新下载、安装」。[官方签名的原版四分包](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/amap-play-17.06.0.2022-official.apks)已验证可进入首页。换装前请先备份本地数据。

## 先选安装方式

| 我的情况 | 下载与使用 |
| --- | --- |
| 已用 LSPosed 等支持 API 102 的框架 | 安装 [通用模块](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/Mapadkiller-lsp-v2.4.4.apk)，搭配原版地图。Android 8.0 起可用。 |
| 免 Root，想装完整内置版 | 下载 [腾讯地图 11.9.0 内置版 v2.4.4-r1](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4-r1/Tencent-2.4.4-r1-nonroot-embedded.apk)。已在 Android 15 模拟器验证可从本站腾讯 v2.4.4 内置版覆盖安装。 |
| 已用带「热更新」页的内置测试版 | 仅适用于兼容的 `24400–24407`。下载 [热更新文件](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/Mapadkiller-payload-v2.4.4.apk)，在地图内选「热更新 → 导入热更新文件」。校验后地图会重启，中断当前导航。 |

**高德和百度请优先使用原版。** 已有兼容框架时可搭配通用模块。高德国内内置版曾提示重新安装，百度内置候选版仍会启动退出。下列原版下载保留官方签名。

| 适配基线 | 高德国内 | 高德 Play | 百度 | 腾讯 |
| --- | --- | --- | --- | --- |
| 原版下载 | [17.06.0.2020](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/amap-17.06.0.2020-official.apk) | [17.06.0.2022](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/amap-play-17.06.0.2022-official.apks) | [22.4.0](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/baidu-22.4.0-official.apk) | [11.9.0](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/tencent-11.9.0-official.apk) |

- 使用**模块版**时，在框架中启用模块，勾选所用地图并重开地图。在模块首页设置实况，在「配置」页分别管理三款地图。普通地图功能无需勾选「系统界面」。从 `2.3.6` 或更早版本升级前请备份配置，旧签名无法覆盖安装。
- **内置版**与原版签名不同。卸载会清除本地数据，换装前请备份。高德两版共用包名，只能选一个。`.apks` 需要成套安装，不能只装 `base.apk`。请勿给内置版重复启用外部模块。
- **热更新文件**只供已有兼容内置版导入，不能独立安装。`2.4.3` 及更早的内置版没有引导壳，`24408` 完整包已含本次更新。

## 导航实况

打开模块首页的「实况活动通知」，或内置面板的「超级岛」。允许地图发送通知，选择「自动适配」后发送测试通知。默认的「接力卡片」会在有换乘或转向信息时提示下一步，也可以切换到「多段进度条」。

![Android 实况示意图，地铁 2 号线剩 3 站，在人民公园站下车后换乘 101 路](docs/images/2.4.4/relay.png)

**小米原生超级岛仍未通过鉴权。** 在小米 13 Pro（HyperOS 3、Android 16）的 `hot7` 测试中，高德国内、百度、腾讯选择「自动适配」均获系统确认 Android 实况。手选小米模板时三款地图均收到 XMS `-300`。看到胶囊、收到「已提交」提示，都不能证明小米原生模板已获授权。其他机型、真实道路导航和车机显示仍待验证。

## 地图内设置

内置版可从悬浮球进入。关掉悬浮球后，腾讯 v2.4.4-r1 可从右上角工具栏左侧的「净化设置」重新进入。旧版高德的入口在右上角「＋ → 净化设置」。「悬浮窗」只调整地图内的入口和设置面板。上下两图均为自绘示意，实际显示由设备和系统决定。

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

[构建说明](BUILD.md) · [源码包](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/MapAdKiller-2.4.4-source.zip) · [SHA-256 校验清单](https://github.com/ldxm666/MapAdKiller/releases/download/v2.4.4/SHA256SUMS.txt) · [问题反馈](https://github.com/ldxm666/MapAdKiller/issues) · [通知频道](https://t.me/MapAdkillerr) · [交流群](https://t.me/MapAdkiller)

反馈时请附地图和系统版本、安装方式、所选平台与复现步骤。分享日志前请移除账号、位置和订单等个人信息。

感谢 libxposed、LSPosed、LSPatch 和 Kotlin 社区。项目代码使用 [GPL-3.0-or-later](LICENSE) 许可证。地图应用、数据与商标归各自权利人所有。
