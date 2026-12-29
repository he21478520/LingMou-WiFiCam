# 灵眸 WiFiCam（LingMou WiFiCam）

把一台 Android 手机变成「局域网无线摄像头」：手机 App 开启后，同一个 WiFi 下的电脑/平板/另一台手机用浏览器就能看实时画面、远程拍照、录像、定时拍照。

- 包名：`com.lingmou.wificam` ｜ 版本 1.0.0 ｜ minSdk 26（Android 8.0+）｜ targetSdk 34
- 依赖：CameraX 1.3.4 + Material 1.11.0，HTTP 服务零第三方库（ServerSocket 手写）
- 默认端口 `8080`，默认 1080p / 20fps / JPEG 质量 70

## 快速开始

1. 安装 `灵眸WiFiCam-v1.0.0.apk`（debug 签名，可直接安装）。
2. 手机连上 WiFi，打开 App → 授予相机、麦克风、通知权限。
3. 点「开启推流」，界面会显示形如 `http://192.168.1.23:8080/` 的地址。
4. 同一 WiFi 下的任意设备浏览器打开该地址 → 网页控制台。

> 稳定运行建议把 App 加入电池优化白名单（不限制后台）；App 已使用前台服务 + 常驻通知。

## 手机端功能

- 实时预览（CameraX Preview）、一键拍照（高画质原图）、开始/结束录像（带声音，FHD 失败自动降级）
- 定时拍照：间隔秒数 + 张数（0 = 不限）
- 补光灯、前后镜头切换、变焦、曝光补偿
- 画面参数：帧率 5–30、JPEG 画质 40–95、长边 1920/1280/854、旋转 0/90/180/270
- 访问密码（PIN）：开启后网页需带 `?pin=xxxx`
- 前台通知快捷键：拍照 / 录像 / 停止
- 开机自启（可选）、插件开关与参数、实时事件日志

## 网页控制台（assets/web/index.html，单文件无外链）

暗色玻璃拟态 UI：实时画面（16:9、可全屏）、状态胶囊（在线/帧率/分辨率/观看人数/电量）、远程控制按钮组、定时拍照表单、变焦滑杆、画面参数表单、文件库（照片缩略图 / 录像播放 / 删除）、插件中心（开关 + 参数编辑）、事件日志。
MJPEG 断流自动重连，多客户端共享同一份最新帧，手机只编码一次。

## HTTP 接口

| 接口 | 说明 |
| --- | --- |
| `GET /` | 网页控制台 |
| `GET /stream.mjpg` | MJPEG 实时流（multipart/x-mixed-replace） |
| `GET /snapshot.jpg` | 当前帧快照 |
| `GET /api/status` | 状态 JSON：streaming/fps/width/height/clients/battery/powered/recording/url/port/pinRequired/timerInterval/timerRemaining/zoom/torch/exposure/limitFps/quality/longSide/rotate |
| `GET /api/photo?prefix=WEB` | 拍照 |
| `GET /api/record/start`、`/api/record/stop` | 开始 / 结束录像 |
| `GET /api/timer?interval=10&count=0` | 定时拍照，interval=0 停止 |
| `GET /api/torch?on=1` | 补光灯 |
| `GET /api/switch` | 前后镜头切换 |
| `GET /api/zoom?v=2.5` | 变焦 |
| `GET /api/exposure?v=-1` | 曝光补偿 |
| `GET /api/settings?fps=20&quality=70&size=1920&rotate=0` | 画面参数 |
| `GET /api/files` | 文件列表（name/type/mb/time） |
| `GET /api/file?name=&type=` | 下载/播放单个文件（type 取 photo 或 record） |
| `GET /api/delete?name=&type=` | 删除文件 |
| `GET /api/logs` | 事件日志数组 |
| `GET /api/plugins` | 插件列表（id/name/desc/enabled/params） |
| `GET /api/plugin?id=&on=1` 或 `id=&key=&value=` | 开关插件 / 改参数 |
| `GET /api/stream/start`、`/api/stream/stop` | 启停推流 |
| `GET /api/restart` | 重建 HTTP 服务 |

所有接口都支持追加 `&pin=你的密码`（设置 PIN 后必需）。

## 内置插件（`app/src/main/java/com/lingmou/wificam/plugins/`）

| id | 名称 | 作用 |
| --- | --- | --- |
| `motion` | 移动侦测 | 40×30 灰度帧差，触发自动抓拍并广播 onMotion（灵敏度/冷却可调） |
| `timelapse` | 延时摄影 | 按间隔循环抓拍，独立于页面上的定时拍照 |
| `webhook` | Webhook 推送 | 事件 JSON POST 到你填的 URL |
| `upload` | 自动上传 | 新照片/录像 multipart 上传到指定地址 |
| `watermark` | 时间水印 | 照片右下角烧录时间 + 自定义文字 |
| `storage` | 存储守护 | 目录超过上限时删除最旧文件 |

### 写一个新插件

```kotlin
class MyPlugin : CameraPlugin {
    override val id = "my"
    override val name = "我的插件"
    override val desc = "示例：每帧回调里做点事"
    override val params = listOf(PluginParam("threshold", "阈值", "10", numeric = true))

    override fun onFrame(ctx: PluginContext, frame: GrayFrame) {
        val t = PluginManager.paramInt(this, "threshold")
        // ...
    }
}
```

在 `PluginManager.bootstrap()` 里 `plugins.add(MyPlugin())` 即可，网页控制台会自动出现开关与参数。

## 构建

```bash
git clone https://github.com/he21478520/LingMou-WiFiCam.git
cd LingMou-WiFiCam
echo "sdk.dir=/your/android/sdk" > local.properties
./gradlew assembleDebug      # Windows 用 gradlew.bat assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。
仓库内 `settings.gradle.kts` 已配置阿里云 Maven 镜像（国内网络可直接拉依赖），并保留 `google()` / `mavenCentral()` 作为 fallback。

## 工程结构

```
app/src/main/java/com/lingmou/wificam/
├── App.kt                 应用入口（Prefs 初始化、插件工厂）
├── MainActivity.kt        手机端界面与权限
├── StreamService.kt       前台服务：持有引擎 + HTTP 服务 + 定时任务
├── CameraEngine.kt        CameraX 三路绑定 / NV21 旋转缩放 / JPEG 编码 / 录像
├── WebServer.kt           ServerSocket HTTP 服务与全部接口
├── EventBus.kt            事件日志缓冲
├── Prefs.kt               SharedPreferences 封装
├── BootReceiver.kt        开机自启
└── plugins/               插件接口、注册中心、6 个内置插件
app/src/main/assets/web/index.html   网页控制台（单文件）
```

## 性能建议

- 弱网 / 远距离：长边选 1280、帧率 15、画质 60 最稳。
- 多设备同时观看不会增加手机负载（共享同一份已编码帧）。
- 手机发烫降频时优先降分辨率，其次降帧率。

## 已知限制

- 仅局域网（同一 WiFi / 热点网段），不含公网穿透；需要外网可自行加 frp / Tailscale。
- 文件下载未实现 HTTP Range 分段，网页里播长录像时拖动进度条可能受限。
- 部分机型不支持三路同时绑定（录像 + 推流），会自动降级为「只看不录」。
- 未在全部机型实测；个别厂商的旋转 / 镜像方向可能需要在设置里手动选旋转角度。
