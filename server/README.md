# 灵眸 WiFiCam 云端中继（server）

外网查看用的自建中继，跑在阿里云 ECS（Ubuntu 22.04，公网 8.137.212.143）。

## 组成

| 组件 | 端口 | 文件 | 作用 |
| --- | --- | --- | --- |
| `wificam-relay` | 8081（仅本机） | `relay.py` | 自研单端口 TCP 隧道中继：手机端出站注册，外网请求反向推送到手机；同时提供 `/raw/` 安装包与 OTA 描述下载 |
| `oldphone-relay` | 8088（公网入口） | 你已有的旧手机监控中继 v4.6 + `patch_oldphone_relay_v47.py` | 复用已放行的 8088：v4.6 加 `/d/`、`/raw/` 桥接到 8081；v4.7 加同端口 `REG` / `DATA` 裸 TCP 透传。入口中继源自你原来的 v4.5/v4.6，不在本仓库公开，这里只给补丁脚本 |

云主机安全组只放行 22 / 3389 / ICMP / 8088 / 21115-21119（8081 未对外开放），所以外网统一走 8088：

- HTTP：`/d/<deviceId>/...` 桥接给 8081
- 裸 TCP 隧道：v4.7 用 `MSG_PEEK` 识别首行 `REG` / `DATA`，整条连接透传给 8081

## 手机端协议（App 出站，不需要公网 IP、不需要端口映射）

```
REG <token> <deviceId>\n     # 上线注册，之后一直保持这条长连接
PING\n                       # 每 25s 一次，保 NAT
DATA <sid>\n                 # 收到 CONNECT 后回连数据通道，之后是纯字节双向透传
```

外网访问：

```
http://8.137.212.143:8088/d/<deviceId>/?token=<TOKEN>              # 控制台 / REST
http://8.137.212.143:8088/d/<deviceId>/stream?token=<TOKEN>        # MJPEG 实时流
http://8.137.212.143:8088/d/<deviceId>/snapshot.jpg?token=<TOKEN>  # 抓一张
http://8.137.212.143:8088/raw/wificam.json                         # 摄像头端 OTA
http://8.137.212.143:8088/raw/viewer.json                          # 监看端 OTA
```

## 部署

```bash
mkdir -p /opt/wificam-relay/releases
cp relay.py /opt/wificam-relay/relay.py
echo '<TOKEN>' > /opt/wificam-relay/TOKEN.txt && chmod 600 /opt/wificam-relay/TOKEN.txt

cat >/etc/systemd/system/wificam-relay.service <<'UNIT'
[Unit]
Description=LingMou WiFiCam cloud relay (TCP tunnel, port 8081)
After=network-online.target

[Service]
Type=simple
Environment=WIFICAM_PORT=8081 WIFICAM_TOKEN_FILE=/opt/wificam-relay/TOKEN.txt
ExecStart=/usr/bin/python3 /opt/wificam-relay/relay.py
Restart=always

[Install]
WantedBy=multi-user.target
UNIT

# 入口中继升到 v4.7（生成的代码里已含 /d/ 桥接与裸 TCP 透传）
python3 patch_oldphone_relay_v47.py /opt/oldphone-relay/relay_server_v4.6.py \
        /opt/oldphone-relay/relay_server_v4.7.py
# 再把 oldphone-relay.service 的 ExecStart 指到 v4.7：
systemctl daemon-reload
systemctl enable --now wificam-relay
systemctl restart oldphone-relay
```

## 自检

```bash
curl -s http://127.0.0.1:8081/health
curl -s http://127.0.0.1:8088/health
curl -s "http://<公网IP>:8088/d/<deviceId>/api/status?token=<TOKEN>"
timeout 6 curl -s "http://<公网IP>:8088/d/<deviceId>/stream?token=<TOKEN>" -o /tmp/t.bin  # 数 JPEG 头
```

## 踩过的坑（已修，勿重犯）

1. 转发头必须改写：强制 `Connection: close`、剔掉 `X-Token`，否则上游 keep-alive 不关连接，请求一直等到超时。
2. 大文件只下一半：`sendall` 返回时内核发送队列里还有数据，这时 `shutdown(SHUT_RDWR)` 会给对端发 RST 把剩余部分丢掉。用 `close_graceful()`（先 `SHUT_WR`，读到 EOF，最多等 6s）才完整。
3. 单端口兼顾 HTTP 与裸 TCP 要 `MSG_PEEK` 预读首行；对端还没发数据时 `recv(MSG_PEEK)` 返回空串而不是阻塞，必须重试，否则会掉进 HTTP 分支把隧道注册当成坏请求回 400。
4. `relay_server_*.py` 顶层没有 `import socket`（桥接函数里是局部 import），新分支里会静默 `NameError` 被 `except` 吞掉，表现成「透传没生效」，必须在模块层显式 import。
