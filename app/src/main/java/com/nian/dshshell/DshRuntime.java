package com.nian.dshshell;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内嵌运行时：把 APK 里带的 bionic node + dsh 解到私有目录，然后直接把 node 拉起来。
 *
 * 为什么不用 proot：实测在自研 APK 里 proot 内部 exec 一律 Permission denied
 * （连 /system/bin/sh 都不行，而同一个 proot 二进制由 Java 直接 exec 却是好的），
 * SELinux / noexec / seccomp 全排除过。换成 bionic 原生 node 后整条链就通了。
 *
 * 主程序 libnodebionic.so 必须放 jniLibs：Android 只允许从 nativeLibraryDir 执行二进制。
 * 它依赖的那几个 .so 放私有目录、用 LD_LIBRARY_PATH 指过去就行（库只要可读）。
 */
public final class DshRuntime {

    public static final int PORT = 3080;

    /**
     * 这个 app 用过的旧包名（还有历史上以 Termux 形态跑的时候那个）。
     *
     * 为什么要留一张表：插件配置（`cordis.patch.yml` 和插件自己的 json）里会写死
     * 绝对路径 `/data/user/0/<包名>/files/...`。包名一改，这些路径不会自己失效成
     * 报错，而是**静默指向空处** —— 插件加载成功、日志干净、功能全废。
     * 装插件目录的时候还会把旧路径再带回来一次，所以每次启动都要过一遍。
     */
    private static final String[] LEGACY_PKGS = { "com.kovak.dshshell", "com.termux" };

    /** dsh 里那个 native addon 的替代实现：只实现 cordis-plugin-loader 用到的那一个入口。 */
    private static final String JS_REQUIRE_BUILTIN =
            "\"use strict\";\n"
            + "// 纯 JS 顶替 android-arm64 缺失的 native addon。\n"
            + "// 拿不到官方预编译包、源码仓库也取不到，但它只被 cordis-plugin-loader 当\n"
            + "// requireBuiltin(id) 用，用 Node 自带的 getBuiltinModule / require 就够了。\n"
            + "// 注意：internal/xxx 这类内部模块要靠启动参数 --expose-internals 才拿得到。\n"
            + "Object.defineProperty(exports, \"__esModule\", { value: true });\n"
            + "function requireBuiltin(moduleId) {\n"
            + "  const id = String(moduleId);\n"
            + "  if (typeof process.getBuiltinModule === 'function') {\n"
            + "    const m = process.getBuiltinModule(id);\n"
            + "    if (m !== undefined) return m;\n"
            + "  }\n"
            + "  return require(id);\n"
            + "}\n"
            + "function isAllowedInternalId(moduleId) {\n"
            + "  return typeof moduleId === 'string' && moduleId.length > 0;\n"
            + "}\n"
            + "function getBindingInfo() {\n"
            + "  return { backend: 'js-fallback', platform: process.platform, arch: process.arch };\n"
            + "}\n"
            + "exports.requireBuiltin = requireBuiltin;\n"
            + "exports.isAllowedInternalId = isAllowedInternalId;\n"
            + "exports.getBindingInfo = getBindingInfo;\n"
            + "exports.default = { requireBuiltin, isAllowedInternalId, getBindingInfo };\n";

    /**
     * Android 上的 flock 替身（纯 JS）。
     *
     * 原实现要求 process.platform 是 linux / darwin，再去 require
     * `@deepseek-ai/node-addon-system-<platform>-<arch>` 的原生 addon。
     * bionic node 的平台名是 `android`，官方也没发 android-arm64 那个包，
     * 于是抛 `flock is not supported on android-arm64`。
     *
     * 为什么直接放行是安全的：这个锁是**跨进程**写独占。手机上 DSH 只有 node 一个进程，
     * 进程内已有写占用仲裁；上游的浏览器 worker 遇到同样情况也是把 native flock
     * stub 成立即成功（lease.ts 模块注释原文：The browser worker stubs the native
     * flock entry to immediate success: it is single-process）。
     * lease.ts 在 acquire 之后仍会核对 inode，release 仍会关句柄，语义不变。
     */
    private static final String JS_FLOCK_FALLBACK =
            "/** Android / 单进程环境下的 flock 替身（纯 JS），由手机壳在每次启动时写入。 */\n"
            + "export async function tryLockExclusive(fd) {\n"
            + "  return;\n"
            + "}\n";

    /**
     * `bash` 的替身：优先走 Shizuku（shell 身份），连不上回退本地 sh。
     *
     * 为什么要分两条路：普通命令（git/npm/一般文件操作）本地 sh 就够了；但读
     * `/sdcard/Android/data/<别的包>/` 这种必须 shell 身份（app 身份是硬拒的，
     * 有 MANAGE_EXTERNAL_STORAGE 也一样）。Shizuku 没起/没授权时不能把命令全废掉，
     * 所以一定要留回退。
     *
     * argv 逐个 base64 再空格拼接 —— 直接拼会把引号、空格、中文全搞坏。
     * 返回体第一行是 exit code，其余是输出，这里拆开还原成 sh 的退出码。
     */
    private static final String BASH_SHIM =
            "#!/system/bin/sh\n"
            + "# 优先走 rish（Shizuku，shell 身份，能读 Android/data）；没授权就本地 sh。\n"
            + "D=\"@RISH_DIR@\"\n"
            + "if [ -f \"$D/READY\" ] && [ -x \"$D/rish\" ]; then\n"
            + "  exec \"$D/rish\" \"$@\"\n"
            + "fi\n"
            + "exec /system/bin/sh \"$@\"\n";

    private final Context ctx;
    private Process proc;

    public DshRuntime(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public File dshRoot() {
        return new File(ctx.getFilesDir(), "dsh");
    }

    public File homeDir() {
        return new File(ctx.getFilesDir(), "home");
    }

    private File libDir() {
        return new File(ctx.getFilesDir(), "runtime/lib");
    }

    private File marker() {
        return new File(ctx.getFilesDir(), ".extracted-bionic-v1");
    }

    public File binJs() {
        return new File(dshRoot(), "node_modules/@deepseek-ai/dsh/lib/bin.js");
    }

    /**
     * 解压的进程级互斥。
     *
     * 🛑 为什么必须有：`launchMode` 是 `singleTask`，但用户按返回键退出再点图标进来，
     * 就是一个**新的 Activity 实例 + 新的 boot 线程**，而旧线程在 `onDestroy` 之后
     * 照样跑完。两个线程同时进 `ensureExtracted` 会撞三处：
     *   ① `copyAsset` 用同名 `FileOutputStream` 交叠写同一个 tar → 解出来是坏包；
     *   ② B 的 `deleteRecursive(home/.dsh)` 把 A 正在解的配置删掉；
     *   ③ 谁先跑完谁写 marker → 之后永远跳过解压，配置残缺却再也修不回来。
     * ③ 是最狠的：用户只能去系统设置清应用数据（会话一起没）。
     *
     * 用 static 锁是因为两个 Activity 在**同一个进程**里，实例锁管不住。
     */
    private static final Object EXTRACT_LOCK = new Object();

    /** 首次启动解压；已经解过就跳过。 */
    public void ensureExtracted(LogSink log) throws IOException {
        synchronized (EXTRACT_LOCK) {
            ensureExtractedLocked(log);
        }
    }

    private void ensureExtractedLocked(LogSink log) throws IOException {
        if (marker().isFile()) {
            log.line("运行时已就绪，跳过解压");
            ensurePatches(log);
            return;
        }
        File home = homeDir();
        if (!home.mkdirs() && !home.isDirectory()) throw new IOException("建 home 目录失败");

        long t0 = System.currentTimeMillis();
        log.line("解压运行时库…");
        // 🛑 临时文件名必须唯一：两个线程用同一个名字会交叠写，解出来是坏 tar。
        //    而且上一次异常退出留下的半截文件不该被复用。
        File libTar = tempTar("bionic-lib");
        // 资源名不叫 *.gz 是有原因的：aapt2 会把 .gz 资源自己解开再塞进 APK，
        // 届时里面只剩一个 .tar、路径对不上，运行时永远打不开。
        copyAsset("runtime-lib.bin", libTar);
        if (!libDir().mkdirs() && !libDir().isDirectory()) throw new IOException("建 lib 目录失败");
        int n1 = TarGz.extract(libTar, libDir());
        if (!libTar.delete()) android.util.Log.w("DSHSHELL", "lib tar 删不掉");

        log.line("解压 dsh（119 MB，约 1~3 分钟，别退出）…");
        File dshTar = tempTar("pkg-dsh");
        copyAsset("pkg-dsh.bin", dshTar);
        if (!dshRoot().mkdirs() && !dshRoot().isDirectory()) throw new IOException("建 dsh 目录失败");
        int n2 = TarGz.extract(dshTar, dshRoot());
        if (!dshTar.delete()) android.util.Log.w("DSHSHELL", "dsh tar 删不掉");

        // ~/.dsh：dsh 启动 --profile web 必须有 profiles/web，光有 node_modules 起不来
        log.line("解压 dsh 配置（profiles / 插件 / 记忆 / 凭据）…");
        File homeTar = tempTar("dshhome");
        copyAsset("dshhome.bin", homeTar);
        // 先清掉旧的：上一次打进来的可能是 proot 的 .l2s 符号链接，
        // 直接往里写会顺着链接写到不存在的路径上去。
        deleteRecursive(new File(home, ".dsh"));
        int n3 = TarGz.extract(homeTar, home);
        if (!homeTar.delete()) android.util.Log.w("DSHSHELL", "home tar 删不掉");

        writeJsFallback(log);
        ensurePatches(log);        // CA 证书：Termux 的 node 同样把证书路径指向自己的 $PREFIX/etc/tls/cert.pem，
        // 到我们这儿读不到，连 api.deepseek.com 就会失败（日志里 could not reach ...）。
        copyAsset("cacert.pem", new File(ctx.getFilesDir(), "runtime/cacert.pem"));
        log.line("解压完成：库 " + n1 + " / dsh " + n2 + " / 配置 " + n3
                + " 项，共 " + ((System.currentTimeMillis() - t0) / 1000) + " 秒");
        // marker 只在这一步写：全部解压成功才认账。中途抛异常就留不下面具。
        if (!marker().createNewFile()) android.util.Log.w("DSHSHELL", "marker 写不进去");
    }

    /** 在 cache 目录造一个唯一名字的临时 tar，避开并发同名写。 */
    private File tempTar(String tag) throws IOException {
        return File.createTempFile(tag + "-", ".tar.gz", ctx.getCacheDir());
    }

    /**
     * 小补丁：每次启动都跑一遍，全部幂等。
     *
     * 这些东西和那几个大包是分开维护的 —— 大包靠 marker 只解一次，但这些会随版本变，
     * 塞进 marker 检查里就会导致「升级了 APK、老用户却拿不到新补丁」。
     */
    /**
     * 小补丁：每次启动都跑一遍，全部幂等。
     *
     * ⚠️ 这里**不预置任何插件** —— 保持 APK 纯净（只有 dsh 核心 +
     * dshhome 里那套基础配置），插件由装机后远程用 `dsh plugin add` / adb 推送装上。
     * 所以只剩「修路径」这类让现有插件能跑起来的事。
     */
    private void ensurePatches(LogSink log) throws IOException {
        writeJsFallback(log);
        ensureWorkspace(log);
        writeMemoryPatch(log);
        ensurePnpmShim(log);
        installRish(log);          // 必须在 writeBashShim 之前：shim 里要写 rish 目录的绝对路径
        writeBashShim(log);
        installWin32Process(log);
        writeFlockFallback(log);
        patchSessionPersistence(log);
        File nm = new File(homeDir(), ".dsh/profiles/web/node_modules");
        if (nm.isDirectory()) {
            sanitizePatches(nm, log);
            relocateRuntimeDeps(log);
        }
        writeUsbInfo(log);
        ensureRipgrep(log);
        ensureSharp(log);
        syncPhotos(log);
    }

    /**
     * 释放 ripgrep（rg 二进制 + libpcre2-8.so + 平台包 package.json）。
     *
     * ## 为什么必须自己带
     * DSH 的 `grep` / `glob` 走 `@vscode/ripgrep`，它按
     * `@vscode/ripgrep-${process.platform}-${arch}` 去 require 平台包。
     * **Android 上的 node 报的 platform 是 `android`（不是 `linux`，也不是 Termux 那种）**，
     * 所以包名必须是 `@vscode/ripgrep-android-arm64` —— 而 npm 上**根本没有**这个平台的
     * 预编译包。缺了它就只剩一句 `ripgrep launch failed`，grep/glob 全废。
     *
     * ## 东西哪来的
     * 二进制取自 Termux 的 `ripgrep_16.0.0_aarch64.deb`（bionic 编译，aarch64）。
     * 它是**动态链接**的，缺 `libpcre2-8.so` —— 所以 bin 旁边那份不是摆设，
     * 库必须落在 `files/runtime/lib/`，正好是 `start()` 已经设好的 LD_LIBRARY_PATH。
     *
     * ## 为什么解到 filesDir
     * 包里存的是相对路径 `dsh/node_modules/...` 和 `runtime/lib/...`，
     * 一次 `TarGz.extract` 就同时落到位，不用解两遍、也不用记两份目标目录。
     *
     * 失败不阻塞启动 —— 只是 grep/glob 继续报错，别的工具照常。
     */
    private void ensureRipgrep(LogSink log) {
        extractAssetBin("rg.bin", ".ripgrep-v16",
                "dsh/node_modules/@vscode/ripgrep-android-arm64/bin/rg", log);
    }

    /**
     * 释放 sharp 的 **WebAssembly 版**。
     *
     * ## 为什么必须自带
     * sharp 在 Android 上加载不出来：它的 `dist/libvips.cjs` 用
     * `${process.platform}${libc}-${process.arch}` 拼运行时平台名，Android 上是
     * **`android-arm64`**，而 `dist/sharp.cjs` 的 switch 里根本没有这个分支。
     * 报错：`Could not load the "sharp" module using the android-arm64 runtime`。
     *
     * ## 为什么是 wasm
     * sharp 官方给「不支持的平台」留了两条后路，第二条就是无条件的：
     * ```js
     * if (!sharp) { sharp = require("@img/sharp-wasm32/sharp.node"); }
     * ```
     * 它**不看平台名**，只要 node_modules 里有 `@img/sharp-wasm32` 就加载。
     * 所以这里带的是 `@img/sharp-wasm32@0.35.5`（和 DSH 用的 sharp 主包同版本），
     * 外加它的两代依赖：`@emnapi/runtime` 和 `tslib`。
     *
     * 实测（Android 16 / arm64）：`sharp 0.35.5` + `libvips 8.18.7`，
     * 能真的编出一张 PNG 再读回元数据。
     *
     * 注意：wasm 版**比原生慢不少**，看图、解码、缩放够用；批量重处理就别指望它。
     */
    private void ensureSharp(LogSink log) {
        extractAssetBin("sharp.bin", ".sharp-wasm-0.35.5", null, log);
    }

    /**
     * 把相册最近的照片搬进私有目录（见 {@link PhotoBridge}），失败不影响启动。
     *
     * 为什么放在启动流程而不是用的时候再做：DSH 里的 AI 没有"操作 app"的能力，
     * 它只会按路径读文件。照片不提前落到私有目录，它永远读不到。
     */
    private void syncPhotos(LogSink log) {
        try {
            int n = PhotoBridge.sync(ctx, homeDir());
            if (log != null && n > 0) {
                log.line("相册桥：复制了 " + n + " 张新照片");
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "相册桥失败: " + t);
        }
    }

    /**
     * 把 assets 里的某个 `.bin`（gzip 过的 tar）解到私有目录，并写标记避免重复解。
     *
     * 包里存的都是**相对 filesDir 的路径**（`dsh/node_modules/...`、`runtime/lib/...`），
     * 所以一次 `TarGz.extract(tar, filesDir)` 就能同时落到好几个目标目录，
     * 不用解两遍、也不用记两份目标。
     *
     * @param execRelPath 解完要置 755 的相对路径；没有传 null
     */
    private void extractAssetBin(String assetName, String markerName, String execRelPath, LogSink log) {
        File marker = new File(ctx.getFilesDir(), markerName);
        if (marker.isFile()) return;
        File tar = new File(ctx.getCacheDir(), assetName);
        try {
            copyAsset(assetName, tar);
            int n = TarGz.extract(tar, ctx.getFilesDir());
            if (execRelPath != null) {
                File f = new File(ctx.getFilesDir(), execRelPath);
                if (!f.setExecutable(true, false)) {
                    android.util.Log.w("DSHSHELL", execRelPath + " 置可执行失败");
                }
            }
            if (marker.createNewFile() && log != null) {
                log.line(assetName + " 已释放（" + n + " 项）");
            }
        } catch (Throwable t) {
            // 补不上不阻塞启动：缺 rg 只是 grep/glob 报错，缺 sharp 只是 read_image 报错
            android.util.Log.w("DSHSHELL", "释放 " + assetName + " 失败: " + t);
            if (log != null) log.line("释放 " + assetName + " 失败：" + t);
        } finally {
            tar.delete();
        }
    }

    /**
     * 刷新 USB 相关的两份清单，DSH 里的 AI 一 `cat` 就知道现在插了什么。
     *
     * 两份分开是因为它们是**两条独立的通道**，别混：
     * · `usb-volumes.json` —— 存储卷（U 盘 / 移动硬盘 / 读卡器），走文件系统
     * · `usb-devices.json` —— USB 主机侧枚举到的设备（串口 / 自制板子 / 相机），走 USB 协议
     *
     * 一个 U 盘会同时出现在两边；而一块单片机板子只会出现在 devices 里。
     *
     * 这是**唯一**的写入入口 —— MainActivity 的插拔广播和启动流程都调这里，
     * 免得两处各写一份、字段慢慢长歪。
     * 失败不影响启动，这就是给 AI 的提示文件。
     */
    public void writeUsbInfo() {
        writeUsbInfo(null);
    }

    private void writeUsbInfo(LogSink log) {
        File home = homeDir();
        try {
            writeText(new File(home, UsbVolumes.FILE_NAME), UsbVolumes.scanJson(ctx));
            writeText(new File(home, UsbDevices.FILE_NAME), UsbDevices.scanJson(ctx));
            if (log != null) log.line("USB 清单已刷新（存储卷 + 主机侧设备）");
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "写 USB 清单失败: " + t);
        }
    }

    private static void writeText(File f, String text) throws IOException {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(text);
        }
    }

    /**
     * Android 上没有 bash。
     *
     * `dsh-bash-local` 把 `"bash"` **硬编码**进 spawn 参数
     * （`lib/index.js` 里 `spawn(..., "bash", ...)`），而 Android 只有 toybox 的
     * `/system/bin/sh`（mksh）。于是每条命令都死在：
     *   `Error: cannot start "bash": ... (spawn bash ENOENT)`
     * 连 `ls` 都跑不起来 —— 改存档、看文件这些全废。
     *
     * 解法：在 PATH（`files/runtime/bin`，`start()` 里已经排在第一位）放一个同名 shim
     * 指向 sh。**注意 mksh 不是 bash**：`[[ ]]`、`$'...'`、数组大体能过，
     * 但进程替换 `<(...)`、`${x^^}` 这类 bash 专有语法没有。日常命令够用。
     */
    private void writeBashShim(LogSink log) {
        File bin = new File(ctx.getFilesDir(), "runtime/bin");
        if (!bin.isDirectory() && !bin.mkdirs()) {
            log.line("建 runtime/bin 失败");
            return;
        }
        File shim = new File(bin, "bash");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(shim), StandardCharsets.UTF_8)) {
            w.write(BASH_SHIM.replace("@RISH_DIR@", rishDir(ctx).getAbsolutePath()));
        } catch (IOException e) {
            log.line("写 bash shim 失败：" + e);
            return;
        }
        if (!shim.setExecutable(true, false)) log.line("bash shim 置可执行失败");
        // 关键验证：app 私有目录在 Android 10+ 常见是 noexec，能不能真跑必须实测
        boolean ok = probeExec(shim);
        log.line(ok ? "bash shim 就绪（指到 /system/bin/sh）"
                    : "bash shim 写了但**执行不了**（files/ 可能是 noexec），bash 工具仍会 ENOENT");
    }

    /** 真的执行一次，别只看文件在不在。 */
    private boolean probeExec(File exe) {
        try {
            Process p = new ProcessBuilder(exe.getAbsolutePath(), "-c", "echo DSH_SHIM_OK")
                    .redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            p.waitFor();
            return sb.indexOf("DSH_SHIM_OK") >= 0;
        } catch (Exception e) {
            android.util.Log.w("DSHSHELL", "probeExec " + exe + " 失败: " + e);
            return false;
        }
    }

    /** 目录名固定，shim 里写死的也是这个，改一处必须两处一起改。 */
    public static File rishDir(android.content.Context ctx) {
        return new File(ctx.getFilesDir(), "runtime/rish");
    }

    /** 授权通过后由 Java 侧创建；shim 靠它决定走 rish 还是回退本地 sh。 */
    public static File rishReadyFile(android.content.Context ctx) {
        return new File(rishDir(ctx), "READY");
    }

    /**
     * rish = Shizuku 官方给的「以 shell 身份跑命令」脚本 + 一个 dex。
     *
     * 为什么走 rish 而不写 Java 执行层：Shizuku 从 13.1.1 起**移除了 `Shizuku#newProcess`**
     * （官方 CHANGELOG：「Prepare to remove Shizuku#newProcess」），替代方案要么是
     * `UserService`（得写 AIDL + 实现 IBinder，一大堆），要么就是它自己提供的 rish。
     * rish 本质是 `app_process` 加载 dex，**不需要我们编译任何执行代码**。
     *
     * 两个坑：
     *  · dex 里 `RISH_APPLICATION_ID` 必须是**我们自己的包名**（Shizuku 靠它核对调用方身份），
     *    所以 assets 里那份已经 sed 改好了，不能直接拿 APK 里的原版。
     *  · Android 14+ 的 `app_process` **拒绝加载可写 dex**，必须 chmod 400。
     */
    private void installRish(LogSink log) {
        File dir = rishDir(ctx);
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        File dex = new File(dir, "rish_shizuku.dex");
        File sh = new File(dir, "rish");
        try {
            boolean need = !dex.isFile() || dex.length() == 0 || !sh.isFile();
            if (need) {
                copyAsset("rish_shizuku.dex", dex);
                copyAsset("rish", sh);
            }
            // 🛑 包名必须跟实际 applicationId 一致，否则 Shizuku 拿 RISH_APPLICATION_ID
            //    去查对应 uid，查不到/对不上就直接退出。
            //    而 BASH_SHIM 是 `exec rish` —— 一旦走 rish 这条路，失败就等于 bash 全废，
            //    而且是**授权成功之后**才废，最容易把人带偏（「明明提示授权了，怎么全报错」）。
            // 2026-12-13 审计实测：assets/rish 里写死的是改名前的旧包名，两处各写一份必漏改。
            // 这里每次启动都按 ctx.getPackageName() 校正一遍，assets 那份只当模板。
            retargetRishPackage(sh, log);
            sh.setExecutable(true, false);
            // Android 14+ 必须不可写，否则 app_process 直接不干
            dex.setWritable(false, false);
            log.line("rish 就绪（" + (need ? "已解出" : "复用旧的") + "，包名 " + ctx.getPackageName() + "）");
        } catch (IOException e) {
            log.line("装 rish 失败：" + e);
        }
    }

    /**
     * 把 rish 里 `RISH_APPLICATION_ID="..."` 校正成实际包名。
     *
     * 为什么要每次启动都做：这个值写死在 `assets/rish` 里，而包名在 `build.gradle` 里。
     * 两处各写一份，改名时**必漏一处** —— 2026-12-13 审计就是这么发现的：
     * assets 里还是 `com.kovak.dshshell`，包名早改成 `com.nian.dshshell` 了。
     * 改成运行时校正后，assets 里写什么都不会出事，真正生效的永远是 getPackageName()。
     */
    private void retargetRishPackage(File sh, LogSink log) {
        if (!sh.isFile()) return;
        try {
            // ⚠️ 别用 java.nio.file.Files.readString —— 那是 Java 11 的 API，
            //    Android 上压根没有；而且整个 java.nio.file 包都要 API 26，
            //    本项目 minSdk 24，API 24/25 会直接 NoClassDefFoundError。
            String txt = readAll(sh);
            if (txt == null) {
                log.line("读不出 rish，跳过包名校正");
                return;
            }
            String want = "RISH_APPLICATION_ID=\"" + ctx.getPackageName() + "\"";
            if (txt.contains(want)) return;   // 已经对了就别写盘
            String out = txt.replaceAll("RISH_APPLICATION_ID=\"[^\"]*\"", want);
            if (out.equals(txt)) {
                log.line("rish 里没找到 RISH_APPLICATION_ID，跳过包名校正");
                return;
            }
            writeText(sh, out);
            log.line("rish 包名已校正为 " + ctx.getPackageName());
        } catch (IOException e) {
            log.line("校正 rish 包名失败：" + e);
        }
    }

    /**
     * 补上 `@deepseek-ai/dsh-win32-process`。
     *
     * 它是 `dsh-subprocess-local` / `dsh-sandbox-local` 的**硬依赖**（不是 optional），
     * 官方的 android 平台包里没有它 —— 少了它这两个 entry 会一直
     * "failed to import: Cannot find package"，于是 subprocess / sandbox 服务起不来，
     * agent preset 装配失败，会话建得出来却激活不了。
     *
     * 界面上看到的样子特别容易判反：**停在「选择一个工作区开始」**，
     * 看起来像工作区配置坏了，其实工作区好好的（点击能选中、sessionIds 也会写进去），
     * 只是没有能装配的 preset。日志里的真话是：
     *   WARNING initial Session restoration failed: SessionCreateError:
     *   agent-preset/invalid: tool-bash ...: waiting for shell
     */
    private void installWin32Process(LogSink log) {
        File dst = new File(dshRoot(), "node_modules/@deepseek-ai/dsh-win32-process");
        if (new File(dst, "lib/index.js").isFile()) return;
        File tar = new File(ctx.getCacheDir(), "w32.tar.gz");
        try {
            copyAsset("w32.bin", tar);
            int n = TarGz.extract(tar, new File(dshRoot(), "node_modules"));
            if (!tar.delete()) android.util.Log.w("DSHSHELL", "w32 tar 删不掉");
            log.line("已补 dsh-win32-process（" + n + " 项）");
        } catch (IOException e) {
            log.line("补 dsh-win32-process 失败：" + e);
        }
    }

    /**
     * 把 `node-addon-system/lib/flock.js` 换成纯 JS 替身。
     *
     * 原实现写死 `platform !== 'linux' && !== 'darwin'` 就抛，而 bionic node 的
     * `process.platform` 是 `'android'`；官方也没发
     * `@deepseek-ai/node-addon-system-android-arm64` 那个原生包。
     * 所以只要碰会话持久化就 `flock is not supported on android-arm64`，
     * 表现是发一句话就「本轮运行失败」。
     */
    private void writeFlockFallback(LogSink log) throws IOException {
        File dir = new File(dshRoot(), "node_modules/@deepseek-ai/node-addon-system/lib");
        if (!dir.isDirectory()) return;
        File f = new File(dir, "flock.js");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(JS_FLOCK_FALLBACK);
        }
        log.line("已注入纯 JS 的 flock（Android 无原生 addon）");
    }

    /**
     * 把会话持久化的 `link()+unlink()` 发布改成 `rename()`。
     *
     * Android 的 SELinux 不允许 app 域对自己的数据目录做 `link(2)` ——
     * 实测同目录 `ln a b` 也是 Permission denied（Android 14 / 16 都一样，跟机型无关）。
     * 上游用 link 是为了「目标已存在就 EEXIST、绝不静默覆盖」，所以补丁里
     * **保留了完全相同的 EEXIST 语义**，只把落地动作换成 rename；调用前上游已经
     * 过了 rejectExistingLog / stat 身份校验，手机端又是单进程，没有要靠 link 挡住的并发写入者。
     *
     * 这里整份文件覆盖（而不是做文本替换）：dsh 版本锁在 0.2.2-rc.5，
     * assets 里那份就是照这个版本打的补丁，覆盖最省事也最不容易出岔子。
     */
    private void patchSessionPersistence(LogSink log) throws IOException {
        File dir = new File(dshRoot(), "node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib");
        if (!dir.isDirectory()) return;
        File target = new File(dir, "index.js");
        File orig = new File(dir, "index.js.orig");
        if (!orig.isFile()) {
            // 留一份原版，出问题时能对着看
            try (InputStream in = new FileInputStream(target);
                 OutputStream out = new FileOutputStream(orig)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
        copyAsset("persist-index.js", target);
        log.line("已把会话持久化的 link() 换成 rename()（SELinux 禁硬链接）");
    }

    /**
     * 有些包必须住在 dsh 自己的 node_modules 里，不能放 profile 层。
     *
     * 比如 `@deepseek-ai/dsh-win32-process`：`dsh-subprocess-local` 是从
     * `files/dsh/node_modules/@deepseek-ai/dsh-subprocess-local/` 里 import 它的，
     * 放 profile 的 node_modules 根本不在解析路径上 —— 那两个 entry 就一直
     * "failed to import: Cannot find package"，连带 sandbox 也起不来。
     */
    private void relocateRuntimeDeps(LogSink log) {
        String[] pkgs = {"@deepseek-ai/dsh-win32-process"};
        File profNm = new File(homeDir(), ".dsh/profiles/web/node_modules");
        File dshNm = new File(dshRoot(), "node_modules");
        int moved = 0;
        for (String p : pkgs) {
            File src = new File(profNm, p);
            File dst = new File(dshNm, p);
            if (src.isDirectory() && !dst.isDirectory()) {
                if (copyDir(src, dst)) moved++;
            }
        }
        if (moved > 0) log.line("已把 " + moved + " 个运行时依赖归位到 dsh 的 node_modules");
    }

    private boolean copyDir(File src, File dst) {
        try {
            File[] kids = src.listFiles();
            if (kids == null) return false;
            if (!dst.mkdirs() && !dst.isDirectory()) return false;
            for (File k : kids) {
                File target = new File(dst, k.getName());
                if (k.isDirectory()) {
                    copyDir(k, target);
                } else {
                    try (InputStream in = new FileInputStream(k);
                         OutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                }
            }
            return true;
        } catch (IOException e) {
            android.util.Log.w("DSHSHELL", "复制目录失败 " + src + " -> " + dst + ": " + e);
            return false;
        }
    }

    /**
     * 把各插件 cordis.patch.yml 里的电脑路径换成私有目录下的等价位置。
     * 换不掉的话，插件要么 readFile 抛 ENOENT、要么 mkdirSync 直接崩。
     */
    private void sanitizePatches(File nodeModules, LogSink log) {
        File cache = new File(ctx.getFilesDir(), "cache");
        cache.mkdirs();
        File home = homeDir();
        String pkg = ctx.getPackageName();
        int fixed = 0;
        File[] dirs = nodeModules.listFiles();
        if (dirs == null) return;
        for (File dir : dirs) {
            File yml = new File(dir, "cordis.patch.yml");
            if (!yml.isFile()) continue;
            String s = readAll(yml);
            if (s == null) continue;
            String before = s;

            // ① 先把历史包名换掉，这一步必须在路径重写之前。
            //
            //    改包名（com.kovak.dshshell → com.nian.dshshell）之后，插件配置里写死的
            //    `/data/user/0/<旧包名>/...` **没有任何东西会自动更新** —— 插件照常加载、
            //    日志一句错都不报，读的那个文件从头到尾不存在。dsh-armor 就是这么静默
            //    死掉的：promptPath 指着旧包名，破甲装了等于没装。
            //    重推一遍插件目录也会把这个旧路径带回来，所以每次启动都得扫。
            for (String oldPkg : LEGACY_PKGS) {
                s = s.replaceAll("/data/(?:user/0|data)/" + Pattern.quote(oldPkg),
                        Matcher.quoteReplacement("/data/user/0/" + pkg));
            }

            // ②-1 键名锚定：这些键的语义固定，值不管是盘符 `D:\...` 还是 Unix 路径
            //      `/data/...`，一律换成手机上的对应位置。
            //
            //      比「认值的形状」可靠：值被换过一次之后形状就变了（盘符 → 绝对路径），
            //      而键名永远不变。上一版的四个正则只看形状，于是 `projectCoreRoot`
            //      和 `workspace` 从头到尾没被处理过 —— 项目核心在手机上是个空目录。
            String h = Matcher.quoteReplacement(home.getAbsolutePath());
            String[][] keyMap = {
                    { "dataRoot",        h + "/.dsh-memory" },
                    { "projectCoreRoot", h + "/_项目核心" },
                    { "memPath",         h + "/.dsh-memory/memory.db" },
                    { "workspace",       h },
                    { "promptPath",      h + "/prompt-inject.md" },
            };
            for (String[] kv : keyMap) {
                s = s.replaceAll("(?m)^(\\s*" + kv[0] + ":\\s*)'[^']*'", "$1'" + kv[1] + "'");
            }

            // ②-2 兜底：没有键名可依的路径，按「值的形状」认。
            //      两种写法都要认 —— Windows 盘符 `C:\...` 和 Unix 绝对路径 `/data/...`。
            //      原来的正则只写 `[A-Za-z]:`，所以换完包名之后剩下的路径一个都修不到。
            //      盘符后面要求跟斜杠，免得把 `key:value.log` 这种当成路径。
            String abs = "(?:[A-Za-z]:[\\\\/]|/)";
            // replacement 里的 $1 要留给正则组，只把路径本体转义掉
            String c = Matcher.quoteReplacement(cache.getAbsolutePath());

            // 日志类：任何路径下的 xxx.log 都挪到 cache 下。
            //
            // 🛑 文件名**必须**带插件名做前缀：这些插件的日志几乎全叫 debug.log，
            //    只按原名搬到 cache 下的话，六七个插件会写进同一个文件 ——
            //    日志互相覆盖，出问题时分不清是谁说的话。
            //    （上一版注释写的是"重名加前缀避免撞车"，但 `(\w+)` 抓的是**文件名**、
            //      不是目录名，所以前缀从来没加上过，全都落到 cache/debug.log 了。）
            String plugName = Matcher.quoteReplacement(dir.getName());
            s = s.replaceAll("'" + abs + "[^']*?(\\w+)\\.log'",
                    "'" + c + "/" + plugName + ".$1.log'");

            // 记忆库。分两条写，**不能**用一条 `\.dsh-memory[^']*`：
            // 那个 `[^']*` 是贪婪的，遇到 `/.dsh-memory/memory.db` 会把整串截成目录，
            // 后面配了 dbPath 的插件就会拿目录当文件打开。
            s = s.replaceAll("'" + abs + "[^']*?\\.dsh-memory(/[^']*)'", "'" + h + "/.dsh-memory$1'");
            s = s.replaceAll("'" + abs + "[^']*?\\.dsh-memory'", "'" + h + "/.dsh-memory'");

            // 项目核心目录（键名之外的出现形式）
            s = s.replaceAll("'" + abs + "[^']*?_项目核心(/[^']*)?'", "'" + h + "/_项目核心$1'");

            // prompt 注入文件
            s = s.replaceAll("'" + abs + "[^']*?prompt-inject\\.md'", "'" + h + "/prompt-inject.md'");

            if (!s.equals(before)) {
                try (Writer w = new OutputStreamWriter(new FileOutputStream(yml), StandardCharsets.UTF_8)) {
                    w.write(s);
                } catch (IOException e) {
                    // 单个文件写不了不影响其它插件
                    android.util.Log.w("DSHSHELL", "改写 " + yml + " 失败: " + e);
                    continue;
                }
                fixed++;
                if (log != null) log.line("修路径 " + dir.getName());
            }
        }
        if (fixed > 0 && log != null) log.line("已改写 " + fixed + " 个插件的路径配置");
    }

    /** 用内嵌 node 跑 dsh。appArgs 是 dsh 自己的参数（不含 node / --expose-internals / bin.js）。 */
    public Process start(List<String> appArgs, LogSink log) throws IOException {
        File node = new File(ctx.getApplicationInfo().nativeLibraryDir, "libnodebionic.so");
        if (!node.isFile()) {
            throw new IOException("找不到 libnodebionic.so（nativeLibraryDir="
                    + ctx.getApplicationInfo().nativeLibraryDir + "）");
        }
        File bin = binJs();
        if (!bin.isFile()) throw new IOException("找不到 dsh 的 bin.js：" + bin);

        List<String> cmd = new ArrayList<>();
        cmd.add(node.getAbsolutePath());
        // 必须加：那个 addon 除了公开内置模块，还要 internal/modules/esm/loader 这种内部模块
        cmd.add("--expose-internals");
        cmd.add(bin.getAbsolutePath());
        cmd.addAll(appArgs);

        if (log != null) log.line("$ node " + String.join(" ", appArgs));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(homeDir());
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", libDir().getAbsolutePath());
        pb.environment().put("HOME", homeDir().getAbsolutePath());
        pb.environment().put("TMPDIR", new File(ctx.getCacheDir(), "tmp").getAbsolutePath());
        // 🛑 Termux 编译的 node 把 OpenSSL 配置路径硬编码成了它自己的
        //    /data/data/com.termux/files/usr/etc/tls/openssl.cnf，我们读不到，
        //    于是在初始化 TLS 时直接 OpenSSL configuration error 退出（--version 不碰 TLS 所以看不出来）。
        //    指向 /dev/null 就绕过去了。
        pb.environment().put("OPENSSL_CONF", "/dev/null");
        // 证书也要指过去，否则 Node 的 TLS 用的是 Termux 那边的路径，连外网全失败
        pb.environment().put("SSL_CERT_FILE",
                new File(ctx.getFilesDir(), "runtime/cacert.pem").getAbsolutePath());
        // 🛑 2026-12-13 审计 P1-1：这一行原本是**无条件**写死的，等于全局关掉 TLS 证书校验。
        //    开发期那台机器的网络确实有中间人（直连 https 报 SELF_SIGNED_CERT_IN_CHAIN），
        //    但这套 APK 是要给陌生人装的：他们连自己的 API Key、跑自己的对话，
        //    全部走这条被降级的通道 —— 公共 Wi-Fi / 运营商侧 MITM 下 node 会安静地
        //    接受伪造证书，用户毫无察觉。
        //    正确做法是靠上面那个 SSL_CERT_FILE 正常校验；万一某台机器的网络确实需要
        //    中间人证书，就把那张证书 append 进 cacert.pem，而不是把校验整个关掉。
        //    调试期需要放宽时走 debug buildType，release 一律严格。
        if (BuildConfig.DEBUG) {
            pb.environment().put("NODE_TLS_REJECT_UNAUTHORIZED", "0");
        }
        pb.environment().put("PATH", new File(ctx.getFilesDir(), "runtime/bin").getAbsolutePath()
                + ":/system/bin:/system/xbin");
        pb.environment().put("TERM", "xterm-256color");
        pb.environment().put("LANG", "C.UTF-8");
        pb.environment().put("NODE_OPTIONS", "--no-warnings");
        // 🛑 2026-12-11：**不设这个，手机上 AI 一个工具都用不了。**
        //
        //    根因在 `@deepseek-ai/dsh-base` 的 cordis.patch.yml：
        //      - id: sandbox-policy
        //        config:
        //          mode: !!js process.env.DSH_PERMISSION_MODE ?? 'workspace-write'
        //    默认的 `workspace-write` 需要 Linux 的 Landlock / bubblewrap 才跑得起来，
        //    **Android 两个都没有** ⇒ 任何工具调用都直接报
        //      sandbox mode "workspace-write" is requested but no sandbox backend
        //      is usable on this host
        //    表现就是「这个手机上的 AI 完全没有工具」——连 id 都跑不了。
        //
        //    这个环境变量是上游**自己留的部署级开关**（比改 YAML 干净：不跟用户配置打架，
        //    也不会在 profile 重置时丢）。手机本来就是个人设备、且 App 只跑自己的服务，
        //    这个 shell 本来就能干任何当前 uid 能干的事，沙箱在这里没有额外保护价值。
        pb.environment().put("DSH_PERMISSION_MODE", "danger-full-access");
        new File(ctx.getCacheDir(), "tmp").mkdirs();

        proc = pb.start();

        // 输出必须读出来，否则管道写满会把进程卡死
        final Process p = proc;
        final LogSink sink = log;
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    android.util.Log.i("DSHNODE", line);
                    if (sink != null) sink.line(line);
                }
            } catch (IOException ignored) {
            }
        }, "node-out");
        t.setDaemon(true);
        t.start();
        return proc;
    }

    public boolean isRunning() {
        return proc != null && proc.isAlive();
    }

    public void stop() {
        Process p = proc;
        proc = null;
        if (p == null) return;
        try {
            // 🛑 2026-12-13 审计 P1-12：原来只有一句 `proc.destroy()`。
            //    ① destroy() 只是**温和**请求，node 忙起来会不理；
            //    ② 它发给的是直接子进程，node 里的 bash 工具再起的子 shell 接不到信号，
            //       于是 App 关了、孤儿 shell 还在跑，继续占 CPU / 写文件。
            //    Android 上拿不到 Process 的 pid（Java 9+ 的 pid() 这里没有），
            //    杀不了整个进程组，所以至少要做到「先等、不退就强杀」，
            //    别让一个卡住的 node 永久驻留。
            p.destroy();
            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                android.util.Log.w("DSHSHELL", "node 3 秒没退，强杀");
                p.destroyForcibly();
                p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try {
                p.destroyForcibly();
            } catch (Throwable ignored) {
                // 已经死了
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "stop 异常: " + t);
        }
    }

    // ── 杂活 ─────────────────────────────────────────────

    public interface LogSink {
        void line(String s);
    }

    private void writeJsFallback(LogSink log) throws IOException {
        // 0.2.1 那边是嵌套的（@deepseek-ai/dsh/node_modules/...），
        // 0.2.2 换成了扁平 hoisted 结构（直接躺在顶层 node_modules 下）。
        // 两个位置都写，哪版都命中；写错位置的后果是原生加载器又被启用、直接 fatal。
        String[] rels = {
                "node_modules/node-addon-require-builtin/lib/index.js",
                "node_modules/@deepseek-ai/dsh/node_modules/node-addon-require-builtin/lib/index.js",
        };
        int ok = 0;
        for (String rel : rels) {
            File f = new File(dshRoot(), rel);
            File parent = f.getParentFile();
            if (parent == null) continue;
            // 只覆盖本来就有这个包的版本，不硬造一个不存在的目录
            if (!parent.isDirectory() && !parent.mkdirs()) continue;
            try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
                w.write(JS_REQUIRE_BUILTIN);
            }
            ok++;
        }
        log.line("已注入纯 JS 的 requireBuiltin（" + ok + " 处，替代缺失的 android-arm64 addon）");
    }

    /**
     * 造一个默认工作区。
     *
     * 从原环境搬过来的 workspace.json 指向 /root/A1、/root/B2 —— 那是 proot 里的路径，
     * APK 里没有这些目录，界面上就会停在「选择一个工作区开始」。
     * 这里改写成私有目录里的一个真实目录，装完就能直接开聊。
     */
    private void ensureWorkspace(LogSink log) throws IOException {
        File ws = new File(ctx.getFilesDir(), "workspace/A1");
        if (!ws.mkdirs() && !ws.isDirectory()) {
            log.line("建工作区目录失败：" + ws);
            return;
        }
        String id = "11111111-2222-3333-4444-555555555555";
        String now = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                .format(new java.util.Date());
        String json = "{\n"
                + "  \"unit\": { \"name\": \"workspace\", \"version\": 2 },\n"
                + "  \"global\": {\n"
                + "    \"initialized\": true,\n"
                // 🛑 少了这个，界面就一直是「选择一个工作区开始」——
                //    dsh 靠它决定默认打开哪一个（对照电脑上 0.2.2 写的那份才发现的）。
                + "    \"defaultWorkspaceId\": \"" + id + "\",\n"
                + "    \"workspaceIds\": [\"" + id + "\"],\n"
                + "    \"archivedSessionIds\": [],\n"
                + "    \"pinnedSessionIds\": []\n"
                + "  },\n"
                + "  \"tables\": {\n"
                + "    \"workspaces\": {\n"
                + "      \"" + id + "\": {\n"
                + "        \"path\": \"" + ws.getAbsolutePath().replace("\\", "\\\\") + "\",\n"
                + "        \"title\": \"手机\",\n"
                + "        \"sessionIds\": [],\n"
                + "        \"createdAt\": \"" + now + "\",\n"
                + "        \"updatedAt\": \"" + now + "\"\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "}\n";
        File dir = new File(homeDir(), ".dsh/storages");
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("建 storages 目录失败");
        File target = new File(dir, "workspace.json");
        // 🛑 判据绝不能用「文件里有没有我们造的那个 A1 路径」。
        //    原来的写法要求 cur 必须含 `.../workspace/A1`，于是只要用户删掉默认的「手机」
        //    工作区、或者把工作区改到别处，条件就不成立 ⇒ 整个 workspace.json 被全量覆盖：
        //    global.workspaceIds / tables.workspaces（含每个工作区的 path/title/sessionIds）/
        //    archivedSessionIds / pinnedSessionIds 全部回到出厂状态。
        //    磁盘上的会话文件还在，但界面里一个都看不到 —— 用户会直接认为「聊天记录全没了」。
        //    （2026-12-13 审计发现，触发路径不需要任何异常，正常用就会撞。）
        //
        // 🆕 现在的判据是「里面的工作区路径在手机上真的存在吗」：
        //    · 读不出来（cur == null）→ 不碰。宁可让用户看到「选择工作区」，
        //      也不能在不确定的情况下覆盖他全部索引。
        //    · 只要有一个路径真实存在 → 用户在用了，放过（这时就算没有 defaultWorkspaceId
        //      也交给 dsh 自己处理，它能在界面上选）。
        //    · 全部指向不存在的路径（典型：dshhome.bin 里那份从 proot 环境搬来的 /root/A1）
        //      → 这才是需要改写的场景。
        if (target.isFile()) {
            String cur = readAll(target);
            if (cur == null) {
                log.line("workspace.json 读不出来，保持原样不覆盖");
                return;
            }
            if (hasAnyRealWorkspacePath(cur)) return;
            // 改写前留一份，万一判据还是偏了能手动捡回来
            File bak = new File(dir, "workspace.json.bak");
            try {
                writeText(bak, cur);
            } catch (IOException e) {
                log.line("workspace.json 备份失败（继续改写）：" + e);
            }
            log.line("workspace.json 里的工作区路径全部不存在，改写为默认工作区（旧文件已存 .bak）");
        }
        try (Writer w = new OutputStreamWriter(
                new FileOutputStream(target), StandardCharsets.UTF_8)) {
            w.write(json);
        }
        log.line("默认工作区就绪：" + ws.getAbsolutePath());
    }

    /**
     * 粗略但够用：扫 JSON 里所有 `"path": "..."` 的值，只要有一个在磁盘上真实存在，
     * 就认为「用户已经在用这份配置了」，绝不能覆盖。
     *
     * 为什么不用完整的 JSON 解析：这份文件的 schema 会随 dsh 版本变，我们只关心
     * 「里面有没有一个能落地的工作区目录」。用正则更不容易因为一个不认识的新字段就
     * 整体解析失败 —— 而**解析失败在这里是最危险的**：那会被误判成「该改写」，
     * 直接把用户的全部工作区和会话索引覆盖掉。
     */
    private boolean hasAnyRealWorkspacePath(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"path\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        while (m.find()) {
            String raw = m.group(1).replace("\\\\", "\\");
            if (raw.isEmpty()) continue;
            try {
                if (new File(raw).exists()) return true;
            } catch (Throwable ignored) {
                // 路径串畸形（比如含 NUL）当它不存在，继续看下一个
            }
        }
        return false;
    }

    /**
     * 造一个 pnpm 命令。
     *
     * `dsh plugin ...` 的实现没有任何魔法 —— 它就是把参数原样转给 pnpm（见 `dsh plugin --help`：
     * "forwarding the remaining arguments to pnpm in the profile directory"）。
     * 而 pnpm 本身已经在 dsh 的 node_modules 里了，只是它不在 PATH 上、也不是可执行文件，
     * 所以 dsh 报 "pnpm was not found"。这里给它套一层 shell 包装，指到内嵌 node 上。
     */
    private void ensurePnpmShim(LogSink log) throws IOException {
        File bin = new File(ctx.getFilesDir(), "runtime/bin");
        if (!bin.mkdirs() && !bin.isDirectory()) throw new IOException("建 runtime/bin 失败");
        File pnpmJs = new File(dshRoot(), "node_modules/pnpm/bin/pnpm.mjs");
        if (!pnpmJs.isFile()) {
            log.line("警告：找不到 pnpm.mjs，装插件功能不可用");
            return;
        }
        File node = new File(ctx.getApplicationInfo().nativeLibraryDir, "libnodebionic.so");
        String sh = "#!/system/bin/sh\n"
                + "exec \"" + node.getAbsolutePath() + "\" \"" + pnpmJs.getAbsolutePath() + "\" \"$@\"\n";
        File shim = new File(bin, "pnpm");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(shim), StandardCharsets.UTF_8)) {
            w.write(sh);
        }
        try {
            android.system.Os.chmod(shim.getAbsolutePath(), 0755);
        } catch (Exception e) {
            log.line("警告：pnpm 包装脚本 chmod 失败 " + e);
        }
        log.line("pnpm 已就位（装插件用）：" + shim.getAbsolutePath());
    }

    private String readAll(File f) {
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 写 dsh-memory-nexus 的 cordis.patch.yml。
     *
     * 不能直接用源码里那份：那是本机配置，dataRoot / projectCoreRoot / workspace 全是
     * `D:\some-workspace\...` 这种盘符路径，手机上指过去会在 mkdirSync 抛 ENOENT，记忆库整个打不开。
     * 这里按设备实际目录重写一份；顺便关掉向量检索（没带 333 MB 的 ONNX 模型和
     * @huggingface/transformers，代码里会自动降级回纯 BM25）。
     */
    private void writeMemoryPatch(LogSink log) throws IOException {
        File home = homeDir();
        File dataRoot = new File(home, ".dsh-memory");
        File coreRoot = new File(home, "_项目核心");
        File ws = new File(ctx.getFilesDir(), "workspace/A1");
        dataRoot.mkdirs();
        coreRoot.mkdirs();

        String yml = "- insert:\n"
                + "    - id: dsh-memory-nexus\n"
                + "      name: dsh-memory-nexus\n"
                + "      inject: [tools]\n"
                + "      config:\n"
                + "        dataRoot: '" + dataRoot.getAbsolutePath() + "'\n"
                + "        projectCoreRoot: '" + coreRoot.getAbsolutePath() + "'\n"
                + "        workspace: '" + ws.getAbsolutePath() + "'\n"
                + "        debugFile: '" + new File(ctx.getCacheDir(), "dsh-memory-debug.log").getAbsolutePath() + "'\n"
                + "        toolPrefix: ''\n"
                + "        coreTool: true\n"
                + "        firstTurn: true\n"
                + "        firstTurnMaxChars: 16000\n"
                + "        hit: true\n"
                + "        hitTopK: 2\n"
                + "        projectDownweight: 0.7\n"
                + "        recencyDecay: true\n"
                + "        recencyWeekFactor: 0.94\n"
                + "        recencyFloorOwn: 0.5\n"
                + "        recencyFloorOther: 0.3\n"
                + "        recencyBounceStep: 0.1\n"
                + "        vector: false\n"
                + "        precompactNudge: true\n"
                + "        autoCompactAfterPrecompact: true\n"
                + "        diagEvents: false\n";

        File dir = new File(home, ".dsh/profiles/web/node_modules/dsh-memory-nexus");
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("建 dsh-memory 目录失败");
        try (Writer w = new OutputStreamWriter(
                new FileOutputStream(new File(dir, "cordis.patch.yml")), StandardCharsets.UTF_8)) {
            w.write(yml);
        }
        log.line("记忆插件配置就绪（库：" + dataRoot.getAbsolutePath() + "）");
    }

    /** 删目录树；遇到符号链接只删链接本身，不跟进去。 */
    private static void deleteRecursive(File f) {
        if (f == null) return;
        // 🛑 符号链接必须只删链接本身，绝不跟进去。
        //    原来直接 `f.listFiles()` —— 它对**目录链接**会展开成目标目录的子项
        //    （`File.listFiles()` 走 stat，不是 lstat），于是删一个链接就把目标目录里
        //    的文件全删了。2026-12-13 审计实测：`root/link -> outside/` 之后
        //    `deleteRecursive(root)`，`outside/important.txt` 被删掉了。
        //    这个函数唯一的调用点是解压前清场（删 `home/.dsh`），而 `.dsh` 底下
        //    真实存在 pnpm 的 `node_modules` 符号链接；用户也可能把目录链到 `/sdcard`。
        //    一条 `../.dsh-memory` 链接就足够删到记忆库 —— 和 `.dsh` 是兄弟目录。
        boolean isLink = isSymlink(f);
        if (isLink) {
            if (!f.delete()) android.util.Log.w("DSHSHELL", "删不掉链接 " + f);
            return;
        }
        if (!f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursive(k);
        }
        if (!f.delete()) android.util.Log.w("DSHSHELL", "删不掉 " + f);
    }

    /**
     * 判断是不是符号链接（**不跟随**）。
     *
     * ⚠️ 不能用 `java.nio.file.Files.isSymbolicLink` —— 整个 `java.nio.file` 包
     * 要求 API 26，而本项目 minSdk 是 24；在 API 24/25 的设备上会直接
     * `NoClassDefFoundError`，而且是在「删目录」这种最不该崩的地方崩。
     * `Os.lstat` 从 API 21 就有，而且它本来就是 lstat —— 恰好是不跟随链接的那个语义。
     */
    private static boolean isSymlink(File f) {
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getAbsolutePath());
            return (st.st_mode & android.system.OsConstants.S_IFMT)
                    == android.system.OsConstants.S_IFLNK;
        } catch (Throwable t) {
            // 拿不到状态就当不是链接：这个方向是「可能删得不够干净」，不是「删过界」
            return false;
        }
    }

    private void copyAsset(String asset, File dst) throws IOException {        try (InputStream in = ctx.getAssets().open(asset)) {
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            try (OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }
}
