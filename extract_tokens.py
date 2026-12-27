#!/usr/bin/env python3
"""从电脑端提取 Trae / WorkBuddy 登录凭据，输出手机 App 可导入的 checkin_auth.json"""
import base64
import hashlib
import json
import os
import subprocess
import sys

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


def main():
    result = {}
    try:
        result.update(extract_trae())
        print("[OK] Trae 凭据提取成功")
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

    out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "checkin_auth.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)
    print(f"已写入 {out}")
    print("字段:", ", ".join(result.keys()))


if __name__ == "__main__":
    main()
