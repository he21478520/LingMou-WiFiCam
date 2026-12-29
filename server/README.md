# 灵眸 WiFiCam 云端中继（server）

外网查看用的自建中继，跑在阿里云 ECS（Ubuntu 22.04，公网 8.137.212.143）。

## 组成

| 组件 | 端口 | 文件 | 作用 |
| --- | --- | --- | --- |
| `wificam-relay` | 8081（仅本机） | `relay.py` | 自研单端口 TCP 隧道中继：手机端出站注册，外网请求反向推送到手机；同时提供 `/raw/` 安装包与 OTA 描述下载 |
| `oldphone-relay` | 8088（公网入口） | `relay_server_v4.7.py` | 原有的旧手机监控中继；v4.6 起把 `/d/`、`/raw/` 桥接到 8081；v4.7 起同端口识别 `REG`/`DATA` 裸 TCP 首行，直接透传给 8081 |

云主机安全组只放行 22 / 3389 / ICMP / 8088 / 21115-21119（8081 未对外开放），所以外网统一走 8088：
HTTP 走 `/d/<deviceId>/...` 桥接，裸 TCP 隧道走 v4.7 的 `REG` / `DATA` 首行识别透传。

## 手机端协议（App 出站，无需公网 IP / 端口映射）

```
REG <token> <deviceId>\n     # 上线注册，之后保持这条长连接
PING\n                       # 每 25s 一次，保 NAT
DATA <sid>\n                 # 收到 CONNECT 后回连数据通道，之后是纯字节双向透传
```

外网访问：

```
http://8.137.212.143:8088/d/<deviceId>/?token=<TOKEN>          # 控制台 / REST
http://8.137.212.143:8088/d/<deviceId>/stream?token=<TOKEN>    # MJPEG 实时流
http://8.137.212.143:8088/d/<deviceId>/snapshot.jpg?token=<TOKEN>
http://8.137.212.143:8088/raw/wificam.json                     # 摄像头端 OTA 描述
http://8.137.212.143:8088/raw/viewer.json                      # 监看端 OTA 描述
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

cp relay_server_v4.7.py /opt/oldphone-relay/relay_server_v4.7.py
# 把 oldphone-relay.service 的 ExecStart 指向 v4.7 后：
systemctl daemon-reload
systemctl enable --now wificam-relay
systemctl restart oldphone-relay
```

## 自检

```bash
curl -s http://127.0.0.1:8081/health
curl -s http://127.0.0.1:8088/health
curl -s "http://<公网IP>:8088/d/<deviceId>/api/status?token=<TOKEN>"
timeout 6 curl -s "http://<公网IP>:8088/d/<deviceId>/stream?token=<TOKEN>" -o /tmp/t.bin   # 数 JPEG 头 \xff\xd8
```

## 踩过的坑（已修，勿重犯）

1. 转发时必须改写 `Connection`（强制 `close`）、剔掉 `X-Token`，否则 keep-alive 会让上游一直不关连接，请求超时。
2. 大文件只下发一半：`sendall` 返回时内核发送队列里还有数据，立刻 `shutdown(SHUT_RDWR)` 会给对端发 RST 把没发完的部分丢掉。改用 `close_graceful()`（先 `SHUT_WR`，读到 EOF，最多 6s）。
3. 单端口兼顾 HTTP 与裸 TCP 时要 `MSG_PEEK` 预读首行；无数据时 `recv(MSG_PEEK)` 返回空串（不是阻塞），必须重试而不是直接落到 HTTP 分支。
4. `relay_server_*.py` 顶层没有 `import socket`，新写的分支里会静默 `NameError`，被 `except` 吞掉后表现成“透传没生效”，要在模块层显式 import。
