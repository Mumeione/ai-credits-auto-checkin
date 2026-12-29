# 单账号浏览器独立授权、失效隔离与 12153 / X-Device-Token 兼容升级方案

> 状态：**Q1~Q7 与 §0 规则全部确认；M1~M4 代码、单测与 Release 打包已完成（已本地提交，未 push）；待真机人工扫码验收与 48h 独立会话观察**
> 版本目标：`1.6.0`（`versionCode` 9 → 10）
> 适用基线：App `1.5.1`、`extract_tokens.py`（当前仅提取桌面端「当前登录态」）

---

## 0. 大白话速览（只看这一节就能审完，后面是技术细节不用看）

**已经拍板的 7 项**：① WB 和 Trae 都做独立浏览器授权，顺带修好 Trae 旧刷新接口漏读错误码、缺设备签名的问题；② 电脑脚本授权结果按账号存进 `auth_store.json`（不进 git），支持连续加号和一次批量导入；③ WB 默认「只有 401 了才刷新」，不再提前 7 天主动刷；④ `X-Device-Token` 电脑授权时现场生成带上，手机默认不发过期旧值也不伪造报错（留个手动开关）；⑤ App 里 Trae 授权用内置网页自动截获回调，附复制链接/粘贴回调兜底；⑥ 成功通知照常全发，死号只在刚坏时提醒 1 次；⑦ 关掉 App 云备份，私钥存应用私有目录，版本号 `1.6.0`（versionCode 10）。

**其余默认规则（大白话版）**：
1. **入口**：电脑双击 `run.cmd` 出常驻菜单（1=WB 浏览器授权新号；2=Trae 浏览器授权新号；3=导出全部账号并复制；4=查看已保存账号；5=老办法提取桌面当前号；0=退出）。App 里也能直接「浏览器授权加新号」和给某张卡「重新授权」，不用开电脑。
2. **按号存、怎么导进手机**：每个号一套独立登录凭据，按账号 ID 存。电脑上授权完会生成 JSON 并复制到剪贴板，粘进 App 即可；连续授权了好几个号也能打包成一段 JSON 一次导入，老格式照样兼容。
3. **重授权不串号**：给某张卡点「重新授权」，登回来是同一个号就原位更新凭据、卡片编号不变、失效红标消掉；要是不小心登成了另一个号，弹窗问你是「另存为新账号」还是「取消」，绝不把原来那张卡冲掉。
4. **死号隔离**：确认 12153（会话被吊销/顶掉）的账号，卡片变红写清原因，旁边就能重授。定时签到跳过它、不再拿死 token 去刷，也不连累其他健康账号；不会因为这个死号触发每天首开 App 的自动补签。
5. **防「自己把自己刷掉」**：同一个号同一时间只准发一个刷新请求；排队时别人刚刷好就直接用新的；网络超时或服务器 5xx 时不拿旧 RT 立刻重发；新 token 一到手立刻存手机再干别的。
6. **删号只删本地**：App 里删账号只删手机上的凭据，**不会**去调服务端注销接口，避免误把电脑桌面端的登录也踢掉。
7. **Trae 设备号的实话**：新授权默认给每个号分配一个专属设备号和一对密钥（重新授权时沿用不换）。先用小实验验证「走授权页登记的新设备号会不会被限流 9074」；万一不行，备选是借用电脑的真实设备号（但那样同设备多个号每天只有一个能签到，界面会明说），绝不偷换号硬刷。
8. **施工顺序**：M0 先跑 3 个小实验锁定细节 → M1 电脑脚本授权 → M2 App 存储/续期/防重刷和单元测试 → M3 App 界面和重授/隔离 → M4 真机验收 + 观察 48 小时 + 打包签名核对。全程不主动 git 提交，每个里程碑给你验收。

---


---

## 1. 背景与问题定位（为什么现在必须做）

今天的直接诱因（见 `.workbuddy/memory/2026-12-29.md` 与本次核对）：

1. **桌面端切换账号会主动吊销旧会话**【本机实测】：
   12-28 13:41:57 桌面端日志 `Starting login... revokePreviousSession=true`，随后 `[AccountScopedAuth] Server session revoked successfully`。
   我们 App 之前用 `extract_tokens.py` 提取的账号 `22fce64b…`（尾号 1161）与桌面端**共用同一条会话/RT 链**，桌面端一切号，App 里的 RT 立即失效。
   上游真实返回原文【本机实测】：
   ```json
   {"code":12153,"msg":"12153:refresh token failed:idsvc token: invalid_grant: session revoked (http 401)"}
   ```
   注意这里的子串是 **`session revoked`**（不是只有 `refresh token revoked`）。当前 App 只报「Token 失效，自动刷新被拒」，既看不出被吊销的原因，也不知道点哪里恢复。
2. **当前 `extract_tokens.py` 只能提取「桌面端此刻登录的那一个账号」**：
   想加第二个账号，必须在电脑上把桌面端切成那个号（又会把前一个号的会话 `revoke` 掉），再跑脚本提取、粘贴导入。多账号根本无法在桌面端和平共存。
3. **根因总结**：App 缺的从来不是「更好的签到请求」，而是**每个账号各自独立、不与桌面端共享的 OAuth 登录会话（独立 token family / RT 轮换链）**。

---

## 2. 调研结论汇总（协议、错误码、设备令牌）

### 2.1 WorkBuddy 官方浏览器授权链路（设备授权 + `state` 轮询，无需本地回调端口、无 PKCE）

桌面端官方登录类为 `ExternalLinkAuthenticationProvider` / `AccountScopedExternalLinkAuthenticationProvider`【官方源码】，社区实现 `workbuddy2api-panel`（`internal/panel/login.go`、`internal/loginsite/loginsite.go`）【社区实测】与官方代码一致。

**实测验证**：本次用未携带任何 Cookie / Token 的请求真实调用了生产环境 `POST https://copilot.tencent.com/v2/plugin/auth/state?platform=workbuddy`【本机实测】：
- 返回 `HTTP 200`，`{"code":0,"msg":...,"data":{"state":"...","authUrl":"https://www.workbuddy.cn/login?platform=workbuddy&state=..."}}`。
- `data` 只有 `state`、`authUrl` 两个键（无 `expiresIn`）；官方客户端超时上限 `SIGN_IN_PENDING_TIMEOUT = 300_000 ms`（5 分钟）【官方源码】。

**四步完整流程**：

| 步骤 | 请求 | 关键请求头 | 响应与处理 |
|---|---|---|---|
| ① 发起 | `POST https://copilot.tencent.com/v2/plugin/auth/state?platform=workbuddy`，body `{}` | 见下方「头族表」；**不发** `Origin` / `Referer` | `code=0` → `data.state`、`data.authUrl` |
| ② 授权 | 用户在系统浏览器打开 `authUrl` | 浏览器行为 | 官网页面内完成微信扫码 / 手机号 / 企业登录 |
| ③ 取 Token | `GET https://copilot.tencent.com/v2/plugin/auth/token?state=<state>`（1~3s 一次，建议 2s） | `X-No-*` 四个全 `true`；无 `x-domain`；`auth/state` 带过的 `X-Device-Token`（若有新鲜值）这里也带（见 §4） | `code=0` 且 `data.accessToken` 非空 → **立即原子落盘 AT+RT**；`code=11217`（`RetryFetchToken`）→ 继续轮询；`12005 / 11212 / 11216`（席位满/许可过期/试用到期）→ 终态失败并显示上游 `msg` |
| ④ 取账号 | `GET https://copilot.tencent.com/v2/plugin/login/account?state=<state>` | `Authorization: Bearer <AT>`、`X-Domain: www.workbuddy.cn`、三个 `X-No-User-Id/Enterprise-Id/Department-Info: true`（**不带** `X-No-Authorization`） | `code=0` → `data.{uid, nickname, enterpriseId}`；`code=12151`（`RetryFetchAccount`，token 已发但账号信息还在落库）→ **继续等**（最多再等 ~60s），不能误报失败 |

**①③ 公共头族（对齐 5.13.2 真机 RPC 族）**【官方源码 + 社区抓包 `loginsite.go`】：
```
Accept: application/json, text/plain, */*
Content-Type: application/json          # 仅 POST auth/state 带；两条 GET 真机不带
User-Agent: WorkBuddy/5.13.2 WorkBuddy/5.13.2 CLI/2.185.0
X-Product: SaaS
X-Request-ID: <32 位随机 hex>
X-Domain: www.workbuddy.cn              # 仅 auth/state 与 login/account 带，auth/token 不带
X-Custom-Channel-Id: unknown            # auth/state 带
X-No-Authorization: true                # auth/token 不带此头
X-No-User-Id: true
X-No-Enterprise-Id: true
X-No-Department-Info: true
```
- `auth/state` 的 `platform` **必须用 `workbuddy`**（不是 `CLI`）。CN 实测授权后默认身份回落为 `product=workbuddy`；而 `platform=CLI` 签发的 `product=cli` 身份在 12-19~12-20 被上游批量吊销（同实例 `cli` 13 号 100% 中招，`workbuddy` / `vscode` 0% 中招）【社区实测 issue #199】。
- `authUrl` 装饰（官方 `openAuthUrl` 行为）【官方源码】：补 `version=5.13.2`、`loginSessionId=<本地 uuid4>`（`traceparent` / `ww_device_nonce` 没有真值就不加，不伪造）。
  - **防「网页 Cookie 静默登错号」**：官方客户端源码支持 `force_login=1` 与 `force_login_type` 参数（`appendLoginPageHintParams`）【官方源码】。如果用户手机浏览器已经登录了 B 号，直接打开 `authUrl` 可能不经确认就用 B 号授权。建议授权 URL **默认补 `force_login=1`**（M0 实测确认页面行为），并在进度弹窗提示「请确认授权页登录的是目标账号」。即使拿到的是 B 号，入库前还有「账号归属确认」兜底（§5.3）。

### 2.2 `12153` / session revoked 的机理与全部已知响应形态

**本质**（Keycloak 风格 offline token，JWT `typ="Offline"`）【社区实测 issue #22 / #89】：
- RT **一次性轮换**且带**重用检测（reuse detection）**：旧 RT 一旦被消费即作废；若旧 RT 被再次提交，服务端会把**整条 token family（含刚换发的新 RT/AT）全部吊销**。
- 吊销后**无法靠刷新自救**，必须重新 OAuth 登录。
- 常见诱因：
  1. **多端/多副本共用同一条链**：桌面端 + 脚本/App 同时用从桌面提取的同一份 RT；或旧导出备份在别处被刷新。桌面端切号 `revokePreviousSession=true` 也是这类。
  2. **网络超时后的盲目重发**：RT 刷新请求服务端已处理并轮换，但响应超时丢失，客户端拿旧 RT 再发一次 → 触发重用吊销【社区实测 #22 头号根因】。
  3. **拿到新 token 后第二步失败而丢弃新 RT**：旧实现刷新后还要调 `account` 接口，接口超时就把新 token 丢了、落盘还是旧 RT → 下次必重放【社区实测 #22】。
  4. **上游风控主动吊销会话**（与本地重放无关）：不带 `X-Device-Token` 的高风险会话形态（尤其是 `token-issue` 签发时就没带）、机房 IP / 多 IP 高并发 chat、`product=cli` 身份、单号多客户端并发等【社区实测 #438 / #199 / #2156】。也有用户在零 RT 轮换、家宽下被服务端批量 revoke 的样本（`WWW-Authenticate: Bearer realm="copilot", error="invalid_token", error_description="Session has been revoked, please login again"`）【社区实测 #438】。

**「独立授权」与桌面端能否共存？**
- 结论：**各自独立走 OAuth 授权，会产生两条独立会话（不同 JWT `sid`、不同 `sessionState`、各自独立 RT 轮换链）**，一方刷新不会重放另一方的 RT【社区实测 #22 维护者答复】。
- 官方 `revokePreviousSession` 的真实语义【官方源码 `revokeReplacedSession`】：仅当某客户端显式以 `revokePreviousSession=true` 登录并成功后，撤销**该客户端本地存储里被替换掉的那一条旧会话**（调 `/v2/plugin/auth/logout`，头 `X-Refresh-Token`）。我们的外部脚本/App 不调用桌面端登录、不写 `workbuddy-desktop.info`、不调用 logout，**因此不会触发桌面端撤销自己的会话，也不会再被桌面端切号连带吊销**（桌面端切号时 `revokeReplacedSession` 撤销的是桌面端当前保存的那条会话，而不是我们新授权的独立会话——**该点列入 M1 真机回归必测项**）。
- 边界（诚实说明）：独立会话**不等于永不被服务端风控清退**（见诱因 4）。所以我们仍要做到 `platform=workbuddy`、低频请求、不跑保活 chat、尽量少刷新 RT。

**需要识别的错误形态全集**（不能只认一种字符串）：

| 场景 | HTTP / 载体 | 特征 | 判定结论 |
|---|---|---|---|
| RT 被轮换/重放吊销 | HTTP 401 JSON | `code=12153`，`msg` 含 `refresh token revoked` | 会话已吊销（`REFRESH_TOKEN_REVOKED`） |
| 会话被主动注销/切号顶掉 | HTTP 401 JSON | `code=12153`，`msg` 含 `session revoked`（如 `invalid_grant: session revoked`） | 会话已吊销（`SESSION_REVOKED`） |
| 服务端会话不存在 | HTTP 401 JSON | `code=12153`，`msg` 含 `Offline user session not found` / `session not found` | 会话不存在（`SESSION_NOT_FOUND`） |
| RT 自然到期 | HTTP 401 JSON | `code=12153`（或未编码业务码的 401），`msg` 含 `refresh token expired`（注意与 `revoked` 区分） | 会话过期（`SESSION_EXPIRED`） |
| 其它 12153 变体 | HTTP 401/200 JSON | `code` 为数字 `12153` 或字符串 `"12153"` | 会话已吊销（`OTHER_REVOKED`），展示原始 `msg` |
| 网关边缘裸 401 HTML | HTTP 401，body 是 `<html>...APISIX...`（`parseJson` 为 null） | 无 `code` | **不可直接判死刑**：进入一次单飞 refresh 求证；refresh 也失败且返回 12153 → 确认吊销；refresh 网络异常/5xx → 判 `Transient` 稍后重试 |
| 边缘 `WWW-Authenticate` 头 | HTTP 401 响应头 | `error_description="Session has been revoked, please login again"` | 作为 revoked 强线索；仍需以 refresh 求证结果为准，避免边缘误伤 |

> 注：社区也有「一次 401 就永久禁用误杀健康账号」的教训【社区实测 `gcli2api` 注释】，所以 App 的隔离判定以 **refresh 求证返回 12153 / 明确吊销文案** 为准，而不是仅凭某一次 billing 401 就直接标死。一旦确认 12153，则**立即停止对该账号 RT 的一切后续重试**（链没了，重试只会加深风控记录）。

### 2.3 Trae 侧浏览器授权与设备证明（本次是否一并纳入见 Q1）

`12153` 与 `X-Device-Token` 是 WorkBuddy 专属；但 Trae 同样存在「必须靠桌面端当前登录态提取、RT 失效只能回电脑重登再跑脚本」的痛点。调研结论如下：

**A. Trae 官方 IDE 线浏览器 OAuth（推荐对齐这条，不要混用 SOLO 线）**【官方源码 `main.js` + 社区 `trae_sms_login.py`】
- 授权页：`https://www.trae.cn/authorization`，关键参数：
  ```
  login_version=1
  auth_from=trae
  login_channel=native_ide
  plugin_version=<客户端 tronBuildVersion，兜底如 2.3.83560>
  auth_type=local
  client_id=ono9krqynydwx5          # IDE 线（SOLO 线是 en1oxy7wnw8j9n，不可混用）
  redirect=0
  login_trace_id=<16 hex>
  auth_callback_url=http://127.0.0.1:<port>/authorize
  machine_id=<32 hex>  device_id=<数字设备号>
  x_device_id=<同上>  x_machine_id=<同上>  x_device_brand=<如 PC 或机器型号>  x_device_type=Windows
  x_os_version=<如 10.0.19045>  x_app_version=3.3.102  x_app_type=stable
  code_challenge=<S256 challenge>  code_challenge_method=S256
  channel_name=common
  ```
- PKCE（官方 `vet()`）【官方源码】：`codeVerifier` = 48 随机字节 base64url；`codeChallenge` = `SHA256(verifier)` 的 base64url（去 `=`）。
- 回调与端口：
  - 官方桌面端用 `http://127.0.0.1:${port}/authorize`（`port` 为客户端临时监听端口）【官方源码】。
  - 社区 `trae_sms_login.py` 称官网前端会探测 `127.0.0.1:17388` 判断客户端在线，固定 17388 被占会卡在「认证中」【社区实测，未经本项目验证】→ 列为 **M0 必测项**：PC 先试 `17388`（`http://127.0.0.1` 独占绑定），被占/超时则改用系统分配空闲端口并验证官网是否照常跳转；同时一律提供**「粘贴回调链接」兜底**（浏览器打不开 `127.0.0.1` 时，用户复制地址栏完整 URL 即可）。
- 回调参数有**两套并存形态**，解析器必须都认【社区实测 `trae_sms_login.py` / `trae-oauth.ts`】：
  1. PKCE 新形态：`authCodeInfo`（URL 编码的 JSON，含 `AuthCode`）或 `code`，另有 `userInfo`（JSON）；
  2. 直传老形态：`refreshToken`（或 `userJwt.RefreshToken`）+ `userJwt.Token` + `userInfo`。
  - 解码坑：官方对参数二次编码，**先按原串 `&` 切分，再对每段最多反复 URL-decode 3 次**（避免把值里的 `%26` 提前切开）【社区实测】。
  - 官网在线探测请求不带 `authCodeInfo / code / accessToken / refreshToken` 等任何标记参数 → 返回 200 但不能当作登录完成。
- AuthCode 兑换（**不需要私钥签名**）【官方源码 `exchangeTokenByAuthCode`】：
  - `POST https://api.trae.cn/trae/api/v3/oauth/ExchangeToken`（若回调带 `host` 参数则优先用该 host）
  - 请求头：`Content-Type: application/json`、`User-Agent: Trae/3.3.102`、`x-device-id: <device_id>`、`x-app-id: 6eefa01c-1036-4c7e-9ca5-d891f63bfcd8`、`x-platform-code: IDE_PC`、**`x-cloudide-token: ""`（头必须存在且值为空串，缺了报 `20403`）**【社区实测 `trae_sms_login.py`】。
  - body：
    ```json
    {
      "ClientID": "ono9krqynydwx5",
      "AuthCode": "<authCode>",
      "CodeVerifier": "<codeVerifier>",
      "DeviceInfo": { ...见下方... },
      "IDEVersion": "3.3.102"
    }
    ```
  - 响应解析：成功取 `Result.Token` 与 `Result.RefreshToken`（兼容 `data` 及 `access_token` / `refresh_token`）；**失败码常在嵌套 `ResponseMetadata.Error.Code`（字符串，如 `"20403"`）里，当前 App 的 `exchangeToken` 只看顶层 `code` / `Result.Token`，完全漏读了 `ResponseMetadata.Error`，必须修**。RT 为空视为失败，不落盘。

**B. Trae 续期 `ExchangeToken` 强制设备证明（ECDSA P-256）**【官方源码 `main.js` 实证】
- 官方 `exchangeTokenByRefreshToken` 请求体：
  ```json
  {
    "ClientID": "ono9krqynydwx5",
    "ClientSecret": "",
    "RefreshToken": "<RT>",
    "DeviceInfo": {
      "DeviceID": "<16位数字did>",
      "MachineID": "<machineId>",
      "PlatformCode": "IDE_PC",
      "DeviceType": "PC",
      "DeviceName": "<如 hostname-user>",
      "DeviceModel": "<型号>",
      "ClientVersion": "3.3.102",
      "DevicePublicKey": "<SPKI PEM>",
      "DeviceBrand": "<厂商>",
      "DeviceCPU": "<CPU>",
      "OSInfo": "Windows",
      "OSVersion": "10.0.19045"
    },
    "DeviceProof": {
      "Signature": "<base64 DER 签名>",
      "Timestamp": 1767000000,
      "Nonce": "<16位hex>"
    },
    "IDEVersion": "3.3.102"
  }
  ```
- 签名算法（`yet()` 函数逐字核对）：拼接串 = `["POST", "/trae/api/v3/oauth/ExchangeToken", ClientID, RefreshToken, String(unixSeconds), Nonce].join("\n")`，用 P-256 私钥做 **SHA256withECDSA（输出 DER）** 后标准 base64。**签名串里的 path 必须与实际请求 URL path 一致**。
- Android 实现零新增依赖：JDK 自带 `KeyPairGenerator("EC")` + `secp256r1`、`Signature.getInstance("SHA256withECDSA")`、`PKCS8EncodedKeySpec` / `X509EncodedKeySpec` 直接读写 PEM，纯 JVM 可写 JUnit 单测。
- 本机 `storage.json` 的设备密钥存放位置已验证：`iCubeAuthInfo://icube-dc:<16位数字>` 的值用现有 `decrypt_trae` 解开后，JSON 里**同时包含 `privateKeyPEM`（约 241 字符）与 `publicKeyPEM`（约 178 字符）**【本机实测，仅读取字段名与长度验证，未输出密钥内容】。当前 `extract_tokens.py` 只取了 key 后缀数字做 `trae_device`，丢掉了公私钥。
- 设备号与 `9074 / 9095` 的冲突权衡（关键风险，诚实列出）：
  - 本项目 2026-09-17 实测：拿桌面 token 配「乱造的、未在客户端注册的 16 位号」→ `9074`；真实 `icube-dc` 16 位号 → 正常业务码 `9095`（同设备当天已被别的账号领过）。
  - 另一个社区安卓项目 `Liqevu324/trae-checkin-android` 的结论是：在 `/authorization` 授权链接里带上新生成的 12~20 位数字 `device_id`（随授权页向服务端登记），之后用同一 `device_id` 签到，每个账号分配不同号即可避开 `9095`【社区实测】；它还指出请求指纹要与授权 URL 里声明的 `x_device_brand / x_os_version` 自洽（比如 URL 声明 `PC / 1.0` 就别在请求里发 `Windows / 10.0.22631`）。
  - **合理假设【假设待验】**：`9074` 针对的是「未经客户端授权流程登记过的伪造设备号」；经 `/authorization` 正式登记的账号专属 `device_id` 能被接受。这与本项目 9-17 的实验不矛盾（当时伪造号没有走授权页登记）。
  - **验证计划（M0 决定性实验）**：用测试 Trae 号走授权页带新 `device_id` 授权 → 换 token → 用同一 `device_id` 调 `status` 与 `claim`（若已签过就只验 `status` 与次日 claim），确认是否 9074/9095。
    - 若通过：每个 App 内 Trae 账号拥有**完全独立的 `device_id` + `machine_id` + 公私钥对**，不依赖桌面、不共享设备号（避开 9095）、重新授权时**沿用该账号已绑定的这一套设备身份不变**。
    - 若未通过（新 `device_id` 仍 9074）：备选是绑定 PC 已注册的 `icube-dc` 设备身份（含公私钥一起导出），代价是同设备号多账号每天只有一个能签（`9095`），文档与 UI 如实提示，绝不偷换设备号硬刷。

### 2.4 `X-Device-Token`（Turing）调研：官方怎么发、我们能不能补

**官方实现**【官方源码 `app.asar` `outbound-headers.js` 与 `WorkbuddyAuthStateHeaderProvider`】：
- 生成方：桌面端 `resources/app.asar.unpacked/native/turing-sdk`（`index.cjs` → `build/Release/turing_sdk.node` + `TuringShieldSDK.dll`），参数 `configure(109144, "WorkBuddy", "<版本>")` + `fetchDeviceToken({usingCachedMessage:true, includesOutdatedMessage:false, includesDeviceInfo:true, timeoutMs:15000})`。
- 形态：`v3:` 前缀 + base64，纯可见 ASCII，每次生成都不同；官方后台约每 5 分钟刷新一次（`3e5 ms`）。
- 长度波动大：本机 5.13.2 实测 **1234** 字符；社区报告部分 Windows 机器因采集软件清单变大达 **22–38 KB**（#441/#447）→ 上限校验设为 **64 KB**，不能卡在 4096。
- 覆盖场景（官方源码原数组）：
  ```js
  [
    { scenario: "checkin",      match: /\/billing\/meter\/(daily-checkin|checkin-activity-status)$/ },
    { scenario: "token-refresh", match: /\/auth\/token\/refresh$/ },
    { scenario: "token-issue",  match: /\/auth\/token(?:\/wxide)?$/ }
  ]
  ```
  外加 `auth/state`（`WorkbuddyAuthStateHeaderProvider`）与 RPC/chat 全局出站头。
- **取不到 token 时官方行为**（`resolveEgressDeviceTokenHeaders`）：不是一律静默省略——对上述 3 个特定场景（`checkin` / `token-refresh` / `token-issue`），超时会发 `X-Device-Token-Error: TIMEOUT`，查询失败发 `TURING_LOOKUP_FAILED`，空结果发 `TURING_UNAVAILABLE`（错误码头有超时预算 `3000ms`，其余场景 `2000ms` 且超时不发错误码头）。
- 与本机现状的关系【本机实测】：当前 App 完全不带 `X-Device-Token` 调 `checkin-activity-status`，本机当前账号返回 `code=0` 成功 → **签到接口目前并未硬校验 `X-Device-Token`**，但上游已在风控模型中参考它（#438 对照实验：补上真实 `X-Device-Token` 后，同机房 IP、同账号的 `session_dead` 消失；属社区对照证据，非官方承诺）。

**PC 侧生成可行性（本次已实测跑通）**【本机实测】：
- 用 `ELECTRON_RUN_AS_NODE=1 D:\Program Files\WorkBuddy\versions\5.13.2\WorkBuddy-app.exe -e "<js>"` 加载本机 `turing-sdk`，无需桌面端 GUI 正在运行、无需安装 Node.js，成功返回 `{"ok":true,"len":1234,"prefix":"v3:AAAAAaK","ascii":true}`。

**三条硬限制（决定了「视情况补」的正确姿势）**：
1. **Android 端生成不了真 `X-Device-Token`**：原生库只编了 win32/darwin，不能也不应打包进 APK；也**绝不能伪造 `v3:` 串或 `X-Device-Token-Error`**（在手机上声称自己是「Windows Turing 超时」是自相矛盾的特征）。
2. **`X-Device-Token` 绑定的是「物理机器指纹」，不是账号**：同一台 PC 生成的 token 天然代表同一台电脑。多账号共用同一 PC 的 Turing token 意味着上游看到「同一台设备上这几个账号」，这对个人自用低频签到属正常形态，但它**不构成设备级风控隔离**（那种隔离需要改 WMI/MAC/注册表，不在本项目范围）。
3. **时效短（约 5 分钟级）**：授权时生成的是新鲜 token；存进 App 几小时/几天后在 refresh/checkin 里发出去的就是**过期 token**（#438 专门批评过「账号 JSON 里存一份静态旧 `device_token` 遮住新鲜 token」的做法）。

**因此推荐的兼容策略（回答「视情况补」）**：
- **协议/代码层全链路支持**（预留好口子，按账号或按次传值）：`WorkBuddyApi` 的 `auth/state`（PC 侧）、`auth/token`、`refresh`、`checkin-activity-status`、`daily-checkin` 都支持可选附加 `X-Device-Token`，非空才发，绝不伪造。
- **PC 授权链路实打实带**：`extract_tokens.py` 浏览器授权时现场调 Turing SDK 生成新鲜 token，带在 `auth/state` 与 `auth/token` 上（#438 证据最看重的「签发时刻就带设备证明」）。导出 JSON 里附带 `wb_device_token` + `wb_device_token_at` 作为留档快照，**默认 App 后续不拿这份过期快照去发请求**（提供显式开关才发）。
- **App 纯手机授权与日常签到默认不发 `X-Device-Token`（也不发伪造的 `X-Device-Token-Error`）**，与官方「无 token 则空」兼容，依靠独立会话 + `platform=workbuddy` + 低频被动续期运行；同时补上低风险的常规头对齐（`X-Request-ID` 32hex、`X-Product: SaaS`、`X-Domain`、`X-User-Id` 等，见 §4.3），若后续遇到因风控引发的吊销，可改用「PC 端带 Turing 授权后导入」这条路恢复。

---

## 3. 总体架构与入口设计

### 3.1 四个授权/提取入口矩阵

| 入口 | 触发方式 | 是否依赖桌面端当前登录 | 授权会话独立性 | 说明 |
|---|---|---|---|---|
| **PC 脚本·WB 单账号浏览器授权** | `python extract_tokens.py --auth wb`（或 `run.cmd` 菜单） | 否（只需本机安装过 WorkBuddy 用于调 Turing；未装则降级无 token 并提示） | 独立新会话 | 自动开浏览器 → 轮询拿回 AT/RT → 累积进 `auth_store.json` → 导出 JSON |
| **PC 脚本·Trae 单账号浏览器授权** | `python extract_tokens.py --auth trae`（若 Q1 纳入） | 否（生成自有设备号与密钥对） | 独立新会话 | 本地 127.0.0.1 回调 + 粘贴链接双通道 |
| **PC 脚本·传统提取（保留）** | 不带参数（`run.cmd` 默认选项 1） | 是 | 与桌面端共享会话（明确提示风险） | 完全向后兼容，老用户习惯不变 |
| **App 内·单账号浏览器授权（添加 & 重授）** | 添加面板按钮 / 每张账号卡「重授」 | **完全不需要电脑和桌面端** | 独立新会话 | WB 走系统浏览器 + `state` 轮询；Trae 走授权页 + 回调截获/粘贴 |

**连续加号**：PC 脚本加 `--loop`（或终端提示「继续授权下一个账号？[y/N]」）可连续给 N 个账号各授权一次；App 端每次授权完一个直接出结果，用户再点「授权新账号」即可（App 端不做复杂队列）。

### 3.2 凭据存储模型：按账号隔离（`auth_store.json` 与 `TokenStore`）

**核心不变量**：
1. App 内每个账号槽位（`WbAccount.id` / `TraeAccount.id`）**独占一条自己的 AT/RT 轮换链**，App 是这条链的唯一刷新者（脚本绝不共享 App 正在用的 RT 链去试刷）。
2. `extract_tokens.py` 新增本地多账号凭据库 `auth_store.json`（放在脚本同目录，**加入 `.gitignore`**），按平台 + 稳定 `uid` 归档每次独立授权的凭据：
   ```json
   {
     "version": 1,
     "wb": { "<uid>": { "token": "...", "refresh": "...", "domain": "...", "nickname": "...", "phone_tail": "...", "device_token_at": 0, "auth_source": "browser_oauth", "updated_at": 0 } },
     "trae": { "<user_id>": { "access": "...", "refresh": "...", "device": "...", "machine_id": "...", "device_pub": "...", "device_priv": "...", "nickname": "...", "hint": "...", "updated_at": 0 } }
   }
   ```
   - 写盘用 `写 .tmp → os.replace` 原子替换。
   - 重新授权同一 `uid` → **只覆盖本地库与 App 对应卡片的凭据，绝不自动调用 `/auth/logout` 去注销旧会话**（避免误撤用户桌面端会话；旧链让服务端自然过期）。
3. 导出格式（`checkin_auth.json`）向后兼容并支持批量：
   - 单账号导出：仍是原来的扁平键（`wb_token`/`wb_refresh`/…、`trae_access`/…），App 老导入逻辑也能认。
   - 多账号导出（`--loop` 授权了多个，或 `--export-all` 导出 `auth_store.json` 全部账号）：
     ```json
     { "accounts": [ { "wb_token": "...", "wb_refresh": "..." }, { "trae_access": "..." } ] }
     ```
   - App 导入解析抽成纯 Kotlin `data/AuthImportParser.kt`，同时支持：① 旧扁平 JSON；② `{"accounts":[...]}`；③ 顶层 JSON 数组 `[...]`。保留对 `$wbEncrypted` / `{` 开头占位 Token 的拦截。

**账号数据类新增字段（全部带默认值，旧 DataStore JSON 零迁移成本直接读）**：

- `WbAccount` 新增：
  - `authSource: String = "desktop_extract"`（`"browser_oauth"` / `"desktop_extract"`）
  - `authState: String = "active"`（`"active"` / `"revoked"` / `"expired"` / `"needs_reauth"`）
  - `authErrorCode: Int = 0`（如 `12153`）
  - `authErrorMsg: String = ""`（上游短文案，截断 160 字符，不含 token）
  - `enterpriseId: String = ""`（个人号空则不发企业头）
  - `deviceToken: String = ""`、`deviceTokenAt: Long = 0`（仅授权时刻快照留档）
  - `lastAuthChangeAt: Long = 0`（用于「revoked 通知只在新发生时发一次」）
- `TraeAccount` 新增（若 Q1 纳入 Trae）：
  - `machineId: String = ""`（正式落盘，不再像现在 `trae_machine_id` 导入时直接丢弃）
  - `devicePub: String = ""`、`devicePriv: String = ""`（账号自有 P-256 密钥对 PEM；从桌面提取且未显式导出私钥时为空）
  - `platformCode: String = "IDE_PC"`、`clientId: String = "ono9krqynydwx5"`、`appVersion: String = "3.3.102"`
  - `authState: String = "active"`、`authErrorCode: Int = 0`、`authErrorMsg: String = ""`

**本地安全加固**：
- `AndroidManifest.xml` 增加 `android:allowBackup="false"`（防云备份/换机备份把 RT 和私钥拷走）。
- `network_security_config.xml` 仅放行 `127.0.0.1` 明文（Trae WebView/回调双保险），其余强制 HTTPS。
- 私钥/RT 默认存应用私有沙箱 DataStore；如需更高强度，可用 Android Keystore AES-GCM 加密 `devicePriv` 列（封装 `SecretBox` 接口，纯 JVM 单测用 NoOp 实现），是否纳入见 Q7 之外的附加说明（默认建议第一版先 `allowBackup=false` 控制改动面）。

---

## 4. 续期防重放与 `X-Device-Token` 头兼容设计（防自伤 12153）

很多 12153 是客户端自己刷出来的。当前 App 虽然用 `WbCheckinGate` 串行了 Worker 和 `queryCredits`，但还存在两个隐患：
1. `WorkBuddyApi.refreshToken()` 失败只返回 `null`，丢失了 `12153` 与网络超时的区别 → 上层只知道「失败」，不知道该隔离还是该重试；且 `ApiClient` 丢弃了响应头（看不到 `WWW-Authenticate`）。
2. 如果未来为了「单账号操作不阻塞其它账号」把锁拆细，没有按账号单飞 + 二次读库，立刻就会产生 RT 并发重放。

### 4.1 单飞续期 + 锁内二次读库（所有刷新唯一入口）

伪代码（`WbAuthService.ensureFreshToken`）：
```text
suspend fun refreshForAccount(accountId, triggerRt):
  mutex = perAccountLock(accountId)        // ConcurrentHashMap<String, Mutex>，同一 accountId 串行
  mutex.withLock {
    val latest = store.getWbAccounts().firstOrNull { it.id == accountId } ?: return Missing
    if (latest.refresh != triggerRt && latest.token.isNotBlank()) {
        return Success(latest.token, latest.refresh)   // 排队期间别人已刷好并写回！直接用新的，绝不再发旧 RT
    }
    // 网络请求纪律：见 §4.2
    val result = WorkBuddyApi.refreshToken(latest.refresh, ...)
    when (result) {
      is Success -> store.patchWbAccount(accountId) {      // 原子局部更新：只改 token/refresh/authState/lastRefreshAt
          copy(token = result.access, refresh = result.refresh, authState = "active", authErrorCode = 0, authErrorMsg = "")
      }                                                  // 第一优先级立即写盘！之后才允许做查状态/补昵称
      is SessionRevoked -> store.patchWbAccount(accountId) {
          copy(authState = ..., authErrorCode = result.code, authErrorMsg = result.rawMsg.take(160),
               lastAuthChangeAt = now())                 // 立即隔离，不覆盖已轮换的新 token（这里本来也没返回新 token）
      }
      else -> Unit                                       // Transient 不改库里的 token/refresh
    }
    return result
  }
```
- Trae 同理加 `TraeAccountLock`（对齐官方 `_refreshTokenPromises` 思路：同一 RT 并发只发一次）。
- `TokenStore` 新增**字段级原子更新方法**（`patchWbAccount(id, transform)` / `patchTraeAccount(id, transform)`，内部在 `TokenStoreGate.mutex` 里「重读最新 → 只改目标字段 → 写回」），替代现在「外面拿着旧 `WbAccount` 对象 `copy` 后 `updateWbAccount` 全量覆盖」的写法，根除并发写回旧 RT 的窗口。
- 手动/自动/查询/单账号签到**全部走这一个续期入口**，锁规则：先拿「账号级锁」刷新，不再为了不同账号互相等待而全局死锁；批量 Worker 遍历账号时仍保持 3s + 0~2s 抖动间隔。

### 4.2 RT 刷新请求的重试纪律（网络层改动核心）

- 连接超时收紧至 12s、读超时 15s（原来 30s 太长）。
- **允许立即重试的情况**（最多 1 次，间隔 1s）：DNS 解析失败（`UnknownHostException`）、TCP 连接未建立（`ConnectException`）、TLS 握手失败（明确发生在握手阶段）——这些情况下请求**未到达业务逻辑**，重发不会重放 RT。
- **绝不立即重发同一 RT 的情况**：
  - 响应阶段超时（`SocketTimeoutException` 读超时）/ 连接中断（请求发出后 EOF）：服务端**可能已经消费了旧 RT**。处理：本次记 `Transient`，本轮**不再刷新也不重试 claim**（直接返回可重试结果，交给下一次定时链，或稍后先只读试当前 AT），绝不拿旧 RT 连发第二次。
  - HTTP 502 / 503 / 504：不立即重发（网关/上游可能已处理）。
  - HTTP 429：仅当响应带明确 `Retry-After` 且 ≤30s 时按它退避重试 1 次，否则交下一轮。
- 响应返回 `code=0` 且新 `accessToken` 非空：立即写回 `TokenStore`（**先于任何 `status` / `login/account` / 积分查询调用**）。新 RT 字段兼容 `refreshToken` / `refresh_token`，为空则沿用刚提交的 RT。

### 4.3 主动续期阈值与请求头成组对齐

- **主动续期阈值**：本机 JWT 实测 AT `exp - iat = 2,419,200s` = **28 天**（社区抓包数据一致【社区实测】），而当前 `WorkBuddyWorker.RENEW_AHEAD_DAYS = 7` 意味着每 21 天就主动刷一次 RT。刷得越频繁，丢响应/撞并发的机会越多。
  - 建议改为**默认「纯被动续期」**：只有接口明确返回鉴权失败（HTTP 401/403、业务码 401/403 或匹配 token 失效文案）才调 refresh（`RENEW_AHEAD_DAYS` 逻辑保留但默认关闭，见 Q3 拍板）。这与「减少 RT 链暴露面」原则一致，且每天有定时签到兜底激活。
- **`X-Device-Token` 与配套头**（不伪造、不半套混搭）：
  - 新增 `WorkBuddyApi.buildBizHeaders(acc, includeStoredDeviceToken)`：统一输出 `X-Request-ID`（32 hex）、`X-Product: SaaS`、`X-Domain`（前端域，默认 `www.workbuddy.cn`）、`X-User-Id`（JWT `sub`/`uid`）、可选 `X-Enterprise-Id`（`enterpriseId` 非空才发）。
  - `X-Device-Token` 只在 `includeStoredDeviceToken == true` 且 `acc.deviceToken` 合法（`v3:` 开头、可见 ASCII、≤64KB）时附加；默认关闭（Q4 拍板）。
  - 续期接口头：`X-Refresh-Token`、`X-Auth-Refresh-Source: plugin`、（可选新鲜 `X-Device-Token`）、`Content-Type: application/json`；参照官方 `restOperations` 与 `workbuddy_login.py` 做法带上 `Authorization: Bearer <当前AT>` 与 `X-User-Id`（M0 实测验证过期 AT 不会导致 refresh 被拦截——若 M0 实测带过期 Bearer 反而 401，则 refresh 不传 `Authorization`，按实测结果定，写进 M0 清单）。
  - **UA 注意**：官方 5.12+ 签到接口 UA 是 Windows Electron 形态，但那是「真桌面 + 真 Turing」的组合。我们手机端不伪装这套桌面 Electron UA，保持现有请求 UA 或明确标识的简单 UA，避免出现「Windows Electron UA + 手机无设备证明」的矛盾组合。

---

## 5. 失效隔离、12153 明确提示与 UI 设计

### 5.1 错误分类模型（纯 Kotlin，可单测）

`WorkBuddyApi` 新增：
```kotlin
enum class WbRevokeReason { REFRESH_TOKEN_REVOKED, SESSION_REVOKED, SESSION_NOT_FOUND, SESSION_EXPIRED, OTHER }

sealed class WbRefreshResult {
    data class Success(val access: String, val refresh: String) : WbRefreshResult()
    data class SessionRevoked(val code: Int, val reason: WbRevokeReason, val rawMsg: String) : WbRefreshResult()
    data class Rejected(val code: Int, val msg: String) : WbRefreshResult()   // 业务拒绝但未确认吊销
    data object MissingRefreshToken : WbRefreshResult()
    data class Transient(val msg: String) : WbRefreshResult()                  // 网络超时/断连/5xx/429
}
```
- `isAuthFailure(resp, json)` 保留签名不删（不破坏现有引用），内部规则升级：`code=12153` 也算鉴权失败，但**上层在处理 `12153` 时直接走 `refresh` 求证一次，若 refresh 本身返回 `12153` 立即隔离，绝不重试 claim**。
- 文案映射（用户看得懂、带下一步动作）：

| 识别结果 | App 卡片 / 弹窗 / 通知提示文案 |
|---|---|
| `REFRESH_TOKEN_REVOKED` | `登录凭据已被顶用或轮换（12153 refresh token revoked）：可能与其它工具或旧导出凭据共用了同一条登录链。请点击「重新授权」为此账号单独登录。` |
| `SESSION_REVOKED` / `SESSION_NOT_FOUND` | `登录会话已被注销或吊销（12153 session revoked）：可能在桌面端切换账号、退出登录或被服务端风控下线。请点击「重新授权」。` |
| `SESSION_EXPIRED` | `登录会话已过期（12153）：长期未续期或会话到期，请点击「重新授权」。` |
| `OTHER` | `登录会话已被吊销（code=12153）：<上游 msg 原文，截断显示>。请点击「重新授权」。` |
| `MissingRefreshToken` | `未保存 refreshToken，无法自动续期。请点击「重新授权」（或粘贴含 wb_refresh 的凭据）。` |
| Trae `20101` | `Trae refresh token 已失效或已被轮换（20101）：请点击「重新授权」。` |
| Trae `20405` | `Trae 续期缺少设备密钥证明（20405）：旧版提取凭据无设备私钥，请点击「重新授权」获取完整凭据。` |
| Trae `10101` / `20403` | `Trae 凭据与客户端/设备不匹配（code=10101/20403）：请点击「重新授权」并沿用原设备身份。` |

### 5.2 失效隔离规则（不传染健康账号、不误触补签）

1. **Worker 过滤与跳过**：
   - `authState == "revoked"`（或 `"expired"` / Trae 的 `"needs_reauth"`）的账号：定时签到循环里**直接跳过网络请求（不发 status、不发 claim、不发 refresh）**，保持 `authState` 与卡片提示不变，只写回展示字段（`lastResult` 若为空则显示「需重新授权」）。
2. **对 `scheduledRunStatus` / `RunStateStore` / `OpenCatchup` 的影响（重点核对过源码）**：
   - 现状：`scheduledRunStatus(allOk, retryable, finalAttempt)` 产出 `RunStatus.SUCCESS/RETRYING/FAILED`；`OpenCatchupPolicy` 在「当日首次打开 + 平台状态 `FAILED`」时触发全平台补签。
   - 若直接让死号把整轮判成 `FAILED` → 用户每天早上第一次打开 App 都会触发全平台补签（白跑健康账号、多发无效通知）。
   - **方案（改动最小，不碰 `RunStatus` 枚举值和 `OpenCatchupPolicy` 结构）**：
     - Worker 汇总时把「已隔离账号」剔除出 `scheduledRunStatus` 的计算样本：`val active = attempts.filterNot { it.second.authIsolated }`，`RunStateStore.record(..., scheduledRunStatus(active.isEmpty() || active.all{OK}, active.any{RETRYABLE}, finalAttempt))`。
     - 效果：只有 revoked 账号坏掉时，平台 `RunStatus` 记为 `SUCCESS`，**绝不触发 `OpenCatchup` 补签**；健康账号若真因限流没签成，`active` 非空且含 `RETRYABLE`，照常按原规则 `RETRYING` / `FAILED` / 补签，行为不变。
     - `scheduledRunStatus` 函数本身不用改签名，只在 Worker 调用处过滤 `active`（也可在 `Attempt` 加 `val authIsolated: Boolean = false` 属性，`scheduledRunStatus` 纯函数逻辑零改动）。
3. **概览卡片（`OverviewState`）与卡片展示**：
   - 不改 `OverviewState` 枚举与 `OpenCatchupPolicy.overviewState` 函数签名；在 `MainActivity.renderOverview` 入口处优先判断 `reauthCount`（该平台 `authState != active` 的账号数）：若 `reauthCount > 0`，概览文案显示 `有 $reauthCount 个账号需重新授权`（颜色用 `UiKit.Danger` / `UiKit.Warn`）。其余逻辑沿用现有 `overviewState`。
   - 账号卡片：`authState != active` 时，状态圆点用红色（`UiKit.Danger`），主文案优先展示上面的吊销/失效明确提示（覆盖旧的「今日已签到」文案），尾号徽标保留方便辨认是哪个号。
4. **通知纪律（严格保留「成功通知一律发」的项目约定，只给已隔离死号防轰炸）**：
   - 成功通知完全不动，照常全部发送。
   - 已隔离账号在定时链中被跳过时**不重复发失败通知**；仅当账号**新进入**失效状态时（`lastAuthChangeAt` 当天且未通知过，或首轮运行新发现 12153）发一条明确通知：标题 `WorkBuddy · <昵称尾号> 需重新授权`，正文写明 `12153 session revoked` 原因与「打开 App 点击该卡片重新授权」。手动点「重新授权」或「单账号签到」的结果永远当场反馈（弹窗直接显示 + 通知）。
   - 详见 Q6 拍板。

### 5.3 UI 交互与「重授权防串号保护」

**卡片与按钮布局**（`MainActivity` 目前只有「删除」）：
- 每张账号卡右侧改为两个小按钮（或点卡片弹出操作菜单）：
  - 推荐：**点卡片空白区域弹出操作对话框**（按钮干净、不怕误触）：选项为「单账号签到」「重新授权（浏览器登录）」「查看/复制诊断摘要（脱敏）」「删除账号」；右侧保留原「删除」按钮不动或收进菜单（为少改布局，建议保留右侧「删除」按钮，另在其左侧加一个 40dp 宽的「管理/重授」或让整张卡可点弹菜单——动工时给你看实际布局，样式沿用 `UiKit` 蓝白风）。
- 「添加账号」面板：在现有粘贴 JSON 导入框上方加一行两个按钮（跟随当前 Tab）：
  - `浏览器授权添加账号`（主按钮，`UiKit.Btn.PRIMARY` 浅蓝/深蓝按面板层级选）
  - 原有 JSON 导入保留（支持粘贴单账号 JSON 与新的 `{"accounts":[...]}` 批量 JSON）。
- 导入面板底部加一行小开关（默认关）：`发送导入凭据中附带的 X-Device-Token（桌面授权快照，可能已过期）`。

**WB 授权流程在 Android 的生命周期处理（容易踩坑，专门说明）**：
- 点击「授权」→ 后台线程 `POST auth/state` 拿 `state + authUrl` → 拼好 `version=5.13.2`、`loginSessionId`（可选 `force_login=1`）→ `startActivity(Intent(ACTION_VIEW, url))` 调起**系统浏览器**（无需新增 Custom Tabs 依赖、不用 WebView 所以不会遇到微信/Google 登录禁 WebView 的问题）。
- **轮询协程用 `lifecycleScope.launch(Dispatchers.IO)`（绑定 Activity 生命周期 DESTROYED 才取消），不要放进 `repeatOnLifecycle(STARTED)`**——否则用户切到浏览器扫码时 App 进入后台（`onStop`），轮询就被取消了！
- 弹一个非阻塞进度提示（带「取消」与「复制授权链接」按钮，不遮死屏幕允许用户手动返回 App）：
  - 用户在浏览器登录完成后，后台轮询自动拿到 `AT/RT` → **先写临时变量/立即走 `TokenStore` 落盘** → 拉 `login/account`（处理 `12151`）→ 弹「授权成功：昵称（尾号 xxxx）」并刷新卡片。
  - 用户中途切回 App 想手动确认：进度框提供「我已完成登录，立即查询结果」按钮（立即触发一次 `pollOnce`，日常轮询继续按 2.5s 间隔）。

**重授权时的「账号归属核对」（防串号核心规则）**：
- **场景 A：给指定已有卡片点「重新授权」**：
  - 解析新凭据的 `uid`（WB `sub`/`uid`；Trae `data.id`/`userInfo.UserID`）和昵称尾号。
  - 若 `uid` 与原卡片 `identityKeys` 匹配（同一账号）→ 原位更新该卡（保留 `id`、`name` 编号、`device`/`machineId` 等绑定信息——Trae 设备身份复用旧的，WB 覆盖新 token/RT/domain/authSource），清除 `authState/authErrorCode/authErrorMsg`，保留并集合并 `identityKeys`。
  - 若 `uid` **不一致**（用户授权时登了另一个号 B）→ **弹窗明确提示，不静默覆盖**：
    `本次授权登录的账号是「B昵称 · 尾号xxxx」，而当前卡片是「A昵称 · 尾号yyyy」。` 提供两个选择：`[作为新账号添加]`（B 新建一张卡，A 原封不动）与 `[取消]`。绝不直接拿 B 覆盖 A 导致 A 的凭据链丢失。
- **场景 B：从「添加账号」发起新授权**：
  - 若解析出的 `uid` 已存在于账号列表 → 提示「该账号已在列表中（昵称尾号），是否覆盖更新它的登录凭据？」，确认后走原位更新并清除失效标记（复活死号），不新增重复卡；否则新增「账号N」。

**Trae App 授权载体（若 Q1 纳入 Trae，见 Q5 拍板）**：
- 推荐方案 A：App 内弹全屏 `Dialog` + `WebView`（`javaScriptEnabled=true`，不添加任何 `addJavascriptInterface`，不注入写页面 JS），`WebViewClient` 在 `shouldOverrideUrlLoading`、`onPageStarted`、`onReceivedError` 三处拦截 `http://127.0.0.1` 开头的回调 URL 并 `return true`（请求根本没发出去，不会真打不开）。
  - 不限制死端口 18080（按 URL 实际带的 `port` 动态填入 `auth_callback_url`，拦截所有 `http://127.0.0.1` 回调），`network_security_config` 放行 `127.0.0.1` 双保险。
  - 顶部提供「复制授权链接（用系统浏览器打开）」「粘贴回调链接」「关闭」按钮。旧 WebView 内核若打不开官网 Modern.js 页面，用户可一键复制链接去系统浏览器，登录后把地址栏 `http://127.0.0.1...` 链接粘回来照样完成。
- 备选方案 B：不用 WebView，直接系统浏览器 + App 在 `127.0.0.1:<port>` 起临时 `ServerSocket` 接回调 + 粘贴兜底（在部分定制 ROM / 浏览器下 `127.0.0.1` 跳转可能被浏览器安全策略拦截，所以仍需粘贴兜底）。

---

## 6. `extract_tokens.py` / `run.cmd` 改造细节（PC 侧）

### 6.1 命令行与交互（默认行为零回归）

- `python extract_tokens.py`（无参）：与现在完全一致，读桌面 `storage.json` 与 `workbuddy-desktop.info`（含 `$wbEncrypted` 自动解密）→ 写 `checkin_auth.json`。
- 新增参数：
  ```
  --auth {wb,trae}        进入「单账号浏览器独立授权」模式（不走桌面登录态）
  --loop                  授权完一个后提示是否继续授权下一个（连续加号）
  --no-open               不自动调起浏览器，只打印授权 URL 供手动复制打开
  --timeout 300           等待用户完成授权的超时秒数（默认 300）
  --site {cn}             WorkBuddy 站点（默认 cn；预留 intl/workbuddy 站点表，本期先保证 cn 实测）
  --force-login / --no-force-login   是否在授权链接加 force_login=1（默认加，避免网页旧 Cookie 直接登错号）
  --export-all            把 auth_store.json 里所有已授权账号打包成 {"accounts":[...]} 写入导出 JSON
  --export-device-key     传统桌面提取模式下显式导出 Trae 私钥（默认不导出私钥，打印安全提示）
  ```
- `run.cmd`：
  - 保持**纯 ASCII + CRLF + 无 BOM** 铁律（改完用字节级检查脚本验证）。
  - 双击无参运行时增加简单数字菜单（`1. Extract current desktop login (default)`、`2. Authorize WorkBuddy account via browser`、`3. Authorize Trae account via browser`、`4. Exit`，直接回车默认 1），同时支持命令行透传：`run.cmd --auth wb` 直接执行 `%PY% extract_tokens.py %*`。
  - 剪贴板复制逻辑：导出 `checkin_auth.json` 后照旧复制，并打印提醒「凭据包含长期 refresh token（Trae 独立授权时还可能含设备私钥），请勿发送给他人；粘贴后可重新复制其它内容覆盖剪贴板」。

### 6.2 WorkBuddy 授权与 Turing 模块（Python）

- 复用现有 `_wb_candidate_exes()` 找 `WorkBuddy-app.exe`；由 exe 路径推导 SDK 目录：
  - `<exe_dir>/resources/app.asar.unpacked/native/turing-sdk`（`versions/5.13.2/` 结构）
  - 兜底向上两级目录找 `resources/app.asar.unpacked/native/turing-sdk`
- `_wb_turing_token(exe)`：
  - 设 `ELECTRON_RUN_AS_NODE=1`，`subprocess.run([exe, "-e", js], ...)`，`timeout=25`。
  - JS 内 `require(sdkPath)`（优先 `index.cjs`，不存在则 `build/Release/turing_sdk.node`）→ `configure(109144, "WorkBuddy", "5.13.2", true)` → `fetchDeviceToken(...)`。
  - 解析 stdout 时从末尾找 JSON 对象（防 Electron  stderr/stdout 夹杂日志），校验 `v3:` 前缀与可见 ASCII、长度 ≤65536；**绝不把 token 原文打进终端日志**，只打印 `len`。
  - 失败（未装客户端 / DLL 报错）→ 打印 `[WARN] 未取得本机 Turing 设备令牌，本次授权不带 X-Device-Token（仍可正常授权，但设备风控证明较弱）`，继续走授权，**不中断**。
- `WbBrowserAuth` 流程：
  1. `start()` → `auth/state`（带上面完整官方头族 + 新鲜 `X-Device-Token`（若取到））→ 拿 `state`、`authUrl` → 装饰 `version=5.13.2`、`loginSessionId`、可选 `force_login=1`。
  2. `webbrowser.open(authUrl)`（除非 `--no-open`），终端打印 URL 与「请确认授权页上是目标账号（尾号会在完成后显示）」。
  3. `pollToken()` 每 2s 一次：`11217` continue、`12005/11212/11216` 抛带 `msg` 的终态异常、网络异常记录一次后 continue（同一错误不刷屏）；`code=0` 拿到 AT/RT 后**立刻原子写入 `auth_store.json`**（在调 `login/account` 之前！）。
  4. `fetchAccount()` 带 Bearer AT 拉 `login/account`，`12151` 最多重试 60s；失败用 AT JWT 的 `sub`/`nickname`/`preferred_username` 兜底生成 `uid/nickname/phone_tail`；`domain` 用接口返回值（补 `https://`），缺失默认 `https://copilot.tencent.com`。
  5. **授权完成后默认不调用 refresh 去「验证 RT 可用性」**——因为 refresh 会把刚拿到的新 RT 立刻轮换掉一次，白消耗一次轮换还增加异常风险（`workbuddy_login.py` 的 `--verify` 也是可选开关而非默认）。改为只读调一次 `checkin-activity-status` 验证 AT 可用并显示今日是否已签，结果写进 `lastResult` 辅助信息。
- 隐私与编码：Windows 终端中文输出统一 `sys.stdout.reconfigure(encoding="utf-8", errors="replace")`（沿用现有脚本风格）；HTTP 请求用标准库 `urllib`（保持脚本除 `pycryptodome` 外零第三方依赖，不强制引入 `requests`）。

### 6.3 Trae 授权（若 Q1 纳入）
- 用 Python 标准库 `cryptography`? —— 注意：当前 `extract_tokens.py` 只依赖 `pycryptodome`，而 `pycryptodome` **支持 ECC P-256 密钥生成与 ECDSA 签名**（`Crypto.PublicKey.ECC.generate(curve="P-256")`、`Crypto.Signature.DSS.new(key, mode='rfc6979')` 或 `mode='det'` 指定 SHA-256）：
  - 需要确认生成的签名编码格式：Trae 官方 Node `crypto.sign("sha256", ...)` 产生的是 **DER 编码签名**；`pycryptodome` 的 `DSS.new(key, mode="fips-186-3")` 默认输出 **DER**（`encode_to_signature` 返回 r||s raw，`fips-186-3` 模式签名是 DER，`Crypto.Signature.DSS` 文档里 `encode_to` 细节在实现时用 `cryptography` 或手写 30 行 ECDSA P-256 纯 Python 也可控）。
  - **更稳妥的选择**：App 侧用 Java JCA `SHA256withECDSA`（天然 DER，已确认）；PC Python 侧由于只需 AuthCode 兑换（**不签名、只要公钥**），**PC 授权当场根本不需要算 `DeviceProof`**！只有以后 Python 脚本自己拿 RT 去 refresh 时才需要签名。我们脚本授权后把 token 交给 App，App 用 JCA 自签续期即可 → **PC 脚本连 ECDSA 签名都不用写**，用 `pycryptodome` 的 `ECC.generate` 生成密钥对并导出 PKCS#8 / SPKI PEM 就完事（若 pycryptodome PEM 导出格式有差异，可在 Python 里用标准 `ssl`/`base64` 或纯 Python P-256 定点运算导出标准 ASN.1 PEM，实现时 M0 验证与 Java 互验通过）。
  - PC 本地回调服务器：`ThreadingHTTPServer(("127.0.0.1", port), Handler)` 跑在 daemon 线程；主线程同时 `queue.Queue` 接收 stdin 粘贴的回调 URL（daemon 线程阻塞 `sys.stdin.readline()` 投入队列）与超时检查，先到先用。

---

## 7. Android App 代码改动清单（文件级）

> 遵守现有工程约束：`TraeStatus` 不加子类（`MainActivity` `when` 穷尽）；`TraeApi.kindOf` 顺序（设备去重→已签到→限流→参数→鉴权→其它）不动；`alreadyHandled` 逻辑不改；`WbCheckinGate` 保留；release 开 R8 且 `proguard-rules.pro` 保留 Worker 构造器。

### 7.1 网络与数据层
| 文件 | 改动内容 |
|---|---|
| `network/ApiClient.kt` | `HttpResult(code, body, headers: Map<String,String> = emptyMap())`（key 统一小写，至少收录 `www-authenticate`、`retry-after`、`x-request-id`）；新增 `getRaw(url, extraHeaders, connectMs, readMs)`；`postRaw` 增加带默认值的超时参数（用 `client.newBuilder()` 派生共享连接池的实例）；非 2xx 照常返回 `HttpResult` 不抛异常。 |
| `data/TokenStore.kt` | `WbAccount`/`TraeAccount` 加 §3.2 新字段（全带默认值），`read*`/`save*` 序列化补齐；新增 `patchWbAccount(id, block)` / `patchTraeAccount(id, block)` 原子局部更新；`addWbAccount`/`addTraeAccount` 扩展新字段并支持指定 `targetAccountId`（原位重授）与显式是否覆盖 `device/machineId`；保留旧字段反序列化兼容。 |
| 新增 `data/AuthImportParser.kt` | 纯 Kotlin 解析单对象 / `{"accounts":[...]}` / 数组三种导入格式，输出结构化账号项与逐项错误；过滤 `$wbEncrypted` 与空 token；供 `MainActivity.addAccounts` 调用（替代现在写死的两个 `if (json.has(...))`）。 |
| `AndroidManifest.xml` + `res/xml/network_security_config.xml` | 加 `android:allowBackup="false"`、`android:networkSecurityConfig="@xml/network_security_config"`（仅放行 `127.0.0.1`）。无需新增权限（`INTERNET` 已有）。 |

### 7.2 OAuth 与加密（新包 `com.example.checkin.oauth`，放纯逻辑便于 JUnit）
| 文件 | 职责 |
|---|---|
| 新增 `oauth/WbOAuthClient.kt` | 常量（CN API `https://copilot.tencent.com`、platform `workbuddy`、版本 UA `5.13.2` / `2.185.0`）、`startSession()`、`pollTokenOnce(session)`、`fetchAccount(access, state)`、`buildAuthorizeUrl(...)`、官方码表（`11217` pending、`12151` account pending、`12005/11212/11216` fatal）。返回密封类结果，不直接碰 Android UI。 |
| 新增 `oauth/TraeOAuth.kt`（若纳入） | PKCE（48B base64url + S256）、授权 URL 构造、`parseCallback`（二次编码兼容、`authCodeInfo`/`refreshToken`/`userJwt` 双形态、探测请求识别）、`exchangeAuthCode`（带 `DeviceInfo` 与 `x-cloudide-token: ""` 头，解析 `ResponseMetadata.Error.Code` 字符串码）。 |
| 新增 `oauth/TraeDeviceProof.kt`（若纳入） | JCA 生成 P-256 密钥对与 PEM 导入导出、`buildDeviceInfo(...)`、`signDeviceProof(...)`（`SHA256withECDSA`，path 与请求严格一致）。全部纯 JCA，`testDebugUnitTest` 可直接跑。 |

### 7.3 API、续期与签到引擎
| 文件 | 改动内容 |
|---|---|
| `worker/WorkBuddyApi.kt` | `refreshToken` 改为返回 `WbRefreshResult`（保留内部兼容 helper 也行，但建议直接改干净并同步改 2 个调用点）；新增 `classifyWbFailure(resp, json)`（识别数字/字符串 `12153`、`session revoked`、`refresh token revoked`、`Offline user session not found`、`WWW-Authenticate`）；新增 `buildBizHeaders` / `deviceTokenHeader`；`parseJson`、`expiresWithinDays`、`isAuthFailure` 保留。 |
| `worker/TraeApi.kt` | **不动** `TraeStatus` / `TraeClaim` 子类与 `kindOf` 顺序；把 `companion object exchangeToken(...)` 返回值升级为独立密封类 `TraeExchangeResult`（`Success` / `Revoked(code,msg)` / `NeedDeviceProof` / `DeviceMismatch(code,msg)` / `Transient(msg)`）：有 `devicePriv` 时走新端点 `/trae/api/v3/oauth/ExchangeToken` + `DeviceInfo` + `DeviceProof` + `x-cloudide-token: ""` 头；无私钥老凭据回退旧请求并在失败文案提示重授权以补齐设备证明。同步更新 `TraeWorker` 与 `MainActivity` 两处 `exchangeToken` 调用。 |
| 新增 `worker/AccountAuthGate.kt` | 按 `accountId` 的 `Mutex` 池 + `withWbAuthLock` / `withTraeAuthLock`（内部二次读库比对 RT 是否已被别人换过），与 `WbCheckinGate` 的关系明确：`WbCheckinGate` 继续串行批量手动/定时大流程，单账号操作走 `AccountAuthGate` 且刷新统一走 `WbAuthService`，不互相嵌套抢锁（统一锁顺序：先全局 `WbCheckinGate`（若在大流程内）后账号锁，严禁反向嵌套）。 |
| 新增 `worker/WbAuthEngine.kt` / `worker/TraeAuthEngine.kt` | 收拢续期（单飞、原子写回、12153 分类、超时纪律）与单账号签到核心逻辑（从 `WorkBuddyWorker.signIn` / `TraeWorker.signIn` 抽出来共用，传 `origin/manual` 标记），让 Worker 与「单账号签到 / 授权后自动验证」复用同一份实现，杜绝口径漂移。 |
| `worker/WorkBuddyWorker.kt` / `TraeWorker.kt` | 遍历账号时跳过已隔离账号（不发网络请求）；把 `active`（未隔离）子集传给 `scheduledRunStatus`；`FATAL` 里识别 `SessionRevoked` / `Trae 20101` 并落库 `authState` 与精确文案；定时链通知按 §5.2 去重，成功通知保持全发。 |

### 7.4 UI 层
| 文件 | 改动内容 |
|---|---|
| 新增 `ui/AuthorizeDialog.kt`（或 `oauth/` 下 Android 侧辅助类） | 承担 WB 授权进度浮层（取消 / 复制链接 / 立即查询）、Trae WebView 授权对话框（拦截 `127.0.0.1` + 复制链接 + 粘贴回调输入框）。把这部分移出 `MainActivity`，避免主 Activity 超过 1600 行。 |
| `MainActivity.kt` | ① 添加面板加「浏览器授权添加账号」入口；② `addAccounts()` 改用 `AuthImportParser`；③ 卡片加「重授 / 管理」入口与 `authState != active` 红色状态展示；④ 重授权结果 `uid` 归属核对弹窗；⑤ WB 授权轮询用 `lifecycleScope.launch` 跨后台持续轮询；⑥ `queryCredits` 与手动续期统一改走 `WbAuthService` / `TraeAuthService`，12153 时弹窗里直接显示具体吊销原因 + 「点此重新授权」可点击项；⑦ `renderOverview` 增加「N 个账号需重新授权」提示分支。 |
| `proguard-rules.pro` | 现有规则已 keep `data.**`、`network.**`、`worker.**`；若新建 `oauth` 包被 R8 裁剪且无反射调用，一般无需 keep，但为稳妥加一条 `-keep class com.example.checkin.oauth.** { *; }`（包很小，体积影响可忽略）。 |

---

## 8. 测试与验收计划（数字与结论全部实测定标）

### 8.1 JVM 单元测试（新增，纯逻辑不碰 Android 框架）
1. `WorkBuddyAuthErrorTest`
   - `12153` + `refresh token revoked` / `session revoked`（用本机真实原文 `12153:refresh token failed:idsvc token: invalid_grant: session revoked (http 401)`）/ `Offline user session not found` / 未知 msg / `code` 为字符串 `"12153"` → 全部归入 `SessionRevoked` 且原因枚举正确。
   - HTTP 401 HTML（`parseJson == null`）→ 不直接判 revoked，走 refresh 求证；refresh 网络超时 → `Transient` 而非 `Revoked`。
   - `WWW-Authenticate` 带 `Session has been revoked` → 线索识别正确。
2. `WorkBuddyOAuthParserTest`
   - `auth/state` 响应解析与 `authUrl` 装饰（不丢原 query、补 `version`/`loginSessionId`/可选 `force_login`）。
   - `11217` pending、`12151` account pending、`11216` fatal、`code=0` 后缺 `refreshToken` 的兜底与报错。
3. `TokenRefreshSingleFlightTest`
   - 两个协程同时拿 `RT0` 调刷新：模拟第一个写回 `RT1` → 第二个进锁后重读到 `RT != RT0` → **验证 fake transport 收到 `RT0` 的次数恰好为 1 次**。
   - 模拟「刷新读超时」→ 断言**没有第二次重发旧 RT**。
4. `TraeOAuthAndProofTest`（若纳入 Trae）
   - PKCE challenge 等于 verifier 的 SHA256 base64url；回调双重编码 `authCodeInfo` 解析正确；无凭据探测参数不触发成功。
   - 用公钥 `X509EncodedKeySpec` 对 `SHA256withECDSA` 签名验签通过（证明 DER 与签名串 `\n` 拼接无误）。
5. `AuthImportParserTest`
   - 旧单账号 JSON、批量 `accounts` 格式、非法 `$wbEncrypted` 拦截、字段默认值填充。

### 8.2 M0 预验证（动工前 / 动工第一步的小实验，不改用户正式数据）
1. 用本机未登录态 token 以外的接口行为验证：
   - 带过期/有效 `Authorization` 调 `token/refresh` 的行为差异（决定 refresh 头里是否带 Bearer）。
   - `force_login=1` 在 `www.workbuddy.cn/login` 授权页是否生效（打开页面人工观察是否强制出现登录方式选择）。
2. Trae 专项（若纳入）：
   - `17388` 与随机端口回调可达性；
   - **新随机 `device_id` 经 `/authorization` 登记后 `status`/`claim` 是否仍 9074**（决定 Trae 设备号默认策略的生死实验）。
3. PC 调 Turing SDK 已实测通过（len 1234），M0 只需补进脚本封装并验证 exe 路径推导。

### 8.3 真机联调验收清单（M4）
1. **独立性验证**：PC 授权账号 A 导入 App → 比较 App 内 AT/RT 的 JWT `sid` 与桌面端当前登录的 JWT `sid` **不同**（只看 `sid` 与哈希前缀，不打印 token）→ 在桌面端正常切换账号登录别的号 → App 内账号 A 查询积分与手动签到仍成功、RT 不被顶掉。
2. **12153 复现与隔离验证**（在明确授权的测试号上执行）：用已被轮换过的旧 RT 调一次 refresh 制造 `12153` → App 下轮签到立即把该账号标为「登录会话已吊销」，卡片与弹窗显示具体原因和「重新授权」按钮；其余健康账号照常签到；`RunStateStore` 未因此记 `FAILED`，次日首开 App **不会**触发针对死号的全平台补签。
3. **重授权闭环**：在该 revoked 卡片上点「重新授权」→ 浏览器扫码登录原账号 → `uid` 匹配原位覆盖 → 卡片恢复 active 并当场完成一次手动签到验证成功。
4. **防串号验证**：在账号 A 卡片点「重新授权」但故意登录 B 号 → App 弹出归属不一致提示，选「作为新账号添加」后 A 卡数据未被改动。
5. **App 纯手机授权长期观察**：不带 Turing token 的纯手机授权会话连续观察 ≥48 小时（至少跨 2 次定时签到），记录是否出现上游风控吊销；同时对比 PC 带 Turing 授权导入的会话表现（如实报告观察样本与天数，不夸大结论）。
6. **构建与签名**：`gradlew.bat testDebugUnitTest assembleDebug assembleRelease` 全过；`apksigner verify --print-certs` 确认 release SHA-256 与 v1.5.1 完全一致；`versionCode=10` 覆盖安装测试机正常升级且旧账号凭据无损保留。

---

## 9. 实施里程碑（按里程碑推进，验收后你再决定是否 commit）

按项目约定：全程不擅自 `git commit` / `push`；文档与代码改动留在工作区供你查验，里程碑完成后可给建议提交命令。

| 里程碑 | 内容 | 交付/验收标志 |
|---|---|---|
| **M0** | 跑完 §8.2 的 3 组预实验，敲定 Trae 设备号策略、refresh 头细节、`force_login` 参数 | 实验结论记录到本文档附录（实测数据） |
| **M1** | `extract_tokens.py`（WB/Trae 浏览器授权、`auth_store.json`、Turing 生成接入、原子写库）+ `.gitignore` + `run.cmd`（菜单与透传，ASCII/CRLF/BOM 校验） | PC 上真机授权 2 个测试账号成功，桌面端当前登录不受影响 |
| **M2** | App 数据模型与网络层（`TokenStore` 新字段与 `patch*`、`ApiClient` GET/响应头、`AuthImportParser`、`WorkBuddyApi` 12153 分类与 `WbRefreshResult`、单飞防重放 `WbAuthService`）+ JVM 单测 | `gradlew.bat testDebugUnitTest` 全绿 |
| **M3** | App 授权入口与 UI（WB 系统浏览器轮询授权、Trae 授权页（若纳入）、重授权归属核对、卡片重授/单账号签到、失效隔离与概览/通知联动） | `assembleDebug` 安装真机走通 §8.3 用例 1~4 |
| **M4** | ≥48h 独立会话稳定性观察、README / CHANGELOG 更新（修改前先 Read）、版本号升 `1.6.0` (`versionCode 10`)、Release 构建与签名核对 | 交付验收总结与建议 commit 分组 |

---

## 10. 参考资料来源清单

1. **本机文件与实测**（2026-12-29）：
   - `D:\Program Files\WorkBuddy\versions\5.13.2\resources\app.asar`：`ExternalLinkAuthenticationProvider`、`AccountScopedExternalLinkAuthenticationProvider`、`revokeReplacedSession`、`AuthStateHeaderComposer` / `WorkbuddyAuthStateHeaderProvider`、`outbound-headers.js`（`X-Device-Token` / `X-Device-Token-Error` 三场景与超时策略）、`SessionPresenceService`（`/v2/plugin/auth/sessions/report`、`heartbeat`）。
   - 本机实调 `POST https://copilot.tencent.com/v2/plugin/auth/state?platform=workbuddy` 返回 `code=0` + `state`/`authUrl`；本机 `WorkBuddy-app.exe` 在 `ELECTRON_RUN_AS_NODE=1` 下调 `turing-sdk` 成功返回 1234 字符 `v3:` token。
   - `D:\Program Files\Trae CN\resources\app\out\main.js` 与 `product.json`：`buildLoginUrl`（`/authorization` 参数、`vet()` PKCE）、`exchangeTokenByAuthCode` / `exchangeTokenByRefreshToken` / `_buildDeviceInfo` / `yet()`（ECDSA P-256 签名串）、`getDeviceKeyPair`/`saveDeviceKeyPair`（`iCubeAuthInfo://icube-dc:<did>` 存 `privateKeyPEM`/`publicKeyPEM`）、`_refreshTokenPromises` 单飞、`product.json` `iCubeApp.authConfig`（`ono9krqynydwx5`）。
   - 本机 WorkBuddy 5.13.2 签到裸请求不带 `X-Device-Token` 返回 `code=0`；12-28 切号日志 `revokePreviousSession=true` 与 `12153 ... invalid_grant: session revoked` 真实报错。
2. **GitHub 公开项目与 issue**：
   - `misakano7545/workbuddy2api-panel`：`internal/panel/login.go`、`internal/loginsite/loginsite.go`、`internal/upstream/headers.go`、`internal/upstream/device_token.go`、`scripts/device-token/generate.cjs`；issues #199（`platform=CLI` / `product=cli` 批量吊销）、#257（`X-Client-*` 与 `X-Device-Token` 注入）、#438（无设备令牌会话被 revoke、token-issue 带 token 与文件新鲜度对照实验）、#443（363 次请求后失效与带 `x-device-token` 对照）、#447（令牌长度波动与 64KB 上限）。
   - `yreidev/workbuddy2api-panel` issue #22（RT 一次一换、超时重试与两步落盘导致重放吊销、各自独立扫码生成独立会话）、`magicapple123/workbuddy-shift` issue #89（多副本 RT 轮换互顶审计）、`magpie-community/plugins` issue #2156、`l0ne-6/workbuddy-daily` issue #71、`dingminhua/dsh-connect-workbuddy` issue #439。
   - `L0NE-6/WorkBuddy-Daily`：`workbuddy_login.py`（`/v2/plugin/login/send-sms`、`token` 短信接口与 JWT `typ`/`iss` 校验，可作为不打开浏览器的备选短信登录参考）。
   - `L0NE-6/Trae-AutoCheckin`：`trae_sms_login.py`（PKCE 授权 URL、`x-cloudide-token: ""` 头、`authCodeInfo` 二次编码解析、`ResponseMetadata.Error` 解析）。
   - `Liqevu324/trae-checkin-android`：`ARCHITECTURE.md`、`LoginActivity.java`、`TraeApi.java`（Android WebView 拦截 `127.0.0.1` 回调、设备身份与 `machine_id` 不变量；注意其 `auth_from=solo`/`req_source=2`/`0.1.43` 是 SOLO 线口径，不与本项目 IDE 线混用）。

---

## 11. 已拍板结论（2026-12-29 用户确认全部通过）

- **Q1 = A**：WorkBuddy 与 Trae 都做独立浏览器授权；顺带修 Trae `exchangeToken` 漏读 `ResponseMetadata.Error` 与缺 `DeviceProof` 的问题。
- **Q2 = 认可**：本地多账号库 `auth_store.json`（已加 `.gitignore`）按 `uid` 累积，导出支持单账号扁平与 `{"accounts":[...]}` 批量格式，保留 `--loop`。
- **Q3 = A**：WorkBuddy 默认改为「只在 401/鉴权失败时被动 refresh」，不再提前 7 天主动刷。
- **Q4 = 认可**：PC 授权现场生成新鲜 Turing token 带在 `auth/state`/`auth/token`；App 默认不发过期留档 token（给手动开关），也不伪造 `X-Device-Token-Error`。
- **Q5 = A**：App 端 Trae 授权用 WebView 截获 `127.0.0.1` 回调 + 复制链接/粘贴回调兜底。
- **Q6 = 认可**：成功通知一律发；12153 吊销仅在新发生时通知 1 次，定时链后续跳过不重复轰炸（手动操作仍当场反馈）。
- **Q7 = 认可**：本期先 `allowBackup=false` + 应用私有沙箱存私钥（不加 Keystore 加密），版本 `1.6.0`（`versionCode 10`）。
- **提交约定**：用户授权按主要里程碑做本地 git commit（可合并紧密相关改动），不执行 git push。
- **补充问答已答**：桌面端会话与独立浏览器会话为两条不同 `sid`/RT 链，机制上可共存不互顶；Trae 专属设备身份 = 独立登录链 + 专属设备号/密钥对（目标同时避开顶号与 9095 单机设备名额，新设备号实机签到表现待真机验证）。

---

## 12. M0 / M1 实测记录（2026-12-29，全部为实测结果）

1. **Python 与 Java 17 密钥/签名互通**：PyCryptodome `ECC.generate("P-256")` 用 `use_pkcs8=True` 导出 `-----BEGIN PRIVATE KEY-----`（PKCS#8，约 240 字符）和 SPKI 公钥 PEM；`DSS.new(key, mode="fips-186-3", encoding="der")` 配 `SHA256` 生成 DER 签名，JDK 17 `KeyFactory("EC")` + `Signature("SHA256withECDSA")` 验签返回 `true`（实测）。
2. **Trae `DeviceProof` 被真实服务端认可**：用新生成的随机 16 位 `device_id` + 新密钥对 + 假 RT 调 `/trae/api/v3/oauth/ExchangeToken`（`api.trae.cn`）与 `/cloudide/api/v3/trae/oauth/ExchangeToken`（`api.trae.com.cn`），两端都返回 HTTP 401 `Code="20101"`（`refresh token is invalid`），**未出现 `20405`（缺设备证明）或 `10101`（参数无效）** → 证明 `DeviceInfo` 结构与 ECDSA 签名格式/path 拼串已被服务端接受；假 RT 走完整参数校验才报 `20101`（实测）。
3. **Trae 错误包结构**：`ExchangeToken` 失败返回 `{"ResponseMetadata":{"Error":{"Code":"<字符串码>","Message":"...","StandardCode":"..."}}}`（HTTP 400/401），`Code` 是字符串（实测）。本机 Trae 版本已从旧记忆更新为 `appVersion=3.4.45`、`tronBuildVersion=2.3.125734`，脚本改为动态读取 `product.json`（实测）。
4. **Turing 与 WB 授权发起实测**：重构后的 `wb_turing_token()` 通过 `ELECTRON_RUN_AS_NODE=1 WorkBuddy-app.exe -e` 实测生成 `v3:` token（1238 字符）；带脚本完整官方头族 + 该新鲜 token 实调生产 `auth/state?platform=workbuddy` 返回 HTTP 200 `code=0`（实测）。
5. **自动化测试**：新增 `tests/test_extract_tokens.py`（12 项，纯标准库 unittest，全临时目录不碰真实凭据），覆盖 WB 四步授权（含「先落盘再拉账号资料」断言、11217 pending、12005 终态、无 Turing 降级）、Trae 真实 loopback 端口（探测请求不误触发、端口被占自动回退）、二次编码回调解析、端到端模拟浏览器授权入库、字符串错误码拦截；另对 `run.cmd` 在隔离临时目录做 5 个菜单分支 + 参数透传 + 失败不拷旧凭据验证，全部通过（实测）。

## 11.1 原始确认项（已全部通过，存档）

- **Q1（平台范围）**
  - **A（推荐）**：WorkBuddy + Trae 都上「单账号浏览器授权」；同时修掉 Trae `exchangeToken` 不读 `ResponseMetadata.Error` 与缺设备证明的隐患。
  - **B**：本期只做 WorkBuddy 的独立授权 / 12153 / `X-Device-Token`；Trae 只做错误提示细分，不动 Trae 授权。

- **Q2（PC 端导出与存储交互）**
  - 是否认可：`--auth wb/trae` 独立授权结果自动按 `uid` 累积到脚本目录的 `auth_store.json`（已加 `.gitignore`），导出 `checkin_auth.json` 支持单账号扁平格式与 `{"accounts":[...]}` 批量格式，App 导入器同时兼容两者？是否保留 `--loop` 连续加号？（默认：认可，保留 `--loop`。）

- **Q3（WorkBuddy RT 主动续期节奏）**
  - **A（推荐）**：默认改为「只在 401/鉴权失败时被动 refresh」（AT 实测 28 天，越少轮换越安全）。
  - **B**：保留现状 7 天内过期主动刷（每 ~21 天换一次 RT）。
  - **C**：折中改为 2 天内过期才主动刷。

- **Q4（`X-Device-Token` 默认策略）**
  - 是否认可：**PC 浏览器授权时现场生成新鲜 Turing token 并带在 `auth/state` / `auth/token` 上；App 默认后续请求不带过期留档 token（导入面板提供手动开启开关），App 纯手机授权默认不带 token 也不伪造 `X-Device-Token-Error`。**（默认：认可。）

- **Q5（App 端 Trae 授权页载体，仅 Q1=A 时相关）**
  - **A（推荐）**：WebView 内嵌打开并自动截获 `127.0.0.1` 回调（无需真监听端口），附「复制链接去系统浏览器」「粘贴回调链接」兜底。
  - **B**：纯系统浏览器 + App 临时监听 `127.0.0.1:<port>` + 粘贴回调兜底（不用 WebView，但部分手机浏览器对跳 `127.0.0.1` 有限制，较依赖手动粘贴）。

- **Q6（已隔离死号的自动通知频率）**
  - 是否认可：**成功通知保持一律发；确认 `12153` 吊销后，只在「新变为吊销状态」时发 1 次明确通知，之后定时链跳过该账号不再重复发同一条失败通知（手动点签到/重授仍当场反馈）？**（默认：认可。）

- **Q7（凭据私钥本地加密与版本号）**
  - `Trae` 设备私钥在 DataStore 中：本期先做 `allowBackup="false"` + 应用私有沙箱（不加 Keystore 加密，减少改动面），版本号定 **`1.6.0`（versionCode 10）** —— 是否同意？

---

## 13. M2~M4 实现与构建核对记录（2026-12-29）

- 里程碑本地 commit（均未 push）：
  - `e7c6a0b` M1 电脑端浏览器独立授权脚本与凭据库
  - `5f08526` M2 App 数据/网络/12153 识别/单飞续期与 Trae DeviceProof
  - `092e310` M3 App 浏览器授权入口、重授归属保护、单号隔离与管理界面
  - M4 版本 `1.6.0`（`versionCode 10`）、README/CHANGELOG、Release 构建与签名校验（本次提交）
- 实现中的关键实测结论（对原方案细节的两处收敛）：
  1. **WorkBuddy refresh 请求头**：保持线上已验证「不带 `Authorization`，只发 `X-Refresh-Token` + `X-Auth-Refresh-Source: plugin`」的口径，不拿真实用户 RT 去冒险试验 Bearer 头。Q4 的「PC 授权实时带 Turing」已落实；App 端留档 `device_token` 默认不发（全局开关在添加面板底部）。
  2. **失效隔离粒度**：`authState` 分 `REVOKED` / `EXPIRED`（确认死链，自动签到直接跳过且不影响 `scheduledRunStatus`）与 `NEEDS_REAUTH`（非 12153 续期被拒，UI 提示重授但不永久屏蔽自动签到，可自愈），防止边缘网关裸 401 把健康号误隔离。
- 自动化构建核对结果（实测）：
  - JVM 单测非缓存重跑 **53 项，0 失败、0 错误、0 跳过**；Python 脚本 12 项离线测试通过。
  - `assembleRelease`（R8 + lintVitalRelease）通过，零 Kotlin 编译警告；`mapping.txt` 确认 `WorkBuddyWorker`、`TraeWorker`、`MainActivity` 未被混淆改名。
  - Release APK `versionCode=10`、`versionName=1.6.0`，签名证书 SHA-256 为 `5ac0c9ab377f853fe0b1974a2d33e1fef6c0dbef0d1d3334e6cdf17adb91e164`，与 v1.5.1 完全一致。
  - 产物：`release/Auto_Checkin-v1.6.0-release.apk`（已签名，`release/` 不入库）。

### 待真机人工验收清单（需要本人扫码/收短信，无法离线代做）

1. 手机覆盖安装 `release/Auto_Checkin-v1.6.0-release.apk`（确认签名一致可直接覆盖，旧账号保留）。
2. WB 添加新号：App「添加账号 → 浏览器授权添加 WorkBuddy 新账号」扫码登录 → 核对与桌面端 `sid` 不同，桌面端切一次号后该新号仍正常签到。
3. 单号重授：对现有老号点「管理 → 浏览器重新授权」扫原账号 → 卡片原位更新（编号不变）且状态恢复；再试一次故意登成别的号 → 确认弹窗不冲掉原卡。
4. Trae 新专属设备号：在 App 内用「浏览器授权」登一个测试 Trae 号 → 看只读验证返回 `code=0` 还是 `9074`，次日实际 `claim` 验证是否避开 9095 与 9074。
5. 持续观察 ≥48h：对比「App 纯手机 WB 授权（无 Turing）」与「PC 带 Turing 授权导入」会话是否被上游风控清退。

## 14. 真机首轮验证结果与 Trae 授权页体验优化（2026-12-29 实测）

- **WB 独立会话实测成立**：用户实测两次浏览器授权分别登录 `123`（尾号1161）与 `momo`（尾号2102），与桌面端当前登录 `momo`（`sid` 前缀 `b909cac5`）对比：两个浏览器授权会话的 JWT `sid` 前缀分别为 `7b7fa93e`、`5f264514`（彼此不同，也均不同于桌面端 `sid`），AT/RT 字符串均不相同；其中 `momo` 的 `sub` 虽与桌面端相同但 `sid` 不同 → **证明同账号独立浏览器授权确实产生独立会话链**。两个号只读 `checkin-activity-status` 均返回 `HTTP 200 code=0 today_checked_in=true`（之前 12-28 被切号吊销的 `123` 账号经重新独立授权后完全复活）。
- **Trae 独立授权与专属设备号实测**：用户授权同一 Trae 账号（`uid 4325950461583098`），新 AT/RT 与桌面端字符串不同；新专属设备号 `3220632150168613`（区别于桌面端 `2179703765488332`）调只读 `status` 返回 `code=0`（无 `9074`）。今日该号已签，次日 `claim` 是否避开 9095 待未签状态实测。
- **Trae 授权页源码核对结论**（`www.trae.cn` 授权页懒加载 chunk `authorization/page.f7640ec6b9.js`）：页面显示的「欢迎回来」本机账号来自 `www.trae.cn` 网页 Cookie 会话，无公开 URL 参数可跳过确认卡（内部 `sso_login_success` 参数会静默授权当前网页账号，禁止使用）；「使用其他账号登录」会先注销网页 Cookie 会话；带 PKCE 时绿色按钮文案虽为「登录并打开 TRAE」，实际 `e7` 执行的是跳转 `http://127.0.0.1:<port>/authorize` 本地回调，不拉起桌面客户端。
- **优化落地**：电脑 `extract_tokens.py --auth trae` 默认优先用 Edge `--inprivate` / Chrome `--incognito` 无痕窗口打开（不带旧 Cookie、不顶日常浏览器网页登录态；`--normal-browser` 可切回普通窗口）；App Trae WebView 每次授权前仅清理 App 沙箱内 WebView Cookie/存储（不影响外部手机浏览器）并拦截非 `http(s)` 外部协议跳转防白屏。对应单测已补（Python 14 项、JVM 54 项全过），Release 重打包并核对签名一致。
