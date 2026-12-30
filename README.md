# H4 应用管理

H4 应用管理是一个开源 Android 工具，用来查看本机已安装应用、在局域网里和电脑互传文字与文件，以及通过浏览器管理手机存储中的文件。

应用启动后会在本机拉起 HTTP / WebSocket 服务。同一 Wi-Fi 下的电脑用浏览器打开「局域网」页显示的地址，即可进入网页聊天室或文件管理页。

当前版本：`2.3`（`versionCode` 23）  
最低系统：Android 7.0（API 24）

## 界面

以下截图来自真机 T17X（Android 14）。

| 应用列表 | 应用详情 | 手机聊天 |
| --- | --- | --- |
| ![应用列表](docs/screenshots/apps.png) | ![应用详情](docs/screenshots/app-details.png) | ![手机聊天](docs/screenshots/chat.png) |

| 局域网 | 网页聊天 | 网页文件管理 |
| --- | --- | --- |
| ![局域网](docs/screenshots/lan.png) | ![网页聊天](docs/screenshots/web-chat.png) | ![网页文件管理](docs/screenshots/web-files.png) |

## 功能

底部导航分为「应用」「聊天」「局域网」三页。

### 应用

- 列出已安装应用，支持按应用名或包名搜索。
- 按用户应用、系统应用、全部筛选，并显示对应数量。
- 按名称、安装包大小、最近更新时间排序。
- 列表展示图标、名称、包名、安装包大小和版本号；系统应用会带「系统」标记。
- 点开应用可查看版本、类型、安装包格式（APK 或 XAPK）、大小、Target SDK、安装/更新时间、APK 路径，以及 MD5 / SHA-1 / SHA-256 签名摘要。包名、路径和签名可点击复制。
- 支持打开应用、跳转系统应用设置、分享安装包、导出安装包。拆分安装的应用会打包成 XAPK 再分享或导出。

### 聊天

- 手机端与网页端共用同一个局域网聊天室。
- 支持发送文字和文件；文件可在对端打开或下载。
- 显示连接状态和当前在线网页端数量。
- 可复制服务地址，或在浏览器中打开网页版。
- 可清空聊天记录和共享文件。

### 局域网

- 显示服务运行状态、本机 IP 和端口。
- 一键复制或分享访问地址。
- 展示在线网页端、聊天消息数、共享文件占用。
- 提供网页聊天（`/`）和网页文件管理（`/file.html`）入口。
- 网页文件管理需要「所有文件访问」权限，可在本页查看授权状态并跳转系统设置。

### 网页聊天

电脑浏览器打开服务地址后进入聊天室，可与手机互发文字和文件，并跳转到文件管理页。

### 网页文件管理

以 `/sdcard` 为根目录浏览手机文件，支持：

- 进入目录、返回上级、刷新、新建文件夹、上传文件、搜索当前目录。
- 按名称、大小、修改时间排序。
- 预览常见图片、文本、音视频和 PDF。
- 查看文件详情，计算并比对 MD5 / SHA-1 / SHA-256 / CRC32。
- 下载、重命名、删除单个文件或文件夹。
- 多选后全选、反选、只选文件或文件夹、复制路径、打包下载 ZIP、批量删除。

## 使用

1. 安装并打开应用，确认「应用」页右上角显示服务运行中。
2. 打开「局域网」页，记下 IP 和端口（默认 HTTP `8080`，WebSocket `8081`）。
3. 电脑与手机连入同一 Wi-Fi，在浏览器访问 `http://<手机IP>:8080`。
4. 如需网页文件管理，在「局域网」页授予「所有文件访问」权限。

未连接 Wi-Fi 时，服务仍可在本机访问，局域网内其他设备无法打开。

## 权限

| 权限 | 用途 |
| --- | --- |
| `QUERY_ALL_PACKAGES` | 列出已安装应用 |
| `INTERNET` / 网络状态 / Wi-Fi 状态 | 局域网服务与地址展示 |
| 存储读写、`MANAGE_EXTERNAL_STORAGE` | 网页端浏览和管理手机文件 |
| 前台服务、唤醒锁 | 保持局域网服务在后台可用 |

## 构建

需要 JDK 22 与 Android SDK 37。

```bash
./gradlew assembleDebug
```

Release 包使用仓库中的 `app.jks` 签名：

```bash
./gradlew assembleRelease
```

生成路径：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release：`app/build/outputs/apk/release/app-release.apk`

推送到 `master`、推送 `v*` 标签，或在 Actions 页手动运行 `Release APK` 后，GitHub Actions 会自动打签名 Release APK，并发布到对应版本的 GitHub Release，例如 `v2.3`。同一版本再次构建会覆盖该 Release 里的 APK。仓库需要允许 Actions 写入 contents。

## 技术栈

- Kotlin、Android View
- 内置 HTTP 服务与 WebSocket 聊天
- 网页端为静态页面：`index.html`（聊天）、`file.html`（文件管理）
