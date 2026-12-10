package com.nian.dshshell;

import android.content.Context;
import android.os.Build;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 外接存储卷扫描。
 *
 * ## 为什么需要这个
 * 手机插上 U 盘 / 移动硬盘 / 读卡器时，系统把它挂在 `/storage/<卷 UUID>`
 * （比如 `/storage/1A2B-3C4D`）。但 DSH 里的 AI **没有"设备插入"这个感觉** ——
 * 它看不见内核的 uevent，只知道有人让它读文件。所以这里扫一遍，
 * 把清单写到 `home/usb-volumes.json`，AI 一 `cat` 就知道现在插了什么、挂在哪。
 *
 * ## 权限分工（很关键，别搞混）
 * · **写清单**的是 app 身份（uid 是 app 自己的）
 * · **读文件**的是 shell 身份（Shizuku 的 rish，见 DshRuntime.BASH_SHIM）
 * shell 在 `sdcard_rw` / `media_rw` 组里，权限比 app 高。
 * 所以清单里的 `appReadable` 字段只是**排查用**的参考值：
 * app 读不了不代表 shell 读不了（反之 shell 读不了就真读不了）。
 *
 * ## 兼容性
 * · `getStorageVolumes()` / `isRemovable()` / `getState()` 都是 API 24 起
 * · `getDirectory()` 是 API 30 起；30 以下只能反射 `getPath()`
 * 本项目 minSdk 24，两条路都得走。
 */
public final class UsbVolumes {

    private static final String TAG = "DSHSHELL";

    /** 清单写到这里，相对 app 的 files 目录。 */
    public static final String FILE_NAME = "usb-volumes.json";

    private UsbVolumes() {}

    /**
     * 扫一遍所有存储卷，返回 JSON 文本。扫不出来也返回合法 JSON（空数组），
     * 绝不返回 null —— 调用方直接写文件就行。
     */
    public static String scanJson(Context ctx) {
        JSONArray arr = new JSONArray();
        try {
            StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
            if (sm == null) return wrap(arr, "拿不到 StorageManager");
            List<StorageVolume> vols = sm.getStorageVolumes();
            for (StorageVolume v : vols) {
                JSONObject o = new JSONObject();
                String path = pathOf(v);
                o.put("label", descOf(ctx, v));
                o.put("path", path == null ? "" : path);
                o.put("state", strOf(v.getState()));
                o.put("removable", v.isRemovable());
                o.put("emulated", v.isEmulated());
                // app 身份能不能真列出内容。只是参考值，真读的人是 shell。
                //
                // 🛑 只对**外接**卷做这件事。内部存储（emulated）的根目录可能有几千项，
                //    而这个函数挂在启动路径上（ensurePatches），list() 一次就是几秒的冷启动。
                //    内部存储能不能读从来不是问题，没必要为了报个条目数去付这个代价。
                boolean readable = false;
                int count = 0;
                if (path != null && isMounted(v) && !v.isEmulated()) {
                    File f = new File(path);
                    try {
                        String[] kids = f.list();
                        if (kids != null) {
                            readable = true;
                            count = kids.length;
                        }
                    } catch (Throwable t) {
                        // 权限不足之类，保持 readable=false
                    }
                }
                o.put("appReadable", readable);
                o.put("entries", count);
                arr.put(o);
            }
        } catch (Throwable t) {
            Log.w(TAG, "扫描存储卷失败: " + t);
            return wrap(arr, String.valueOf(t));
        }
        return wrap(arr, null);
    }

    private static String wrap(JSONArray arr, String err) {
        try {
            JSONObject root = new JSONObject();
            root.put("volumes", arr);
            root.put("count", arr.length());
            if (err != null) root.put("error", err);
            // 说明怎么用，省得 AI 拿到清单不知道怎么下手
            root.put("note",
                    "removable=true 且 state=mounted 的就是插着的外接设备。"
                    + "path 就是它的挂载点，shell 身份（rish）直接 ls/cat/cp 即可。"
                    + "appReadable=false 不代表读不了 —— 读文件的是 shell 不是 app。"
                    + "emulated=true 的是手机内部存储，不统计 entries（那是 0，不是读不了）。");
            return root.toString(2);
        } catch (Throwable t) {
            return "{\"volumes\":[],\"count\":0,\"error\":\"序列化失败\"}";
        }
    }

    private static boolean isMounted(StorageVolume v) {
        return "mounted".equals(strOf(v.getState()));
    }

    private static String strOf(String s) {
        return s == null ? "" : s;
    }

    private static String descOf(Context ctx, StorageVolume v) {
        try {
            CharSequence d = v.getDescription(ctx);
            return d == null ? "" : d.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 拿卷的挂载路径。
     *
     * API 30+ 用公开的 getDirectory()；24~29 没有这个方法，
     * 只能反射那个一直存在的 hidden `getPath()`。
     * 反射失败就返回 null，清单里 path 是空串 —— 上层不用崩溃。
     */
    private static String pathOf(StorageVolume v) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                File d = v.getDirectory();
                if (d != null) return d.getAbsolutePath();
            } catch (Throwable t) {
                Log.w(TAG, "getDirectory 失败: " + t);
            }
        }
        try {
            Method m = StorageVolume.class.getMethod("getPath");
            m.setAccessible(true);
            Object r = m.invoke(v);
            if (r instanceof String) return (String) r;
        } catch (Throwable t) {
            Log.w(TAG, "反射 getPath 失败: " + t);
        }
        return null;
    }
}
