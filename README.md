# bms_hud_app — BMS HUD 手机端（Phase 4 极简版）

配套 `bms_hud` ESP32-S3 项目的极简 Android 端：**通知监听 + GPS 车速 → BLE NUS 推送**。
零第三方依赖（纯 Android SDK），全中文注释，面向"先跑通、后校准"。

## 文件树

```
bms_hud_app/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/bmshud/app/
        │   ├── HudProtocol.kt              # 指令组装(#v/#n/#d/#t/#c) + #b 回传解析
        │   ├── NavNotificationParser.kt    # 高德/百度通知文本 → 转向/距离/路名(启发式)
        │   ├── NusBleClient.kt             # 扫 ESP-HUD → NUS 连接 → 订阅TX → 写RX + 自动重连
        │   ├── GpsSpeedSource.kt           # LocationManager GPS 速度(m/s×3.6)
        │   ├── NotificationListenerImpl.kt # 通知监听,喂解析器,缓存 latestNav
        │   ├── HudService.kt               # 前台服务:1s节拍 + 节流发送
        │   └── MainActivity.kt             # 状态 + 授权跳转 + 服务开关
        └── res/ (values/strings.xml, layout/activity_main.xml)
```

## 构建（二选一）

### 方式 A：GitHub Actions 云编译（推荐，零安装）
本机不需要 Android Studio / SDK，只要有 VS Code + Git：
1. 在 GitHub 新建空仓库（如 `bms_hud_app`），把本目录推上去：
   ```
   cd bms_hud_app
   git init && git add -A && git commit -m "init"
   git remote add origin https://github.com/<你的用户名>/bms_hud_app.git
   git push -u origin main
   ```
2. 推送后 GitHub 自动触发 **Actions → Build APK**（`.github/workflows/build-apk.yml`），
   约 3~5 分钟出包，在 run 页面底部 **Artifacts** 下载 `bms_hud_app-debug.apk`，传手机安装。
3. 打 tag（如 `git tag v0.3 && git push --tags`）会把 APK 挂到 Release 页。

以后每次改代码 → push → 等几分钟 → 下载新 APK，全程 VS Code。

### 方式 B：本机 Android Studio
直接用 Android Studio 打开本目录，Run 即可（需要 SDK 34）。

## 权限开通步骤（装好后一次性）

| 权限 | 入口 |
|---|---|
| 通知使用权（通知监听，**必需**） | App 内「1. 打开通知使用权设置」按钮 → 系统页勾选 **BMS HUD**（路径：设置 → 通知 → 通知使用权/特殊应用访问） |
| 附近设备（BLUETOOTH_CONNECT/SCAN，API 31+） | 启动服务时系统弹窗允许 |
| 精确定位（GPS 车速 + 旧版扫描） | 启动服务时系统弹窗允许"精确位置"，且系统快捷开关里开启**定位服务** |
| 通知（前台服务通知，API 33+） | 系统弹窗允许 |

## 高德通知校准 TODO（Phase 4 实测步骤）

解析器当前是**启发式假设**，真机校准清单（改 `NavNotificationParser.kt`）：

1. `adb shell dumpsys notification --noredact | grep -A5 autonavi`（或百度 `baidu.BaiduMap`）抓真实通知的 title/text/extras；
2. 校准 `TURN_KEYWORDS` 优先级表（掉头文案是"向左后方行驶"还是"掉头"？直行是"直行"还是"沿当前道路继续"？）；
3. 校准 `DIST_RE`（"300米后"词序、"1.2公里"小数、全角字符）；
4. 校准 `ROAD_RE` 路名捕获（高德"沿XX(向XX方向)行驶"）；
5. 确认通知是常驻更新还是每次转向新发一条（影响 `onNotificationRemoved` 清空逻辑）；
6. 确认 extras 里 `EXTRA_BIG_TEXT`/进度字段是否比 title+text 更稳。

## 与板子联调（nRF Connect 对拍方法）

先用 nRF Connect 排除板子侧问题，再上 App：

1. **板子收**：nRF Connect 连 ESP-HUD → 找 NUS 服务 → 写特征 `6e400002`（选 *Text* 格式）发 `#v,42.5\n`、`#n,L\n`、`#d,350\n`、`#t,12.3\n`、`#c,1435\n` → HUD 页应显示 42.5 / 左转箭头 / 350m / 12.3km / 14:35（= Phase 3 验收 2）。
2. **板子发**：订阅通知特征 `6e400003` → 每 2s 收到 `#b,85,13.26,+2.50`（= Phase 3 验收 3）。
3. **App 对拍**：App 启动推送服务后，串口应打印 `[HUD] cmd v/n/c/d/t`；同一时刻用 nRF Connect 订阅 TX 对照 `#b` 行是否与 App 界面"电池"栏一致。
4. **节流核对**：手机静止时串口不应刷屏 `cmd v`（>1 km/h 才发）；时钟只在整分钟出现一条 `cmd c`。

## 变更记录

### v0.3（2027-01-01）电池选择 + 云编译
- **电池选择**（用户需求：路上很多保护板，不能乱连）：新增 `BmsScanner`，扫描周围所有 BMS 广播并按品牌（JBD/JK/Daly/ANT）分类、按信号排序；MainActivity 加列表，点一项即通过 NUS 发 `#m,<mac>` 给板子，板子存 NVS 后**只连这块**。新增"解除绑定"（发 `#m,0`）。
- 板子侧协议对应：`bms_hud` commit `43455d4`（绑定优先级高于品牌过滤，`#m` 指令解析主机测试 13 项全过）。
- **GitHub Actions 云编译**：`.github/workflows/build-apk.yml`，push 即出 debug APK，无需本机 SDK。
- 权限：`BLUETOOTH_SCAN` 补进运行时请求（Android 12+ 扫描必需）。


### v0.2（2027-01-01）与屏幕一屏全览版对齐
- 屏幕只显示 时间/车速/电量/导航 四项 → **不再发行程 `#t`**（HudProtocol.toTripLine 保留未删，屏幕不显示）。
- **BLE 发送队列**（NusBleClient）：Android BLE 同一时刻只能挂一个 write，之前 1s 内连发 `#v/#n/#d` 会静默丢包；现在全部入队，`onCharacteristicWrite` 回调后再发下一条，队列上限 16。
- **车速节流改进**（HudService）：变化阈值 1 km/h → 0.5 km/h，且至少每 3s 强制刷新（防小幅波动卡旧值）。
- **GPS 停更保护**：5s 没拿到 GPS 速度自动判停车发 0（隧道/室内不卡在 25km/h）。与板子侧"车速 5s 过期归零"双保险。
- **导航退出清屏**：导航通知消失时主动发 `#n,N` 清掉箭头（不等板子 30s 超时）。

## 已知未决点

- 通知文案启发式未实测（上文 TODO）；
- 通知监听授权后部分 ROM 要求重启 App 才回调 `onListenerConnected`；
- `onNotificationRemoved` 按包名清状态，若导航与聊天通知同包名可能误清（低概率）；
- 未做 MTU 扩展：单行指令 ≤20 字节（与板子约定一致，最长指令 `#c,1435` 7 字节，安全）；
- 本机无 Android SDK，v0.2 改动未经编译验证，首次在 Android Studio 构建时留意 Kotlin 版本（NusBleClient 用 kotlin.collections.ArrayDeque，Kotlin ≥1.4 自带）。
