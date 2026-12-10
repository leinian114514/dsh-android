package com.nian.dshshell;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * USB 主机侧设备探测。
 *
 * ## 用来干什么
 * 判断「插上去的那个口到底是充电口还是数据口」——这是所有外接设备方案的第一个岔路口：
 * · 手机当 **host**（OTG）才能枚举到对方 ⇒ `getDeviceList()` 有东西
 * · 对方是 host（比如一个只会往外供电的充电口）⇒ 列表永远是空的，手机读不到它
 * 所以**空列表本身就是一条结论**，不是"没扫到"。
 *
 * ## 顺便认芯片
 * 光有 VID/PID 不够，还得说人话：CDC-ACM 是标准串口，CH340/CP2102/FTDI 这些
 * 厂商自定义类（0xFF）要按 VID 对号入座，否则拿到 0x1A86 也不知道那是 CH340。
 *
 * ## 权限说明
 * **枚举不需要权限**，`getDeviceList()` 直接就能拿到。
 * 只有真正 `openDevice()` 读写才要 `requestPermission()` —— 那一步留给后续的串口功能，
 * 这里只负责"看清楚插了什么"，不申请任何权限。
 */
public final class UsbDevices {

    private static final String TAG = "DSHSHELL";

    /** 清单写到这里，相对 app 的 files 目录。 */
    public static final String FILE_NAME = "usb-devices.json";

    /** 常见 USB 转串口芯片的 VID。认不出来就只报十六进制数，别瞎猜。 */
    private static final Map<Integer, String> VID = new HashMap<>();

    static {
        VID.put(0x1A86, "WCH（CH340 / CH341 / CH9102，最常见的廉价 USB-TTL）");
        VID.put(0x10C4, "Silicon Labs（CP2102 / CP2104）");
        VID.put(0x0403, "FTDI（FT232 / FT2232）");
        VID.put(0x067B, "Prolific（PL2303）");
        VID.put(0x2341, "Arduino");
        VID.put(0x2E8A, "Raspberry Pi（Pico / RP2040）");
        VID.put(0x0483, "STMicroelectronics（STM32）");
        VID.put(0x1A40, "Terminus USB Hub");
        VID.put(0x05AC, "Apple");
        VID.put(0x18D1, "Google");
        VID.put(0x04E8, "Samsung");
        VID.put(0x2717, "Xiaomi");
        VID.put(0x12D1, "Huawei");
        VID.put(0x22D9, "OPPO / OnePlus");
    }

    private UsbDevices() {}

    /** 扫一遍 USB 主机侧设备。任何异常都吞掉，返回合法 JSON（空数组也算结论）。 */
    public static String scanJson(Context ctx) {
        JSONArray arr = new JSONArray();
        String err = null;
        try {
            UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
            if (um == null) {
                err = "拿不到 UsbManager";
            } else {
                HashMap<String, UsbDevice> list = um.getDeviceList();
                for (UsbDevice d : list.values()) {
                    arr.put(one(ctx, d, um));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "枚举 USB 设备失败: " + t);
            err = String.valueOf(t);
        }
        try {
            JSONObject root = new JSONObject();
            root.put("devices", arr);
            root.put("count", arr.length());
            if (err != null) root.put("error", err);
            // 空列表这件事本身要解释清楚，否则看的人会以为是扫失败了
            root.put("note", arr.length() == 0
                    ? "没有枚举到任何 USB 设备。这通常意味着：① 那个口只是充电口（对方当主机往外供电）；"
                      + "② 手机没进 OTG 主机模式；③ 线是纯充电线、没有数据线芯。"
                      + "换一根确定能传数据的线再试，仍然为空就基本可以断定那个口不通信。"
                    : "有设备就说明手机已经当上 USB 主机了，对方是正常的数据设备。"
                      + "看 serials 字段：cdcAcm=true 是标准串口，vendorClass=true 是厂商自定义"
                      + "（多数 USB-TTL 芯片走这条）。真正读写要再申请权限。");
            return root.toString(2);
        } catch (Throwable t) {
            return "{\"devices\":[],\"count\":0,\"error\":\"序列化失败\"}";
        }
    }

    private static JSONObject one(Context ctx, UsbDevice d, UsbManager um) {
        JSONObject o = new JSONObject();
        try {
            int vid = d.getVendorId();
            int pid = d.getProductId();
            o.put("name", safe(d.getDeviceName()));
            o.put("vid", hex(vid));
            o.put("pid", hex(pid));
            o.put("vendor", VID.containsKey(vid) ? VID.get(vid) : "未知厂商");
            o.put("deviceClass", clsName(d.getDeviceClass()));
            o.put("deviceSubclass", hex(d.getDeviceSubclass()));
            o.put("manufacturer", safe(d.getManufacturerName()));
            o.put("product", safe(d.getProductName()));
            o.put("serial", safe(d.getSerialNumber()));
            o.put("hasPermission", um.hasPermission(d));

            JSONArray ifs = new JSONArray();
            boolean cdcAcm = false;
            boolean vendorClass = false;
            boolean massStorage = false;
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface it = d.getInterface(i);
                if (it == null) continue;
                int c = it.getInterfaceClass();
                if (c == UsbConstants.USB_CLASS_CDC_DATA) cdcAcm = true;
                if (c == UsbConstants.USB_CLASS_VENDOR_SPEC) vendorClass = true;
                if (c == UsbConstants.USB_CLASS_MASS_STORAGE) massStorage = true;
                JSONObject io = new JSONObject();
                io.put("index", i);
                io.put("class", clsName(c));
                io.put("subclass", hex(it.getInterfaceSubclass()));
                io.put("protocol", hex(it.getInterfaceProtocol()));
                io.put("endpoints", it.getEndpointCount());
                ifs.put(io);
            }
            o.put("interfaces", ifs);
            o.put("cdcAcm", cdcAcm);
            o.put("vendorClass", vendorClass);
            o.put("massStorage", massStorage);
            o.put("guess", guess(cdcAcm, vendorClass, massStorage, vid));
        } catch (Throwable t) {
            try { o.put("error", String.valueOf(t)); } catch (Throwable ignored) {}
        }
        return o;
    }

    /** 给出人能看懂的结论，别让 AI 自己从类号反推。 */
    private static String guess(boolean cdc, boolean vendor, boolean msc, int vid) {
        if (msc) return "大容量存储（U 盘 / 移动硬盘 / 读卡器）";
        if (cdc) return "标准 CDC-ACM 串口（可以直接当 /dev/ttyACM 用）";
        if (vendor) {
            String chip = VID.get(vid);
            if (chip != null) return "厂商自定义类，按 VID 看像：" + chip;
            return "厂商自定义类（VID 不认识，需要看协议或抓包判断）";
        }
        return "既不是存储也不是串口（可能是 HID / 音频 / 私有设备）";
    }

    /**
     * 类号 → 人话。
     *
     * 这里**故意写数字**不用 UsbConstants 的常量：那些常量名在各版本 SDK 里拼法不一致
     * （比如内容安全是 USB_CLASS_CONTENT_SECURITY，不是 USB_CLASS_CONTENT_SEC），
     * 拿常量名去赌编译期会直接报"找不到符号"。数字是 USB 规范定的，永远不变。
     */
    private static String clsName(int c) {
        switch (c) {
            case 0x00: return "0x00 由接口决定";
            case 0x01: return "0x01 音频";
            case 0x02: return "0x02 通信(CDC控制)";
            case 0x03: return "0x03 HID";
            case 0x05: return "0x05 物理";
            case 0x06: return "0x06 静态图像(PTP)";
            case 0x07: return "0x07 打印机";
            case 0x08: return "0x08 大容量存储";
            case 0x09: return "0x09 集线器";
            case 0x0A: return "0x0A CDC数据";
            case 0x0B: return "0x0B 智能卡";
            case 0x0D: return "0x0D 内容安全";
            case 0x0E: return "0x0E 视频";
            case 0xE0: return "0xE0 无线";
            case 0xEF: return "0xEF 杂项";
            case 0xFE: return "0xFE 应用专用";
            case 0xFF: return "0xFF 厂商自定义";
            default: return hex(c);
        }
    }

    private static String hex(int v) {
        return "0x" + Integer.toHexString(v).toUpperCase();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
