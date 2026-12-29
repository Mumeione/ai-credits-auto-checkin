#!/usr/bin/env python3
"""Trae / WorkBuddy 凭据提取与单账号浏览器独立授权工具。

两种模式：
1. 默认（无参）：从电脑桌面端「当前登录态」提取凭据，写 checkin_auth.json（与旧版一致）。
2. --auth wb / --auth trae：为单个账号走独立的官网浏览器授权（不读桌面端当前登录态），
   每个账号拿到独立会话/RT 链，按账号存入本地 auth_store.json，再导出 checkin_auth.json。
"""
import argparse
import base64
import hashlib
import http.client
import http.server
import json
import os
import queue
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import webbrowser

# ---------- Trae 解密常量（来自 trae-check 项目） ----------
HEADER = bytes([116, 99, 5, 16, 0, 0])
LEFT_SECRET = bytes([82, 9, 106, 213, 48, 54, 165, 56, 191, 64, 163, 158, 129, 243, 215, 251, 124, 227, 57, 130, 155, 47, 255, 135, 52, 142, 67, 68, 196, 222, 233, 203, 84, 123, 148, 50, 166, 194, 35, 61, 238, 76, 149, 11, 66, 250, 195, 78, 8, 46, 161, 102, 40, 217, 36, 178, 118, 91, 162, 73, 109, 139, 209, 37])
RIGHT_SECRET = bytes([31, 221, 168, 51, 136, 7, 199, 49, 177, 18, 16, 89, 39, 128, 236, 95, 96, 81, 127, 169, 25, 181, 74, 13, 45, 229, 122, 159, 147, 201, 156, 239, 160, 224, 59, 77, 174, 42, 245, 176, 200, 235, 187, 60, 131, 83, 153, 97, 23, 43, 4, 126, 186, 119, 214, 38, 225, 105, 20, 99, 85, 33, 12, 125])

# 服务端认得的设备号来源：storage.json 里 iCubeAuthInfo://icube-dc:<16 位数字>
DC_KEY_PREFIX = "iCubeAuthInfo://icube-dc:"

try:
    from Crypto.Cipher import AES  # pycryptodome
except ImportError:
    sys.exit("需要 pycryptodome: pip install pycryptodome")


def sha512(data: bytes) -> bytes:
    return hashlib.sha512(data).digest()


def jwt_payload(token: str) -> dict:
    """读 JWT payload（不校验签名），仅用于提取稳定账号 ID 与展示名。"""
    try:
        parts = token.split(".")
        if len(parts) < 2:
            return {}
        seg = parts[1] + "=" * (-len(parts[1]) % 4)
        data = json.loads(base64.urlsafe_b64decode(seg))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def decrypt_trae(encoded_b64: str) -> dict:
    envelope = base64.b64decode(encoded_b64)
    if len(envelope) <= 38 or envelope[:6] != HEADER:
        raise ValueError("无效的 Trae 凭据信封")
    random_key = envelope[6:38]
    secret = bytes(l ^ r for l, r in zip(LEFT_SECRET, RIGHT_SECRET))
    derived = sha512(sha512(random_key) + secret)
    key, iv = derived[:16], derived[16:32]
    plaintext = AES.new(key, AES.MODE_CBC, iv).decrypt(envelope[38:])
    plaintext = plaintext[:-plaintext[-1]]  # 去除 PKCS7 填充
    digest, payload = plaintext[:64], plaintext[64:]
    if digest != sha512(payload):
        raise ValueError("HMAC 校验失败")
    return json.loads(payload.decode("utf-8"))


def find_trae_storage() -> str:
    appdata = os.environ.get("APPDATA", "")
    candidates = [
        os.path.join(appdata, "Trae CN", "User", "globalStorage", "storage.json"),
        os.path.join(appdata, "TRAE SOLO CN", "User", "globalStorage", "storage.json"),
        os.path.join(appdata, "Trae", "User", "globalStorage", "storage.json"),
    ]
    for p in candidates:
        if os.path.exists(p):
            return p
    sys.exit("找不到 Trae storage.json，请确认已登录 Trae 桌面端")


def trae_device_id(storage: dict) -> str:
    """
    取服务端认得的 Trae 设备号：**16 位纯数字的 Aha 设备号**。

    为什么不能用 telemetry.devDeviceId：那是 UUID 格式的**旧**设备号。
    本机 storage.json 里有 `has_device_id_updated_to_aha = true`，
    说明客户端已经迁移到 Aha 设备号；而服务端按**注册指纹**校验 device id，
    UUID 不被识别为已注册设备，会被当成陌生设备更严格限流
    （签到接口表现为 9074「参与用户太多」）。
    正确来源是 `iCubeAuthInfo://icube-dc:<16 位数字>` 这个 key 的后缀。
    """
    for key in storage:
        if key.startswith(DC_KEY_PREFIX):
            suffix = key[len(DC_KEY_PREFIX):]
            if suffix.isdigit():
                return suffix
    # 兜底：未迁移到 Aha 的老客户端可能没有 dc key，退回 devDeviceId（UUID，可能被限流）
    return storage.get("telemetry.devDeviceId", "")


def masked_phone_hint(raw: str) -> str:
    """把客户端已脱敏/未脱敏的手机号归一成展示尾号（如 `138**88`），不保留完整号码。"""
    s = str(raw or "").strip()
    if not s:
        return ""
    if "*" in s:
        left = "".join(c for c in s.split("*", 1)[0] if c.isdigit())
        right = "".join(c for c in s.rsplit("*", 1)[-1] if c.isdigit())
        if left and right:
            return left + "**" + right[-2:]
        if right:
            return "**" + right[-2:]
    digits = "".join(c for c in s if c.isdigit())
    if len(digits) >= 7:
        return digits[:3] + "**" + digits[-2:]
    if len(digits) >= 4:
        return "**" + digits[-2:]
    return ""


def extract_trae() -> dict:
    with open(find_trae_storage(), encoding="utf-8") as f:
        storage = json.load(f)
    auth = decrypt_trae(storage["iCubeAuthInfo://icube.cloudide"])
    device_id = trae_device_id(storage)
    if not device_id:
        sys.exit("storage.json 中找不到可用设备号（icube-dc 或 telemetry.devDeviceId）")
    access = auth.get("token") or auth.get("accessToken", "")
    claims = jwt_payload(access)
    claim_data = claims.get("data") if isinstance(claims.get("data"), dict) else {}
    account = auth.get("account") if isinstance(auth.get("account"), dict) else {}
    # 稳定身份：storage 里的 auth.userId 与 JWT payload.data.id 是同一个 16 位数字
    user_id = str(auth.get("userId") or claim_data.get("id") or "")
    return {
        "trae_access": access,
        "trae_refresh": auth.get("refreshToken", ""),
        # 16 位纯数字设备号；App 的 x-device-id 直接用它
        "trae_device": device_id,
        # 客户端指纹的另一半：App 目前只发 x-device-id，
        # 这个值一并留档，供后续需要 X-Machine-Id 时使用（导入时会被忽略）
        "trae_machine_id": storage.get("telemetry.machineId", ""),
        "trae_expired_at": auth.get("expiredAt", ""),
        # 展示/去重元数据（旧版 App 会忽略未知字段，不影响兼容）
        "trae_user_id": user_id,
        "trae_nickname": str(account.get("username") or ""),
        # 手机号仅输出脱敏提示（如 `138**88`），不输出完整手机号
        "trae_phone_hint": masked_phone_hint(account.get("nonPlainTextMobile", "")),
    }


# ---------- WorkBuddy 本地凭据解密 ----------
# 5.13.x 起 WorkBuddy 不再把 accessToken / refreshToken 明文写进 workbuddy-desktop.info，
# 而是写成 {"$wbEncrypted":1,"envelope":"..."}（AES-256-GCM，suite 1）。
# 直接把这个对象丢给脚本会得到 wb_token={...}，App 拿它当 Bearer Token 请求 -> 401 ->
# 「Token 无效」。这里用客户端自己的本地密钥把它解回明文。
_WB_AAD_PREFIX = b"WB-AAD\x00"
_WB_SYMMETRIC_TAGS = {"file": b"WBEF1", "field": b"WBEV1", "record": b"WBER1", "stream": b"WBES1"}
_WB_FRAMING_IDS = {"file": 1, "field": 2, "record": 3, "stream": 4}


def _wb_length_prefixed(value: str) -> bytes:
    raw = value.encode("utf-8")
    return len(raw).to_bytes(4, "big") + raw


def _wb_aad(key_id: str, suite: int, framing: str) -> bytes:
    """与客户端 credential-protection 的 buildAuthenticatedContextAad 保持一致（sym-v1）。"""
    # file/field 都是整值封装，不带 sequence / final：两个可选字段的标记各占 1 字节 0
    return (
        _WB_AAD_PREFIX
        + bytes([1])
        + _wb_length_prefixed(_WB_SYMMETRIC_TAGS[framing].decode("ascii"))
        + _wb_length_prefixed("sym-v1")
        + int(suite).to_bytes(4, "big")
        + _wb_length_prefixed(key_id)
        + bytes([_WB_FRAMING_IDS[framing]])
        + b"\x00"  # encodeOptionalUint64(undefined)
        + b"\x00"  # final === undefined
    )


def _wb_open_envelope(envelope_b64: str, key: bytes, framing: str) -> bytes:
    envelope = json.loads(base64.b64decode(envelope_b64))
    if envelope.get("suite") != 1:
        raise ValueError(f"不支持的 WorkBuddy 信封 suite={envelope.get('suite')}")
    if envelope.get("keyId") != hashlib.sha256(key).hexdigest()[:16]:
        raise ValueError("WorkBuddy 信封 keyId 与解密密钥不匹配")
    nonce = base64.b64decode(envelope["nonce"])
    tag = base64.b64decode(envelope["authTag"])
    ciphertext = base64.b64decode(envelope["ciphertext"])
    if len(nonce) != 12 or len(tag) != 16:
        raise ValueError("WorkBuddy 信封 nonce/authTag 长度异常")
    cipher = AES.new(key, AES.MODE_GCM, nonce=nonce)
    cipher.update(_wb_aad(envelope["keyId"], envelope["suite"], framing))
    return cipher.decrypt_and_verify(ciphertext, tag)


def _wb_candidate_exes():
    """找 WorkBuddy 的 Electron 主程序（WorkBuddy-app.exe），用于向客户端原生绑定取本地密钥。"""
    exes = []

    def add(path):
        if path and os.path.isfile(path) and path.lower().endswith(".exe") and path not in exes:
            exes.append(path)

    def add_from_root(root):
        if not root:
            return
        root = os.path.normpath(root.strip('"'))
        if not os.path.isdir(root):
            return
        add(os.path.join(root, "WorkBuddy-app.exe"))
        versions = os.path.join(root, "versions")
        if os.path.isdir(versions):
            names = sorted(os.listdir(versions), reverse=True)
            for name in names:
                add(os.path.join(versions, name, "WorkBuddy-app.exe"))

    # 1) 环境变量（从 WorkBuddy 内置终端运行时可直接拿到）
    app_path = os.environ.get("WORKBUDDY_APP_PATH", "")
    if app_path:
        add_from_root(os.path.dirname(os.path.dirname(app_path)))
    res_path = os.environ.get("WORKBUDDY_RESOURCES_PATH", "")
    if res_path:
        add_from_root(os.path.dirname(os.path.normpath(res_path)))
    add_from_root(os.environ.get("WB_SHT_INSTDIR", ""))

    # 2) 注册表卸载项里的 DisplayIcon（兼容装在非默认盘，如 D:\Program Files\WorkBuddy）
    if sys.platform == "win32":
        try:
            import winreg

            for hive in (winreg.HKEY_LOCAL_MACHINE, winreg.HKEY_CURRENT_USER):
                for view in (winreg.KEY_WOW64_64KEY, winreg.KEY_WOW64_32KEY):
                    try:
                        root = winreg.OpenKey(
                            hive,
                            r"Software\Microsoft\Windows\CurrentVersion\Uninstall",
                            0, winreg.KEY_READ | view,
                        )
                    except OSError:
                        continue
                    i = 0
                    while True:
                        try:
                            sub = winreg.EnumKey(root, i)
                            i += 1
                        except OSError:
                            break
                        try:
                            k = winreg.OpenKey(root, sub)
                            name = str(winreg.QueryValueEx(k, "DisplayName")[0])
                            if "workbuddy" not in name.lower():
                                continue
                            icon = str(winreg.QueryValueEx(k, "DisplayIcon")[0])
                            exe = icon.split(",")[0].strip('"')
                            add_from_root(os.path.dirname(exe))
                        except OSError:
                            pass
        except Exception:
            pass

    # 3) 常见默认安装位置
    roots = [
        os.path.join(os.environ.get("LOCALAPPDATA", ""), "Programs", "WorkBuddy"),
        os.path.join(os.environ.get("ProgramFiles", ""), "WorkBuddy"),
        os.path.join(os.environ.get("ProgramFiles(x86)", ""), "WorkBuddy"),
        r"D:\Program Files\WorkBuddy",
    ]
    for root in roots:
        add_from_root(root)
    return exes


def _wb_key_map() -> dict:
    """取 WorkBuddy 客户端本地对称密钥，并按 keyId 建表（含可选的 keyblob 主密钥）。"""
    errors = []
    payload = None
    for exe in _wb_candidate_exes():
        try:
            env = dict(os.environ)
            env["ELECTRON_RUN_AS_NODE"] = "1"
            code = (
                "const b=process._linkedBinding('electron_browser_workbuddy_storage');"
                "process.stdout.write(String(b.loggerGet()))"
            )
            proc = subprocess.run(
                [exe, "-e", code], capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=20, env=env,
            )
            out = (proc.stdout or "").strip()
            if proc.returncode == 0 and "{" in out:
                payload = json.loads(out[out.find("{"): out.rfind("}") + 1])
                break
            errors.append(f"{exe}: rc={proc.returncode} {(proc.stderr or '').strip()[:120]}")
        except Exception as e:
            errors.append(f"{exe}: {e}")
    if not payload:
        raise RuntimeError(
            "无法从 WorkBuddy 客户端读取本地密钥（请确认已安装/运行过 WorkBuddy 桌面端）"
            + ("：" + "；".join(errors[-2:]) if errors else "")
        )

    secret = payload.get("atRestSecretKey")
    if not isinstance(secret, str) or len(base64.b64decode(secret, validate=True)) != 32:
        raise ValueError("WorkBuddy 本地密钥格式异常：atRestSecretKey 不是 32 字节")
    # normalizeAtRestKeyPayload: key = sha256(atRestSecretKey 的 UTF-8 文本)
    key = hashlib.sha256(secret.encode("utf-8")).digest()
    keys = {hashlib.sha256(key).hexdigest()[:16]: key}

    # 可选：解出 ~/.workbuddy/keyblob 里的主密钥（未来字段若改用主密钥加密也能解）
    config_dir = os.environ.get("WORKBUDDY_CONFIG_DIR") or os.path.join(
        os.path.expanduser("~"), ".workbuddy"
    )
    keyblob_path = os.path.join(config_dir, "keyblob")
    if os.path.exists(keyblob_path):
        try:
            keyblob = json.load(open(keyblob_path, encoding="utf-8"))
            for slot in keyblob.get("slots", []):
                if slot.get("type") != "static-v1" or not slot.get("wrapped"):
                    continue
                env = json.loads(base64.b64decode(slot["wrapped"]))
                slot_key = keys.get(env.get("keyId"))
                if not slot_key:
                    continue
                master = _wb_open_envelope(slot["wrapped"], slot_key, "file")
                if len(master) == 32 and hashlib.sha256(master).hexdigest()[:16] == keyblob.get("keyId"):
                    keys[keyblob["keyId"]] = master
        except Exception:
            pass
    return keys


def _wb_decrypt_field(value, keys: dict) -> str:
    """字段可能是明文 str（老版本），也可能是 {$wbEncrypted:1, envelope} 信封。"""
    if isinstance(value, str):
        return value
    if (
        not isinstance(value, dict)
        or value.get("$wbEncrypted") != 1
        or value.get("scheme") == "asym-v1"
        or not isinstance(value.get("envelope"), str)
    ):
        raise ValueError("不支持的 WorkBuddy 凭据字段格式（预期明文或标准 $wbEncrypted 信封）")
    env = json.loads(base64.b64decode(value["envelope"]))
    key = keys.get(env.get("keyId"))
    if not key:
        raise ValueError(f"找不到 WorkBuddy 字段加密所用密钥 keyId={env.get('keyId')}")
    return _wb_open_envelope(value["envelope"], key, "field").decode("utf-8")


def extract_workbuddy() -> dict:
    candidates = [
        os.path.join(
            os.environ.get("LOCALAPPDATA", ""),
            "CodeBuddyExtension", "Data", "Public", "auth", "workbuddy-desktop.info",
        ),
        os.path.join(
            os.environ.get("WORKBUDDY_CONFIG_DIR") or os.path.join(os.path.expanduser("~"), ".workbuddy"),
            "auth", "workbuddy-desktop.info",
        ),
    ]
    existing = [p for p in candidates if os.path.exists(p)]
    if not existing:
        print("跳过 WorkBuddy：未找到 workbuddy-desktop.info")
        return {}
    # 5.13.x 会把凭据同步/迁移到 ~/.workbuddy/auth，取较新的那份，避免读到旧文件
    path = max(existing, key=os.path.getmtime)
    with open(path, encoding="utf-8") as f:
        info = json.load(f)
    auth = info.get("auth", info)
    account = info.get("account") if isinstance(info.get("account"), dict) else {}
    access = auth.get("accessToken", "")
    refresh = auth.get("refreshToken", "")
    nick_field = account.get("nickname")
    phone_field = account.get("phoneNumber")
    need_keys = (
        isinstance(access, dict) or isinstance(refresh, dict)
        or isinstance(nick_field, dict) or isinstance(phone_field, dict)
    )
    keys = _wb_key_map() if need_keys else {}
    if isinstance(access, dict) or isinstance(refresh, dict):
        access = _wb_decrypt_field(access, keys)
        refresh = _wb_decrypt_field(refresh, keys)
    if not isinstance(access, str) or not access:
        raise ValueError("凭据文件中没有可用的 accessToken")
    domain = auth.get("domain") or "copilot.tencent.com"
    if not domain.startswith(("http://", "https://")):
        domain = "https://" + domain

    claims = jwt_payload(access)
    uid = str(account.get("uid") or claims.get("sub") or "")
    nickname = ""
    if isinstance(nick_field, str):
        nickname = nick_field
    elif isinstance(nick_field, dict):
        try:
            nickname = _wb_decrypt_field(nick_field, keys)
        except Exception:
            nickname = ""
    if not nickname:
        nickname = str(claims.get("nickname") or "")

    phone_tail = ""
    phone = ""
    if isinstance(phone_field, str):
        phone = phone_field
    elif isinstance(phone_field, dict):
        try:
            phone = _wb_decrypt_field(phone_field, keys)
        except Exception:
            phone = ""
    if phone.isdigit() and len(phone) >= 4:
        phone_tail = phone[-4:]
    elif not phone_tail:
        preferred = str(claims.get("preferred_username") or "")
        if preferred.isdigit() and len(preferred) >= 4:
            phone_tail = preferred[-4:]

    return {
        "wb_token": access,
        "wb_refresh": refresh if isinstance(refresh, str) else "",
        "wb_domain": domain,
        # 展示/去重元数据（只输出手机尾号，不写完整手机号）
        "wb_uid": uid,
        "wb_nickname": nickname,
        "wb_phone_tail": phone_tail,
    }


# =====================================================================
# 公共工具：HTTP、原子文件存储、版本读取
# =====================================================================

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OUT = os.path.join(SCRIPT_DIR, "checkin_auth.json")
DEFAULT_STORE = os.path.join(SCRIPT_DIR, "auth_store.json")


class NetworkError(Exception):
    """网络层异常（连接失败 / 超时 / 响应中断），区别于上游业务拒绝。"""


def _loads_or_none(raw: str):
    try:
        return json.loads(raw) if raw and raw.strip() else None
    except Exception:
        return None


def _int_code(value, default=-1) -> int:
    try:
        return int(value)
    except Exception:
        return default


def http_json(method: str, url: str, headers: dict = None, payload=None, timeout: int = 25):
    """无 Cookie 的 JSON HTTP 请求，返回 (HTTP状态码, 小写响应头dict, JSON对象或None)。

    绝不共享桌面端或浏览器的 Cookie 会话。网络层异常统一抛 NetworkError。
    """
    hdrs = dict(headers or {})
    data = None
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    opener = urllib.request.build_opener()  # 不挂 CookieJar
    try:
        with opener.open(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            rh = {k.lower(): v for k, v in resp.headers.items()}
            return resp.status, rh, _loads_or_none(raw)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace") if e.fp is not None else ""
        rh = {k.lower(): v for k, v in (e.headers or {}).items()}
        return e.code, rh, _loads_or_none(raw)
    except (urllib.error.URLError, http.client.HTTPException,
            TimeoutError, socket.timeout, ConnectionError, OSError) as e:
        raise NetworkError(str(e)) from e


def write_json_atomic(path: str, data) -> None:
    """先写同目录临时文件再 os.replace，避免中途异常留下半截 JSON。"""
    tmp = f"{path}.{os.getpid()}.tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def normalize_base_url(raw: str, default: str) -> str:
    d = str(raw or "").strip().rstrip("/")
    if not d:
        return default
    if not d.startswith(("http://", "https://")):
        d = "https://" + d
    return d


def safe_msg(value: str, limit: int = 160) -> str:
    s = str(value or "").replace("\r", " ").replace("\n", " ").strip()
    return s[:limit]


# =====================================================================
# 本地多账号独立凭据库 auth_store.json（不进 git）
# =====================================================================

def _normalize_store(d: dict) -> dict:
    return {
        "version": 1,
        "wb": d.get("wb") if isinstance(d.get("wb"), dict) else {},
        "trae": d.get("trae") if isinstance(d.get("trae"), dict) else {},
    }


def _extract_json_object_after(raw: str, key: str):
    """在可能截断的文本里定位 "key": { ... } 并做字符串感知的括号配对提取完整子对象。"""
    import re
    m = re.search(r'"' + key + r'"\s*:\s*\{', raw)
    if not m:
        return None
    bstart = raw.find("{", m.start())
    depth = 0
    in_str = False
    esc = False
    for i in range(bstart, len(raw)):
        ch = raw[i]
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                try:
                    obj = json.loads(raw[bstart:i + 1])
                    return obj if isinstance(obj, dict) else None
                except Exception:
                    return None
    return None


def _salvage_store(raw: str):
    """整文件 JSON 解析失败时，尽力把 wb / trae 两个子对象分别抢救回来。"""
    wb = _extract_json_object_after(raw, "wb")
    tr = _extract_json_object_after(raw, "trae")
    if wb is None and tr is None:
        return None
    store = {"version": 1, "wb": wb or {}, "trae": tr or {}}
    print(f"[WARN] 检测到凭据库 JSON 不完整，已自动抢救出 WB {len(store['wb'])} 个、Trae {len(store['trae'])} 个账号并合并修复")
    return store


class _StoreFileLock:
    """跨进程文件锁（Windows msvcrt.locking），防止多个窗口同时改写 auth_store.json 互相覆盖。"""

    def __init__(self, target_path: str, timeout: float = 20.0):
        self.lock_path = target_path + ".lock"
        self.timeout = timeout
        self.f = None

    def __enter__(self):
        if sys.platform != "win32":
            return self
        import msvcrt
        self.f = open(self.lock_path, "a+b")
        self.f.seek(0, os.SEEK_END)
        if self.f.tell() == 0:
            self.f.write(b"0")
            self.f.flush()
        self.f.seek(0)
        deadline = time.monotonic() + self.timeout
        while True:
            try:
                msvcrt.locking(self.f.fileno(), msvcrt.LK_NBLCK, 1)
                return self
            except OSError:
                if time.monotonic() >= deadline:
                    self.f.close()
                    self.f = None
                    raise TimeoutError("等待 auth_store.lock 文件锁超时（可能有其它窗口卡住，请关掉多余窗口后重试）")
                time.sleep(0.1)

    def __exit__(self, exc_type, exc, tb):
        if self.f is not None:
            if sys.platform == "win32":
                try:
                    import msvcrt
                    self.f.seek(0)
                    msvcrt.locking(self.f.fileno(), msvcrt.LK_UNLCK, 1)
                except Exception:
                    pass
            self.f.close()
            self.f = None


def load_auth_store(path: str = DEFAULT_STORE) -> dict:
    store = {"version": 1, "wb": {}, "trae": {}}
    if not os.path.exists(path):
        return store
    try:
        with open(path, encoding="utf-8") as f:
            raw = f.read()
    except Exception:
        return store
    if not raw.strip():
        return store
    try:
        raw_obj = json.loads(raw)
        if isinstance(raw_obj, dict):
            return _normalize_store(raw_obj)
    except Exception:
        pass
    salvaged = _salvage_store(raw)
    if salvaged is not None:
        return salvaged
    backup = f"{path}.corrupt.{int(time.time())}"
    try:
        os.replace(path, backup)
        print(f"[WARN] 凭据库无法解析，已保留备份到 {backup} 后重建")
    except Exception:
        pass
    return store


def save_auth_store(store: dict, path: str = DEFAULT_STORE) -> None:
    write_json_atomic(path, store)


def upsert_store_account(store_path: str, section: str, uid: str, entry: dict,
                         remove_keys: tuple = (), sync_dict: dict = None) -> dict:
    """跨进程锁内「重新读磁盘最新文件 → 只合并本条 uid → 原子写回」，绝不拿旧内存快照整库覆盖。"""
    with _StoreFileLock(store_path):
        cur = load_auth_store(store_path)
        cur[section][uid] = entry
        for rk in remove_keys:
            if rk and rk != uid:
                cur[section].pop(rk, None)
        # 同凭据去重：WB 条目用 token 字段、Trae 条目用 access 字段，两个都要比对
        token_field = "token" if entry.get("token") else ("access" if entry.get("access") else "")
        if token_field:
            for k in [k for k, v in list(cur[section].items())
                      if k != uid and isinstance(v, dict)
                      and v.get(token_field) == entry.get(token_field)]:
                cur[section].pop(k, None)
        save_auth_store(cur, store_path)
    if sync_dict is not None:
        sync_dict.clear()
        sync_dict.update(cur)
    return cur


# =====================================================================
# 客户端版本与 WorkBuddy Turing 设备令牌
# =====================================================================

def wb_app_version(exe: str = "") -> str:
    if exe:
        manifest = os.path.join(os.path.dirname(exe), "resources", "install-manifest.json")
        if os.path.isfile(manifest):
            try:
                with open(manifest, encoding="utf-8") as f:
                    v = json.load(f).get("appVersion")
                if v:
                    return str(v).strip()
            except Exception:
                pass
    return "5.13.2"


def _turing_sdk_dirs(exe: str) -> list:
    dirs = []
    cur = os.path.dirname(os.path.abspath(exe))
    for _ in range(4):
        cand = os.path.join(cur, "resources", "app.asar.unpacked", "native", "turing-sdk")
        if cand not in dirs:
            dirs.append(cand)
        cur = os.path.dirname(cur)
    return dirs


def wb_turing_token() -> tuple:
    """用本机官方 WorkBuddy 自带的 Turing SDK 生成新鲜 X-Device-Token。

    返回 (token, version)；失败抛 RuntimeError（调用方降级不带该头，不伪造）。
    """
    exes = _wb_candidate_exes()
    if not exes:
        raise RuntimeError("未找到本机 WorkBuddy-app.exe")
    last_err = ""
    for exe in exes[:3]:
        sdk_dir = None
        for cand in _turing_sdk_dirs(exe):
            if os.path.isdir(cand) and (
                os.path.isfile(os.path.join(cand, "index.cjs"))
                or os.path.isfile(os.path.join(cand, "build", "Release", "turing_sdk.node"))
            ):
                sdk_dir = cand
                break
        if not sdk_dir:
            last_err = f"{exe}: 未找到 turing-sdk 目录"
            continue
        ver = wb_app_version(exe)
        js = (
            "const fs=require('fs'),path=require('path');"
            f"const sdk={json.dumps(sdk_dir)};"
            "(async()=>{"
            "let b=null,last='';"
            "for(const rel of ['index.cjs','build/Release/turing_sdk.node']){"
            "const p=path.join(sdk,rel);if(!fs.existsSync(p))continue;"
            "try{b=require(p);break;}catch(e){last=String(e&&e.message||e);}}"
            "if(!b)throw new Error('load sdk failed: '+last);"
            "if(typeof b.isSupported==='function'&&!b.isSupported())"
            "throw new Error('unsupported: '+String(b.getLoadError&&b.getLoadError()));"
            f"b.configure(109144,'WorkBuddy',{json.dumps(ver)},true);"
            "const t=await b.fetchDeviceToken({usingCachedMessage:true,includesOutdatedMessage:false,"
            "includesDeviceInfo:true,timeoutMs:15000});"
            "process.stdout.write('\\n__WB_TOKEN_JSON__'+JSON.stringify({ok:true,token:String(t||'')}));"
            "})().catch(e=>{process.stdout.write('\\n__WB_TOKEN_JSON__'+JSON.stringify({ok:false,err:String(e&&e.message||e)}));});"
        )
        env = dict(os.environ, ELECTRON_RUN_AS_NODE="1")
        try:
            proc = subprocess.run(
                [exe, "-e", js], capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=30, env=env,
            )
            out = proc.stdout or ""
            idx = out.rfind("__WB_TOKEN_JSON__")
            if idx >= 0:
                payload, _ = json.JSONDecoder().raw_decode(out[idx + len("__WB_TOKEN_JSON__"):].lstrip())
                tok = str(payload.get("token") or "").strip()
                if payload.get("ok") and _valid_device_token(tok):
                    return tok, ver
                last_err = f"{exe}: {payload.get('err') or '返回空令牌'}"
            else:
                last_err = f"{exe}: rc={proc.returncode} {(proc.stderr or '').strip()[:120]}"
        except Exception as e:
            last_err = f"{exe}: {e}"
    raise RuntimeError(last_err or "未取到 Turing 设备令牌")


def _valid_device_token(tok: str) -> bool:
    if not isinstance(tok, str) or not tok.startswith("v3:"):
        return False
    t = tok.strip()
    if len(t) > 65536 or len(t) < 20:
        return False
    return all(0x21 <= ord(c) <= 0x7E for c in t)


# =====================================================================
# WorkBuddy 单账号浏览器 OAuth（auth/state → auth/token 轮询 → login/account）
# =====================================================================

WB_CN_API = "https://copilot.tencent.com"
WB_CN_DOMAIN = "www.workbuddy.cn"
WB_PLATFORM = "workbuddy"
WB_BUILTIN_CLI = "2.185.0"


def _wb_rpc_headers(ver: str, device_token: str = "", *, post: bool = False,
                    domain: bool = False, custom_channel: bool = False,
                    no_auth: bool = True) -> dict:
    h = {
        "Accept": "application/json, text/plain, */*",
        "User-Agent": f"WorkBuddy/{ver} WorkBuddy/{ver} CLI/{WB_BUILTIN_CLI}",
        "X-Product": "SaaS",
        "X-Request-ID": uuid.uuid4().hex,
        "X-No-User-Id": "true",
        "X-No-Enterprise-Id": "true",
        "X-No-Department-Info": "true",
    }
    if post:
        h["Content-Type"] = "application/json"
    if domain:
        h["X-Domain"] = WB_CN_DOMAIN
    if custom_channel:
        h["X-Custom-Channel-Id"] = "unknown"
    if no_auth:
        h["X-No-Authorization"] = "true"
    if device_token and _valid_device_token(device_token):
        h["X-Device-Token"] = device_token
    return h


def decorate_wb_auth_url(raw_url: str, ver: str, force_login: bool = True) -> str:
    u = urllib.parse.urlsplit(raw_url)
    q = dict(urllib.parse.parse_qsl(u.query, keep_blank_values=True))
    q.setdefault("version", ver)
    q.setdefault("loginSessionId", str(uuid.uuid4()))
    if force_login and "force_login" not in q:
        q["force_login"] = "1"
    return urllib.parse.urlunsplit((u.scheme, u.netloc, u.path, urllib.parse.urlencode(q), u.fragment))


def wb_account_from_jwt(access: str) -> tuple:
    claims = jwt_payload(access)
    uid = str(claims.get("sub") or "")
    nick = str(claims.get("nickname") or "")
    tail = ""
    pref = str(claims.get("preferred_username") or "")
    if pref.isdigit() and len(pref) >= 4:
        tail = pref[-4:]
    return uid, nick, tail


def _wb_export_from_entry(e: dict) -> dict:
    d = {
        "wb_token": e.get("token", ""),
        "wb_refresh": e.get("refresh", ""),
        "wb_domain": e.get("domain", WB_CN_API),
        "wb_uid": e.get("uid", ""),
        "wb_nickname": e.get("nickname", ""),
        "wb_phone_tail": e.get("phone_tail", ""),
        "wb_auth_source": e.get("auth_source", "browser_oauth"),
    }
    if e.get("enterprise_id"):
        d["wb_enterprise_id"] = e["enterprise_id"]
    if e.get("device_token"):
        d["wb_device_token"] = e["device_token"]
        d["wb_device_token_at"] = e.get("device_token_at", 0)
    return d


def wb_browser_authorize(args, store: dict, store_path: str) -> dict:
    device_token = ""
    turing_at = 0
    if not args.no_device_token:
        print("[1/4] 正在调用本机官方 Turing SDK 生成设备令牌 ...")
        try:
            device_token, tver = wb_turing_token()
            turing_at = int(time.time())
            print(f"      [OK] 已取得新鲜 X-Device-Token（长度 {len(device_token)}，不打印内容）")
        except Exception as e:
            print(f"      [WARN] 未取得 Turing 令牌，本次授权不带 X-Device-Token（仍可授权）: {safe_msg(str(e), 120)}")
    else:
        print("[1/4] 按参数跳过 Turing 设备令牌")

    ver = wb_app_version()
    state_headers = _wb_rpc_headers(ver, device_token, post=True, domain=True, custom_channel=True, no_auth=True)
    status, _, body = http_json("POST", f"{WB_CN_API}/v2/plugin/auth/state?platform={WB_PLATFORM}", state_headers, {})
    if status != 200 or not isinstance(body, dict) or _int_code(body.get("code")) != 0:
        raise RuntimeError(f"申请授权链接失败：HTTP {status}，code={body.get('code') if isinstance(body, dict) else '-'} "
                           f"{safe_msg((body or {}).get('msg') if isinstance(body, dict) else '')}")
    data = body.get("data") or {}
    state = str(data.get("state") or "").strip()
    raw_url = str(data.get("authUrl") or "").strip()
    if not state or not raw_url:
        raise RuntimeError("上游未返回 state / authUrl")
    auth_url = decorate_wb_auth_url(raw_url, ver, force_login=args.force_login)

    print("[2/4] 授权链接已就绪（5 分钟内有效，请勿泄露 state 链接）:")
    print("      " + auth_url)
    if not args.no_open:
        try:
            webbrowser.open(auth_url)
            print("      已尝试自动打开默认浏览器。请在网页里登录【你要授权的那个账号】。")
        except Exception as e:
            print(f"      自动打开浏览器失败（请手动复制上方链接）: {e}")
    print("      提示：每个号独立授权一次即可，互不顶号。登录完成后本脚本会自动继续，无需按回车。")

    token_headers = _wb_rpc_headers(ver, device_token, post=False, domain=False, custom_channel=False, no_auth=True)
    token_url = f"{WB_CN_API}/v2/plugin/auth/token?state=" + urllib.parse.quote(state, safe="")
    deadline = time.monotonic() + max(60, args.timeout)
    last_notice = ""
    access = refresh = ""
    domain = WB_CN_API

    while time.monotonic() < deadline:
        time.sleep(2.0)
        try:
            t_status, _, tbody = http_json("GET", token_url, token_headers, None, timeout=20)
        except NetworkError as e:
            note = f"网络波动（继续等待）: {safe_msg(str(e), 80)}"
            if note != last_notice:
                print("      " + note)
                last_notice = note
            continue

        code = _int_code((tbody or {}).get("code")) if isinstance(tbody, dict) else -1
        if t_status == 200 and code == 0 and isinstance(tbody.get("data"), dict):
            td = tbody["data"]
            access = str(td.get("accessToken") or "").strip()
            refresh = str(td.get("refreshToken") or td.get("refresh_token") or "").strip()
            if access and refresh:
                domain = normalize_base_url(td.get("domain"), WB_CN_API)
                # ★ 关键纪律：AT/RT 一到手先原子落盘，再去做拉取账号信息等后续步骤
                uid_jwt, nick_jwt, tail_jwt = wb_account_from_jwt(access)
                store_uid = uid_jwt or hashlib.sha256(access.encode()).hexdigest()[:16]
                upsert_store_account(store_path, "wb", store_uid, {
                    "uid": store_uid, "nickname": nick_jwt, "phone_tail": tail_jwt,
                    "enterprise_id": str(td.get("enterpriseId") or ""),
                    "token": access, "refresh": refresh, "domain": domain,
                    "device_token": device_token, "device_token_at": turing_at,
                    "auth_source": "browser_oauth", "updated_at": int(time.time()),
                }, sync_dict=store)
                break
            raise RuntimeError("auth/token 返回成功但缺少 accessToken 或 refreshToken")

        if code == 11217:  # RetryFetchToken：还没登完
            continue
        if code in (12005, 11212, 11216):  # 席位满 / 许可证过期 / 试用到期
            raise RuntimeError(f"登录被上游拒绝（code={code}）：{safe_msg(tbody.get('msg'))}")
        if t_status in (429, 500, 502, 503, 504) or t_status >= 500:
            note = f"上游繁忙 HTTP {t_status}（稍后继续轮询）"
            if note != last_notice:
                print("      " + note)
                last_notice = note
            continue
        raise RuntimeError(f"获取登录 token 被拒：HTTP {t_status} code={code} {safe_msg((tbody or {}).get('msg') if isinstance(tbody, dict) else '')}")

    if not access or not refresh:
        raise TimeoutError(f"等待浏览器授权超时（{args.timeout} 秒），本次未写入 App 导出文件（已领到的旧凭据不受影响）")

    print("[3/4] 已拿到独立会话 Token 并保存到本地凭据库，正在读取账号资料 ...")
    acct_headers = _wb_rpc_headers(ver, "", post=False, domain=True, custom_channel=False, no_auth=False)
    acct_headers["Authorization"] = "Bearer " + access
    acct_url = f"{WB_CN_API}/v2/plugin/login/account?state=" + urllib.parse.quote(state, safe="")
    acct_deadline = min(deadline + 60, time.monotonic() + 60)

    # 先用 JWT 里的信息兜底
    uid, nickname, phone_tail = wb_account_from_jwt(access)
    enterprise_id = ""
    abody = None
    for key in list(store["wb"].keys()):
        if store["wb"][key].get("token") == access:
            uid = uid or key
            enterprise_id = store["wb"][key].get("enterprise_id", "")
            break

    while time.monotonic() < acct_deadline:
        try:
            a_status, _, abody = http_json("GET", acct_url, acct_headers, None, timeout=15)
        except NetworkError:
            time.sleep(2.0)
            continue
        code = _int_code((abody or {}).get("code")) if isinstance(abody, dict) else -1
        if a_status == 200 and code == 0 and isinstance(abody.get("data"), dict) and abody["data"].get("uid"):
            ad = abody["data"]
            uid = str(ad.get("uid") or uid)
            nickname = str(ad.get("nickname") or nickname)
            enterprise_id = str(ad.get("enterpriseId") or enterprise_id)
            break
        if code == 12151:  # RetryFetchAccount：token 已发、账号信息还在落库
            time.sleep(1.5)
            continue
        # 其它情况不再死等账号接口，JWT 已足够定位账号和尾号
        break

    if not phone_tail and isinstance(abody, dict):
        phone_tail = _tail_from_str(str(abody.get("phoneNumber") or ""))
    final_uid = uid or hashlib.sha256(access.encode()).hexdigest()[:16]
    entry = {
        "uid": final_uid,
        "nickname": nickname, "phone_tail": phone_tail, "enterprise_id": enterprise_id,
        "token": access, "refresh": refresh, "domain": domain,
        "device_token": device_token, "device_token_at": turing_at,
        "auth_source": "browser_oauth", "updated_at": int(time.time()),
    }
    upsert_store_account(store_path, "wb", entry["uid"], entry, sync_dict=store)
    label = (nickname or "WorkBuddy 账号") + (f"（尾号{phone_tail}）" if phone_tail else f"（ID {uid[-6:]}）")
    print(f"      [OK] 授权账号：{label}")
    print(f"      [OK] 已保存到 {store_path}（同一账号再次授权只覆盖它自己的记录）")

    # 只读验证签到状态（不调用 refresh，避免白白轮换一次刚拿到的 RT）
    print("[4/4] 只读检查今日签到状态（不刷新 token，不影响桌面端） ...")
    try:
        s_status, _, sbody = http_json(
            "POST", f"{domain}/v2/billing/meter/checkin-activity-status",
            {"Content-Type": "application/json", "Authorization": "Bearer " + access}, {}, timeout=15,
        )
        sc = _int_code((sbody or {}).get("code")) if isinstance(sbody, dict) else -1
        sd = (sbody or {}).get("data") if isinstance(sbody, dict) else None
        if sc in (0, 200) and isinstance(sd, dict):
            print(f"      验证通过：HTTP {s_status}，今日{'已签到' if sd.get('today_checked_in') else '未签到'}"
                  f"，本期累计 {sd.get('streak_days', '?')} 天")
        else:
            msg = safe_msg((sbody or {}).get("msg") if isinstance(sbody, dict) else s_status)
            print(f"      [提示] 状态查询返回 code={sc}（HTTP {s_status}）{msg}；凭据已保存，可在 App 内重试")
    except Exception as e:
        print(f"      [提示] 状态只读验证未完成（不影响已保存凭据）: {safe_msg(str(e), 100)}")

    return _wb_export_from_entry(entry)


def _tail_from_str(raw: str) -> str:
    digits = "".join(c for c in str(raw or "") if c.isdigit())
    return digits[-4:] if len(digits) >= 4 else ""


# =====================================================================
# Trae 单账号浏览器 OAuth（PKCE + 127.0.0.1 回调 / 手动粘贴回调 URL 双通道）
# =====================================================================

TRAE_AUTHORIZE = "https://www.trae.cn/authorization"
TRAE_ACCOUNT_API = "https://api.trae.cn"
TRAE_LEGACY_OAUTH = "https://api.trae.com.cn"
TRAE_EXCHANGE_PATH = "/trae/api/v3/oauth/ExchangeToken"
TRAE_LEGACY_EXCHANGE_PATH = "/cloudide/api/v3/trae/oauth/ExchangeToken"
TRAE_DEFAULT_CLIENT_ID = "ono9krqynydwx5"
TRAE_OAUTH_APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"
TRAE_STATUS_URL = "https://api.trae.cn/trae/api/v2/ug/checkin_credits/status"
CRED_MARKERS = ("authCodeInfo", "code", "accessToken", "access_token", "refreshToken", "refresh_token", "userJwt")


def find_trae_product() -> dict:
    appdata = os.environ.get("APPDATA", "")
    localapp = os.environ.get("LOCALAPPDATA", "")
    pf = os.environ.get("ProgramFiles", r"C:\Program Files")
    candidates = [
        r"D:\Program Files\Trae CN\resources\app\product.json",
        os.path.join(pf, "Trae CN", "resources", "app", "product.json"),
        os.path.join(localapp, "Programs", "Trae CN", "resources", "app", "product.json"),
    ]
    for p in candidates:
        if os.path.isfile(p):
            try:
                with open(p, encoding="utf-8") as f:
                    pj = json.load(f)
                client_id = (
                    ((pj.get("iCubeApp") or {}).get("authConfig") or {}).get("TRAE", {}) or {}
                ).get("stable") or TRAE_DEFAULT_CLIENT_ID
                return {
                    "app_version": str(pj.get("appVersion") or "3.4.45"),
                    "plugin_version": str(pj.get("tronBuildVersion") or "2.3.125734"),
                    "client_id": client_id,
                }
            except Exception:
                pass
    return {"app_version": "3.4.45", "plugin_version": "2.3.125734", "client_id": TRAE_DEFAULT_CLIENT_ID}


def trae_pkce_pair() -> tuple:
    verifier = base64.urlsafe_b64encode(secrets.token_bytes(48)).rstrip(b"=").decode("ascii")
    challenge = base64.urlsafe_b64encode(
        hashlib.sha256(verifier.encode("ascii")).digest()
    ).rstrip(b"=").decode("ascii")
    return verifier, challenge


def _generate_p256_pem() -> tuple:
    from Crypto.PublicKey import ECC
    k = ECC.generate(curve="P-256")
    priv_pem = k.export_key(format="PEM", use_pkcs8=True)
    pub_pem = k.public_key().export_key(format="PEM")
    return priv_pem, pub_pem


def trae_new_device_identity() -> dict:
    did = str(secrets.randbelow(9) + 1) + "".join(secrets.choice("0123456789") for _ in range(15))
    priv_pem, pub_pem = _generate_p256_pem()
    return {
        "device_id": did, "machine_id": secrets.token_hex(16),
        "private_pem": priv_pem, "public_pem": pub_pem, "from": "new",
    }


def trae_pc_device_identity() -> dict:
    storage_path = find_trae_storage()
    with open(storage_path, encoding="utf-8") as f:
        storage = json.load(f)
    did = trae_device_id(storage)
    raw = storage.get(DC_KEY_PREFIX + did)
    dev = decrypt_trae(raw) if isinstance(raw, str) else {}
    if isinstance(dev, str):
        dev = json.loads(dev)
    pub = str(dev.get("publicKeyPEM") or "").strip()
    priv = str(dev.get("privateKeyPEM") or "").strip()
    if not (did.isdigit() and pub and priv):
        raise RuntimeError("本机 storage.json 的 icube-dc 设备记录缺少公私钥或设备号")
    return {
        "device_id": did, "machine_id": str(storage.get("telemetry.machineId") or secrets.token_hex(16)),
        "private_pem": priv, "public_pem": pub, "from": "pc",
    }


def trae_device_info(identity: dict, app_version: str, platform_code: str = "IDE_PC") -> dict:
    user = os.environ.get("USERNAME") or "user"
    dev_name = "".join(c for c in user if 32 <= ord(c) < 127)[:24] or "user"
    return {
        "DeviceID": identity["device_id"],
        "MachineID": identity["machine_id"],
        "PlatformCode": platform_code,
        "DeviceType": "PC",
        "DeviceName": dev_name + "-PC",
        "DeviceModel": "PC",
        "ClientVersion": app_version,
        "DevicePublicKey": identity["public_pem"],
        "DeviceBrand": "PC",
        "DeviceCPU": "",
        "OSInfo": "Windows",
        "OSVersion": "10.0.19045",
    }


def open_browser_incognito(url: str, popen_fn=None) -> str:
    """优先用 Edge/Chrome 的无痕窗口打开授权链接，避免旧网页 Cookie 显示「本机账号欢迎回来」。

    无痕窗口初始不带 www.trae.cn Cookie，页面会直接出手机号/扫码登录表单，也省去「使用其他账号登录」
    去注销当前网页会话的步骤。找不到支持无痕启动参数的浏览器时返回空串，由调用方回退默认浏览器。
    """
    pf86 = os.environ.get("ProgramFiles(x86)", r"C://Program Files (x86)")
    pf = os.environ.get("ProgramFiles", r"C://Program Files")
    local = os.environ.get("LOCALAPPDATA", "")
    cands = [
        (shutil.which("msedge"), "--inprivate", "Edge 无痕(InPrivate)窗口"),
        (os.path.join(pf86, "Microsoft", "Edge", "Application", "msedge.exe"), "--inprivate", "Edge 无痕(InPrivate)窗口"),
        (os.path.join(pf, "Microsoft", "Edge", "Application", "msedge.exe"), "--inprivate", "Edge 无痕(InPrivate)窗口"),
        (shutil.which("chrome"), "--incognito", "Chrome 无痕(Incognito)窗口"),
        (os.path.join(pf86, "Google", "Chrome", "Application", "chrome.exe"), "--incognito", "Chrome 无痕(Incognito)窗口"),
        (os.path.join(pf, "Google", "Chrome", "Application", "chrome.exe"), "--incognito", "Chrome 无痕(Incognito)窗口"),
        (os.path.join(local, "Google", "Chrome", "Application", "chrome.exe"), "--incognito", "Chrome 无痕(Incognito)窗口"),
    ]
    launch = popen_fn or (lambda cmd: subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
    tried = set()
    for exe, flag, label in cands:
        if not exe or exe in tried or not os.path.isfile(exe):
            continue
        tried.add(exe)
        try:
            launch([exe, flag, "--new-window", url])
            return label
        except Exception:
            continue
    return ""


def build_trae_authorize_url(identity: dict, code_challenge: str, port: int, meta: dict) -> str:
    params = [
        ("login_version", "1"),
        ("auth_from", "trae"),
        ("login_channel", "native_ide"),
        ("plugin_version", meta["plugin_version"]),
        ("auth_type", "local"),
        ("client_id", meta["client_id"]),
        ("redirect", "0"),
        ("login_trace_id", secrets.token_hex(16)),
        ("auth_callback_url", f"http://127.0.0.1:{port}/authorize"),
        ("machine_id", identity["machine_id"]),
        ("device_id", identity["device_id"]),
        ("x_device_id", identity["device_id"]),
        ("x_machine_id", identity["machine_id"]),
        ("x_device_brand", "PC"),
        ("x_device_type", "Windows"),
        ("x_os_version", "10.0.19045"),
        ("x_app_version", meta["app_version"]),
        ("x_app_type", "stable"),
        ("code_challenge", code_challenge),
        ("code_challenge_method", "S256"),
        ("channel_name", "common"),
    ]
    return TRAE_AUTHORIZE + "?" + urllib.parse.urlencode(params, quote_via=urllib.parse.quote)


def parse_trae_query(raw_query: str) -> dict:
    """先按原串 & 切分，再对每段反复 URL 解码 ≤3 次，最后 partition('=')。

    这样官方二次编码的 authCodeInfo / 含 %26 的参数不会被误切，base64 末尾 '=' 也不会丢。
    """
    out = {}
    for pair in str(raw_query or "").split("&"):
        if not pair:
            continue
        s = pair
        for _ in range(3):
            # 只解 % 编码，不用 unquote_plus：否则第一轮解出的 + 会在下一轮被误改成空格
            n = urllib.parse.unquote(s)
            if n == s:
                break
            s = n
        k, _, v = s.partition("=")
        if k:
            out[k] = v
    return out


def parse_trae_callback(raw_input: str) -> dict:
    s = str(raw_input or "").strip().strip('"').strip("'").strip()
    if s.startswith(("http://", "https://")):
        raw_query = urllib.parse.urlsplit(s).query
    elif "?" in s:
        raw_query = s.split("?", 1)[1].split("#", 1)[0]
    else:
        raw_query = s.lstrip("?").split("#", 1)[0]

    params = parse_trae_query(raw_query)
    auth_code = ""
    raw_ac = params.get("authCodeInfo") or params.get("authcodeinfo") or ""
    if raw_ac.strip():
        data = _loads_or_none(raw_ac) or {}
        if isinstance(data, dict):
            auth_code = str(data.get("AuthCode") or data.get("authCode") or "").strip()
    if not auth_code:
        auth_code = (params.get("code") or "").strip()

    refresh = ""
    for k in ("refreshToken", "refresh_token", "RefreshToken"):
        v = str(params.get(k) or "").strip().strip('"').strip()
        if v:
            refresh = v
            break
    user_jwt_raw = params.get("userJwt") or ""
    if not refresh and user_jwt_raw:
        uj = _loads_or_none(user_jwt_raw) or {}
        if isinstance(uj, dict):
            refresh = str(uj.get("RefreshToken") or uj.get("refreshToken") or "").strip()

    user_info = {}
    raw_ui = params.get("userInfo") or params.get("user_info") or ""
    if raw_ui:
        ui = _loads_or_none(raw_ui)
        if isinstance(ui, dict):
            user_info = ui

    uid = str(user_info.get("UserID") or user_info.get("uid") or params.get("UserID") or "").strip()
    nickname = ""
    for k in ("ScreenName", "NickName", "nickname", "nickName", "name"):
        v = str(user_info.get(k) or "").strip()
        if v:
            nickname = v
            break
    phone_hint = masked_phone_hint(user_info.get("NonPlainTextMobile") or params.get("phone") or "")

    # 安全：回调里的 host 只接受官方 trae.cn / trae.com.cn 域名，防止被恶意链接把 code 外发
    host = ""
    raw_host = (params.get("host") or "").strip().rstrip("/")
    if raw_host:
        hu = urllib.parse.urlsplit(raw_host if "://" in raw_host else "https://" + raw_host)
        hname = (hu.hostname or "").lower()
        if hu.scheme == "https" and (hname.endswith(".trae.cn") or hname.endswith(".trae.com.cn")):
            host = "https://" + hname

    return {
        "params": params, "auth_code": auth_code, "refresh_token": refresh,
        "host": host, "uid": uid, "nickname": nickname, "phone_hint": phone_hint,
    }


def _parse_trae_exchange(text_body_or_json, status: int) -> tuple:
    j = text_body_or_json if isinstance(text_body_or_json, dict) else _loads_or_none(str(text_body_or_json or ""))
    if not isinstance(j, dict):
        return "", "", f"HTTP {status} 响应不是合法 JSON"
    err = ((j.get("ResponseMetadata") or {}).get("Error") or {}) if isinstance(j.get("ResponseMetadata") or {}, dict) else {}
    ecode = err.get("Code")
    if ecode is not None and str(ecode) not in ("", "0"):
        return "", "", f"code={ecode}(std={err.get('StandardCode', '')}) {safe_msg(err.get('Message'), 120)}"
    if isinstance(j.get("code"), int) and j["code"] != 0:
        return "", "", f"code={j['code']} {safe_msg(j.get('message') or j.get('msg'), 120)}"
    res = j.get("Result") if isinstance(j.get("Result"), dict) else (j.get("data") if isinstance(j.get("data"), dict) else j)
    access = ""
    refresh = ""
    for k in ("Token", "AccessToken", "accessToken", "access_token", "token"):
        if res.get(k):
            access = str(res[k]).strip()
            break
    for k in ("RefreshToken", "refreshToken", "refresh_token"):
        if res.get(k):
            refresh = str(res[k]).strip()
            break
    if not access or not refresh:
        return "", "", f"HTTP {status} 响应缺少 Token/RefreshToken（keys={list(res.keys())[:6]}）"
    return access, refresh, ""


def _trae_exchange_headers(identity: dict, app_version: str) -> dict:
    return {
        "Content-Type": "application/json",
        "Accept": "*/*",
        "User-Agent": f"Trae/{app_version}",
        "x-device-id": identity["device_id"],
        "x-app-id": TRAE_OAUTH_APP_ID,
        "x-platform-code": "IDE_PC",
        "x-cloudide-token": "",  # 必须存在且为空串
    }


def _dss_sign_der_b64(priv_pem: str, message: str) -> str:
    from Crypto.PublicKey import ECC
    from Crypto.Signature import DSS
    from Crypto.Hash import SHA256
    key = ECC.import_key(priv_pem)
    sig = DSS.new(key, mode="fips-186-3", encoding="der").sign(SHA256.new(message.encode("utf-8")))
    return base64.b64encode(sig).decode("ascii")


def trae_exchange_by_auth_code(auth_code: str, verifier: str, identity: dict, meta: dict, cb_host: str = "") -> tuple:
    """AuthCode 兑换（无需私钥签名，只要 DevicePublicKey），返回 (access, refresh, 详情或错误)。"""
    body = {
        "ClientID": meta["client_id"],
        "AuthCode": auth_code,
        "CodeVerifier": verifier,
        "DeviceInfo": trae_device_info(identity, meta["app_version"]),
        "IDEVersion": meta["app_version"],
    }
    headers = _trae_exchange_headers(identity, meta["app_version"])
    base_host = cb_host or TRAE_ACCOUNT_API
    errors = []

    try:
        st, _, j = http_json("POST", base_host + TRAE_EXCHANGE_PATH, headers, body, timeout=30)
        access, refresh, err = _parse_trae_exchange(j, st)
        if access and refresh:
            return access, refresh, f"{base_host}{TRAE_EXCHANGE_PATH}"
        errors.append(f"主端点: {err}")
    except NetworkError as e:
        errors.append(f"主端点网络异常: {safe_msg(str(e), 80)}")

    # 旧端点兜底（社区已验证的兼容形态）
    legacy_headers = dict(headers)
    legacy_headers.pop("x-cloudide-token", None)
    legacy_variants = [
        {"ClientID": meta["client_id"], "AuthCode": auth_code, "CodeVerifier": verifier,
         "DeviceID": identity["device_id"], "PlatformCode": "IDE_PC"},
        {"ClientID": meta["client_id"], "Code": auth_code, "CodeVerifier": verifier,
         "DeviceID": identity["device_id"], "PlatformCode": "IDE_PC"},
    ]
    for idx, lb in enumerate(legacy_variants, start=1):
        try:
            st, _, j = http_json("POST", TRAE_LEGACY_OAUTH + TRAE_LEGACY_EXCHANGE_PATH, legacy_headers, lb, timeout=30)
            access, refresh, err = _parse_trae_exchange(j, st)
            if access and refresh:
                return access, refresh, f"{TRAE_LEGACY_OAUTH}{TRAE_LEGACY_EXCHANGE_PATH}(兼容{idx})"
            errors.append(f"旧端点{idx}: {err}")
        except NetworkError as e:
            errors.append(f"旧端点{idx}网络异常: {safe_msg(str(e), 80)}")

    raise RuntimeError("AuthCode 兑换失败 → " + " | ".join(errors))


def trae_exchange_by_refresh(refresh_token: str, identity: dict, meta: dict) -> tuple:
    """用 RT + ECDSA DeviceProof 换新 AT（用于回调直传 refreshToken 形态兜底）。"""
    path = TRAE_EXCHANGE_PATH
    ts = int(time.time())
    nonce = secrets.token_hex(16)
    msg = "\n".join(["POST", path, meta["client_id"], refresh_token, str(ts), nonce])
    sig = _dss_sign_der_b64(identity["private_pem"], msg)
    body = {
        "ClientID": meta["client_id"],
        "ClientSecret": "",
        "RefreshToken": refresh_token,
        "DeviceInfo": trae_device_info(identity, meta["app_version"]),
        "DeviceProof": {"Signature": sig, "Timestamp": ts, "Nonce": nonce},
        "IDEVersion": meta["app_version"],
    }
    st, _, j = http_json("POST", TRAE_ACCOUNT_API + path, _trae_exchange_headers(identity, meta["app_version"]), body, timeout=30)
    access, next_refresh, err = _parse_trae_exchange(j, st)
    if access:
        return access, next_refresh or refresh_token, ""
    raise RuntimeError(f"refreshToken 兑换 accessToken 失败：{err}")


class _TraeCallbackServer(http.server.ThreadingHTTPServer):
    # Windows 下不能开 SO_REUSEADDR，否则两个进程可能同时绑到同一端口导致回调被截走
    allow_reuse_address = False
    daemon_threads = True


def start_trae_callback_server(preferred_port: int, result_q: queue.Queue):
    class Handler(http.server.BaseHTTPRequestHandler):
        def _handle(self):
            parsed = urllib.parse.urlsplit(self.path or "/")
            params = parse_trae_query(parsed.query)
            if parsed.path in ("/authorize", "/", "/authorize/") and any(k in params for k in CRED_MARKERS):
                try:
                    result_q.put_nowait(("callback", self.path))
                except Exception:
                    pass
                html = (
                    "<!doctype html><html><head><meta charset='utf-8'><title>授权完成</title></head>"
                    "<body style='font-family:sans-serif;text-align:center;padding-top:64px'>"
                    "<h2>授权成功</h2><p>请回到电脑终端查看结果，本页面可以关闭。</p></body></html>"
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(html)))
                self.end_headers()
                self.wfile.write(html)
            else:
                # 官网在线探测请求：返回 200 让页面继续走，但绝不当作登录完成
                body = b"OK"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        do_GET = _handle

        def log_message(self, fmt, *args):
            pass

    try:
        srv = _TraeCallbackServer(("127.0.0.1", preferred_port), Handler)
        used_port = srv.server_address[1]
        if preferred_port and used_port != preferred_port:
            print(f"[提示] 端口 {preferred_port} 被占用，已改用空闲端口 {used_port}")
        return srv, used_port
    except OSError as e:
        print(f"[提示] 端口 {preferred_port} 绑定失败（{e}），改用系统分配的随机端口")
        srv = _TraeCallbackServer(("127.0.0.1", 0), Handler)
        return srv, srv.server_address[1]


def stop_trae_callback_server(srv, thread=None):
    """安全关闭本地回调服务：只有 serve_forever 线程仍在跑时才调 shutdown()。

    socketserver.shutdown() 会阻塞等待 serve_forever 循环退出；若循环从未启动或已退出，
    直接调用 shutdown() 会永久死锁。
    """
    try:
        if thread is not None and thread.is_alive():
            srv.shutdown()
    except Exception:
        pass
    try:
        srv.server_close()
    except Exception:
        pass


_PASTE_STDIN_BUF = []


def _poll_stdin_line() -> str:
    """非阻塞读取一行粘贴输入。

    不启后台读 stdin 线程：常驻菜单里用浏览器回调完成一次 Trae 授权后，残留的读线程
    会继续抢走用户下一次菜单输入，表现为「菜单卡住」。
    """
    if os.name == "nt":
        try:
            import msvcrt
        except Exception:
            return ""
        while msvcrt.kbhit():
            ch = msvcrt.getwch()
            if ch in ("\r", "\n"):
                line = "".join(_PASTE_STDIN_BUF).strip()
                _PASTE_STDIN_BUF.clear()
                if line:
                    return line
                continue
            if ch == "\b":
                if _PASTE_STDIN_BUF:
                    _PASTE_STDIN_BUF.pop()
                continue
            if ch in ("\x00", "\xe0"):
                if msvcrt.kbhit():
                    msvcrt.getwch()
                continue
            if ch == "\x03":
                raise KeyboardInterrupt
            _PASTE_STDIN_BUF.append(ch)
        return ""
    try:
        import select
        if not sys.stdin or not sys.stdin.isatty():
            return ""
        ready, _, _ = select.select([sys.stdin], [], [], 0)
        if ready:
            return sys.stdin.readline().strip()
    except Exception:
        pass
    return ""


def _exp_iso(access: str, fallback: str = "") -> str:
    exp = jwt_payload(access).get("exp")
    if exp:
        try:
            return time.strftime("%Y-%m-%dT%H:%M:%S+08:00", time.gmtime(int(exp) + 8 * 3600))
        except Exception:
            pass
    return str(fallback or "")


def _trae_export_from_entry(e: dict, include_priv: bool = True) -> dict:
    d = {
        "trae_access": e.get("access", ""),
        "trae_refresh": e.get("refresh", ""),
        "trae_device": e.get("device", ""),
        "trae_machine_id": e.get("machine_id", ""),
        "trae_expired_at": e.get("expired_at", ""),
        "trae_user_id": e.get("uid", ""),
        "trae_nickname": e.get("nickname", ""),
        "trae_phone_hint": e.get("hint", ""),
        "trae_client_id": e.get("client_id", TRAE_DEFAULT_CLIENT_ID),
        "trae_app_version": e.get("app_version", ""),
        "trae_platform_code": e.get("platform_code", "IDE_PC"),
        "trae_auth_source": e.get("auth_source", "browser_oauth"),
    }
    if include_priv and e.get("device_priv"):
        d["trae_device_priv"] = e["device_priv"]
        d["trae_device_pub"] = e.get("device_pub", "")
    return d


def trae_browser_authorize(args, store: dict, store_path: str) -> dict:
    meta = find_trae_product()
    # 设备身份必须在生成授权 URL 前确定：AuthCode 会绑定 URL 里声明的 device_id。
    identity = None
    wanted_did = str(getattr(args, "device_id", "") or "").strip()
    if wanted_did:
        for e in store["trae"].values():
            if e.get("device") == wanted_did and e.get("device_priv") and e.get("device_pub"):
                identity = {
                    "device_id": e["device"], "machine_id": e.get("machine_id") or secrets.token_hex(16),
                    "private_pem": e["device_priv"], "public_pem": e["device_pub"], "from": "store",
                }
                break
        if identity is None:
            raise RuntimeError(f"--device-id {wanted_did} not found in store with device keys")
        print(f"[1/4] Reuse dedicated device identity from store (device_id={wanted_did})")
    elif args.reuse_pc_device:
        identity = trae_pc_device_identity()
        print("[提示] 使用本机 Trae 桌面已注册的设备号/密钥（注意：同一设备号多个账号每天只有一个能签到，9095）")
    else:
        identity = trae_new_device_identity()
        print(f"[1/4] 已为该账号生成专属设备身份（设备号长度 {len(identity['device_id'])} 位 + 独立 P-256 密钥对）")

    verifier, challenge = trae_pkce_pair()
    result_q: queue.Queue = queue.Queue()
    srv, port = start_trae_callback_server(args.port, result_q)
    auth_url = build_trae_authorize_url(identity, challenge, port, meta)

    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()

    try:
        print(f"[2/4] 等待浏览器授权回调（http://127.0.0.1:{port}/authorize，超时 {args.timeout} 秒）")
        print("      授权链接（不泄露给他人）：")
        print("      " + auth_url)
        if not args.no_open:
            opened_label = ""
            if not getattr(args, "normal_browser", False):
                opened_label = open_browser_incognito(auth_url)
            if opened_label:
                print(f"      已用 {opened_label} 打开（不带本机网页 Cookie，直接出登录表单，不会显示本机旧账号）。")
            else:
                try:
                    webbrowser.open(auth_url)
                    print("      已用默认浏览器打开（如需换号，页面若显示『欢迎回来』其它账号，请点『使用其他账号登录』）。")
                except Exception as e:
                    print(f"      自动打开浏览器失败，请手动复制上方链接到浏览器: {e}")
        else:
            print("      提示：手动在浏览器打开时若显示本机旧账号『欢迎回来』，点『使用其他账号登录』即可。")
        print("      操作提示：登录完成后页面会出现一次『欢迎回来 <你的账号>』确认卡，点一次绿色按钮即可；")
        print("                绿色按钮虽写着『登录并打开 TRAE』，但带 PKCE 时实际只跳回本地回调，不会拉起桌面客户端。")
        print("      若浏览器跳转 127.0.0.1 后页面打不开，可复制地址栏完整 URL 粘贴到本窗口后按回车：")

        item = None
        deadline = time.monotonic() + max(60, args.timeout)
        while time.monotonic() < deadline:
            pasted = _poll_stdin_line()
            if pasted:
                item = ("paste", pasted)
                break
            try:
                item = result_q.get(timeout=min(0.15, max(0.05, deadline - time.monotonic())))
                break
            except queue.Empty:
                continue
    finally:
        stop_trae_callback_server(srv, t)

    if item is None:
        raise TimeoutError(f"等待 Trae 授权超时（{args.timeout} 秒）")
    kind, payload = item
    print(f"      [OK] 收到{'官网回调' if kind == 'callback' else '手动粘贴的链接'}，正在解析并兑换 ...")

    info = parse_trae_callback(payload)

    if info["auth_code"]:
        access, refresh, used_ep = trae_exchange_by_auth_code(
            info["auth_code"], verifier, identity, meta, cb_host=info["host"]
        )
        print(f"      [OK] AuthCode 兑换成功（{used_ep}）")
    elif info["refresh_token"]:
        access, refresh, _ = trae_exchange_by_refresh(info["refresh_token"], identity, meta)
        print("      [OK] 回调直传 refreshToken 已通过设备签名兑换 accessToken")
    else:
        raise RuntimeError("回调里没有可识别的授权码或 refreshToken（请确认登录完成后地址栏完整 URL）")

    # 稳定 user_id：优先 AT JWT payload.data.id（与 App 去重口径一致）
    claims = jwt_payload(access)
    cdata = claims.get("data") if isinstance(claims.get("data"), dict) else {}
    uid = str(cdata.get("id") or info["uid"] or "").strip()
    if not uid:
        raise RuntimeError("无法从 token 中解析稳定账号 ID")

    # 先原子落盘 AT/RT 与设备密钥，再做只读状态验证
    entry = {
        "uid": uid,
        "nickname": info["nickname"] or str(cdata.get("username") or ""),
        "hint": info["phone_hint"] or "",
        "access": access, "refresh": refresh,
        "device": identity["device_id"], "machine_id": identity["machine_id"],
        "device_pub": identity["public_pem"], "device_priv": identity["private_pem"],
        "platform_code": "IDE_PC", "client_id": meta["client_id"], "app_version": meta["app_version"],
        "expired_at": _exp_iso(access), "auth_source": "browser_oauth", "updated_at": int(time.time()),
    }
    if not entry["hint"] and entry["uid"]:
        entry["hint"] = f"ID {entry['uid'][-4:]}"
    upsert_store_account(store_path, "trae", uid, entry, sync_dict=store)
    print(f"      [OK] 已保存账号 {uid}（尾号/提示 {entry['hint'] or '-'}）到 {store_path}")

    print("[4/4] 只读检查签到状态（不调用 claim、不消耗奖励、不刷新 token） ...")
    try:
        st, _, sj = http_json(
            "POST", TRAE_STATUS_URL, {
                "Content-Type": "application/json",
                "Accept": "application/json",
                "User-Agent": "Trae/1.107.1",
                "Authorization": "Cloud-IDE-JWT " + access,
                "x-device-id": identity["device_id"],
                "x-device-type": "windows",
                "x-os-version": "10.0.19045",
                "x-app-version": meta["app_version"],
            }, {"req_source": 1}, timeout=15,
        )
        code = _int_code((sj or {}).get("code")) if isinstance(sj, dict) else -1
        msg = safe_msg((sj or {}).get("message") or (sj or {}).get("msg") if isinstance(sj, dict) else "")
        if code == 0 or code == 200:
            print(f"      [OK] 状态接口通过：HTTP {st} code={code}，今日{'已签到' if (sj or {}).get('checked_in') else '未签到'}，"
                  f"checked_in={(sj or {}).get('checked_in')}，enable={(sj or {}).get('enable')}")
        else:
            print(f"      [注意] 状态接口返回 code={code}（HTTP {st}）：{msg or '-'}（若为 9074 请先观察，不要频繁重试）")
    except Exception as e:
        print(f"      [提示] 状态只读检查未完成（凭据已保存）: {safe_msg(str(e), 100)}")

    return _trae_export_from_entry(entry, include_priv=True)


# =====================================================================
# 传统桌面提取（原逻辑保留）与命令行入口
# =====================================================================

def legacy_desktop_extract(export_device_key: bool = False) -> dict:
    result = {}
    try:
        t = extract_trae()
        result.update(t)
        print("[OK] Trae 凭据提取成功")
        if export_device_key:
            with open(find_trae_storage(), encoding="utf-8") as f:
                storage = json.load(f)
            raw = storage.get(DC_KEY_PREFIX + t["trae_device"])
            dev = decrypt_trae(raw) if raw else {}
            if isinstance(dev, str):
                dev = json.loads(dev)
            result["trae_device_pub"] = str(dev.get("publicKeyPEM") or "")
            result["trae_device_priv"] = str(dev.get("privateKeyPEM") or "")
            print("[WARN] 已显式导出本机 Trae 设备私钥，checkin_auth.json 属于敏感文件，请勿外发")
    except SystemExit as e:
        print(e)
    except Exception as e:
        print(f"[SKIP] Trae 提取失败: {e}")
    try:
        wb = extract_workbuddy()
        result.update(wb)
        if wb:
            print("[OK] WorkBuddy 凭据提取成功")
    except Exception as e:
        print(f"[SKIP] WorkBuddy 提取失败: {e}")
    return result


def export_all_from_store(store: dict) -> list:
    items = []
    for uid in sorted(store.get("wb", {})):
        e = store["wb"][uid]
        if e.get("token"):
            items.append(_wb_export_from_entry(e))
    for uid in sorted(store.get("trae", {})):
        e = store["trae"][uid]
        if e.get("access"):
            items.append(_trae_export_from_entry(e, include_priv=True))
    return items


def parse_args(argv=None):
    p = argparse.ArgumentParser(
        description="Trae / WorkBuddy 凭据提取与单账号浏览器独立授权工具",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例:\n"
            "  python extract_tokens.py                    # 老用法：提取桌面当前登录态\n"
            "  python extract_tokens.py --auth wb          # WB 浏览器独立授权 1 个账号\n"
            "  python extract_tokens.py --auth trae        # Trae 浏览器独立授权 1 个账号\n"
            "  python extract_tokens.py --auth wb --loop   # 连续给多个账号分别授权\n"
            "  python extract_tokens.py --export-all       # 导出 auth_store.json 全部已授权账号\n"
        ),
    )
    p.add_argument("--auth", choices=["wb", "workbuddy", "trae"], help="进入单账号浏览器授权模式（不走桌面登录态）")
    p.add_argument("--site", choices=["cn"], default="cn", help="WorkBuddy 站点（当前仅支持 cn）")
    p.add_argument("--loop", action="store_true", help="浏览器授权模式下，授权完一个后询问是否继续授权下一个")
    p.add_argument("--interactive", action="store_true", help="进入常驻循环菜单（双击 run.cmd 默认进入，可随时切换平台或导出）")
    p.add_argument("--no-open", action="store_true", help="不自动打开浏览器，只打印授权链接")
    p.add_argument("--normal-browser", action="store_true", help="Trae 授权不用无痕窗口，改用默认浏览器打开")
    p.add_argument("--no-device-token", action="store_true", help="WorkBuddy 授权时不调用本机 Turing 生成 X-Device-Token")
    p.add_argument("--timeout", type=int, default=300, help="等待浏览器授权秒数（默认 300）")
    p.add_argument("--port", type=int, default=17388, help="Trae 本地回调首选端口（默认 17388，被占自动换随机端口）")
    p.add_argument("--reuse-pc-device", action="store_true", help="Trae 授权沿用本机桌面端设备号与密钥（多号会共享 9095 名额）")
    p.add_argument("--device-id", default="", help="Trae 重授权时指定本地凭据库中已有的设备号（沿用其专属密钥，需在生成链接前确定）")
    p.add_argument("--force-login", dest="force_login", action="store_true", default=True,
                  help="WB 授权链接加 force_login=1，避免网页旧 Cookie 静默登错号（默认开启）")
    p.add_argument("--no-force-login", dest="force_login", action="store_false", help="不加 force_login=1")
    p.add_argument("--export-all", action="store_true", help="把 auth_store.json 里所有已保存账号导出为批量格式")
    p.add_argument("--export-device-key", action="store_true", help="传统桌面提取 Trae 时显式导出本机设备私钥（敏感）")
    p.add_argument("--out", default=DEFAULT_OUT, help="导出 JSON 路径（默认脚本目录 checkin_auth.json）")
    p.add_argument("--store", default=DEFAULT_STORE, help="本地多账号凭据库路径（默认脚本目录 auth_store.json）")
    return p.parse_args(argv)


def _confirm_next_account() -> bool:
    try:
        ans = input("\n继续授权【同一个平台】的下一个账号请输入 y 回车；结束请输入 N 回车 [y/N]: ").strip().lower()
    except (EOFError, KeyboardInterrupt):
        print("\n已结束连续授权。")
        return False
    return ans in ("y", "yes")


def _copy_text_to_win_clipboard(text: str) -> bool:
    """纯 ctypes 调 Win32 API 写 Unicode 剪贴板（不启动外部进程，中文无乱码）。"""
    if sys.platform != "win32":
        return False
    import ctypes
    from ctypes import wintypes
    CF_UNICODETEXT = 13
    GMEM_MOVEABLE = 0x0002
    kernel32 = ctypes.windll.kernel32
    user32 = ctypes.windll.user32
    kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = wintypes.HGLOBAL
    kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
    user32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
    user32.SetClipboardData.restype = wintypes.HANDLE
    data = text.encode("utf-16-le") + b"\x00\x00"
    ok = False
    if user32.OpenClipboard(None):
        try:
            user32.EmptyClipboard()
            h = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
            if h:
                ptr = kernel32.GlobalLock(h)
                if ptr:
                    ctypes.memmove(ptr, data, len(data))
                    kernel32.GlobalUnlock(h)
                    if user32.SetClipboardData(CF_UNICODETEXT, h):
                        ok = True
            if not ok:
                user32.EmptyClipboard()
        finally:
            user32.CloseClipboard()
    return ok


def copy_file_to_clipboard(path: str) -> bool:
    try:
        text = open(path, encoding="utf-8").read()
        return _copy_text_to_win_clipboard(text)
    except Exception:
        return False


def export_store_to_file(store_path: str, out_path: str) -> tuple:
    """把 auth_store.json 里全部账号导出到 checkin_auth.json（1 个用扁平格式，多个用 accounts 批量格式）。"""
    store = load_auth_store(store_path)
    items = export_all_from_store(store)
    if not items:
        return 0, 0, "auth_store.json 里还没有已保存的独立授权账号"
    payload = items[0] if len(items) == 1 else {"accounts": items}
    write_json_atomic(out_path, payload)
    wb_n = sum(1 for x in items if "wb_token" in x)
    return len(items), wb_n, ""


def _print_saved_summary(store_path: str) -> None:
    store = load_auth_store(store_path)
    wb, tr = store["wb"], store["trae"]
    if not wb and not tr:
        print("  当前 auth_store.json 里还没有保存的独立授权账号。")
        return
    print(f"  当前已保存账号（WB {len(wb)} 个 · Trae {len(tr)} 个）：")
    for k, e in wb.items():
        hint = f"尾号{e.get('phone_tail')}" if e.get("phone_tail") else f"ID尾号{str(k)[-4:]}"
        print(f"    [WorkBuddy] {e.get('nickname') or '未命名'}（{hint}）")
    for k, e in tr.items():
        print(f"    [Trae]      {e.get('nickname') or '未命名'}（{e.get('hint') or 'ID尾号' + str(k)[-4:]}）")


def interactive_menu(args) -> int:
    """常驻循环菜单：授权完自动回菜单，随时可切换平台或一键导出，绝不被卡在 Y/N。"""
    out_path = args.out
    store_path = args.store

    def auto_export_and_copy(reason: str):
        n, wb_n, err = export_store_to_file(store_path, out_path)
        if err:
            print(f"  [提示] {err}")
            return False
        copied = copy_file_to_clipboard(out_path)
        tr_n = n - wb_n
        fmt = "扁平单账号格式" if n == 1 else '{"accounts":[...]} 批量格式'
        print(f"\n[自动导出 · {reason}] 已写入 {out_path}（共 {n} 个：WB {wb_n} / Trae {tr_n}，{fmt}）")
        print(f"  剪贴板复制：{'成功（可直接粘贴到 App）' if copied else '未成功，请手动打开 checkin_auth.json 复制'}")
        return True

    while True:
        print("\n" + "=" * 58)
        print("  签到凭据助手 · 常驻菜单（可连续操作多个账号/平台）")
        print("=" * 58)
        print("  1. 浏览器授权 WorkBuddy 账号（添加或更新已有号）")
        print("  2. 浏览器授权 Trae 账号（无痕窗口打开，添加或更新）")
        print("  3. 导出 auth_store.json 全部账号到 checkin_auth.json 并复制")
        print("  4. 查看当前 auth_store.json 里已保存了哪些账号")
        print("  5. 传统提取电脑桌面端当前登录态（覆盖 checkin_auth.json）")
        print("  0. 退出")
        try:
            choice = input("\n请输入数字后按回车: ").strip().lower()
        except (EOFError, KeyboardInterrupt):
            choice = "0"
            print("")

        if choice == "1" or choice == "2":
            mode = "wb" if choice == "1" else "trae"
            try:
                store = load_auth_store(store_path)
                if mode == "wb":
                    wb_browser_authorize(args, store, store_path)
                else:
                    trae_browser_authorize(args, store, store_path)
                auto_export_and_copy("本次授权完成")
                print("\n  → 已回到主菜单：想继续加别的号直接输入 1 或 2，想复制 JSON 输入 3，想退出输入 0。")
            except Exception as e:
                print(f"\n[失败] 本次授权未完成：{e}")
                print("  已保存过的账号不受影响，已自动回到主菜单，可换其它选项继续。")
            continue

        if choice == "3":
            n, wb_n, err = export_store_to_file(store_path, out_path)
            if err:
                print(f"[提示] {err}，请先用选项 1 或 2 授权至少一个账号。")
            else:
                copied = copy_file_to_clipboard(out_path)
                print(f"[OK] 已导出全部 {n} 个账号到 {out_path}，剪贴板复制{'成功' if copied else '失败（请手动打开文件复制）'}。")
                print("     App 导入路径：添加账号 → 备用方式：批量粘贴 JSON 导入（支持批量 accounts 格式）。")
            continue

        if choice == "4":
            _print_saved_summary(store_path)
            continue

        if choice == "5":
            try:
                if os.path.exists(out_path):
                    shutil.copyfile(out_path, out_path + ".before_legacy")
                result = legacy_desktop_extract(export_device_key=args.export_device_key)
                if not result:
                    print("[失败] 未提取到桌面端凭据，原导出文件未改动。")
                    continue
                write_json_atomic(out_path, result)
                copied = copy_file_to_clipboard(out_path)
                print(f"[OK] 已提取桌面端当前登录态并写入 {out_path}（旧导出文件已备份为 .before_legacy），剪贴板{'已复制' if copied else '复制失败'}。")
            except Exception as e:
                print(f"[失败] 传统提取异常：{e}")
            continue

        if choice in ("0", "q", "quit", "exit"):
            try:
                if os.path.exists(store_path):
                    stale = (not os.path.exists(out_path)) or (os.path.getmtime(store_path) > os.path.getmtime(out_path) + 0.5)
                    if stale:
                        n, _, err = export_store_to_file(store_path, out_path)
                        if not err:
                            copy_file_to_clipboard(out_path)
                            print(f"[退出前已自动补导出] {n} 个账号已写入 {out_path}")
            except Exception as e:
                print(f"[提示] 退出前自动导出未完成：{e}")
            print(f"已退出。凭据库位置：{store_path}")
            return 0

        print("输入无效：请输入 1、2、3、4、5 或 0。")


def main(argv=None):
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    args = parse_args(argv)
    out_path = args.out
    store_path = args.store
    if args.interactive:
        return interactive_menu(args)
    store = load_auth_store(store_path)

    if args.export_all:
        items = export_all_from_store(store)
        if not items:
            print("[ERROR] auth_store.json 里还没有已授权保存的账号，请先运行 --auth wb 或 --auth trae")
            return 2
        payload = items[0] if len(items) == 1 else {"accounts": items}
        write_json_atomic(out_path, payload)
        print(f"\n[DONE] 已导出 {len(items)} 个账号到 {out_path}")
        if len(items) > 1:
            print("      批量格式为 {\"accounts\":[...]}（请用支持批量导入的新版 App 一次粘贴导入）")
        _print_export_notice()
        return 0

    if not args.auth:
        result = legacy_desktop_extract(export_device_key=args.export_device_key)
        write_json_atomic(out_path, result)
        print(f"已写入 {out_path}")
        print("字段:", ", ".join(result.keys()))
        return 0

    mode = "wb" if args.auth in ("wb", "workbuddy") else "trae"
    if mode == "wb" and args.device_id:
        print("[WARN] --device-id 仅用于 Trae，WorkBuddy 授权忽略该参数")
    if mode == "trae" and args.loop and (args.device_id or args.reuse_pc_device):
        print("[WARN] 连续加号与固定设备号同时使用时，多个账号会共用同一设备号（可能触发 9095 设备名额限制）")
    results = []
    round_no = 1
    while True:
        print("=" * 56)
        print(f"  浏览器独立授权 · 第 {round_no} 个 · {'WorkBuddy' if mode == 'wb' else 'Trae'}")
        print("  与桌面端当前登录互不影响；结果只写入本机文件")
        print("=" * 56)
        try:
            if mode == "wb":
                one = wb_browser_authorize(args, store, store_path)
            else:
                one = trae_browser_authorize(args, store, store_path)
            results.append(one)
            # 本轮成功立即导出（单账号扁平格式向后兼容），后续账号失败也不丢已完成的
            payload = results[0] if len(results) == 1 else {"accounts": results}
            write_json_atomic(out_path, payload)
            print(f"\n[OK] 已导出 {len(results)} 个账号到 {out_path}")
            if len(results) > 1:
                print("      当前导出为批量格式 {\"accounts\":[...]}（M2 起 App 支持一次粘贴导入）")
        except Exception as e:
            print(f"\n[ERROR] 本账号授权未完成：{e}")
            if not results:
                # 本轮第一个都没成功：不覆盖旧 checkin_auth.json，避免误拿旧文件粘贴
                if os.path.exists(out_path) and out_path == DEFAULT_OUT:
                    print(f"[提示] 保留已有的 {out_path} 未改动；注意别误把旧凭据粘进 App。")

        if not args.loop or not _confirm_next_account():
            break
        round_no += 1

    if results:
        _print_export_notice()
        return 0
    return 1


def _print_export_notice():
    print("=" * 56)
    print("  下一步：打开 App →「＋ 添加账号」→ 粘贴 checkin_auth.json 内容 → 确认导入")
    print("  安全提醒：该文件含长期 refreshToken（Trae 独立授权还含设备私钥），")
    print("            等同于账号密码，请勿发给别人或提交到 git。粘贴后可随便复制点别的文字覆盖剪贴板。")
    print("=" * 56)


if __name__ == "__main__":
    sys.exit(main())
