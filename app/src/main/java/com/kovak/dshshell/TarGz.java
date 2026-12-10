package com.kovak.dshshell;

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
            File target = new File(dest, name);

            switch (type) {
                case '5':                       // 目录
                    target.mkdirs();
                    chmod(target, mode != 0 ? mode : 0755);
                    break;
                case '2':                       // 符号链接
                    target.getParentFile().mkdirs();
                    try {
                        Os.symlink(linkName, target.getAbsolutePath());
                    } catch (ErrnoException e) {
                        // 已存在就当成功；其余记录下来但不中断整体解压
                        android.util.Log.w("DSHSHELL", "symlink " + name + " -> " + linkName + ": " + e);
                    }
                    count++;
                    break;
                case '1': {                     // 硬链接：退化成复制
                    target.getParentFile().mkdirs();
                    File src = new File(dest, linkName);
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
