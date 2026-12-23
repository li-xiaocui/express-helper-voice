package com.express.helper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 静态注册的启动接收器。
 * 无障碍服务里的动态接收器可能尚未注册（服务未连接/被回收），这里保证请求标志一定落盘，
 * 服务连上或收到无障碍事件后会从标志恢复抓取。
 */
public class StartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Store.log(context, "静态接收器收到开始指令");
        if (!Store.hasCaptureRequest(context)) {
            Store.requestCapture(context);
            Store.log(context, "静态接收器已补写请求标志");
        }
    }
}
