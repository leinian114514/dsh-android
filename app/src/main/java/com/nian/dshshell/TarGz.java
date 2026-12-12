package com.nian.dshshell;

import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

/**
 * 最小 tar.gz 解压器。
 *
 * 为什么自己写：Android 没有内置 tar 解析，而引 commons-compress 会平白多几 MB。
 * 这里只实现我们用得到的那几种条目：普通文件 / 目录 / 符号链接 / 硬链接，
 * 外加 GNU 长文件名（'L'）和 pax 头（'x'）的跳过 —— rootfs 里就这些。
 *
 * 符号链接必须支持：rootfs 里 /lib -> usr/lib、/usr/lib/ld-linux-aarch64.so.1 ->
 * aarch64-linux-gnu/ld-linux-aarch64.so.1 都是链接，少一条 node 就起不来。
 */
public final class TarGz {

    private TarGz() {
    }

    public static int extract(File tarGz, File dest) throws IOException {
        try (InputStream in = new GZIPInputStream(
                new BufferedInputStream(new FileInputStream(tarGz), 1 << 16))) {
            return extract(in, dest);
        }
    }

    public static int extract(InputStream rawIn, File dest) throws IOException {
        if (!dest.exists() && !dest.mkdirs()) {
            throw new IOException("建目录失败: " + dest);
        }
        // 🛑 越界校验的基准路径（见下面 `target` 处）。算一次就够 ——
        //    别在 45946 次循环里反复 getCanonicalPath。
        final String basePath = dest.getCanonicalPath();
        int count = 0;
        byte[] hdr = new byte[512];
        String pendingLongName = null;

        while (true) {
            int got = readFully(rawIn, hdr, 512);
            if (got == 0) break;
            if (got < 512) throw new IOException("tar 头不完整（" + got + " 字节）");

            boolean allZero = true;
            for (byte b : hdr) {
                if (b != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) break;   // 结束块

            long stored = parseOctal(hdr, 148, 8);
            long calc = 0;
            for (int i = 0; i < 512; i++) {
                calc += (i >= 148 && i < 156) ? 0x20 : (hdr[i] & 0xff);
            }
            if (stored != calc) throw new IOException("tar 校验和不符");

            String name = pendingLongName != null ? pendingLongName : readString(hdr, 0, 100);
            pendingLongName = null;
            long size = parseOctal(hdr, 124, 12);
            int type = hdr[156] & 0xff;
            String linkName = readString(hdr, 157, 100);
            // 权限位必须照抄：tar 里 node 是 0755，丢了 x 位 proot 会直接报
            // "'/opt/node/bin/node' is not executable" 然后退出。
            int mode = (int) (parseOctal(hdr, 100, 8) & 0777);

            if (type == 'L') {
                byte[] nb = new byte[(int) size];
                readFully(rawIn, nb, (int) size);
                pendingLongName = new String(nb, StandardCharsets.UTF_8).trim();
                skipPadding(rawIn, size);
                continue;
            }
            if (type == 'x' || type == 'g') {   // pax 扩展头，跳过
                skipExact(rawIn, size);
                continue;
            }

            if (name.startsWith("./")) name = name.substring(2);
            if (name.isEmpty() || ".".equals(name)) {
                skipExact(rawIn, size);
                continue;
            }
            // 🛑 2026-12-13 审计 P1-2：条目名可以带 `../` 或绝对路径，而 Java 的 File
            //    **不规范化**，写的时候由内核解析 `..` —— 实测 `new File(dest, "../escaped.txt")`
            //    真的能写到 dest 外面。
            //    正常发行包里没有这种条目（tar 都是我们自己打的），但 README 明确教用户
            //    「自己打包三个资源」，别人从别的渠道拿 rootfs 塞进来就会中招 ——
            //    能覆盖 /sdcard 上任意可写文件。
            File target = new File(dest, name);
            try {
                String canon = target.getCanonicalPath();
                if (!canon.equals(basePath) && !canon.startsWith(basePath + File.separator)) {
                    android.util.Log.w("DSHSHELL", "跳过越界条目: " + name);
                    skipExact(rawIn, size);
                    continue;
                }
            } catch (IOException e) {
                android.util.Log.w("DSHSHELL", "条目路径无法规范化，跳过: " + name);
                skipExact(rawIn, size);
                continue;
            }

            switch (type) {
                case '5':                       // 目录
                    target.mkdirs();
                    chmod(target, mode != 0 ? mode : 0755);
                    break;
                case '2': {                     // 符号链接
                    // 🛑 链接目标也要拦：绝对路径或指到外面的相对路径，等于给后续条目
                    //    留了一条「顺着链接写出去」的路 —— 条目名本身合规也没用。
                    if (!linkInsideDest(dest, target, linkName, basePath)) {
                        android.util.Log.w("DSHSHELL", "跳过越界符号链接: " + name + " -> " + linkName);
                        break;
                    }
                    target.getParentFile().mkdirs();
                    try {
                        Os.symlink(linkName, target.getAbsolutePath());
                    } catch (ErrnoException e) {
                        // 已存在就当成功；其余记录下来但不中断整体解压
                        android.util.Log.w("DSHSHELL", "symlink " + name + " -> " + linkName + ": " + e);
                    }
                    count++;
                    break;
                }
                case '1': {                     // 硬链接：退化成复制
                    // 硬链接的 linkName 是**相对 tar 根**的路径，同样要拦
                    File src = new File(dest, linkName);
                    String srcCanon;
                    try {
                        srcCanon = src.getCanonicalPath();
                    } catch (IOException e) {
                        android.util.Log.w("DSHSHELL", "硬链接源无法规范化，跳过: " + name + " -> " + linkName);
                        break;
                    }
                    if (!srcCanon.equals(basePath) && !srcCanon.startsWith(basePath + File.separator)) {
                        android.util.Log.w("DSHSHELL", "跳过越界硬链接: " + name + " -> " + linkName);
                        break;
                    }
                    target.getParentFile().mkdirs();
                    if (src.isFile()) copyFile(src, target);
                    count++;
                    break;
                }
                case '0':
                case 0:
                default: {                      // 普通文件
                    target.getParentFile().mkdirs();
                    try (OutputStream out = new BufferedOutputStream(
                            new FileOutputStream(target), 1 << 16)) {
                        copyExactly(rawIn, out, size);
                    }
                    if (mode != 0) chmod(target, mode);
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    /**
     * 符号链接的目标会不会指到 dest 外面。
     *
     * 绝对路径直接判越界（tar 里的绝对 symlink 一定有问题）。
     * 相对路径以**链接所在目录**为基准解析，再规范化后比较 —— 不能只看字符串里有没有
     * `..`，`a/../../b` 这种也能逃出去。
     *
     * 拿不准（规范化失败）一律当越界：这个方向错了只是「少建一个链接」，
     * 另一个方向错了是「把文件写到 /sdcard 任意位置」。
     */
    private static boolean linkInsideDest(File dest, File target, String linkName, String basePath) {
        if (linkName == null || linkName.isEmpty()) return false;
        File raw = new File(linkName);
        if (raw.isAbsolute()) return false;
        File parent = target.getParentFile();
        File resolved = parent == null ? new File(dest, linkName) : new File(parent, linkName);
        try {
            String canon = resolved.getCanonicalPath();
            return canon.equals(basePath) || canon.startsWith(basePath + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    // ── 小工具 ────────────────────────────────────────────────

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return off;
    }

    private static void copyExactly(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = size;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new IOException("文件体提前结束");
            out.write(buf, 0, n);
            left -= n;
        }
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) skipExact(in, pad);
    }

    private static void skipExact(InputStream in, long n) throws IOException {
        byte[] buf = new byte[8192];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) throw new IOException("跳过数据时提前结束");
            left -= r;
        }
    }

    private static long parseOctal(byte[] b, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            int c = b[i] & 0xff;
            if (c == 0 || c == ' ') continue;
            if (c < '0' || c > '7') continue;
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    private static String readString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src));
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst))) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /** 尽力而为：设不上权限也不要中断整个解压，但要吱一声。 */
    private static void chmod(File f, int mode) {
        try {
            Os.chmod(f.getAbsolutePath(), mode);
        } catch (ErrnoException e) {
            android.util.Log.w("DSHSHELL", "chmod " + f + " -> 0" + Integer.toOctalString(mode) + ": " + e);
        }
    }
}
