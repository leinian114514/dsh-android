package com.nian.dshshell;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * 相册桥（SAF 版）。
 *
 * ## 为什么是 SAF
 * Android 16 上实测，targetSdk 28 的 app **三条路全堵死**：
 * · `fs.readFile('/sdcard/DCIM/...')` → `EACCES`
 * · `READ_EXTERNAL_STORAGE` → Manifest 里有 `maxSdkVersion=32`，API 36 上整条被忽略
 * · `READ_MEDIA_IMAGES` + MediaStore → 权限 granted=true，查询仍返回 **0 行**
 *   （`external` 和 `external_primary` 两个 collection 都试了；shell 身份查同一张表有数据）
 * · `requestLegacyExternalStorage="true"` → 加了也不管用
 *
 * SAF（`ACTION_OPEN_DOCUMENT_TREE`）是唯一**不按 targetSdk 区别对待**的存储通道：
 * 用户选一次目录、`takePersistableUriPermission` 之后，app 就能按 `content://` 树
 * 遍历那个目录。代价是需要人点一次。
 *
 * ## 产出
 * · `files/home/photos/<id>_<原文件名>` —— 图片本体（AI 的 read_image 要文件路径）
 * · `files/home/photos.json` —— 清单，AI 一 `cat` 就知道有哪些图、路径是什么
 *
 * 只搬最近 {@link #MAX_COUNT} 张、且 {@link #MAX_AGE_MS} 内的，避免第一次就吃掉几个 G。
 */
public final class PhotoBridge {

    private static final String TAG = "DSHSHELL";

    /** 清单文件名。 */
    public static final String LIST_NAME = "photos.json";
    /** 放图的目录名（相对 home）。 */
    public static final String DIR_NAME = "photos";
    /** SharedPreferences 里存树 URI 的键。 */
    public static final String PREF_TREE = "photo_tree";
    public static final String PREF_NAME = "shell";

    private static final int MAX_COUNT = 12;
    private static final long MAX_AGE_MS = 30L * 24 * 3600 * 1000;
    private static final long MAX_BYTES = 40L * 1024 * 1024;

    private PhotoBridge() {}

    /** 取用户之前授权的树 URI；没有就返回 null。 */
    public static Uri savedTree(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String s = sp.getString(PREF_TREE, null);
        if (s == null) return null;
        try {
            return Uri.parse(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按已授权的树同步最近的照片。
     *
     * **递归最多 3 层**：用户选的多半是 `DCIM`，而照片躺在 `DCIM/Camera/` 里 ——
     * 只看根目录第一层的话，一张图都捞不到（实测：选 DCIM 复制 0 张）。
     *
     * @return 本次新复制的张数
     */
    // 🛑 2026-12-13 审计 P1-7：`sync` 有**两个**并发入口 —— DshRuntime 的启动线程
    //    和 MainActivity.onActivityResult 线程（用户选完相册目录那一下）。
    //    而「要不要写」的判据是 `!dst.isFile() || dst.length() == 0`，
    //    两个线程同时看到「不存在」就会同时往同一个文件里写，得到半截图片；
    //    `writeList` 也会被两边各覆盖一遍。
    //    加 synchronized（static 方法 = 类锁）就够：这两个入口都在同一进程里。
    public static synchronized int sync(Context ctx, File homeDir) {
        Uri tree = savedTree(ctx);
        if (tree == null) return 0;
        File dir = new File(homeDir, DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) return 0;

        JSONArray out = new JSONArray();
        int[] budget = { MAX_COUNT };
        long cutoff = System.currentTimeMillis() - MAX_AGE_MS;
        int copied;
        try {
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            copied = collect(ctx.getContentResolver(), tree, rootId, dir, 0, cutoff, out, budget);
        } catch (Throwable t) {
            // 🛑 2026-12-13 审计 P1-8：这里原来只把 copied 置 0，然后照样往下 writeList ——
            //    于是「遍历失败」会把 photos.json 覆盖成 {"photos":[],"count":0}。
            //    之前已经复制到 files/home/photos/ 的图片还在，但清单没了，
            //    DSH 里的 AI 就再也找不到它们（用户会觉得「明明拍给我看过，怎么说没图」）。
            //    触发场景一点都不极端：用户撤销目录授权 / 目录被删 /
            //    SAF provider 暂时不可用 / 外部存储正在卸载。
            //    正确做法：遍历失败就**什么都不写**，保住上一份清单。
            Log.w(TAG, "SAF 同步失败，保留上一份清单不覆盖: " + t);
            return 0;
        }
        writeList(homeDir, out, copied, tree.toString());
        Log.i(TAG, "SAF 同步完成：复制 " + copied + " 张，清单 " + out.length() + " 条");
        return copied;
    }

    private static final String[] COLS = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
    };

    /** 递归遍历。budget[0] 是还能再收几张，收到 0 就停。 */
    private static int collect(ContentResolver cr, Uri tree, String docId, File dir,
                               int depth, long cutoff, JSONArray out, int[] budget) {
        if (depth > 3 || budget[0] <= 0) return 0;
        int copied = 0;
        java.util.List<String> subDirs = new java.util.ArrayList<>();
        Cursor c = null;
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            c = cr.query(children, COLS, null, null, null);
            if (c == null) return 0;

            while (c.moveToNext() && budget[0] > 0) {
                String cid = c.getString(0);
                String name = c.isNull(1) ? "" : c.getString(1);
                String mime = c.isNull(2) ? "" : c.getString(2);
                long modified = c.isNull(3) ? 0 : c.getLong(3);
                long size = c.isNull(4) ? 0 : c.getLong(4);

                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    subDirs.add(cid);
                    continue;
                }
                if (!mime.startsWith("image/")) continue;
                if (modified > 0 && modified < cutoff) continue;
                if (size > MAX_BYTES) continue;

                File dst = new File(dir, safeName(cid));
                boolean fresh = false;
                if (!dst.isFile() || dst.length() == 0) {
                    Uri file = DocumentsContract.buildDocumentUriUsingTree(tree, cid);
                    if (!copyOne(cr, file, dst)) continue;
                    fresh = true;
                    copied++;
                }
                budget[0]--;

                JSONObject o = new JSONObject();
                o.put("path", dst.getAbsolutePath());
                o.put("name", name);
                o.put("mime", mime);
                o.put("bytes", dst.length());
                o.put("modifiedAt", modified);
                o.put("fresh", fresh);
                out.put(o);
            }
        } catch (Throwable t) {
            Log.w(TAG, "遍历失败 depth=" + depth + ": " + t);
        } finally {
            if (c != null) c.close();
        }

        // 子目录放在这一层处理完之后再递归，避免游标没关就嵌套查询
        for (String sub : subDirs) {
            if (budget[0] <= 0) break;
            copied += collect(cr, tree, sub, dir, depth + 1, cutoff, out, budget);
        }
        return copied;
    }

    private static boolean copyOne(ContentResolver cr, Uri uri, File dst) {
        InputStream in = null;
        OutputStream os = null;
        try {
            in = cr.openInputStream(uri);
            if (in == null) return false;
            os = new FileOutputStream(dst);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "复制失败 " + uri + ": " + t);
            dst.delete();
            return false;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (os != null) os.close(); } catch (Throwable ignored) {}
        }
    }

    private static void writeList(File homeDir, JSONArray arr, int copied, String tree) {
        try {
            JSONObject root = new JSONObject();
            root.put("photos", arr);
            root.put("count", arr.length());
            root.put("copiedThisRun", copied);
            root.put("tree", tree);
            root.put("note",
                    "把相册照片复制到 app 私有目录后的清单。AI 的 read_image 要文件路径，"
                    + "所以每张图的 path 字段直接喂给它就行。"
                    + "只搬最近 30 天、最多 12 张（Android 16 上 targetSdk 28 拿不到 MediaStore，"
                    + "只能靠 SAF 授权一个目录）。要更多就让主人手动发图。");
            File out = new File(homeDir, LIST_NAME);
            // 🛑 2026-12-13 审计 P1-8：改成「先写 tmp 再原子 rename」。
            //    直接往 photos.json 上覆盖写，中途失败（进程被杀 / 磁盘满）会留下半截 JSON，
            //    AI 一 `cat` 就是解析错误 —— 等于清单丢了。
            //    这也顺带解决并发写：两个线程各写各的 tmp，最后 rename 是原子操作。
            File tmp = new File(homeDir, LIST_NAME + ".tmp");
            try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                w.write(root.toString(2));
            }
            if (!tmp.renameTo(out)) {
                // 某些文件系统 rename 到已存在的文件会失败，退化成先删再 rename
                out.delete();
                if (!tmp.renameTo(out)) {
                    Log.w(TAG, "photos.json 原子替换失败，清单可能没更新");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "写 photos.json 失败: " + t);
        }
    }

    /**
     * SAF 的 docId 形如 `primary:DCIM/Camera/IMG1234.jpg`。
     * 要的是**最后一段**（文件名），否则拼出来的文件名会变成
     * `DCIM_Camera_IMG1234.jpg_IMG1234.jpg` 这种带整条路径的怪物。
     */
    private static String safeName(String docId) {
        String s = docId == null ? "0" : docId;
        int i = s.lastIndexOf(':');
        if (i >= 0 && i < s.length() - 1) s = s.substring(i + 1);
        int j = s.lastIndexOf('/');
        if (j >= 0 && j < s.length() - 1) s = s.substring(j + 1);
        return sanitize(s);
    }

    private static String sanitize(String name) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (s.isEmpty()) s = "photo.jpg";
        return s.length() > 80 ? s.substring(s.length() - 80) : s;
    }
}
