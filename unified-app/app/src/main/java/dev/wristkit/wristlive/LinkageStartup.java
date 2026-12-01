package dev.wristkit.wristlive;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public final class LinkageStartup extends Application {
    @Override public void onCreate() {
        super.onCreate();
        grantBridgeAccess(this);
        // 系统发现：扫一次带 Seedling SDK 标记的应用进名单（GET_PROVIDERS 全量扫，放后台）。
        // 装新应用后下次启动自动更新，不用手动维护名单。
        new Thread(() -> SourceSettings.discoverSystemSources(this), "seedling-discover").start();
    }

    public static void grantBridgeAccess(Context context) {
        for (String target : new String[]{"com.huawei.health", "com.miui.notification"}) {
            try {
                context.grantUriPermission(target, SourceSettings.URI.buildUpon().appendPath("visibility").build(),
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (RuntimeException error) {
                Log.w("FitLinkage", "Could not grant bridge access to " + target, error);
            }
        }
    }

    public static final class RestoreAccess extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            grantBridgeAccess(context);
        }
    }
}
