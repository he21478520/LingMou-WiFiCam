# 灵眸 监看端（viewer 模块）

另一台手机 / 平板用来“看”的那一端。装完后不需要开浏览器：填一次 IP 就能直接看，下次打开自动重连。

- 包名 `com.lingmou.wificam.viewer`｜与摄像头端（`app` 模块）可同装可分离，互不冲突
- 拉流方式：原生 MJPEG 解码（HttpURLConnection 读 multipart + 按 Content-Length 精确取帧 + Bitmap 直绘 SurfaceView），不靠 WebView，因此不会被网页排版卡住

## 用法

1. 先在摄像头手机上点【开启推流】，记下它显示的 IP（形如 `192.168.1.23`）。
2. 监看端手机连同一个 WiFi，打开 App。
   - 点「搜索设备」→ 自动扫本网段 `xxx.1~254:8080`，找到的会列出来，点一下就连接；
   - 或直接填 IP / 端口，点「连接」。
3. 画面下面一排按钮：拍照 / 录像 / 补光 / 切镜头 / 定时 10s / 全屏。
4. 需要文件库、插件中心、画面参数时，点「完整控制台」——那是内嵌 WebView，不用开浏览器、不用输网址。

IP / 端口 / 密码会记住（SharedPreferences `viewer`），下次打开点一下「连接」即可。

## 构建

```bash
./gradlew :viewer:assembleDebug      # 产物：viewer/build/outputs/apk/debug/viewer-debug.apk
./gradlew assembleDebug              # 同时产出摄像头端与监看端
```

## 文件

```
viewer/src/main/java/com/lingmou/wificam/viewer/
├── ViewerActivity.kt     主界面：连接、状态轮询、远程按钮、全屏
├── MjpegView.kt          SurfaceView + 后台线程拉 MJPEG，断线自动重连
├── Net.kt                HTTP 小工具（Net） + 局域网扫描（Lan）
└── WebConsoleActivity.kt 内嵌完整控制台
```
