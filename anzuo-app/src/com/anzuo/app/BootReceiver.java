package com.anzuo.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机后把常驻服务拉起来。
 *
 * 大概率会失败：Android 12 起禁止从后台（包括 BOOT_COMPLETED）启动 dataSync 类型的前台服务。
 * 所以这里必须 try/catch —— 抛出去就是「开机即崩」，而实际结果只是「服务没起来」。
 *
 * 真正能让它活下来的是厂商白名单：小米/红米要手动打开「自启动」并把省电策略设为「无限制」。
 * 这不是代码能绕过的，所以安装后必须引导用户去做（见「我的」页）。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent i) {
        try {
            Intent s = new Intent(c, RelayService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) c.startForegroundService(s);
            else c.startService(s);
        } catch (Exception e) {
            // 被系统拒绝：不崩，等用户下次打开应用
        }
    }
}
