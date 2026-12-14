# 一加 ACE 2（PHK110）救砖 + Root 踩坑记录

> 设备：一加 ACE 2（PHK110 / taro / udon），ColorOS 14.0.0.806（Android 14），A/B 分区，Bootloader 已解锁。
> 本文只记录实测过的技术细节：一次「从起不来到能正常进系统、再装上 Magisk 拿到 root」的完整经过，以及中间踩过的坑。
> 刷机有风险，解锁 Bootloader 通常会清空数据并影响保修，请对自己的设备负责。

---

## 0. 先看这几条

- 这台机器**没有 `init_boot` 分区**（Android 13 才引入的布局，它是 Android 12 那套）→ **Magisk 补丁的目标是 `boot`，不是 `init_boot`**。
- **`recovery.img` 里 `kernel_size = 0`**（纯 ramdisk，kernel 来自 `boot` 分区）→ 把 `boot` 刷没了，recovery 也起不来。这不是 recovery 坏了。
- **只有音量上 + 音量下 + 电源三键能进 EDL(9008)**。`fastboot reboot edl` / `reboot-edl` / `oem edl` 都不行，只会回到 bootloader 菜单。
- 到了 bootloader 菜单，**必须先 `fastboot set_active a` 再 `fastboot continue`**；只敲 `continue` 会报 `Failed to load image from partition: Device Error`。
- **`fastboot reboot` 只回到 bootloader 菜单，不会启动系统**。
- Magisk 补丁要**在手机上的 Magisk App 里做**（电脑端 `boot_patch.sh` 出来的会被 App 判为「需要修复运行环境」）。

---

## 1. 分区与启动链事实

`fastboot getvar:all` 里能看到的分区（节选）：

```
boot_a / boot_b                0xC000000     192 MB
vendor_boot_a / vendor_boot_b  0xC000000     192 MB
recovery_a / recovery_b        0x6400000     100 MB
dtbo_a / dtbo_b                0x1800000      24 MB
vbmeta_a / vbmeta_b            0x10000        64 KB
misc                           0x100000        1 MB
metadata                       0x1000000      16 MB
super                          0x380000000    14 GB
userdata                       0x72AB10F000
```

OFP 包里的 `META/misc_info.txt`：

```
mkbootimg_args=--header_version 4
no_recovery=true
boot_size=201326592
recovery_size=0x06400000
avb_boot_algorithm=SHA256_RSA4096
```

**没有 `init_boot`**：`getvar:all`、`misc_info.txt`、全量包解出来的 48 个镜像里都没有。
**recovery.img 的 kernel_size = 0**：只有 ramdisk，kernel 从 `boot` 分区拿。所以 `boot` 被 erase 掉时，`recovery` 必然起不来。
（`getvar:partition-size:recovery_b` 能返回一个数也不代表分区真的存在 —— bootloader 对 `xxx_a/xxx_b` 这种查询有回退行为。）

---

## 2. 流程（按实测顺序）

### 2.1 进 EDL(9008)

关机状态下，按住 **音量上 + 音量下 + 电源 10~15 秒**，屏幕保持全黑，Windows 上出现 `Qualcomm HS-USB QDLoader 9008`（VID:PID `05c6:9008`）。

没有软命令能进 9008：`fastboot reboot edl`、`reboot-edl`、`oem edl`、`oem enter-download-mode` 全都返回 unknown 或只是回到 bootloader。**必须人手按键。**

### 2.2 EDL 里的操作

用开源的 `edl` 工具（`edl.py`，UFS 内存模式），加载固件包对应的 Firehose loader（`loader_udon.elf` 等）：

- 写 `super`：用 `lpmake` 组 806 的 super 镜像 —— `--device-size 11274289152`，17 个 a 槽逻辑分区 + 17 个 b 槽 0 大小。EDL 写这个 14 GB 的镜像约 310 秒。
- 控制命令：`cmd_setbootablestoragedrive(2)`、`cmd_setactiveslot('a')`、`power reset`。
- `power reset` 之后可能又回到 9008 —— 等 EDL 超时或再连一次读，设备才会出现在 fastboot 菜单（`18d1:d00d`）。

### 2.3 bootloader 菜单（`18d1:d00d`）

```
fastboot set_active a
fastboot continue
```

**必须两条都敲，顺序不能省**。只敲 `continue` → `Failed to load image from partition: Device Error`。
`fastboot reboot` 只会回菜单（它会消失 12 秒左右再回来，还是 `18d1:d00d`）。

刷分区：

```
fastboot flash boot_a boot.img
fastboot flash vbmeta_a vbmeta.img
fastboot flash -S 32M userdata userdata.simg     # sparse 镜像必须带 -S
```

### 2.4 `/data` 起不来（挂的是 tmpfs）

现象：`mount | grep /data` → `tmpfs on /data`；`logcat -b crash` 里 `init` 收到 `Fatal signal 6`；zygote / system_server 没起；`sys.boot_completed` 是空的。
这时 shell 里不能 `ls /data`、不能看 `dmesg` / `/dev/kmsg` / `/proc/cmdline`，只能靠 `logcat` 里 vold/init 的输出找线索。

做过的步骤（按顺序）：

1. `fastboot erase userdata`、`fastboot erase metadata`；
2. 自己造一个 f2fs 的 userdata 镜像（见 3.7），转 Android sparse，`fastboot -S 32M flash userdata`；
3. `fastboot flash metadata <metadata.img>`；
4. `adb reboot recovery`（那次没进 recovery，变成了普通重启）。

**之后 `sys.boot_completed=1`、`/data` 正常挂上 f2fs，zygote/system_server 在跑，一路过了首次设置进了桌面。**
具体是哪一步起效的未能确定（做完第 3 步之后才重启的，所以大概率是 metadata + f2fs 一起到位）。

另外：`fastboot erase metadata` 之后，`/metadata` 会由系统自动格式化成 ext4 挂上。

### 2.5 Magisk 与 root（31.1）

**补丁**——两条路，实测结果不同：

- 电脑端 `boot_patch.sh`：`magiskboot` 可以用 x86_64 的（在 WSL 里跑）；但 **`magiskinit` / `magisk` / `init-ld` 必须取 APK 里的 `lib/arm64-v8a/`**。用 x86_64 那一套 → 开机反复重启。这样 patch 出来的 boot 能被识别，但 Magisk App 会报「需要修复运行环境：recovery 模式无法正确获取设备信息」。
- **正解：手机端 Magisk App →「安装 → Patch firmware / image → Select from storage → 选 boot.img」** → 生成 `magisk_patched-31100_*.img` → `fastboot flash boot_a` → 重启。App 主页一切正常。

**拿 root**：

```
adb shell su -v          # → 31.1:MAGISKSU（在 /debug_ramdisk/su，没有 /system/bin/su）
adb shell su -c id       # 被拒；logcat: Magisk: su: request rejected (2000)
```

解法：Magisk App → 超级用户 → 右下角「授予超级用户权限」FAB → 允许读取应用列表 → 列表里选 **Shell**。
之后 `su -c id` → `uid=0(root) context=u:r:magisk:s0`。

`adb root` 不行（production build）。

---

## 3. 踩坑清单

### 3.1 `continue` 报 Device Error

`fastboot continue` → `Failed to load image from partition: Device Error`。
先 `fastboot set_active a` 再 `continue` 就能启动。另外这个报错跟分区内容无关 —— 即使把 boot/vendor_boot/recovery/vbmeta 全刷回原版，只 continue 照样报同一句。

### 3.2 `fastboot boot <镜像>` 报 Load Error 是正常的

`fastboot boot` 不支持 header v4 的 boot image，官方原包里的 v4 镜像也一样失败：

```
FAILED (remote: 'Failed to load/authenticate boot image: Load Error')
```

所以别指望 `fastboot boot` 临时起系统或 recovery。

### 3.3 槽位与重试计数

- `set_active:a` / `set_active:b` 会持久化，重启后仍是新值；它还会把 `slot-unbootable` 清成 no。
- 但 `slot-retry-count` 恒为 7，一次都没减过 → bootloader 在真正尝试启动之前就拒了，走的不是「启动失败重试」那条路。

### 3.4 WSL 里的 USB 与 fastboot

- **`usbip attach` 和 `fastboot` 必须在同一次 `wsl -e bash` 调用里**（WSL 一停，attach 就丢）。
- `usbipd attach --wsl` 会报 `WSL kernel is not USBIP capable`，别用。手动绑定：`usbip attach -r $WINIP -b 1-5`，`$WINIP` 用 `ip route` 里的默认网关。
- **`fastboot flash` 刷 sparse 镜像必须带 `-S 32M`**：不带时它把 sparse 文件原样发出去（打印 `Sending 'userdata'` 而不是 `Sending sparse 'userdata' N/M`），设备写进去的是 sparse 原始字节。

### 3.5 自己生成 Android sparse 镜像

chunk 头是 **`<HHII` = type, reserved, chunk_sz, total_sz`**（后两个别写反，写反会报 `Invalid sparse file format at data block at N`）：

| type | 含义 | 说明 |
|---|---|---|
| `0xCAC1` | RAW | 数据块 |
| `0xCAC2` | FILL | 后面必须跟 4 字节填充值 |
| `0xCAC3` | DONT_CARE | total_sz = 12 |
| `0xCAC4` | CRC32 | |

### 3.6 fastboot 的 format / -w 都不能用

- `fastboot -w`：erase 成功，但本机找不到 `make_f2fs` → failed。
- `fastboot format userdata`：`Sparse mode is only supported for android`，status 255。

→ 只能自己造 f2fs 镜像再 `fastboot -S 32M flash userdata`。

### 3.7 f2fs 镜像要带 Android 的 feature

```
mkfs.f2fs -f -l userdata -O encrypt,extra_attr,verity,project_quota,casefold
```

（`project_quota` 要和 `extra_attr` 一起开，否则报错。WSL 里默认装的可能不带这些 feature。）

### 3.8 TWRP 不可用

`fastboot boot twrp.img` → `Device Error`；把它刷进 `boot_a` 再 continue → `Bad Buffer Size`。

### 3.9 Magisk 组件混用会 bootloop

`magiskboot` 用 x86_64 的没问题；`magiskinit` / `magisk` / `init-ld` 必须用 `lib/arm64-v8a/` 里的。**用 x86_64 的那套 → 开机疯狂重启。**

### 3.10 电脑端 patch 的 boot 不被 App 接受

Magisk App 会弹「需要修复运行环境：recovery 模式无法正确获取设备信息」。
**用手机端 Magisk App 重新 Patch boot.img**，刷回 `boot_a` 即可。

### 3.11 `su` 被拒绝（uid 2000）

`adb shell su -c id` → `Permission denied`，logcat 里是 `Magisk: su: request rejected (2000)`。
去 Magisk App → 超级用户 → 右下角「授予超级用户权限」→ 选 **Shell**。

---

## 4. 报错对照表

| 报错 | 原因 / 修法 |
|---|---|
| `Failed to load image from partition: Device Error` | 没先 `fastboot set_active a` |
| `Failed to load/authenticate boot image: Load Error` | `fastboot boot` 不吃 v4 镜像，正常现象 |
| `Invalid sparse file format at data/fill block at N` | chunk 头 chunk_sz/total_sz 写反，或 FILL 没跟 4 字节值 |
| `make_f2fs` 不存在 / `fastboot -w` failed | 改用自己造 f2fs 镜像 + `fastboot -S 32M flash userdata` |
| `Sparse mode is only supported for android` | `fastboot format userdata` 不支持本设备 |
| `Magisk: su: request rejected (2000)` | Magisk App 超级用户里授予 Shell |
| 「需要修复运行环境：recovery 模式无法正确获取设备信息」 | 用手机端 Magisk App 重新 patch boot.img |
| 开机反复重启 | Magisk 组件用了 x86_64 的，换 arm64-v8a |

---

## 5. 复现顺序（简版）

1. 从官方固件/OTA 取 `boot.img`、`vbmeta.img`、`super` 等（用 `payload-dumper-go` 拆 `payload.bin`）。
2. 三键进 EDL → 写回正确的 `super`（`lpmake` 组出来的或官方重打包）。
3. `fastboot set_active a` → `fastboot continue`。
4. 进系统后，装 Magisk APK → 「安装 → Patch firmware / image → 选 boot.img」→ 把生成的 `magisk_patched-*.img` 刷进 `boot_a`。
5. 重启 → Magisk App 里给 Shell 授权 → `su -c id` 拿到 root。
