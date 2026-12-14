# DSH 手机版（非官方）

> ## ⚠️ 非官方声明
>
> **本项目是第三方开源客户端，不是 DeepSeek 官方出品，与 DeepSeek 没有任何隶属或授权关系。**
> 名字里的 "DSH" 是 DeepSeek Harness 的缩写，仅用于说明本 App 运行的是哪套服务端。
> App 图标、名称、启动页里都标注了「非官方」。

在 Android 手机上直接跑 [DeepSeek Harness](https://github.com/deepseek-ai)，**不需要 Termux、不需要 root、不需要连电脑**。

装完打开就能用：自带 node 运行时、自带 CA 证书、自带工作区骨架，首次启动解压完就能对着手机聊天。

---

## 它做什么

- **自包含**：把整套 DSH（node 运行时 + pnpm + 工作区骨架）打进 APK，不依赖外部环境
- **原生启动**：`node` 以 `libnodebionic.so` 的形式落在 `nativeLibraryDir` 里运行 —— Android 只允许那个目录执行二进制文件，这是免 Termux 的关键
- **真机可用**：全屏 WebView 加载本机 `127.0.0.1` 的服务，返回键、音量键长按（开关悬浮球）、深色背景都做过适配
- **插件生态**：和桌面版同一套机制，`dsh plugin` / `pnpm add` 都能用；插件不打进 APK，装完再推
- **Shizuku 支持**（可选）：授权后可以以 shell 身份读写 `/sdcard/Android/data/`（改游戏存档、备份其他 App 的数据这类活）
- **外接设备探测**：插上 U 盘 / 串口板子 / 相机时自动把两份清单写到工作区 ——
  `usb-volumes.json`（存储卷挂载点、app 能否读）和 `usb-devices.json`（USB 主机侧枚举到的
  VID/PID、设备类、是否 CDC-ACM 串口、按 VID 认 CH340/CP2102 这类芯片）。
  AI 读一眼就知道接了什么、那个口到底是不是数据口

## 它不做什么

- 不内置任何大模型。你需要自己填 API Key，连自己的服务端
- 不上架任何应用商店
- 不收集任何数据

---

## 需要的环境

| 项 | 要求 |
|---|---|
| JDK | 21（`JAVA_HOME` 指向它） |
| Android SDK | platform 34 + build-tools 34 |
| Gradle | 8.9（或用 wrapper） |
| 目标设备 | **仅 arm64-v8a**，Android 7.0（API 24）以上 |

## 怎么构建

### 1. 克隆

```bash
git clone https://github.com/leinian114514/dsh-android.git
cd dsh-android
```

### 2. 准备大资源（**这一步不能跳过**）

仓库里**故意不包含**这三个大文件（合计约 229 MB）：

| 文件 | 大小 | 说明 |
|---|---|---|
| `app/src/main/assets/pkg-dsh.bin` | 162 MB | 整个 DSH 的 node 运行时打包 |
| `app/src/main/assets/runtime-lib.bin` | 18 MB | node 运行时依赖库 |
| `app/src/main/jniLibs/arm64-v8a/libnodebionic.so` | 48 MB | bionic 版 node 主程序 |

原因：GitHub 单文件上限 100 MB，而且二进制进 git 历史会让仓库重到没法克隆。

**从 Release 页面下载**（或者自己打包，见下一节）：

```bash
# 把 Release 里的三个文件放到对应位置
python tools/prepare-assets.py --from-release leinian114514/dsh-android v2.5.6
```

> **为什么都叫 `.bin`？** aapt2 打包时会自动解压 `*.gz` 资源，用 `.bin` 后缀能避免它被提前拆开。

### 3. 编译

```bash
./gradlew clean assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk（约 200 MB）
```

> **如果卡在 `Downloading https://services.gradle.org/distributions/...`**
> 那是 wrapper 在下 Gradle 本体，网络不通会报 `timeout (10000ms)`。三个办法：
> 1. 已经装过 Gradle 8.9 的话，直接用它：`gradle clean assembleRelease`
> 2. 给自己的 wrapper 配置镜像（改 `gradle/wrapper/gradle-wrapper.properties` 里的 `distributionUrl`）
> 3. 手动下 `gradle-8.9-bin.zip` 放到 `~/.gradle/wrapper/dists/gradle-8.9-bin/<hash>/` 下

### 自己打包那三个资源

如果你想从零自己做，而不是用 Release 里的成品，大致流程是：

1. 拿一份 Linux arm64 的 node（bionic，不能用 glibc 版）+ pnpm + 一个空的 DSH 工作区
2. 打包成 tar.gz，重命名成 `pkg-dsh.bin`
3. node 主程序改名为 `libnodebionic.so` 放进 `jniLibs/arm64-v8a/`
4. `runtime-lib.bin` 是 node 运行时需要的额外库

细节见 `tools/` 下的脚本和源码里的注释。

---

## 首次启动会做什么

1. **解压运行时**（首次约 1~3 分钟，别退出）
2. 自检（node 能不能跑、dsh 版本）
3. 启动本地 Web 服务，WebView 载入
4. 之后每次启动只要几秒

如果卡住不动，看 `adb logcat -s DSHSHELL`。

---

## 相关文档

- [一加 ACE 2（PHK110）救砖 + Root 踩坑记录](docs/oneplus-ace2-root-notes.md) —— 一次把刷坏的机器救回来并装上 Magisk 的实测过程与坑

---

## 第三方组件

| 组件 | 许可证 | 说明 |
|---|---|---|
| [Shizuku](https://github.com/RikkaApps/Shizuku) | **Apache-2.0** | `assets/rish`、`assets/rish_shizuku.dex`、依赖 `dev.rikka.shizuku:api/provider` 13.1.5 |
| [DeepSeek Harness](https://github.com/deepseek-ai) | 见上游 | `pkg-dsh.bin` 里打包的就是它 |
| CA 证书 | Mozilla 公共许可证 | `assets/cacert.pem`，来自 Mozilla 的 CA 列表 |

Shizuku 的 Apache-2.0 附加限制：**不能把以 "Shizuku" 命名的 APK 分发到应用商店**。本项目的 App 叫「DSH 手机版」，也不上架任何商店，不涉及该限制。

完整许可见 `THIRD_PARTY_NOTICES.md`。

## 已知限制

- **只支持 arm64-v8a**：32 位设备跑不动这个 node
- **首次启动慢**：162 MB 的运行时解压要一两分钟
- **Shizuku 需要手动启动**：手机重启后 Shizuku 服务会失效，得重新拉一次（免 root 方案的固有代价，不是本项目的问题）；部分厂商定制的 Android 14+ ROM 会限制 Shizuku，导致 `rish` 超时
- **`/sdcard/Android/data/` 权限分两半**：shell 身份能读目录、能新建文件，但读不了别的 App 自己写的 `660` 私有档 —— 这是 Android FUSE 的硬边界

## 许可证

本项目代码见 `LICENSE`。

`pkg-dsh.bin` 里打包的 DeepSeek Harness 遵循其上游许可证；Shizuku 相关文件遵循 Apache-2.0。
