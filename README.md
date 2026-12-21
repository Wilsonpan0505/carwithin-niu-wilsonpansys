# CarWithin X NIU

小牛电动（NIU）仪表投屏 · Android App

把 **小米 CarWith / 百度 CarLife** 的画面投到小牛仪表（TCP 11119 · H.264），并在应用内自动检查更新。

> 基于 [CarWithin](https://github.com/xmz28/CarWithin)（xmz28）二次开发 · 再开发 [@wilsonpansys](https://github.com/Wilsonpan0505)

## 下载

- 下载页：https://wilsonpan0505.github.io/carwithin-niu-wilsonpansys/
- 国内高速下载：[Gitee 发行版](https://gitee.com/wilsonpgx/carwithin-niu-wilsonpansys/releases)
- 最新 APK：见 [Releases](https://github.com/Wilsonpan0505/carwithin-niu-wilsonpansys/releases)
- 支持 Android 8.0+

## 支持车型 / 验证状态

**2025 款 5 寸仪表（车机连手机 WiFi，同一类）：**
- ✅ **FX Pro 2025**（已验证）
- ✅ **NXT Ultra 2025**（已验证）
- ⚠️ NX Pro 2025 及同类：原理相同，需自测

**小牛 U3 Pro 2026（4.3"）**：自动连车机热点，需自测

> ⚠️ 目前仅 **FX Pro / NXT Ultra + 小米手机** 实测通过；其他机型请自行测试，**不保证可用**。车联组件：小米 CarWith / 百度 CarLife+。

## 功能

- CarWith / CarLife → 小牛仪表（TCP 11119，H.264，FIT 到面板尺寸）
- 应用内检查更新：**每次打开自动检查**，下载 + SHA-256 校验 + 安装
- 控制页：触控回传、缩放/平移、横竖屏、全屏、"在手机上输入"
- 小牛账号登录 → 云端获取蓝牙密钥 / 热点密码
- 登录后自动读取账号绑定车辆，只显示 FX Pro / NX Pro / NXT Ultra 对应的车型
- 车型显示优先使用 `sku_name` 型号，`scooter_name` 作为昵称副标题，并显示云端车辆照片
- 云端能力校验：`wifi_navigation` 才允许投屏；蓝牙图片/蓝牙导航车型直接禁用
- 三档画质：15 FPS / 1 Mbps、30 FPS / 4 Mbps、60 FPS / 6 Mbps（含大帧保护）
- 手机 Wi-Fi 断线检测：3 秒主动心跳、8 秒无回应断开重连

## 源码结构

```
android/         Android 工程（Kotlin + Compose，AGPL-3.0）
index.html       GitHub Pages 下载页
update.json      应用内更新清单
icon.png         App 图标
```

## 构建

需要 JDK 17 + Android SDK：

```sh
cd android
echo "sdk.dir=/path/to/Android/sdk" > local.properties
JAVA_HOME=/path/to/jdk17 ./gradlew :app:assembleDebug
```

## 许可 / License

本项目基于 CarWithin（AGPL-3.0）二次开发，整体按 **AGPL-3.0-only** 发布。详见 [LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES](android/THIRD_PARTY_NOTICES.md)。分发/修改需同样开源。

## 致谢 / Credits

- [CarWithin](https://github.com/xmz28/CarWithin)（xmz28）— 投屏引擎与大量车型协议
- [Carwithin_NIU](https://github.com/LuoJuly/Carwithin_NIU)（LuoJuly）— 小牛适配参考
- [CarNine](https://github.com/xiaolu5hao/CarNine)（xiaolu5hao）— CarLife 会话 / 软件解码（Apache-2.0）
- RIDE DASH 主题（wsxlma / 小刘不柒糖，GPL-3.0）— 占位画面风格
- 字体：Smiley Sans（OFL）、Chakra Petch（OFL）
- 其余上游作者见 `android/THIRD_PARTY_NOTICES.md`

再开发：**@wilsonpansys**
