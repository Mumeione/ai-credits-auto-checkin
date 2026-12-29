#!/usr/bin/env python3
"""extract_tokens.py 的离线单元/集成测试（不触碰真实账号、不读写仓库根目录的凭据文件）。

运行：python -m unittest discover -s tests -v
"""
import base64
import hashlib
import http.client
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)

import extract_tokens as ext  # noqa: E402


def fake_jwt(payload: dict) -> str:
    def b64(d):
        return base64.urlsafe_b64encode(json.dumps(d).encode()).rstrip(b"=").decode()
    return f"{b64({'alg': 'RS256', 'typ': 'JWT'})}.{b64(payload)}.sigpart"


def make_args(**kw):
    base = dict(
        auth="wb", loop=False, no_open=True, no_device_token=False, timeout=30,
        port=17388, reuse_pc_device=False, force_login=True, device_id="", normal_browser=False,
        export_all=False, export_device_key=False,
    )
    base.update(kw)
    return type("Args", (), base)()


class WbOAuthTests(unittest.TestCase):
    def test_decorate_url_keeps_state_and_adds_hints(self):
        raw = "https://www.workbuddy.cn/login?platform=workbuddy&state=abc%2B1"
        out = ext.decorate_wb_auth_url(raw, "5.13.2", force_login=True)
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(out).query))
        self.assertEqual(q["state"], "abc+1")
        self.assertEqual(q["version"], "5.13.2")
        self.assertEqual(q["force_login"], "1")
        self.assertTrue(q["loginSessionId"])
        out2 = ext.decorate_wb_auth_url(raw, "5.13.2", force_login=False)
        self.assertNotIn("force_login", urllib.parse.parse_qs(urllib.parse.urlsplit(out2).query))

    def _run_wb_flow(self, token_plan, fail_turing=False):
        with tempfile.TemporaryDirectory() as td:
            store_path = os.path.join(td, "auth_store.json")
            store = ext.load_auth_store(store_path)
            at = fake_jwt({"sub": "wb-uid-001", "nickname": "JWT名", "preferred_username": "13812341111"})
            state = {"seen_headers": [], "account_called": False, "store_existed_at_account": False}

            def fake_http(method, url, headers=None, payload=None, timeout=25):
                headers = dict(headers or {})
                if "/auth/state?" in url:
                    self.assertIn("X-Device-Token" if not fail_turing else "X-No-Authorization", headers)
                    if not fail_turing:
                        self.assertIn("X-Device-Token", headers)
                    self.assertNotIn("Origin", headers)
                    self.assertEqual(payload, {})
                    return 200, {}, {"code": 0, "data": {"state": "ST123", "authUrl": "https://www.workbuddy.cn/login?platform=workbuddy&state=ST123"}}
                if "/auth/token?" in url:
                    state["seen_headers"].append(headers)
                    self.assertNotIn("X-Domain", headers)
                    self.assertEqual(headers.get("X-No-Authorization"), "true")
                    item = token_plan.pop(0)
                    if item == "pending":
                        return 200, {}, {"code": 11217, "msg": "login ing"}
                    return 200, {}, {"code": 0, "data": {"accessToken": at, "refreshToken": "RT_NEW_1", "domain": "www.workbuddy.cn"}}
                if "/login/account?" in url:
                    state["account_called"] = True
                    state["store_existed_at_account"] = os.path.exists(store_path)
                    self.assertEqual(headers.get("Authorization"), "Bearer " + at)
                    self.assertNotIn("X-No-Authorization", headers)
                    self.assertEqual(headers.get("X-No-User-Id"), "true")
                    return 200, {}, {"code": 0, "data": {"uid": "wb-uid-001", "nickname": "小明", "enterpriseId": ""}}
                if "checkin-activity-status" in url:
                    self.assertEqual(url.split("/v2/")[0], "https://www.workbuddy.cn")
                    return 200, {}, {"code": 0, "data": {"today_checked_in": True, "streak_days": 3}}
                raise AssertionError("unexpected url: " + url)

            with mock.patch.object(ext, "wb_turing_token", side_effect=(RuntimeError("no turing") if fail_turing else lambda: ("v3:" + "A" * 60, "5.13.2"))), \
                    mock.patch.object(ext, "http_json", side_effect=fake_http), \
                    mock.patch.object(ext.time, "sleep", return_value=None):
                result = ext.wb_browser_authorize(make_args(), store, store_path)

            self.assertTrue(state["account_called"])
            self.assertTrue(state["store_existed_at_account"], "AT/RT 必须在拉取账号资料之前就已落盘")
            saved = ext.load_auth_store(store_path)
            self.assertEqual(saved["wb"]["wb-uid-001"]["refresh"], "RT_NEW_1")
            self.assertEqual(result["wb_token"], at)
            self.assertEqual(result["wb_refresh"], "RT_NEW_1")
            self.assertEqual(result["wb_uid"], "wb-uid-001")
            self.assertEqual(result["wb_nickname"], "小明")
            self.assertEqual(result["wb_phone_tail"], "1111")
            self.assertEqual(result["wb_domain"], "https://www.workbuddy.cn")
            return result, state

    def test_wb_flow_pending_then_success(self):
        result, state = self._run_wb_flow(["pending", "ok"])
        self.assertTrue(result["wb_token"].count(".") == 2)
        self.assertEqual(len(state["seen_headers"]), 2)
        for h in state["seen_headers"]:
            self.assertTrue(h.get("X-Device-Token", "").startswith("v3:"))

    def test_wb_flow_without_turing_still_works(self):
        _, state = self._run_wb_flow(["ok"], fail_turing=True)
        for h in state["seen_headers"]:
            self.assertNotIn("X-Device-Token", h)

    def test_wb_license_fatal_stops_without_saving(self):
        with tempfile.TemporaryDirectory() as td:
            store_path = os.path.join(td, "s.json")
            store = ext.load_auth_store(store_path)

            def fake_http(method, url, headers=None, payload=None, timeout=25):
                if "/auth/state" in url:
                    return 200, {}, {"code": 0, "data": {"state": "S", "authUrl": "https://www.workbuddy.cn/login?state=S"}}
                return 200, {}, {"code": 12005, "msg": "席位已满"}

            with mock.patch.object(ext, "wb_turing_token", return_value=("v3:" + "B" * 40, "5.13.2")), \
                    mock.patch.object(ext, "http_json", side_effect=fake_http), \
                    mock.patch.object(ext.time, "sleep", return_value=None):
                with self.assertRaises(RuntimeError) as ctx:
                    ext.wb_browser_authorize(make_args(), store, store_path)
            self.assertIn("12005", str(ctx.exception))
            self.assertEqual(ext.load_auth_store(store_path)["wb"], {})


class TraeOAuthTests(unittest.TestCase):
    def test_pkce_and_authorize_url(self):
        verifier, challenge = ext.trae_pkce_pair()
        expect = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        self.assertEqual(challenge, expect)
        ident = ext.trae_new_device_identity()
        self.assertTrue(ident["device_id"].isdigit() and len(ident["device_id"]) == 16)
        url = ext.build_trae_authorize_url(ident, challenge, 17388, {"app_version": "3.4.45", "plugin_version": "2.3.1", "client_id": "ono9krqynydwx5"})
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
        self.assertEqual(q["auth_callback_url"], ["http://127.0.0.1:17388/authorize"])
        self.assertEqual(q["code_challenge_method"], ["S256"])
        self.assertEqual(q["device_id"], [ident["device_id"]])
        self.assertEqual(q["client_id"], ["ono9krqynydwx5"])

    def test_callback_double_encoded_and_host_whitelist(self):
        ac_json = json.dumps({"AuthCode": "AUTH_CODE_+=="}, separators=(",", ":"))
        enc1 = urllib.parse.quote(ac_json, safe="")
        enc2 = urllib.parse.quote(enc1, safe="")
        url = (
            f"http://127.0.0.1:17388/authorize?authCodeInfo={enc2}"
            "&host=" + urllib.parse.quote(urllib.parse.quote("https://api.trae.cn"), safe="")
        )
        info = ext.parse_trae_callback(url)
        self.assertEqual(info["auth_code"], "AUTH_CODE_+==")
        self.assertEqual(info["host"], "https://api.trae.cn")

        bad = ext.parse_trae_callback("http://127.0.0.1/authorize?code=x&host=https://evil.example.com")
        self.assertEqual(bad["host"], "")

    def test_loopback_server_ignores_probe_and_accepts_callback(self):
        q = ext.queue.Queue()
        srv, port = ext.start_trae_callback_server(0, q)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            for path in ["/authorize", "/favicon.ico", "/?foo=bar"]:
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                conn.request("GET", path)
                resp = conn.getresponse()
                resp.read()
                conn.close()
                self.assertEqual(resp.status, 200)
                self.assertTrue(q.empty(), f"探测请求 {path} 不应触发完成")

            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            conn.request("GET", "/authorize?refreshToken=DIRECT_RT_001&userInfo=%7B%22UserID%22%3A%22U9%22%7D")
            resp = conn.getresponse()
            resp.read()
            conn.close()
            self.assertEqual(resp.status, 200)
            kind, raw = q.get(timeout=2)
            self.assertEqual(kind, "callback")
            info = ext.parse_trae_callback(raw)
            self.assertEqual(info["refresh_token"], "DIRECT_RT_001")
            self.assertEqual(info["uid"], "U9")
        finally:
            srv.shutdown()
            srv.server_close()

    def test_port_fallback_when_busy(self):
        q1 = ext.queue.Queue()
        s1, p1 = ext.start_trae_callback_server(0, q1)
        try:
            q2 = ext.queue.Queue()
            s2, p2 = ext.start_trae_callback_server(p1, q2)
            try:
                self.assertNotEqual(p1, p2)
            finally:
                ext.stop_trae_callback_server(s2)
        finally:
            ext.stop_trae_callback_server(s1)

    def test_end_to_end_trae_authorize_with_real_callback_and_mock_exchange(self):
        with tempfile.TemporaryDirectory() as td:
            store_path = os.path.join(td, "store.json")
            out_store = ext.load_auth_store(store_path)
            captured = {}
            at = fake_jwt({"data": {"id": "7399001122334455"}, "exp": int(time.time()) + 86400})

            def fake_http(method, url, headers=None, payload=None, timeout=25):
                if "ExchangeToken" in url:
                    captured["exchange_url"] = url
                    captured["exchange_headers"] = dict(headers or {})
                    captured["exchange_body"] = payload
                    return 200, {}, {"Result": {"Token": at, "RefreshToken": "TRAEE_NEW_RT"}}
                if "checkin_credits/status" in url:
                    captured["status_device"] = (headers or {}).get("x-device-id")
                    return 200, {}, {"code": 0, "checked_in": False, "enable": True}
                raise AssertionError("unexpected url " + url)

            def fake_open(url):
                cb = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["auth_callback_url"][0]
                q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
                captured["auth_did"] = q["device_id"][0]
                ac = urllib.parse.quote(json.dumps({"AuthCode": "GOOD_CODE"}))
                target = f"{cb}?authCodeInfo={urllib.parse.quote(ac)}"
                # 模拟浏览器发起到本机 loopback 的真实请求
                conn = http.client.HTTPConnection("127.0.0.1", ext.urllib.parse.urlsplit(cb).port, timeout=5)
                path_q = urllib.parse.urlsplit(target).path + "?" + urllib.parse.urlsplit(target).query
                conn.request("GET", path_q)
                resp = conn.getresponse()
                resp.read()
                conn.close()
                self.assertEqual(resp.status, 200)
                return True

            args = make_args(auth="trae", port=0, no_open=False, normal_browser=False)
            with mock.patch.object(ext, "http_json", side_effect=fake_http), \
                    mock.patch.object(ext, "open_browser_incognito", side_effect=lambda u: (fake_open(u), "MockBrowser")[1]), \
                    mock.patch.object(ext.webbrowser, "open", side_effect=fake_open):
                result = ext.trae_browser_authorize(args, out_store, store_path)

            self.assertEqual(captured["auth_did"], result["trae_device"])
            self.assertEqual(captured["status_device"], result["trae_device"])
            self.assertEqual(captured["exchange_body"]["DeviceInfo"]["DeviceID"], result["trae_device"])
            self.assertEqual(captured["exchange_body"]["AuthCode"], "GOOD_CODE")
            self.assertEqual(captured["exchange_headers"].get("x-cloudide-token"), "")
            self.assertIn("x-cloudide-token", captured["exchange_headers"])
            self.assertEqual(result["trae_refresh"], "TRAEE_NEW_RT")
            self.assertEqual(result["trae_user_id"], "7399001122334455")
            self.assertIn("-----BEGIN PRIVATE KEY-----", result["trae_device_priv"])
            self.assertIn("-----BEGIN PUBLIC KEY-----", result["trae_device_pub"])

    def test_exchange_never_accepts_metadata_error_as_token(self):
        with mock.patch.object(ext, "http_json", return_value=(400, {}, {"ResponseMetadata": {"Error": {"Code": "10101", "Message": "bad field", "StandardCode": "040004"}}})):
            ident = ext.trae_new_device_identity()
            with self.assertRaises(RuntimeError) as ctx:
                ext.trae_exchange_by_auth_code("bad", "v" * 64, ident, {"client_id": "ono9krqynydwx5", "app_version": "3.4.45"})
            self.assertIn("10101", str(ctx.exception))


class IncognitoBrowserTests(unittest.TestCase):
    def test_picks_edge_inprivate_or_chrome_incognito(self):
        fake_exe = r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"
        launched = []

        def fake_popen(cmd):
            launched.append(cmd)
            return object()

        real_isfile = os.path.isfile

        def fake_isfile(p):
            if p == fake_exe:
                return True
            return real_isfile(p)

        with mock.patch("os.path.isfile", side_effect=fake_isfile), \
                mock.patch.object(ext.shutil, "which", return_value=None), \
                mock.patch.dict(os.environ, {"ProgramFiles(x86)": r"C:\Program Files (x86)"}):
            label = ext.open_browser_incognito("https://www.trae.cn/authorization?x=1", popen_fn=fake_popen)
        self.assertIn("Edge", label)
        self.assertEqual(len(launched), 1)
        self.assertIn("--inprivate", launched[0])
        self.assertEqual(launched[0][-1], "https://www.trae.cn/authorization?x=1")

    def test_falls_back_gracefully_when_no_browser(self):
        with mock.patch("os.path.isfile", return_value=False), \
                mock.patch.object(ext.shutil, "which", return_value=None):
            label = ext.open_browser_incognito("https://example.com", popen_fn=lambda cmd: None)
        self.assertEqual(label, "")


class StoreTests(unittest.TestCase):
    def test_atomic_store_and_corrupt_backup(self):
        with tempfile.TemporaryDirectory() as td:
            p = os.path.join(td, "s.json")
            s = ext.load_auth_store(p)
            s["wb"]["u1"] = {"uid": "u1", "token": "tok"}
            ext.save_auth_store(s, p)
            self.assertEqual(ext.load_auth_store(p)["wb"]["u1"]["token"], "tok")

            with open(p, "w", encoding="utf-8") as f:
                f.write("{ broken json")
            s2 = ext.load_auth_store(p)
            self.assertEqual(s2["wb"], {})
            backups = [x for x in os.listdir(td) if ".corrupt." in x]
            self.assertEqual(len(backups), 1)

    def test_export_all_batch_shape(self):
        store = {"version": 1, "wb": {"u1": {"uid": "u1", "token": "AT", "refresh": "RT"}}, "trae": {}}
        items = ext.export_all_from_store(store)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["wb_token"], "AT")


class StoreLockAndMenuTests(unittest.TestCase):
    def test_stale_snapshot_upserts_never_wipe_other_platforms(self):
        with tempfile.TemporaryDirectory() as td:
            p = os.path.join(td, "store.json")
            s1 = ext.load_auth_store(p)
            s2 = ext.load_auth_store(p)  # 两个窗口都拿着旧的空快照
            ext.upsert_store_account(p, "wb", "w1", {"uid": "w1", "token": "WA", "refresh": "WR"}, sync_dict=s1)
            ext.upsert_store_account(p, "trae", "t1", {"uid": "t1", "access": "TA", "refresh": "TR"}, sync_dict=s2)
            final = ext.load_auth_store(p)
            self.assertEqual(len(final["wb"]), 1)
            self.assertEqual(len(final["trae"]), 1, "后一个窗口必须用合并写，不能把前一个窗口的 WB 账号抹掉")

    def test_truncated_json_is_salvaged_not_wiped(self):
        with tempfile.TemporaryDirectory() as td:
            p = os.path.join(td, "store.json")
            # 模拟真实事故现场：wb 写完，trae 还没写就截断
            full = {"version": 1, "wb": {"w1": {"uid": "w1", "token": "WA", "nickname": "123", "phone_tail": "1161"}}, "trae": {}}
            txt = json.dumps(full, ensure_ascii=False, indent=2)
            cut = txt.rfind('"trae"')
            with open(p, "w", encoding="utf-8") as f:
                f.write(txt[:cut].rstrip() + ",")
            st = ext.load_auth_store(p)
            self.assertIn("w1", st["wb"])
            self.assertTrue(os.path.exists(p), "可抢救时不应把原文件改名挪走")
            ext.upsert_store_account(p, "trae", "t9", {"uid": "t9", "access": "TA2"})
            reloaded = ext.load_auth_store(p)
            self.assertIn("w1", reloaded["wb"])
            self.assertIn("t9", reloaded["trae"])
            json.load(open(p, encoding="utf-8"))  # 修复后必须是合法 JSON

    def test_interactive_menu_can_switch_wb_wb_then_trae_and_export(self):
        with tempfile.TemporaryDirectory() as td:
            out = os.path.join(td, "checkin_auth.json")
            store_p = os.path.join(td, "store.json")
            args = ext.parse_args(["--interactive", "--out", out, "--store", store_p])
            calls = []

            def fake_wb(a, store, sp):
                calls.append("wb")
                n = len(calls)
                ext.upsert_store_account(sp, "wb", f"w{n}", {
                    "uid": f"w{n}", "token": f"WAT{n}", "refresh": f"WRT{n}", "domain": "https://www.workbuddy.cn",
                    "nickname": f"wb号{n}", "phone_tail": f"000{n}", "auth_source": "browser_oauth",
                })

            def fake_tr(a, store, sp):
                calls.append("trae")
                ext.upsert_store_account(sp, "trae", "t1", {
                    "uid": "t1", "access": "TAT", "refresh": "TRT", "device": "1234567890123456",
                    "nickname": "trae号", "hint": "199**02", "auth_source": "browser_oauth",
                })

            inputs = ["1", "1", "2", "3", "4", "0"]  # 连录两次 WB，然后直接切 Trae，再导出
            with mock.patch.object(ext, "wb_browser_authorize", side_effect=fake_wb), \
                    mock.patch.object(ext, "trae_browser_authorize", side_effect=fake_tr), \
                    mock.patch.object(ext, "copy_file_to_clipboard", return_value=True), \
                    mock.patch("builtins.input", side_effect=inputs):
                rc = ext.interactive_menu(args)

            self.assertEqual(rc, 0)
            self.assertEqual(calls, ["wb", "wb", "trae"])
            exported = json.load(open(out, encoding="utf-8"))
            self.assertIn("accounts", exported)
            self.assertEqual(len(exported["accounts"]), 3)


if __name__ == "__main__":
    unittest.main()
