# X_download

轻量级 Android 媒体下载器：粘贴推文链接，勾选图片/视频，一键保存到本地。

<p align="center">
  <img src="docs/screenshots/parse.png" width="300" alt="解析页" />
  <img src="docs/screenshots/downloads.png" width="300" alt="下载列表" />
</p>

界面由本地 WebView 承载（离线可用），解析与下载由 Kotlin 原生层完成。**零第三方依赖**，仅使用 Android SDK 与 Kotlin 标准库。

> 仅用于下载你有权保存的内容。请遵守 X（Twitter）的服务条款与当地法律法规。

---

## 功能

- **链接解析**：单条或多条链接（每行一条），支持 `x.com` / `twitter.com` / `t.co` 短链 / 纯推文 ID
- **解析与下载分离**：先解析成缩略图网格（默认全选），勾选后再下载
- **图片 / 视频**：图片取原图直链；视频取最高码率 mp4，m3u8 自动选择最高带宽变体并逐段拼接
- **重复检测**：下载前比对历史记录，弹窗确认「跳过重复 / 重新下载」
- **断点续传**：中断后保留已下载字节，重试时通过 `Range` 续传
- **下载列表**：纯缩略图网格；右上角状态圆点（成功/失败/取消/进行中），失败可点圆点重试
- **快捷手势**：左右滑动切换「解析 / 下载列表」；轻点预览，长按定位到文件夹
- **保存目录可配置**：默认 `Download/Twitter_download/pictures`、`Download/Twitter_download/movies`
- **分享直达**：从 X 客户端分享到本应用自动填入链接

## 支持的内容格式

| 类型 | X 侧字段 | 保存为 | 说明 |
|---|---|---|---|
| 图片 | `photo` | JPG / PNG / WebP | 取原图直链；多图推文逐张解析 |
| 视频 | `video` | MP4（H.264/AVC） | 自动选择最高码率变体（720p / 1080p 等） |
| GIF | `animated_gif` | **GIF**（本地转码） | X 源文件是无音轨 mp4，App 抽帧后重编码为 256 色 GIF（≤480px、12fps、≤200 帧）。取帧顺序：WebView(Chromium) → MediaCodec → jcodec；全部失败回退保存 mp4 |
| HLS 流 | `m3u8` 变体 | MP4（TS 拼接） | 仅在没有 mp4 变体时兜底，不做转封装 |
| 不支持 | 直播 / 受保护账号 / 需登录内容 / 长文与投票 | — | 只处理公开可访问的图片与视频 |

## 下载安装

**安装包位置：[`docs/apk/`](docs/apk)（目录内 `X_download-v1.10.7.apk`，约 116 KB，Android 8.0+）**
（克隆后同样在 `docs/apk/` 目录下）

> 该包使用仓库内的**演示签名**（`CN=X_download Demo`）构建，仅供试用。长期分发请用自己的 keystore 重新签名：
>
> ```bash
> # keystore.properties（不入库）
> storeFile=keystore/your.jks
> storePassword=******
> keyAlias=your_alias
> keyPassword=******
>
> ./gradlew assembleRelease
> ```

## 技术要点

| 模块 | 说明 |
|---|---|
| UI | 本地 `assets/web`（HTML/CSS/JS），WebView 全屏承载，无外部 CDN |
| 桥接 | `@JavascriptInterface`，requestId + 事件回推，主线程只做 UI |
| 解析 | 三级 fallback：`api.fxtwitter.com` → `syndication`（含 token 算法）→ `vxtwitter` |
| 下载 | 前台服务（`dataSync`）+ 3 并发 + 进度落盘 + MediaStore/外部存储双通道 |
| 缩略图 | 原生解码（`loadThumbnail` / `MediaMetadataRetriever`）→ 采样 320px → base64 回传 |
| 状态 | 任务以 `md5(url)` 为主键持久化到 `filesDir/downloads.json` |

## 项目结构

```
.
├─ app/
│  ├─ build.gradle.kts
│  ├─ proguard-rules.pro
│  └─ src/main/
│     ├─ AndroidManifest.xml
│     ├─ assets/web/            # 全部界面（index.html / styles.css / app.js）
│     ├─ java/net/twitterdownload/app/
│     │  ├─ MainActivity.kt     # WebView 容器、分享接收、权限
│     │  ├─ WebBridge.kt        # JS ⇄ 原生桥
│     │  ├─ core/               # Http / 链接解析 / 推文解析 / 数据模型
│     │  ├─ download/           # MediaSink / TaskStore / DownloadService
│     │  └─ ui/                 # Previewer / FileLocator / ThumbnailProvider
│     └─ res/
├─ gradle/libs.versions.toml    # 依赖版本集中声明
├─ build.gradle.kts
├─ settings.gradle.kts
├─ gradlew / gradlew.bat
└─ docs/
   ├─ screenshots/               # 界面截图
   └─ apk/                       # 可直接安装的签名包
```

## 构建

环境要求：JDK 17+、Android SDK 35。

```bash
# Debug
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk

# Release（R8 + 资源压缩）
./gradlew assembleRelease
# 需自行配置 signingConfigs
```

安装：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> Windows 下工程路径若含中文，`gradle.properties` 中的 `android.overridePathCheck=true` 可关闭 AGP 的路径检查。

## 使用

1. 复制推文链接，打开应用粘贴（或从 X 客户端直接分享到本应用）；
2. 点「解析」，等待缩略图网格出现；
3. 点格子右下角圆圈取消/选中，点其他区域可全屏预览；
4. 点「下载所选」，在「下载列表」查看状态；
5. 长按记录可跳转到文件所在文件夹。

## 已知限制

1. 仅支持公开可访问的推文；受保护账号 / 需登录内容无法下载（未内置登录态）。
2. 免密钥的账号时间线接口最多返回最近约 20 条且不稳定，因此**未提供账号批量功能**，批量请直接粘贴多条链接。
3. `m3u8` 采用 TS 直拼，不做转封装，且不支持断点续传。
4. GIF 为本地重编码：颜色量化到 256 色、无透明通道、按 12fps 重采样，体积可能大于原 mp4；转码失败会回退保存为 mp4。
5. GIF 转码较慢（7 秒视频约 30~60 秒，取决于设备），请在 App 前台完成；在后台可能被系统降频或中断。
6. 媒体直链带时效参数（`?tag=`），过期后重试会返回 403，需重新解析。
7. 缩略图依赖媒体读取权限（Android 13+ 为 `READ_MEDIA_IMAGES/VIDEO`），未授权时显示占位。
8. 下载并发固定为 3，大量任务时可能触发 CDN 限速。

## 免责声明

本项目仅供技术学习与个人备份使用。使用者需自行确保：

- 仅下载自己发布或已获授权的内容；
- 遵守 X 的服务条款、robots 协议及所在地法律；
- 不将下载内容用于商业传播或侵权用途。

作者不对任何滥用行为承担责任。

## License

[MIT](LICENSE)
