package dev.wristkit.wristlive;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 场景代发卡来源入册的广播入口。
 *
 * <p>宿主（{@code com.huawei.health}）在 ColorOS 上拉不起本模块的 Provider 进程
 * （OplusAppStartupManager 限制），{@code callHost("status", observed=true)} 写
 * OBSERVED 会静默失败。宿主改发本广播，静态接收器在模块进程内直接落盘——
 * 广播送达时若进程已死，系统会为接收器拉起进程，这是 Provider 路径做不到的。
 */
public class ObservedReceiver extends BroadcastReceiver {
    public static final String ACTION_OBSERVED = "dev.wristkit.ACTION_OBSERVED";
    /** UI → 宿主：拉取暂存的发现列表（有序广播，宿主回填 {@link #EXTRA_ENTRIES}）。 */
    public static final String ACTION_PULL = "dev.wristkit.ACTION_PULL_OBSERVED";
    /** 应答载荷：JSON 对象 {pkg: label}。 */
    public static final String EXTRA_ENTRIES = "entries";
    /** 本模块包名（宿主侧发广播时 setPackage 用；不能取宿主 context 的包名）。 */
    public static final String MODULE_PACKAGE = "dev.wristkit";
    public static final String HOST_PACKAGE = "com.huawei.health";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!ACTION_OBSERVED.equals(intent.getAction())) return;
        String pkg = intent.getStringExtra("pkg");
        if (pkg == null || pkg.isEmpty()) return;
        SourceSettings.markObservedLocal(context.getApplicationContext(),
                pkg, intent.getStringExtra("label"), intent.getStringExtra("sid"));
    }
}
