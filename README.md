# Auto Checkin · Trae / WorkBuddy 安卓自动签到

![Platform](https://img.shields.io/badge/platform-Android-3DDC84?logo=android\&logoColor=white)
![Language](https://img.shields.io/badge/Kotlin-100%25-7F52FF?logo=kotlin\&logoColor=white)
![minSdk](https://img.shields.io/badge/minSdk-26-blue)
![targetSdk](https://img.shields.io/badge/targetSdk-35-blue)
![License](https://img.shields.io/badge/license-MIT-green)

一个纯原生 Kotlin 安卓应用，用 WorkManager 每日定时完成 **Trae** 与 **WorkBuddy** 的自动化签到，并通过系统通知播报结果。

应用不常驻后台，每天只短暂唤醒一次发起 HTTP 请求，电量开销可以忽略。

> ⚠️ **免责声明**
> 本项目仅用于个人学习与自用，接口均由社区逆向获得，与 Trae / WorkBuddy 官方无关。
> 请仅对**你自己的账号**使用，不要用于批量、代签、倒卖等用途。
> 使用本项目产生的一切后果（包括但不限于账号被风控、积分被回收）由使用者自行承担。

***

## 目录

- [功能特性](#功能特性)
- [环境要求](#环境要求)
- [快速开始](#快速开始)
- [项目结构](#项目结构)
- [工作原理](#工作原理)
- [Token 生命周期与刷新](#token-生命周期与刷新)
- [常见问题](#常见问题)
- [隐私与安全](#隐私与安全)
- [相关项目](#相关项目)
- [更新日志](#更新日志)

***

## 功能特性

| 功能                 | 说明 |
| ------------------ | --------------------------------------------------------------------------------------------------- |
| **多账号签到**          | 每个平台支持任意数量账号，循环签到；账号间隔 3 秒 + 0~2 秒抖动防风控。单平台账号列表**最多显示 3 张卡片**，超出在列表内滑动查看。⚠️ Trae 有设备级去重：同机多账号每天只有第一个能签成（见常见问题） |
| **账号显示名**          | 账号卡片与通知显示「**昵称 + 脱敏尾号**」（WorkBuddy 手机尾号；Trae 脱敏手机提示或 ID 后 4 位），取不到昵称才回退「账号N」，Token 过期/签到失败时能分辨是哪一个账号 |
| **Trae 每日签到**      | 自动查询签到状态 → 未签则领取（+150/+200 积分）→ 推送通知；遇到服务端限流（9074）按固定节奏重试，最多 3 次后提醒手动签到 |
| **WorkBuddy 每日签到** | 签到结果随通知一并展示；Token 通过官方插件接口自动续期（refreshToken 轮换写回，参考 WorkBuddy-Daily） |
| **积分查询**           | 遍历全部账号：Trae 展示额度用量（已用 / 总额），WorkBuddy 展示今日签到、本期累计天数与积分；结果弹窗可长按复制 |
| **一键提取 Token**     | `run.cmd` 双击完成「装依赖 → 提取 → 剪贴板」；自动解密 WorkBuddy 5.13+ 的 `$wbEncrypted` 凭据，输出脱敏展示字段 |
| **签到天数口径**         | 平台侧没有「连续签到天数」字段：`streak_days` / `checkin_dates` 都是**本期赛季累计**（换期归零）；成长中心 `days` 是连续登录 PC 端的天数，与签到无关，App 不显示「连续 N 天」 |
| **同一账号覆盖更新**       | 多身份键匹配（WorkBuddy `sub/uid/preferred_username`、Trae `data.id`），任意键命中即覆盖更新并保留原编号；启动/导入时自动清理旧版无效凭据、合并历史重复；导入串行化防连点 |
| **Token 自动刷新**     | Trae 失效时自动调用 `ExchangeToken` 并写回对应账号；WorkBuddy 自动续期，终端凭据被拒时通知重新提取 |
| **定时签到（8 点档）**     | 每天东八区 **08:00 起、50 分钟内**随机错峰（不晚于 08:50）；失败后每 10 分钟一轮、最多 3 轮后通知手动处理。**打开 App 不再无条件补签**：仅「当日首次打开 App + 当日自动签到最终失败」自动补签一次；定时任务完全未执行（MISSED）只提示不自动签 |
| **手动触发**           | 手动签到按钮一键遍历全部账号，导入后立即验证是否生效（提交后按钮防连点） |
| **界面与图标**         | 白底 + 低饱和柔和蓝按钮的新版原生界面；日历 + 对勾线条自适应图标 |

***

## 环境要求

| 用途            | 依赖                                                                      |
| ------------- | ----------------------------------------------------------------------- |
| 提取 Token（电脑端） | Python 3.8+、`pycryptodome`（跑 `run.cmd` 自动安装）；解密 WorkBuddy 加密凭据需本机装有 WorkBuddy 客户端 |
| 编译 APK        | JDK 17、Android SDK（`compileSdk 35` / `build-tools 35`）、Gradle Wrapper（已内置） |
| 安装到手机         | Android 8.0（API 26）及以上                                                  |
| Token 来源      | 电脑上已登录的 Trae 桌面端 / WorkBuddy 客户端                                        |

> 编译不强制要求 Android Studio：配置好 JDK 17 与 Android SDK 后，Windows 命令行（cmd / Terminal）即可直接 `gradlew.bat`，**不需要 WSL / Linux**。
> 提取 Token 需要 Trae / WorkBuddy 的客户端数据文件。

***

## 快速开始

### 1. 电脑端提取 Token

**方式 A：一键脚本（推荐）**

直接**双击项目根目录的** **`run.cmd`**，或在该目录打开 cmd 执行：

```cmd
run.cmd
```

脚本会自己按顺序做完四件事：

1. 找 Python（优先用 Windows 官方启动器 `py -3`，找不到再退回 `python`）
2. 检测 `pycryptodome`，缺了就用 pip 自动装上
3. 执行 `extract_tokens.py` 生成 `checkin_auth.json`（上一轮产物先改名成 `checkin_auth.json.bak`，避免提取失败时把旧文件当成新结果）
4. 把 `checkin_auth.json` 的**内容直接塞进剪贴板**，切到手机 App 长按粘贴即可

**方式 B：命令行手动执行**

```cmd
py -m pip install pycryptodome
py extract_tokens.py
```

> `py` 是 Python 官方 Windows 启动器。若提示找不到 `py`，把它换成 `python` 或 `python3`。

**脚本会自动完成：**

- **Trae**：读取 `storage.json`，取出 `accessToken` / `refreshToken` / 设备号
  - 设备号取的是 `icube-dc:` 键后缀的 **16 位纯数字 Aha 设备号**，而**不是** UUID 格式的旧设备号
  - 服务端按注册指纹校验设备号，填 UUID 会被当成陌生设备、触发更严格的限流（签到报 `9074`）
- **WorkBuddy**：读取 `workbuddy-desktop.info`（优先取 `~/.workbuddy/auth` 与旧路径中较新的一份），
  取出 `accessToken` / `refreshToken` 与 `domain`
  - 5.13.x 起凭据在本地存为 `$wbEncrypted` 加密字段（AES-256-GCM），脚本自动通过本机 WorkBuddy 客户端本地密钥解密，同时兼容旧版明文格式
- **脱敏展示/去重元数据**（不输出完整手机号）：
  - WorkBuddy：`wb_uid`、`wb_nickname`、`wb_phone_tail`（仅后 4 位）
  - Trae：`trae_user_id`、`trae_nickname`、`trae_phone_hint`（脱敏提示，如 `138**88`）

产物为 `checkin_auth.json`，结构如下（值均为占位符）：

```json
{
  "trae_access": "<Trae accessToken>",
  "trae_refresh": "<Trae refreshToken>",
  "trae_device": "<16 位纯数字设备号>",
  "trae_machine_id": "<telemetry.machineId，App 暂未使用，先留档>",
  "trae_expired_at": "<accessToken 到期时间>",
  "trae_user_id": "<Trae 16 位用户 ID>",
  "trae_nickname": "<Trae 昵称>",
  "trae_phone_hint": "<脱敏手机提示，如 138**88>",
  "wb_token": "<WorkBuddy accessToken>",
  "wb_refresh": "<WorkBuddy refreshToken>",
  "wb_domain": "<WorkBuddy domain>",
  "wb_uid": "<WorkBuddy 用户 UUID>",
  "wb_nickname": "<WorkBuddy 昵称>",
  "wb_phone_tail": "<手机号后 4 位>"
}
```

> 多出的展示/去重字段为 1.5.0 新增，旧版 App 会忽略未知字段；完整 Token 仍是敏感信息，只保存在本机 `checkin_auth.json`。
> 客户端版本更新后文件位置可能变化，若脚本报「路径不存在」，请自行搜索同名文件。

> **账号切换后一键拿 Token** —— 完整流程只有三步：
>
> 1. 在电脑端把 Trae / WorkBuddy **切换到目标账号并确认已登录**
> 2. **双击** **`run.cmd`**（自动装依赖 → 提取 → 结果进剪贴板）
> 3. 打开 App → 点「＋ 添加账号」→ 长按输入框**粘贴** → 点「确认导入」
>
> 结果：新账号自动追加并编号为「账号N」，同时显示昵称+尾号；如果是**已有账号续期**，重新提取后粘贴会**覆盖更新原账号**、编号保持不变。

### 2. 导入手机（多账号）

打开 App，点「＋ 添加账号」展开导入区，把 `checkin_auth.json` 的**完整内容**粘贴进输入框 → 点「确认导入」。

- 用 `run.cmd` 提取的话，内容已经在剪贴板里了，**长按输入框 → 粘贴**即可，不用手动开文件
- 卡片和通知显示「昵称 + 脱敏尾号」（取不到昵称回退「账号N」），过期时能分辨具体账号
- 同一账号（身份键任意命中）会**覆盖更新**并保留原编号与名称；旧版加密占位凭据/历史重复会在启动或导入时自动清理
- 导入过程中按钮禁用，连续点击不会重复添加
- 每个平台的账号需在电脑上**分别登录**该账号后跑一次提取脚本（桌面端只保存当前登录账号，没有多账号历史记录）
- 账号卡片上会显示最近一次签到结果，不需要的账号可直接删除

导入后可用「签到 Trae / 签到 WorkBuddy」按钮立即验证全部账号。

### 3. 构建（Windows 本机，无需 WSL）

首次使用前配置 JDK 17 / Android SDK 环境变量（以下为示例，按本机实际安装路径调整）：

```bat
set JAVA_HOME=<JDK 17 安装目录>
set ANDROID_HOME=<Android SDK 目录>
```

> 当前开发机已配置好本地 JDK 17 与 Android SDK；首次构建会自动下载 Gradle 8.7 与缺失的 Android SDK Platform 35。

```bat
cd checkin-app

rem 调试包
gradlew.bat assembleDebug
rem 签名 release 包（需自备 keystore，见下）
gradlew.bat assembleRelease
rem 产物：app\build\outputs\apk\debug 或 release
```

在终端里如果是 PowerShell，也可用 `.\gradlew.bat assembleDebug`。

**构建校验：**

```bat
set "AAPT=%ANDROID_HOME%\build-tools\35.0.0\aapt2.exe"
set "APKSIGNER=%ANDROID_HOME%\build-tools\35.0.0\apksigner.bat"
"%AAPT%" dump badging app\build\outputs\apk\release\app-release.apk | findstr "package"
"%APKSIGNER%" verify --print-certs app\build\outputs\apk\release\app-release.apk
```

**自签名 keystore**：仓库不包含任何签名文件，请自行生成一套（首次使用需替换 `keystore.properties` 中的口令）：

```bash
keytool -genkeypair -v \
  -keystore keystore/checkin-release.jks \
  -alias checkin \
  -keyalg RSA -keysize 4096 -validity 10950 \
  -dname "CN=Your Name, O=Your Org, C=CN"
```

`checkin-app/keystore.properties` 格式：

```properties
storeFile=keystore/checkin-release.jks
storePassword=<你的库口令>
keyAlias=checkin
keyPassword=<你的密钥口令>
```

> `build.gradle.kts` 会在 `keystore.properties` 不存在时自动跳过签名配置，所以直接 `assembleDebug` 不需要任何签名文件。

***

## 项目结构

```
Auto_Checkin/
├── run.cmd                      # 电脑端一键脚本：装依赖 → 提取 → 结果复制到剪贴板（纯 ASCII + CRLF）
├── extract_tokens.py            # 电脑端：提取并解密两平台 Token + 脱敏展示字段 → checkin_auth.json
├── checkin_auth.json            # 提取产物（敏感文件，务必勿提交 git）
├── docs/                        # 方案与设计稿（UI 预览、App 图标 SVG、更新方案）
└── checkin-app/                 # 安卓工程
    ├── settings.gradle.kts      # 仓库配置（含阿里云镜像）
    ├── build.gradle.kts
    ├── gradle.properties
    ├── keystore.properties      # 签名配置（敏感文件，务必勿提交 git）
    ├── keystore/                # 签名密钥库（敏感文件，务必勿提交 git）
    │   └── checkin-release.jks
    └── app/
        ├── build.gradle.kts     # 依赖与构建配置
        ├── proguard-rules.pro   # release 混淆与压缩保留规则
        └── src/
            ├── main/
            │   ├── AndroidManifest.xml
            │   ├── res/
            │   │   ├── drawable/ic_launcher_foreground.xml  # 日历+对勾线条图标前景
            │   │   ├── mipmap-anydpi-v26/ic_launcher*.xml   # 自适应图标
            │   │   └── values/colors.xml
            │   └── java/com/example/checkin/
            │       ├── MainActivity.kt          # UI：概览 / 账号列表 / 导入 / 手动签到 / 查询积分
            │       ├── ui/UiKit.kt              # 视觉规范：颜色 / 圆角 / 按钮样式
            │       ├── data/
            │       │   ├── TokenStore.kt        # 多账号凭据存储 + 多身份键去重 + 清理迁移
            │       │   ├── AccountIdentity.kt   # 身份键匹配 / 展示名（昵称+尾号）纯逻辑
            │       │   ├── RunStateStore.kt     # 每日自动签到状态 / 首次打开 / 补签标记
            │       │   └── Jwt.kt               # 读 JWT payload，取稳定标识与展示信息
            │       ├── network/ApiClient.kt     # OkHttp 封装（保留 HTTP 状态码）
            │       ├── notify/Notifier.kt       # 系统通知（含 Android 13+ 权限处理）
            │       └── worker/
            │           ├── DailySchedule.kt     # 每日排程：8 点档窗口、重试链、补签任务入队
            │           ├── OpenCatchup.kt       # 首次打开补签决策与入队准备
            │           ├── OpenCatchupPolicy.kt # 补签判定与每日状态纯逻辑
            │           ├── CheckinOutcome.kt    # 单账号结果归类：OK / 可重试 / 终止
            │           ├── Attempt.kt           # 单账号一次签到结果（两个 Worker 共用）
            │           ├── WbCheckinGate.kt     # WorkBuddy 签到互斥闸门
            │           ├── CnTime.kt            # 活动时区（东八区）下的「今天」
            │           ├── WbFields.kt          # WorkBuddy 服务端字段安全读取
            │           ├── TraeApi.kt           # Trae 签到 / 积分 / Token 刷新 API
            │           ├── TraeWorker.kt        # Trae 定时任务
            │           ├── WorkBuddyWorker.kt   # WorkBuddy 定时任务
            │           └── WorkBuddyApi.kt      # WorkBuddy 接口层：RT 续期 / 鉴权判定
            └── test/java/com/example/checkin/   # 纯逻辑 JVM 单测（身份匹配 / 补签策略）
```

主要依赖：`androidx.work`（任务调度）、`OkHttp`（网络）、`DataStore`（凭据/状态存储），无第三方 UI 框架。
所有 UI 都是 Kotlin 代码直接构建的，没有 `res/layout` 布局文件。

***

## 工作原理

`MainActivity.onCreate` 调用 `DailySchedule.ensureScheduled`，为两个平台各排一条**一次性任务自链**（不是 `PeriodicWorkRequest`），**只负责排程，不再触发补签**：

- 执行窗口：**东八区 08:00 起、50 分钟内**（即 08:00–08:50，由 `JITTER_MINUTES` 决定），在窗口内随机取一个落点，避免整点抢高峰
- 约束：网络已连接 + 电量不低
- 每次跑完再把下一天排上（唯一任务名带目标日期，重复排程天然幂等）；执行器是 WorkManager，不需要常驻服务

**失败重试与当日状态**

1. 服务端限流（`9074`）等可重试失败 → 10 分钟后自动重试一轮，**最多 3 次**（约 20 分钟内跑完）即收手
2. Worker 把当日自动签到结果写入 `RunStateStore`：`SUCCESS / RETRYING / FAILED`；只由定时/重试链写入，手动签到与首次打开补签不会覆盖它
3. 失败通知只在「不再重试」的那一轮发出，成功（含「今日已签到」）一律通知，用来确认定时任务真的跑了

**打开 App 的补签规则（1.5.0 起）**

| 场景 | 行为 |
| --- | --- |
| 当日**首次**打开 App，且该平台当日自动签到**最终失败** | 自动补签 **1 次**（单轮执行，不接入 10 分钟重试链） |
| 当日首次打开，但自动签到成功 / 仍在重试 / 尚未到窗口 | 不签到，只展示状态 |
| 当日首次打开，但定时任务**完全没跑**（被 ROM 清理等，`MISSED`） | 不自动签到；页面显示「今日未执行」，由用户点手动签到 |
| 当日**非首次**打开 App | 永不自动签到 |
| 点击「Trae 签到 / WorkBuddy 签到」按钮 | 始终允许手动执行 |

- 「首次打开」按东八区自然日持久化记录；同一天切后台再回来不重复计数
- 两个平台独立判定：只有失败的那个平台触发补签；补签任务使用独立唯一名，确保一天最多一次

**多账号流程**：Worker 读取对应平台的全部账号逐个签到，账号之间间隔 3 秒 + 0~2 秒抖动。每个账号结果（含失效、异常）会写回账号卡片，通知标题带「昵称 + 尾号」。Trae 的 Token 刷新写回对应账号；WorkBuddy 每次续期轮换 refreshToken，「手动签到」与定时链通过 `WbCheckinGate` 互斥串行。

其余细节：

- **通知权限**：Android 13+ 启动时运行时申请；未授权时签到照常执行，可进 App 用「查询积分」查看结果
- **凭据存储**：多账号列表（JSON）存在应用私有 DataStore；旧版单账号数据首次启动自动迁移
- **身份去重**：`TokenStore` 进程内互斥 + 多身份键匹配；旧版无效加密占位记录与历史重复自动清理/合并

***

## Token 生命周期与刷新

以下数值来自对本机桌面客户端凭据的实测，官方未公开文档承诺，平台更新可能调整：

| 平台        | accessToken | refreshToken    | 刷新方式                                                                                                                            |
| --------- | ----------- | --------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| Trae      | 约 14 天      | 约 180 天（约 6 个月） | App 内自动调用 `ExchangeToken`；实测该接口**幂等**——重复调用返回同一个 Token，传入的 refreshToken **不轮换**，只顺延 `RefreshExpireAt`                           |
| WorkBuddy | 约 60 天      | 约 70 天          | App 内自动调用官方插件接口续期（参考 [WorkBuddy-Daily](https://github.com/L0NE-6/WorkBuddy-Daily)）；**每次续期 refreshToken 会轮换并自动写回**，RT 也失效时才需重新提取 |

> Trae 的 refreshToken 只要仍在有效期内，App 就能自动续期 accessToken，正常情况下无需人工干预；
> WorkBuddy 同样支持自动续期——accessToken 距过期不足 7 天时先主动刷新，鉴权失败也会自动刷新后重试。
> 仅当 refreshToken 也被服务端拒绝（提示「自动刷新被拒」）时，才需重新运行提取脚本。

***

## 常见问题

**Q：多账号的 Token 怎么获取？**
桌面端只保存当前登录账号，所以需要在电脑上**轮流登录**每个账号，每切换一次就双击一次 `run.cmd`，把产出的 JSON 依次粘贴进 App（`run.cmd` 会自动把内容放进剪贴板，直接长按粘贴）。同一个账号 Token 过期后重新提取，再次粘贴会覆盖更新原账号，不会重复。

**Q：双击** **`run.cmd`** **提示「Python not found」？**
说明 Python 没装或没加进 PATH。装 Python 3.8+ 时勾上「Add python.exe to PATH」，或者改用命令行手动跑 `py -m pip install pycryptodome` + `py extract_tokens.py`。

**Q：`run.cmd`** **跑完没生成** **`checkin_auth.json`？**
说明没读到凭据。确认 Trae / WorkBuddy 桌面端已经登录了目标账号，再重跑一次；上一轮的产物会保留在 `checkin_auth.json.bak`，不会被覆盖丢失。

**Q：通知里没看到结果？**
先检查应用通知权限（Android 13+ 需手动授权），再进 App 用「查询积分」确认签到状态——签到本身不受通知权限影响。
（通知标题现在带「平台·昵称 + 脱敏尾号」，例如 `WorkBuddy 签到失败 · 示例昵称（尾号1234）`，可以直接定位账号。）

**Q：打开 App 会自动签到吗？**
不会。1.5.0 起打开 App 只负责排程下一次定时任务，不再无条件补签：
- 只有**当日首次打开 App** + 该平台当日自动签到**最终失败**（定时链 3 轮都失败）时，才自动补签 **1 次**；
- 定时任务**完全没跑**（如被 ROM 清理，页面显示「今日未执行」）→ 不自动签，请点「签到」按钮手动执行；
- 当日已经打开过 App、之后再次打开 → 永不自动签到；手动按钮随时可用。

**Q：定时签到总不跑 / 后台被杀？**App 没有常驻后台服务，靠 WorkManager 定时唤醒；但国产 ROM 的省电策略可能把定时任务连根清掉（尤其息屏数小时后），WorkManager 的「最终执行」保证在这类强杀面前会失效。建议手动给本 App 放行：

- **自启动**：系统设置 → 应用管理 → Auto Checkin → 允许「自启动」
- **电池策略**：改为「无限制 / 不优化」，不要放进深度休眠或省电严格档
- **后台运行**：允许「后台活动 / 后台弹出界面」；多任务界面里下拉锁定卡片更稳
- **通知权限**：Android 13+ 单独一项运行时授权，见上一条
- **兜底机制**：定时任务最终失败且当日首次打开 App 时自动补签一次；若定时任务被清掉完全没跑（页面提示「今日未执行」），不自动签，请手动点签到按钮。

**Q：提示「请重新提取 Token」？**
说明 Trae 的 refreshToken 刷新被服务端拒绝了。在电脑上重新跑一次 `run.cmd`，把新产出的 `checkin_auth.json` 粘贴回 App 即可。

**Q：WorkBuddy 凭据以前能导入，现在提示 Token 无效？**
WorkBuddy 5.13.x 起把本地 `workbuddy-desktop.info` 里的 accessToken / refreshToken 改成加密字段（`$wbEncrypted` 信封），旧版提取脚本会把整个加密对象写进 `wb_token`，App 拿它当 Bearer 请求就会鉴权失败。用新版 `run.cmd` 重新提取即可，脚本会自动通过本机 WorkBuddy 客户端密钥解密并输出明文 Token。

**Q：Trae 提示「当前参与用户太多，请稍后重试」？**
这是 Trae 服务端**限流**（错误码 `9074`）。**首要看** **`x-device-id`** 是否正确

- **`9074`** **与设备号取值强相关**：只有客户端**注册过的**那个 16 位 Aha 号
  （`storage.json` 里 `iCubeAuthInfo://icube-dc:` 的后缀）才会被正常处理，**伪造号一律 9074**
  （UUID、乱造的 16 位、拼接串都试过，全部 9074）。所以「换个设备号重签」是**没用的**，
  频繁换号本身还是风控高危信号。
- App 的处理：每轮只发 1 次签到请求，失败后每 **10 分钟**自动重试一轮、**最多 3 次**
  （约 20 分钟内跑完）即收手，并推一条通知提醒你**手动到客户端签到**。

**Q：Trae 多个账号能同时签到吗？**
Trae **同一台设备每天只有第一个账号能签成**，这是平台的设备级去重（返回 `9095`
「当前设备今日已经签到，请明日再来哦～」，此时该账号自己的 `checked_in` 仍是 `false`，
即**账号没签、是设备的名额被占了**）。

- **每个账号要配「它自己那台机器」的设备号**，把 A 机的设备号配给 B 机提取的账号，就会撞上设备级去重
- 同一台机器提取的多个账号，每天只有第一个能签成
- 多账号要都签上，现实解法是**一个账号配一台设备**

**Q：重新粘贴同一个账号，为什么编号没变/还是多了一个账号？**
1.5.0 起编号不变说明识别成功、走的正是「覆盖更新」。识别依据从单一 Token 摘要升级为**多身份键**：
WorkBuddy 同时比对 `sub`、`account.uid`、`preferred_username`，Trae 比对 `data.id`，任意一个键相同即同一账号；
Token 轮换后依然认得出来，**编号保持不变、不会新增**。同时：
- 旧版把 `$wbEncrypted` 加密对象当 Token 导入的无效占位记录，会在启动/导入时自动清理；
- 历史遗留的重复条目会按身份键自动合并；
- 导入流程加了互斥锁与按钮禁用，连续点两次不会并发写入重复账号。
注意：Trae 与 WorkBuddy 分别计数，粘贴一份同时含两平台字段的 JSON 会各更新/新增一个账号。

**Q：账号卡片上的昵称/尾号是哪来的？会不会泄露隐私？**
展示名优先取提取脚本输出的脱敏字段：WorkBuddy 为昵称 + 手机号后 4 位（`wb_nickname` / `wb_phone_tail`），
Trae 为昵称 + 脱敏手机提示（如 `138**88`）或用户 ID 后 4 位；取不到昵称时回退「账号N」。
提取脚本**只输出尾号/脱敏提示，不输出完整手机号**；这些展示字段只保存在本机 App 私有存储里，用于卡片与通知区分账号。

**Q：App 里为什么没有「连续签到天数」？**
因为 WorkBuddy 平台侧没这个字段：`checkin-activity-status` 的 `streak_days` / `checkin_dates`
都是**本期赛季累计**（赛季起止见响应里的 `start_time` / `end_time`，换期一起归零），
它统计的是「本赛季一共签了几天」。

- 成长中心（`www.workbuddy.cn/profile/growth-center`）页面上那个「连续 N 天」是**连续登录天数**
  ——数的是每天有没有登录 WorkBuddy PC 端，**跟签到毫无关系**。

**Q：WorkBuddy 签到失败了？**
WorkBuddy 的 accessToken 约 60 天过期，但 App 会**自动续期**（accessToken 临近过期先刷，鉴权失败也会刷完重试），
无需人工干预；只有 refreshToken 也被服务端拒绝（约 70 天或刷新链断裂）时才重新跑 `run.cmd`。
注意：把同一账号导入多台设备会互相顶掉 refreshToken 轮换链，请只在一处使用。
反过来也一样：**重新粘贴桌面端提取的旧快照，会把 App 里已轮换到最新节点的 RT 覆盖回旧值**——
如果 App 的续期一直正常，就没必要重新导入；确需重导（比如换机 / 刷新被拒）时，先在桌面端登录并保持在线片刻再提取，
让桌面端自己把凭据刷新到最新节点。

**Q：签到时间准确吗？**
每天在**东八区 08:00 起、50 分钟内**（即 08:00-08:50）执行，具体时刻是当天随机取的（错峰），不保证整点。
WorkManager 的任务是「尽量」而非「精确」执行，会受系统省电策略影响。
如果这个时段没跑成：

- 任务还挂在队列里（没网、低电量）→ 条件恢复后会自动补跑；
- 任务 3 轮重试后仍然失败 → 若这是**当日首次打开 App**，会自动补签 1 次，否则由通知提示手动签到；
- 当天**完全没有任务记录**（比如被 ROM 清掉，页面显示「今日未执行」）→ 不自动签到，请手动点按钮。

**Q：怎么把签到时间改到别的时段？**
改 `DailySchedule.kt`：
`WINDOW_START_HOUR`（窗口起点小时，默认 8）、`JITTER_MINUTES`（窗口内随机错峰幅度，默认 50 分钟）、
`RETRY_DELAY_MINUTES`（失败后的重试间隔，默认 10 分钟）、`MAX_RUN_ATTEMPTS`（最多尝试次数，默认 3），
时区固定东八区。

**Q：接口突然开始报错？**
两平台接口均来自社区，客户端 / 服务端更新后可能失效，需要跟进社区实现更新。

***

## 隐私与安全

**以下文件等同账号密码，绝对不能提交到公开仓库：**

- `checkin_auth.json`（含两平台的 accessToken / refreshToken）
- `checkin-app/keystore.properties`（含签名口令）
- `checkin-app/keystore/*.jks`（签名私钥）

仓库根目录已附带 `.gitignore`，覆盖上述敏感文件以及构建产物：

**推送前自检**（确认没有敏感文件被跟踪）：

```bash
git ls-files | grep -Ei "checkin_auth|keystore|\.jks|\.apk"
# 无输出 = 干净
```

已经误提交过？**仅加 .gitignore 是没用的**——历史提交里仍然能翻到。必须重写历史
（`git filter-repo`）或删除仓库重建，并且**立即去平台重新提取 / 作废旧 Token**。

App 自身的隐私行为：Token 只保存在应用私有存储中，仅用于向 Trae / WorkBuddy 官方域名发起签到请求，不上传到任何第三方服务器。
提取与展示仅使用脱敏字段（手机号尾号 / 脱敏提示，如 `138**88`），不输出、不存储完整手机号；代码、文档与测试样例均使用虚构占位数据。

***

## 相关项目

本项目参考了以下社区项目，感谢作者们的付出：

- [Trae-AutoCheckin](https://github.com/L0NE-6/Trae-AutoCheckin)
- [WorkBuddy-Daily](https://github.com/L0NE-6/WorkBuddy-Daily)
- [trae-check](https://github.com/inlayin/trae-check)
- [traework2api](https://github.com/Sliverkiss/traework2api)
- [trae-mate](https://github.com/luckymiaow/trae-mate)
- [workbuddy-switch](https://github.com/changexbc/workbuddy-switch)

***

## 许可证

本项目基于 [MIT License](LICENSE) 开源。

***

## 更新日志

详见 [CHANGELOG.md](CHANGELOG.md)。
