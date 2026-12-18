package com.uestcit.download.remote;

import org.json.JSONObject;

/**
 * 供截屏、UI 树、远程输入等子模块调用底层双引擎 Shell/环回 ADB 的解耦接口。
 */
public interface ShellBridge {

    /**
     * 执行一条 Shell/ADB 命令。
     *
     * @param command        命令内容
     * @param engine         "auto" | "system_sh" | "local_adbd"
     * @param timeoutMs      超时毫秒
     * @param maxOutputBytes 最大输出截断字节数
     * @param autoEnableAdb  若选 local_adbd 且 5555 未开时是否尝试自动开启无线 ADB
     */
    JSONObject exec(String command, String engine, long timeoutMs,
                    int maxOutputBytes, boolean autoEnableAdb) throws Exception;

    /**
     * 执行返回原始二进制的命令（如 screencap -p），优先走 local_adbd exec: 通道，兜底 system_sh。
     */
    byte[] execRawBinary(String command, long timeoutMs) throws Exception;
}
