# 机车投屏 · Moto Screen

把手机上的 CarLife 画面投送到 **CFMOTO CF450 系列摩托车 MotoPlay 仪表** 的 Android 应用。

当前正式版：**1.0.30**

- 包名：`com.jiche.carwith.screen`
- 作者：super-band
- 项目：https://github.com/super-band/MotoScreen
- 安装包：GitHub Actions 最近一次 `main` 构建产物的 `moto-mi-debug-apk` / `moto-mi-release-apk`

> 本项目与 CFMOTO、小米、百度、OPPO、荣耀等厂商无隶属或官方合作关系。
> 协议实现参考了 OpenCfMoto、CarPToCarL、CarVeX、CarWithin 等开源项目。

## 界面预览

<p align="center">
  <img src="docs/images/home.jpg" width="43%" alt="机车投屏首页：连接状态、直通模式和投送按钮">
  <img src="docs/images/simulation-output.png" width="53%" alt="模拟输出：导航画面预览">
</p>

左：首页连接状态与直通模式开关。右：模拟输出中的导航画面。

## 功能

- 将手机 CarLife 画面和声音投送到 CF450 系列 MotoPlay 仪表
- 仪表触控回传手机
- 扫码或手动填写 Wi-Fi 配对
- 音乐、导航双音量独立调节
- 本地 CarLife 模式：不连接仪表，直接把手机作为 CarLife 显示端
- 模拟输出：在手机上预览实际发送给仪表的布局，固定走转码链路
- 手把按键：上/下移动焦点，SET 单击确认、双击返回（当前仪表固件只发短按）
- 全屏虚拟键：底部提供上/下/SET 三个键，便于不接手把时测试
- 诊断日志导出：生成可分享的 ZIP 诊断包
- 不依赖 Root、Shizuku、无障碍、悬浮窗或 Xposed

## 发送端支持

| 发送端 | 说明 |
|---|---|
| 小米 CarWith | 主力支持，优先自动探测和拉起 |
| 百度 CarLife+ | 兼容支持 |
| OPPO / 一加 / realme Car+ | 兼容支持 |
| vivo / iQOO 智能车载 | 兼容支持 |
| 荣耀车联 | 兼容支持 |

应用本身不内置车联服务，实际可用性取决于手机厂商、系统版本和已安装的车联应用。

## 画面模式

### 直通模式（默认）

开启后，应用把 CarWith 当前实际输出的 H.264 码流原样转发给仪表，不做缩放和重编码。

- 分辨率不写死，跟随 CarWith 当前 SPS 实际尺寸
- CarWith 改成 1280×768、1920×1080 或其他尺寸时，直通自动使用新尺寸
- 仪表如果能在内部缩放，会按自己的屏幕显示
- 默认开启

### 转码模式

关闭直通开关后，应用会把 CarWith 画面缩放到仪表画布，再编码发送。

- 适合仪表无法直接接收当前 CarWith 分辨率的情况
- 模拟输出固定使用转码模式

### 5 秒看门狗

仪表请求画面后，如果 5 秒内没有开始拉取视频帧，应用会自动：

1. 关闭直通
2. 创建编码器
3. 请求关键帧
4. 回退到转码

如果仪表仍在拉帧但肉眼看到黑屏、花屏或变形，协议层无法自动判断。此时：

1. 关闭首页「直通模式」开关
2. 停止投送
3. 重新连接

## 手把按键

首页「连接」上方有「启用车把按键捕获」开关，默认关闭，需要时手动打开。启用后应用会自动建立车机 A2DP 链路来接收获手把 AVRCP；App 自身的媒体和导航声音仍然固定在手机扬声器，不跟随 A2DP。

| 操作 | 行为 |
|---|---|
| 上/下 短按 | 方向上/下 |
| SET 短按 | 确认 |
| SET 双击 | 返回 |

手把按键固定走四方向键：上/下发 `MOVE_UP/MOVE_DOWN`。当前 CarWith 实测不接受 `SEEK_SUB/SEEK_ADD` 作为焦点移动，因此不提供旋钮顺序模式。

当前 CFMOTO 仪表固件只发送“按下即抬起”，不会发送长按；因此不提供长按连续移动或长按返回。SET 双击有约 200ms 判定窗口，单击确认会相应延迟。全屏虚拟 SET 也采用单击确认、双击返回。

全屏控制页底部提供「上 / 下 / SET」三个虚拟键，走同一套 CarLife 硬键命令；上/下跟随「方向 / 顺序」模式，SET 单击确认、双击返回。可先点屏幕验证再上车测试。虚拟键可在设置 →「连接与画面」→「全屏显示虚拟按键」中关闭。

手把按键走蓝牙 AVRCP，不走 Wi-Fi/PXC；应用会尝试建立 A2DP 媒体链路，但按键本身依赖 HFP/AVRCP。若日志显示 `A2DP=DISCONNECTED`，先检查系统蓝牙里车机的 HFP/AVRCP 是否已连接；需要车机媒体音频时再处理 A2DP。

设置 →「连接与画面」→「音频蓝牙设备」可以选择固定的 A2DP 设备；未选择时仍按 CFMOTO 名称自动识别。选择后应用只重连该地址，避免误连无钥匙启动等蓝牙设备。

## 环境要求

- Android 10 及以上（minSdk 29）
- 小米 / Redmi 机型建议 HyperOS，安装小米 CarWith
- CFMOTO CF450 系列仪表，打开 MotoPlay 页面
- 权限：附近 Wi-Fi、通知、相机（扫码）、蓝牙、定位（Android 12+）

HyperOS 建议把本应用的省电策略设为「无限制」，并允许自启动，否则息屏后可能被系统中断。

## 安装

从 GitHub Releases 的 [`latest`](https://github.com/super-band/MotoScreen/releases/latest) 下载：

- `MotoScreen-<版本>-release.apk`：正式签名包，可直接覆盖安装
- `MotoScreen-<版本>-debug.apk`：调试包，仅用于开发
- `MotoScreen-<版本>-release-unsigned.apk`：未签名包，需要自行签名

每次 `main` 构建成功都会更新同一个 `latest` Release，不创建版本 tag，也不会堆积历史 Release。

应用内「关于 → 检查更新」读取同一个 `latest` Release，并从 APK 文件名提取版本号；内置下载会并行测速 `gh-proxy.com`、`gh-proxy.org`、`ghfast.top`、`ghproxy.net`，自动选择当前网络下最快的线路，再交给系统下载器。

## 使用

1. 在仪表打开 MotoPlay，停留在手机互联页面
2. 手机连接仪表 Wi-Fi，或通过应用扫码 / 手动填写热点
3. 打开机车投屏，点击连接

「打开应用后自动连接已保存车辆」默认关闭，需要时在首页手动开启。
4. 应用会尝试拉起 CarWith
5. 在 CarWith 中进入「CarLife → 无线连接」
6. 仪表出现画面后即可使用

### CarWith 自动拉起的限制

CarWith 的无线连接页在部分版本中是 `private` Activity，外部应用直接启动会被 MIUI 拒绝。应用会：

- 优先尝试能启动 CarLife 引擎的入口
- 失败时尝试打开 CarWith 导出的连接/设置页
- 仍然失败时提示手动进入「CarLife → 无线连接」

因此部分机型仍需要手动点一次无线连接页，这不是应用崩溃。

## 构建

要求：

- JDK 17
- Android SDK Platform 36
- Android Build Tools 35.0.0

```bash
git clone https://github.com/super-band/MotoScreen.git
cd MotoScreen
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Release 签名通过仓库 Secrets 配置：

- `MOTO_RELEASE_KEYSTORE_BASE64`
- `MOTO_RELEASE_STORE_PASSWORD`
- `MOTO_RELEASE_KEY_ALIAS`
- `MOTO_RELEASE_KEY_PASSWORD`

未配置时 CI 会产出未签名 release 和可安装的 debug 包。

## CI

`.github/workflows/build.yml` 的行为：

- push 到 `main`：lint、单测、构建 debug/release
- 构建成功后更新同一个 `latest` Release，APK 从 Releases 下载
- 不再按 `v*` tag 构建或发版，也不会为每个版本创建新 Release
- 可选配置 `WECOM_WEBHOOK`，`main` 构建成功/失败会直接发送企业微信通知（通知内附 `releases/latest` 链接）

## 已知限制

- CarWith 无线连接页可能无法被外部应用直接打开，需要手动点击
- 直通是否可用取决于仪表解码器和缩放能力；不同固件可能不同
- 仪表固件升级可能改变 PXC 协议，导致投送失效
- 模拟输出固定走转码，不能用来验证直通画面
- 触控转发在部分 CarLife 版本上可能不生效

## 目录

```text
app/src/main/java/com/jiche/carwith/screen/
  MiniActivity.kt              主界面与关于页
  CarPlusBridgeService.kt      前台服务与投送生命周期
  MiniVideoPipeline.kt         解码、直通/转码、编码
  MotoLink.kt                  PXC 仪表协议与帧发送
  carplus/                     CarLife 接收与协议
  sender/                      各手机车联发送端适配
```

## 上游项目与许可

本项目基于以下上游项目的研究与代码，完整版权与许可文本见 [NOTICE](NOTICE)。

| 项目 | 用途 | 许可 |
|---|---|---|
| [QITOU](https://github.com/yuppiesnotzhuhao/QITOU) | 基础项目与车机投送框架 | AGPL-3.0 |
| OpenCfMoto | Android Auto 接收、车机 Wi-Fi、重连与手柄按键 | AGPL-3.0-or-later |
| [headunit-revived](https://github.com/andreknieriem/headunit-revived) | Android Auto 接收器部分实现 | AGPL-3.0 |
| [CarPToCarL](https://github.com/boysye/CarPToCarL) | CarLife 3.0 车机端协议与接收器 | MIT |
| [CarVeX](https://github.com/iamr0s/carvex-android) | OPPO Car+ CarLife AIDL / Surface 宿主 | GPL-3.0-or-later |
| [MoreLife](https://github.com/Lw-erpang/MoreLife) | 更新检查、APK 下载流程与 H.264 NAL 工具 | MIT |
| [CarWithin](https://github.com/xmz28/CarWithin) | 产品设计与协议研究启发 | 仅致谢，具体以仓库声明为准 |

### 第三方依赖

- AndroidX / Material Components：Apache-2.0
- Google ML Kit Barcode Scanning：Google APIs Terms of Service
- 其他依赖与完整声明见 [NOTICE](NOTICE)

### 版权与分发

本项目以 **AGPL-3.0-only** 开源。分发本软件或其衍生版本时，必须保留版权与许可声明，并按 AGPL 要求提供 Corresponding Source。

## License

[AGPL-3.0](LICENSE)

## 免责声明

本项目是个人开源项目，与 CFMOTO、小米、百度、OPPO、荣耀、Google 等厂商无隶属、授权、赞助或官方合作关系。

本项目仅用于个人设备互联、协议研究与互操作性测试，不构成任何官方支持或质量保证。车机固件、手机系统、CarWith、CarLife 或其他第三方应用的升级都可能导致功能失效、画面异常、触控偏移、音频异常或连接中断。

使用本项目即表示你理解并自行承担相关风险，包括但不限于设备损坏、数据丢失、车辆功能异常和交通违法风险。请在安全环境下测试，驾驶过程中不要操作手机或仪表；如出现画面、触控或音频异常，请立即在安全位置停车处理。

本项目按现状提供，不提供任何明示或暗示担保。因使用或无法使用本项目造成的任何直接或间接损失，作者及贡献者不承担责任。请在遵守当地法律法规和车辆厂商要求的前提下使用。
