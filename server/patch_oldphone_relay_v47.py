#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 /opt/oldphone-relay/relay_server_v4.6.py 升级成 v4.7。

v4.7 做的事：让 8088 这同一个端口既能接 HTTP（原有的 /monitor/*、/view/* 全部不变），
也能接灵眸 WiFiCam 手机端的裸 TCP 隧道（首行以 REG / DATA 开头），
隧道连接整体透传给它本机的 8081 中继。

用法：python3 patch_oldphone_relay_v47.py <输入 v4.6 路径> <输出 v4.7 路径>
"""
import io
import sys

PATCH = '''
import socket  # v4.7: 单端口裸 TCP 透传需要

WIFICAM_RAW_TARGET = ("127.0.0.1", 8081)


def _raw_pump(a, b):
    try:
        while True:
            chunk = a.recv(65536)
            if not chunk:
                break
            b.sendall(chunk)
    except Exception:
        pass
    finally:
        try:
            b.shutdown(socket.SHUT_WR)
        except Exception:
            pass


def _raw_proxy_to_wificam(conn, addr):
    """把以 REG / DATA 开头的原始 TCP 连接整体转发给 WiFiCam 中继（8081）。"""
    up = None
    try:
        up = socket.create_connection(WIFICAM_RAW_TARGET, timeout=10)
        up.settimeout(None)
        conn.settimeout(None)
    except Exception as e:
        print("[relay] wificam raw proxy connect fail: %r" % (e,), flush=True)
        try:
            conn.close()
        except Exception:
            pass
        return
    t1 = threading.Thread(target=_raw_pump, args=(conn, up), daemon=True)
    t2 = threading.Thread(target=_raw_pump, args=(up, conn), daemon=True)
    t1.start()
    t2.start()
    t1.join()
    t2.join()
    for sk in (conn, up):
        try:
            sk.close()
        except Exception:
            pass


class RawAwareServer(ThreadingHTTPServer):
    """同一端口兼顾 HTTP 与裸 TCP 隧道：先 PEEK 首行，REG/DATA 走透传。"""

    daemon_threads = True

    def process_request(self, request, client_address):
        head = b""
        try:
            for _ in range(6):
                # MSG_PEEK 不消费数据；对端还没发时返回空串，要重试而不是直接落 HTTP
                head = request.recv(256, socket.MSG_PEEK)
                if not head:
                    time.sleep(0.02)
                    continue
                if head.startswith(b"REG ") or head.startswith(b"DATA "):
                    break
                if b"\\n" in head or len(head) >= 8:
                    break
                time.sleep(0.02)
        except Exception:
            head = b""
        if head.startswith(b"REG ") or head.startswith(b"DATA "):
            print("[relay] raw tunnel passthrough -> 8081: %r" % (head[:24],), flush=True)
            threading.Thread(target=_raw_proxy_to_wificam,
                             args=(request, client_address), daemon=True).start()
            return
        return super().process_request(request, client_address)


def main():
'''


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    src, dst = sys.argv[1], sys.argv[2]
    s = io.open(src, encoding="utf-8").read()
    if "RawAwareServer" in s:
        print("已经打过补丁")
        return 1
    s = s.replace('"OldPhoneRelay/4.6"', '"OldPhoneRelay/4.7"')
    s = s.replace("oldphone-relay v4.5 listening", "oldphone-relay v4.7 listening")
    s = s.replace("\ndef main():\n", PATCH, 1)
    s = s.replace("srv = ThreadingHTTPServer((args.host, args.port), Handler)",
                  "srv = RawAwareServer((args.host, args.port), Handler)")
    io.open(dst, "w", encoding="utf-8").write(s)
    print("已生成", dst)
    return 0


if __name__ == "__main__":
    sys.exit(main())
