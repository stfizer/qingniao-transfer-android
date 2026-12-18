# 青鸟快传 · 手机端（QingniaoTransfer Android）

同一 Wi-Fi 下手机与电脑极速互传文件 —— Android 原生客户端（Java）。

- 电脑端仓库：[qingniao-transfer-pc](https://github.com/stfizer/qingniao-transfer-pc)
- 两端使用同一套协议与图标：青绿色圆角方块 + 白色纸飞机

## 功能特性

- **同一局域网直连**：只接受私有 / 回环地址（`10.x`、`172.16–31.x`、`192.168.x`、`127.x`、`169.254.x`），不经过外网服务器。
- **双向主动连接**：任意一端在「附近设备」里点对方右侧「连接」发起请求，被连接端弹出「连接请求」，接受后建立直连；45 秒未处理自动失效。搜不到时可输入对方 IP 手动连接。
- **多选待传输列表**：一次多选多个文件进入待传输列表，支持单个删除、勾选删除、全选 / 取消全选、清空列表。
- **发送前确认**：点「开始传输」先弹出确认框，确认后才真正发送。
- **无速度上限**：应用层不设限速，速度取决于 Wi-Fi 带宽。
- **后台保活**：连接 / 连接请求 / 传输期间运行前台服务（`dataSync` 类型 + 常驻低优先级通知），并持有 `PARTIAL_WAKE_LOCK` 与 Wi-Fi 锁。打开系统文件选择器选文件、切到其他应用或锁屏时，进程不会被冻结、Wi-Fi 不休眠、心跳照常、连接不断。断开或退出即停止服务并释放锁。
- **首次运行选择保存位置**：默认 `Download/青鸟快传`，也可通过系统文件夹选择器自选目录（SAF 授权）。
- **点击已接收文件打开**：接收完成后，接收面板列出本次成功接收的文件（类型徽标、文件名、大小），点击任意一项弹出系统「选择打开方式」，选择应用即可打开。
- **同名不覆盖**：接收端自动重命名为 `文件名 (1).后缀`、`文件名 (2).后缀`……
- **实时进度**：百分比、实时速度、已传输 / 总量、用时、当前文件；支持取消传输，取消或断线自动清理未写完的半成品。

## 传输协议

与电脑端完全一致：

| 项目 | 说明 |
| --- | --- |
| 设备发现 | UDP 广播，端口 `45789` |
| 文件传输 | 原生 TCP 长连接，端口 `45790` |
| 握手 | `hello` → `accept` / `reject` / `busy` / `error`，`APP_ID=qingniao`、协议版本 `1` |
| 帧格式 | 一行 JSON 控制帧（`\n` 结尾，含 `type`、`bytes`）+ 可选二进制负载；单块 256 KB，最大帧 4 MB |
| 会话帧 | `ping` / `pong` / `bye`、`batch_start`、`file_start`、`file_chunk`、`file_end`、`file_cancel`、`batch_cancel`、`batch_end`、`file_ack` |
| 心跳与超时 | 心跳 8 秒；25 秒无数据判定断线（含 0.6 秒宽限期）；连接请求 45 秒超时；ACK 30 秒超时 |

协议核心位于 `app/src/main/java/com/qingniao/transfer/core/`，是纯 Java 实现（不依赖 Android API），可直接在 JVM 上单测。

## 环境要求

- JDK 17
- Android SDK（`compileSdk 34`，`minSdk 26` / Android 8.0 及以上）
- Gradle 8.7（AGP 8.5.2）

在项目根目录创建 `local.properties` 指向本机 SDK：

```properties
sdk.dir=/path/to/Android/sdk
```

## 构建与测试

```bash
# 运行 JVM 单元测试（Robolectric，真实 TCP 帧驱动界面流程）
./gradlew :app:testDebugUnitTest

# 静态检查
./gradlew :app:lintRelease

# 构建发布包
./gradlew :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

仓库自带 8 项单元测试：

- `AppFlowTest`：首次保存位置弹窗 → 收到连接请求 → 接受 / 拒绝 → 待传输列表增删 / 全选 → 确认发送 → 传输进度 → 断开
- `KeepAliveTest`：前台保活服务启动 / 更新 / 停止，选文件退到后台期间连接保持
- `WatchdogTest`：看门狗超时宽限期，避免进程短暂挂起后误判断线
- `ReceivedFileOpenTest`：接收完成后列出已接收文件，点击弹出系统「选择打开方式」（校验 `ACTION_VIEW`、`content://` Uri、MIME、读权限与 ClipData），以及文件缺失提示

## 发布签名

发布签名信息不随仓库提交。把 `keystore.properties.example` 复制为 `keystore.properties` 并填入自己的密钥信息（`keystore.properties`、`keystore/`、`*.jks` 均已被 `.gitignore` 忽略）：

```properties
storeFile=keystore/qingniao-release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

没有 `keystore.properties` 时，release 构建会回退为 debug 签名，方便直接构建体验。

## 保存位置与打开文件

| 保存位置 | 写入方式 | 打开文件使用的 Uri |
| --- | --- | --- |
| 默认位置（Android 10+） | MediaStore `Downloads`，无需存储权限 | `content://media/external/downloads/<id>` |
| 默认位置（Android 8 / 9） | 公共 `Download/青鸟快传` 目录 | 应用内置 `FileProvider` 生成的 `content://` Uri |
| 自选文件夹 | SAF（`ACTION_OPEN_DOCUMENT_TREE`，持久授权） | SAF `DocumentFile` 的 `content://` Uri |

点击已接收文件时，使用 `ACTION_VIEW` + `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` 传递读权限，并包在 `Intent.createChooser(…, "选择打开方式")` 中交给系统选择应用；MIME 优先取 `ContentResolver.getType`，取不到按扩展名推断，仍未知则使用 `*/*`。

## 目录结构

```
android/
├─ settings.gradle / build.gradle / gradle.properties
├─ keystore.properties.example     # 发布签名配置示例（真实配置不提交）
└─ app/
   ├─ build.gradle                 # 模块配置、依赖、测试参数
   ├─ proguard-rules.pro
   └─ src/
      ├─ main/
      │  ├─ AndroidManifest.xml
      │  ├─ java/com/qingniao/transfer/
      │  │  ├─ core/               # 纯 Java 协议核心：分帧、会话、发现、存储接口
      │  │  ├─ QingniaoApp.java
      │  │  ├─ MainActivity.java   # 界面与交互
      │  │  ├─ TransferManager.java# 连接、会话、保活服务调度
      │  │  ├─ TransferService.java# 前台保活服务
      │  │  ├─ AndroidStorage.java # MediaStore / 公共目录 / SAF 存储实现
      │  │  ├─ Handshake.java / PendingFile.java / UriInputFile.java
      │  └─ res/                   # 布局、图标、主题、字符串、FileProvider 路径
      └─ test/java/com/qingniao/transfer/  # Robolectric 单元测试
```

## 权限说明

| 权限 | 用途 |
| --- | --- |
| `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`、`CHANGE_WIFI_MULTICAST_STATE` | 局域网发现与 TCP 传输、获取 Wi-Fi 信息、多播锁与 Wi-Fi 锁 |
| `WAKE_LOCK`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC` | 后台保活：传输 / 连接期间保持进程与网络 |
| `POST_NOTIFICATIONS`（Android 13+） | 显示常驻保活通知 |
| `WRITE_EXTERNAL_STORAGE`（仅 Android 8 / 9） | 写入公共 `Download` 目录 |

## 常见问题

- **选文件时断连？** 连接建立后会自动启动前台保活服务。部分品牌系统（小米 / 华为 / OPPO / vivo 等）仍可能限制后台，请在系统设置中允许「青鸟快传」自启动 / 后台运行 / 不限制耗电。
- **点击已接收文件打不开？** 弹出的是系统「选择打开方式」，需要手机装有能打开该类型文件的应用；若提示「找不到该文件，可能已被移动或删除」，说明文件已不在保存目录。
- **搜不到对方？** 确认两端打开软件、连接同一 Wi-Fi（非访客网络）、路由器未开启 AP 隔离、关闭 VPN / 代理；仍不行用「手动连接」输入对方 IP。

## 许可

MIT
