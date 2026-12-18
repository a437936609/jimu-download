package com.uestcit.download.remote;

/**
 * 远程 MCP 运行态只读快照契约，供首页磁贴与设置页展示状态，避免与服务内部强耦合。
 */
public final class RemoteMcpStatus {

    public static final int STATE_STOPPED = 0;
    public static final int STATE_WAITING_PAIR = 1;
    public static final int STATE_PAIRED = 2;

    /** 状态变化应用内广播（仅本包接收）。 */
    public static final String ACTION_STATE_CHANGED =
            "com.uestcit.download.remote.ACTION_STATE_CHANGED";

    private static volatile int state = STATE_STOPPED;
    private static volatile String shortHint = "已关闭";
    private static volatile String pairCodeDisplay = "";
    private static volatile String peerName = "";
    private static volatile long expiresAtMs = 0L;

    private RemoteMcpStatus() {
    }

    public static int getState() {
        return state;
    }

    public static String getShortHint() {
        return shortHint;
    }

    public static String getPairCodeDisplay() {
        return pairCodeDisplay;
    }

    public static String getPeerName() {
        return peerName;
    }

    public static long getExpiresAtMs() {
        return expiresAtMs;
    }

    public static boolean isRunning() {
        return state != STATE_STOPPED;
    }

    public static boolean isPaired() {
        return state == STATE_PAIRED;
    }

    public static void update(int newState, String newShortHint,
                              String newPairCodeDisplay, String newPeerName,
                              long newExpiresAtMs) {
        state = newState;
        shortHint = newShortHint == null ? "" : newShortHint;
        pairCodeDisplay = newPairCodeDisplay == null ? "" : newPairCodeDisplay;
        peerName = newPeerName == null ? "" : newPeerName;
        expiresAtMs = newExpiresAtMs;
    }

    public static void reset() {
        update(STATE_STOPPED, "已关闭", "", "", 0L);
    }
}
