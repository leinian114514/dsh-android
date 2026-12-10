package com.kovak.dshshell;

import android.content.pm.PackageManager;
import android.util.Log;

import rikka.shizuku.Shizuku;

/**
 * Shizuku 的**权限侧**：探测服务、检查授权、发起申请。
 *
 * ## 执行不走这里
 * Shizuku 从 13.1.1 起移除了 `Shizuku#newProcess`（官方 CHANGELOG：
 * 「Prepare to remove Shizuku#newProcess, developers should have to use UserService instead」），
 * 替代方案一是写 `UserService`（AIDL + IBinder 实现，工作量大），二是用它自带的 `rish`。
 * 我们用后者：`rish` 是个 `app_process` 加载 dex 的脚本，**不用编任何执行代码**。
 * 具体部署见 {@link DshRuntime#installRish}，`bash` shim 见 {@link DshRuntime#BASH_SHIM}。
 *
 * ## 为什么必须借 shell 身份
 * Android 11+ 的 Scoped Storage 里 `/sdcard/Android/data/<别的包>/` 和 `obb/` 是
 * 任何第三方 app 都读不到的 —— 给不给 `MANAGE_EXTERNAL_STORAGE` 都一样。实测：
 *   · app 身份（u0_a434，只有 1077 external_storage）→ Permission denied
 *   · shell 身份（uid 2000，有 1078 ext_data_rw）→ 能列出 126 个目录
 * 所以要读写别的应用私有目录，手机上只能借 shell 身份。
 */
public final class ShizukuExec {

    private static final String TAG = "DSHSHIZUKU";

    /** 申请授权用的 requestCode；和 listener 里那个判断要对上。 */
    public static final int REQ_SHIZUKU = 4210;

    private ShizukuExec() {}

    /** Shizuku 服务连上了吗（binder 在不在）。 */
    public static boolean available() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 已经授权我们了吗。 */
    public static boolean granted() {
        try {
            if (!available()) return false;
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 发起授权（会弹 Shizuku 的确认框）。 */
    public static void request() {
        try {
            if (available() && !granted()) Shizuku.requestPermission(REQ_SHIZUKU);
        } catch (Throwable t) {
            Log.w(TAG, "requestPermission: " + t);
        }
    }
}
