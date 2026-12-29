#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
灵眸 WiFiCam 云端中继（局域网摄像头 → 外网查看）

原理：手机端（摄像头）主动【出站】连到本服务的 8081，注册成一台在线设备；
外网任意客户端访问 http://<服务器>:8081/d/<deviceId>/... ，本服务把请求原样
转发进那条 TCP 隧道，手机本地 127.0.0.1:8080 的 HTTP 服务直接把响应写回来。
所以网页控制台、MJPEG 实时流、文件下载、REST 接口全部原样可用。不需要公网 IP、
不需要路由器端口映射，手机侧只跑出一个长连接。

另外 /raw/<文件名> 提供安装包与升级描述文件的下载（不需要 token），
手机端「一键升级」就从这里取 wificam.json / viewer.json。

鉴权：Token（URL 带 ?token=xxx，或请求头 X-Token: xxx；注册行 REG <token> <deviceId>）
"""

import os
import re
import socket
import socketserver
import threading
import time
import uuid

PORT = int(os.environ.get("WIFICAM_PORT", "8081"))
VERSION = "1.1.0"
BASE = os.path.dirname(os.path.abspath(__file__))
RELEASE_DIR = os.environ.get("WIFICAM_RELEASE_DIR", os.path.join(BASE, "releases"))
NAME_OK = re.compile(r"^[A-Za-z0-9._-]{1,64}$")

TOKEN = os.environ.get("WIFICAM_TOKEN", "").strip()
if not TOKEN:
    for path in ("/opt/wificam-relay/TOKEN.txt", os.path.join(BASE, "TOKEN.txt")):
        try:
            with open(path, "r", encoding="utf-8") as f:
                TOKEN = f.read().strip()
            break
        except Exception:
            pass

DEVICES = {}
PENDING = {}
GUARD = threading.Lock()
LOGS = []
LOGS_MAX = 300


def log(msg):
    line = time.strftime("%Y-%m-%d %H:%M:%S ") + str(msg)
    LOGS.append(line)
    if len(LOGS) > LOGS_MAX:
        del LOGS[: len(LOGS) - LOGS_MAX]
    print(line, flush=True)


def read_line(sock, maxlen=512):
    buf = bytearray()
    while len(buf) < maxlen:
        ch = sock.recv(1)
        if not ch:
            return None
        if ch == b"\n":
            return bytes(buf).rstrip(b"\r")
        buf += ch
    return bytes(buf)


def read_until(sock, marker=b"\r\n\r\n", maxlen=16384):
    buf = bytearray()
    while len(buf) < maxlen:
        chunk = sock.recv(1)
        if not chunk:
            return None
        buf += chunk
        if buf.endswith(marker):
            return bytes(buf)
    return bytes(buf)


def close_quiet(sock):
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except Exception:
        pass
    try:
        sock.close()
    except Exception:
        pass


def pump(src, dst):
    try:
        while True:
            data = src.recv(32768)
            if not data:
                break
            dst.sendall(data)
    except Exception:
        pass
    finally:
        close_quiet(src)
        close_quiet(dst)


def token_of(head_text, query):
    if "token=" in query:
        for part in query.split("&"):
            if part.startswith("token="):
                return part[6:]
    lowered = (head_text or "").lower()
    for line in lowered.split("\r\n"):
        if line.startswith("x-token:"):
            return line.split(":", 1)[1].strip()
    return ""


def close_graceful(sock, wait=6.0):
    """先把发送方向关了，再把对端剩余数据读完，最后关闭。
    直接 shutdown(SHUT_RDWR) 会丢掉内核发送队列里还没发完的数据、让对端收到 RST，
    下载大文件时就会表现为“只下了一半”。"""
    try:
        sock.shutdown(socket.SHUT_WR)
    except Exception:
        pass
    deadline = time.time() + wait
    try:
        sock.settimeout(0.5)
        while time.time() < deadline:
            if not sock.recv(65536):
                break
    except Exception:
        pass
    try:
        sock.close()
    except Exception:
        pass


def http_response(sock, code, body, ctype="application/json; charset=utf-8", extra=""):
    if isinstance(body, str):
        body = body.encode("utf-8")
    head = (
        "HTTP/1.1 %d %s\r\n"
        "Content-Type: %s\r\n"
        "Content-Length: %d\r\n"
        "Access-Control-Allow-Origin: *\r\n"
        "%s"
        "Connection: close\r\n\r\n"
    ) % (code, "OK" if code == 200 else "ERR", ctype, len(body), extra)
    try:
        sock.sendall(head.encode("ascii") + body)
    except Exception:
        pass
    close_graceful(sock)


def device_snapshot():
    with GUARD:
        now = time.time()
        return [{"id": k, "idle": int(now - v["time"])} for k, v in DEVICES.items()]


def serve_home(sock):
    items = "".join(
        '<li><a href="/d/%s/">%s</a> <span>%ss 前活动</span></li>' % (d["id"], d["id"], d["idle"])
        for d in device_snapshot()
    )
    if not items:
        items = "<li>暂无设备在线</li>"
    rel = ""
    try:
        for name in sorted(os.listdir(RELEASE_DIR)):
            if name.lower().endswith(".apk"):
                rel += '<li><a href="/raw/%s">%s</a></li>' % (name, name)
    except Exception:
        pass
    html = (
        "<!doctype html><html><head><meta charset='utf-8'>"
        "<title>灵眸 WiFiCam 中继</title>"
        "<style>body{background:#0b0f16;color:#e9effa;font-family:sans-serif;padding:30px}"
        "a{color:#3ea1ff}li{margin:8px 0}span{color:#8fa3bf;font-size:12px}"
        "h3{color:#8fa3bf;font-size:13px;margin-top:26px}</style></head>"
        "<body><h2>灵眸 WiFiCam 云端中继</h2>"
        "<p>在线设备（点进去就是完整的网页控制台）：</p><ul>%s</ul>"
        "<h3>安装包下载</h3><ul>%s</ul>"
        "<p style='color:#8fa3bf;font-size:12px'>访问设备需要 token：在网址后加 ?token=你的令牌</p>"
        "</body></html>"
    ) % (items, rel or "<li>暂无安装包</li>")
    http_response(sock, 200, html, "text/html; charset=utf-8")


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        sock.settimeout(20)
        first = read_line(sock)
        if not first:
            close_quiet(sock)
            return
        try:
            text = first.decode("utf-8", "replace")
        except Exception:
            close_quiet(sock)
            return

        if text.startswith("REG "):
            return self.on_register(sock, text)
        if text.startswith("DATA "):
            return self.on_data(sock, text)
        return self.on_http(sock, text)

    def on_register(self, sock, line):
        parts = line.split()
        if len(parts) < 3:
            close_quiet(sock)
            return
        token, device_id = parts[1], parts[2]
        if TOKEN and token != TOKEN:
            log("REG 拒绝：token 不对 device=%s" % device_id)
            close_quiet(sock)
            return
        sock.settimeout(None)
        entry = {"sock": sock, "time": time.time(), "lock": threading.Lock()}
        with GUARD:
            old = DEVICES.get(device_id)
            DEVICES[device_id] = entry
        if old:
            close_quiet(old["sock"])
        log("设备上线 %s（%s）" % (device_id, self.client_address[0]))
        try:
            while True:
                data = sock.recv(64)
                if not data:
                    break
                entry["time"] = time.time()
        except Exception:
            pass
        finally:
            with GUARD:
                if DEVICES.get(device_id) is entry:
                    DEVICES.pop(device_id, None)
            log("设备离线 %s" % device_id)
            close_quiet(sock)

    def on_data(self, sock, line):
        pairs = line.split()
        sid = pairs[1] if len(pairs) > 1 else ""
        with GUARD:
            slot = PENDING.get(sid)
        if not slot:
            close_quiet(sock)
            return
        sock.settimeout(None)
        slot["device"] = sock
        slot["event"].set()
        try:
            while True:
                time.sleep(1)
        except Exception:
            pass

    def on_http(self, sock, first_line):
        parts = first_line.split(" ")
        if len(parts) < 3:
            close_quiet(sock)
            return
        method, target, version = parts[0], parts[1], parts[2]
        path = target.split("?")[0] if "?" in target else target
        query = target.split("?", 1)[1] if "?" in target else ""

        if path == "/health" or path == "/status":
            http_response(sock, 200, '{"ok":true,"version":"%s","devices":%d}' % (VERSION, len(device_snapshot())))
            close_quiet(sock)
            return
        if path == "/" or path == "/index.html":
            serve_home(sock)
            close_quiet(sock)
            return

        # 安装包 / 升级描述文件：公开可下载
        if path.startswith("/raw/"):
            sock.settimeout(None)
            name = path[5:]
            if not NAME_OK.match(name):
                http_response(sock, 400, '{"ok":false,"msg":"文件名不合法"}')
                close_quiet(sock)
                return
            fp = os.path.join(RELEASE_DIR, name)
            if not os.path.isfile(fp):
                http_response(sock, 404, '{"ok":false,"msg":"文件不存在"}')
                close_quiet(sock)
                return
            ctype = "application/vnd.android.package-archive" if name.endswith(".apk") else "application/json; charset=utf-8"
            with open(fp, "rb") as f:
                data = f.read()
            http_response(sock, 200, data, ctype)
            close_quiet(sock)
            return

        if not path.startswith("/d/"):
            http_response(sock, 404, '{"ok":false,"msg":"路径不对，应为 /d/<deviceId>/..."}')
            close_quiet(sock)
            return

        rest = path[3:]
        device_id = rest.split("/")[0]
        sub = "/" + rest.split("/", 1)[1] if "/" in rest else "/"

        head = read_until(sock) or b""
        head_text = head.decode("utf-8", "replace")
        if TOKEN and token_of(head_text, query) != TOKEN:
            http_response(sock, 403, '{"ok":false,"msg":"token 不对"}')
            close_quiet(sock)
            return

        with GUARD:
            entry = DEVICES.get(device_id)
        if not entry:
            http_response(sock, 502, '{"ok":false,"msg":"设备 %s 不在线，请确认摄像头端 App 已开启云端远程且联网"}' % device_id)
            close_quiet(sock)
            return

        sid = uuid.uuid4().hex
        slot = {"viewer": sock, "event": threading.Event(), "device": None}
        with GUARD:
            PENDING[sid] = slot
        try:
            with entry["lock"]:
                entry["sock"].sendall(("CONNECT %s\n" % sid).encode())
            entry["time"] = time.time()
            if not slot["event"].wait(6):
                http_response(sock, 504, '{"ok":false,"msg":"设备没有及时建立数据通道"}')
                close_quiet(sock)
                return
            dev = slot["device"]
            if dev is None:
                http_response(sock, 502, '{"ok":false,"msg":"数据通道失败"}')
                close_quiet(sock)
                return
            keep = []
            for line in head_text.split("\r\n")[1:]:
                if not line or ":" not in line:
                    continue
                name = line.split(":", 1)[0].strip().lower()
                if name in ("connection", "proxy-connection", "keep-alive", "x-token"):
                    continue
                keep.append(line)
            q_parts = [p for p in query.split("&") if p and not p.startswith("token=")]
            out_target = sub if sub.startswith("/") else "/" + sub
            if q_parts:
                out_target += "?" + "&".join(q_parts)
            new_head = ("%s %s %s\r\n" % (method, out_target, version))
            new_head += "\r\n".join(keep) + "\r\n"
            new_head += "Connection: close\r\n\r\n"
            dev.sendall(new_head.encode("utf-8"))
            sock.settimeout(None)
            threading.Thread(target=pump, args=(sock, dev), daemon=True).start()
            pump(dev, sock)
        finally:
            with GUARD:
                PENDING.pop(sid, None)


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 64


def main():
    log("灵眸 WiFiCam 中继启动，端口 %s，token %s，安装包目录 %s" % (
        PORT, "已配置" if TOKEN else "未配置(!)", RELEASE_DIR))
    with Server(("0.0.0.0", PORT), Handler) as srv:
        srv.serve_forever()


if __name__ == "__main__":
    main()
