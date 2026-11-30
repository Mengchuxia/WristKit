package dev.wristkit.wristlive;

import dev.wristkit.LinkageDiagnostics;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

final class XiaomiCatalog {
    private static final String TAG = "FitWristLive";
    private final Method packageName;
    private final Method label;

    XiaomiCatalog(XposedInterface framework, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> appLoader = Class.forName("miui.notification.management.AppListLoader", false, loader);
        Class<?> item = Class.forName("miui.notification.management.model.AppItem", false, loader);
        packageName = item.getMethod("getPkgName");
        label = item.getMethod("getLabel");
        Method focusType = item.getMethod("getFocusType");
        Field context = appLoader.getDeclaredField("mContext");
        context.setAccessible(true);
        for (Method method : new Method[]{
                appLoader.getDeclaredMethod("getAllAppList", int.class),
                appLoader.getDeclaredMethod("getPreloadAppList", Set.class, int.class)}) {
            framework.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (!(result instanceof List) || ((List<?>) result).isEmpty()) return result;
                        try {
                            List<?> apps = (List<?>) result;
                            int type = ((Number) focusType.invoke(apps.get(0))).intValue();
                            if (type >= 5 && type <= 7) {
                                publish((Context) context.get(chain.getThisObject()), 1 << (type - 5), apps);
                            }
                        } catch (ReflectiveOperationException | RuntimeException error) {
                            LinkageDiagnostics.failure("LIVE_CATALOG_FAILED", error);
                            Log.w(TAG, "Could not import Xiaomi source list", error);
                        }
                        return result;
                    });
        }
        LinkageDiagnostics.mark("LIVE_CATALOG_READY");
        Log.i(TAG, "Xiaomi source catalog capture ready");
    }

    private void publish(Context settings, int category, List<?> apps) throws ReflectiveOperationException {
        if (apps == null || apps.isEmpty()) return;
        ArrayList<String> packages = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        for (Object app : apps) {
            Object pkg = packageName.invoke(app);
            Object title = label.invoke(app);
            if (!(pkg instanceof String) || title == null) continue;
            packages.add((String) pkg);
            labels.add(title.toString());
        }
        Bundle extras = new Bundle();
        extras.putInt("category", category);
        extras.putStringArrayList("packages", packages);
        extras.putStringArrayList("labels", labels);
        settings.getContentResolver().call(SourceSettings.URI, "catalog", null, extras);
        Log.i(TAG, "Imported Xiaomi source group " + category + " count=" + packages.size());
    }
}
