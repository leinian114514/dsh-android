# 第三方组件与许可声明

本项目包含或打包了以下第三方组件。**各组件的许可优先于本项目自身的 MIT 许可**，使用/再分发相应文件时请遵守它们各自的条款。

---

## Shizuku

| 项 | 内容 |
|---|---|
| 作者 | RikkaApps (Rikka) |
| 仓库 | https://github.com/RikkaApps/Shizuku |
| 许可 | **Apache License 2.0** |
| 涉及文件 | `app/src/main/assets/rish`<br>`app/src/main/assets/rish_shizuku.dex`<br>Gradle 依赖 `dev.rikka.shizuku:api:13.1.5`、`dev.rikka.shizuku:provider:13.1.5` |
| 用途 | 以 shell 身份执行命令（读写 `/sdcard/Android/data/` 这类需要特权的目录） |

**Apache-2.0 附加条款**（Shizuku 作者在仓库 README 中声明，依据 Apache-2.0 第 6 条）：
> 禁止将以 "Shizuku" 命名的 APK 分发到任何应用商店。

本项目名称为「DSH 手机版」，且不上架任何应用商店，不涉及该限制。

---

## DeepSeek Harness

| 项 | 内容 |
|---|---|
| 上游 | https://github.com/deepseek-ai |
| 许可 | 遵循上游仓库 |
| 涉及文件 | `app/src/main/assets/pkg-dsh.bin`（**不在本仓库中**，从 Release 下载） |
| 说明 | 本 App 是它的第三方 Android 客户端，**非官方出品** |

---

## Node.js

| 项 | 内容 |
|---|---|
| 上游 | https://nodejs.org |
| 许可 | MIT |
| 涉及文件 | `app/src/main/assets/pkg-dsh.bin`（node 运行时打包）<br>`app/src/main/assets/runtime-lib.bin`<br>`app/src/main/jniLibs/arm64-v8a/libnodebionic.so`<br>**以上三个都不在本仓库中**，从 Release 下载 |

> `libnodebionic.so` 就是 node 主程序改名而来 —— Android 只允许 `nativeLibraryDir` 目录里的文件被执行，所以必须伪装成 `.so` 才能免 Termux 跑起来。

---

## CA 证书

| 项 | 内容 |
|---|---|
| 来源 | Mozilla 的 CA 证书列表（NSS） |
| 许可 | MPL 2.0 |
| 涉及文件 | `app/src/main/assets/cacert.pem` |
| 用途 | 内置根证书，让 node 的 TLS 请求能正常校验 |

---

## Gradle / AndroidX

构建期依赖，均不进入最终 APK 的代码逻辑部分：

- Gradle 8.9 — Apache-2.0
- Android Gradle Plugin — Apache-2.0
- `androidx.annotation`（由 Shizuku 的 provider 传递引入）— Apache-2.0

---

## 字体（仅开发期）

图标是用 PIL 在开发者机器上生成的，用到 Arial Bold / 微软雅黑粗体作为**渲染字体**。
最终产物是 PNG 图片，**APK 内不含任何字体文件**，不涉及字体再分发。

---

## 关于图标

App 图标为**纯文字设计**（深色底 + "DSH" 三字母 + 右下角「非官方」角标），由项目内的脚本生成：
`tools/gen-icon.py`。

**没有使用任何第三方的角色立绘、同人图或商标素材。**
"DSH" 是 DeepSeek Harness 的缩写，此处用于说明本 App 运行的是哪套服务端，属描述性使用。
