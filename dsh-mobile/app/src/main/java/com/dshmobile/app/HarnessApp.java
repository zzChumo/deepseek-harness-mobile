package com.dshmobile.app;

import android.app.Application;

/** 应用入口：尽早初始化 Shizuku Binder 状态监听。 */
public class HarnessApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        ShizukuBridge.init(this);
    }
}
