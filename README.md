# 蓝牙 SPP 转 TCP（给 PocketNT 里用 SecureCRT 连蓝牙 console 线）

一个小型 Android App：把经典蓝牙 **SPP（RFCOMM 串口）** 转成本机 **TCP 端口**。
装到 Android 手机上，在 PocketNT 里用 SecureCRT 通过 Telnet / Raw TCP 连 `127.0.0.1:2323`，
就相当于用上了那根蓝牙 console 线，不需要改 PocketNT 内核、也不需要虚拟 COM 口驱动。

## 使用步骤

1. 在 Android 系统「设置 → 蓝牙」里配对蓝牙 console 线（Windows 侧不需要配对）。
2. 安装并打开本 App（首次打开会申请「附近的设备」/蓝牙权限和通知权限，点允许）。
3. 在设备下拉框里选中已配对的 console 线，端口默认 `2323`，点「启动桥接」。
   状态栏显示「蓝牙 SPP：已连接」即可。
4. 在 PocketNT 里打开 SecureCRT，新建会话：
   - 协议：`Telnet` 或 `Raw`（桥接会自动识别 Telnet 协商并安全丢弃 IAC 字节）；
   - 主机：`127.0.0.1`，端口：`2323`；
   - 连接后直接回车，就能看到 console 输出。
5. 如果 PocketNT 里 `127.0.0.1` 连不上：回到 App 勾选「允许局域网」重新启动桥接，
   查看手机 Wi-Fi IP（设置 → 关于手机 → 状态信息），SecureCRT 里连 `手机IP:2323`。
   注意：勾选后同一局域网内的其他设备也能连接这个端口，用完建议取消。

App 保持前台服务运行；把手机连上 console 线后会每 2 秒自动重连一次。
App 界面下方的日志会显示 TCP 监听、蓝牙连接、Telnet 协商检测等信息。

## 构建 APK

### 方式一：GitHub Actions 自动打包（不用装 Android Studio）

本工程已带 `.github/workflows/build-apk.yml`。把代码推到 GitHub 仓库的 `main` 分支后，
Actions 会自动用 JDK 17 + Gradle 8.7 编译 debug APK，并上传为构建产物：

1. 在 GitHub 上新建一个仓库（如 `bt-spp-bridge`），不需要勾选 README；
2. 把本目录全部文件推到该仓库的 `main` 分支（或用 GitHub 网页 "uploading an existing file" 整体上传）；
3. 打开仓库的 **Actions** 页，等 `Build debug APK` 跑完（约 3–5 分钟）；
4. 点进本次运行，在页面底部 **Artifacts** 下载 `bt-spp-bridge-debug.zip`，解压出 `app-debug.apk`；
5. 把 APK 发到手机安装。之后每次推送到 `main` 都会自动重新打包，也可以在 Actions 页手动点 **Run workflow**。

### 方式二：本地 Android Studio 打包

本机没有 Android SDK/JDK 时无法在这里打包，需要你在装了 Android Studio 的电脑上构建一次：

1. Android Studio 打开本目录 `bt-spp-bridge`；
2. 等待 Gradle Sync（需要联网下载 Android Gradle Plugin、Android 14 SDK Platform 34、Gradle 8.7+）；
3. 菜单 **Build → Build App Bundle(s) / APK(s) → Build APK(s)**；
   产物在 `app/build/outputs/apk/debug/app-debug.apk`，传到手机安装即可。

也可以在项目根目录执行（需本机有 Gradle 8.7+ 与 JDK 17）：

```
gradle assembleDebug
```

> 如果 Android Studio 提示缺少 Gradle wrapper，在它的 Settings 里把 Gradle 设为本地安装的
> Gradle 8.7+，或先执行 `gradle wrapper --gradle-version 8.7` 生成 wrapper。

## 代码结构

| 文件 | 作用 |
| --- | --- |
| `MainActivity.java` | 列出已配对设备、端口设置、启动/停止、状态和日志 |
| `BridgeService.java` | 前台服务：蓝牙 SPP 连接（标准 SPP UUID，失败回退通道 1）+ TCP 服务端 + 双向转发 + Telnet 过滤 |
| `BridgeState.java` | 服务与界面间共享的状态、日志缓冲 |

## 已知限制

- 只支持**经典蓝牙 SPP**（RFCOMM），不支持 BLE（BLE 串口线需要另写 GATT 转发）。
- 明文、无认证，只适合个人调试用；默认仅监听 `127.0.0.1`。
- 蓝牙未连上时，SecureCRT 输入的字节会被丢弃，不会缓存重发。
- 正式给 PocketNT 做原生支持时，可以把 `BridgeService` 的逻辑并进 `pntbtd` 助手程序，
  由 PocketNT 的 AFD/网络层直接对接，而不必依赖本 App 的 TCP 端口。
