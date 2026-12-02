package com.headtrack.pocket.pose;

/** 头部姿态数据源抽象。 */
public interface HeadSource {

    interface Listener {
        void onPose(HeadPose pose);

        void onStatus(String status);
    }

    /** 返回 false 表示启动失败（已通过 onStatus 给出原因）。 */
    boolean start();

    void stop();

    void setListener(Listener listener);
}
