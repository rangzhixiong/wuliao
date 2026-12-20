package com.anzuo.app;

import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 通话界面：语音与视频共用，只差一个视频层 */
public class ScreenCall {

    public static View build(final MainActivity a) {
        FrameLayout root = new FrameLayout(a);
        root.setBackgroundColor(0xFF070C14);

        final Chat.Friend f = a.chats == null ? null : a.chats.friend(Call.peer);
        String name = f == null ? "对方" : f.display();

        // 远端画面：SurfaceView 直接接 H.264 解码器输出，不再逐帧 Bitmap
        final SurfaceView remote = new SurfaceView(a);
        // SurfaceView 默认在 window 最底层（所有普通 View 之下），不设置会整块黑/被背景盖住
        remote.setZOrderMediaOverlay(true);
        root.addView(remote, new FrameLayout.LayoutParams(-1, -1));
        Call.attachRemote(remote);

        LinearLayout overlay = UI.col(a);
        overlay.setGravity(Gravity.CENTER_HORIZONTAL);
        overlay.setPadding(UI.dp(a, 24), UI.dp(a, 70), UI.dp(a, 24), UI.dp(a, 30));

        if (f != null) overlay.addView(ScreenChats.avatar(a, f, 88));
        UI.space(overlay, a, 14);
        overlay.addView(UI.bold(a, name, 22f, 0xFFFFFFFF), UI.mt(-1, -2, 0, a));
        UI.space(overlay, a, 6);

        final TextView status = UI.tv(a, Call.detail, 14f, 0xFFB9CBE4);
        overlay.addView(status);

        UI.space(overlay, a, 6);
        final TextView hint = UI.tv(a, "", 11.5f, 0xFF7E93B0);
        hint.setGravity(Gravity.CENTER);
        overlay.addView(hint);

        root.addView(overlay, new FrameLayout.LayoutParams(-1, -2));

        // 本地预览（视频通话时）
        final SurfaceView local = new SurfaceView(a);
        if (Call.kind == Call.VIDEO) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(UI.dp(a, 92), UI.dp(a, 130));
            lp.gravity = Gravity.TOP | Gravity.RIGHT;
            lp.topMargin = UI.dp(a, 20);
            lp.rightMargin = UI.dp(a, 16);
            // 本地小窗必须盖在远端画面之上：两个 SurfaceView 之间不遵循普通 View 层级，
            // 必须 setZOrderMediaOverlay 且后 add，否则小窗会被全屏的 remote 盖住看不见。
            local.setZOrderMediaOverlay(true);
            // 关键：背景绝不能用不透明色。SurfaceView 的 setBackground 会绘制在相机
            // surface 之上，不透明背景会把预览画面整个盖住（只露圆角外的一点点）。
            // 用「透明填充 + 一圈淡淡描边」：完全不遮挡相机画面，只留边框提示这是预览窗。
            local.setBackground(UI.box(0x00000000, 10, 0x66FFFFFF, 1.5f, a));
            root.addView(local, lp);
            Call.attachPreview(local);
            // 点本地预览小窗 = 前后摄像头翻转（比单独按钮更顺手）
            local.setClickable(true);
            UI.press(local, new Runnable() {
                public void run() {
                    Call.switchCamera();
                }
            });
        }

        // 底部按钮
        LinearLayout bar = UI.row(a);
        bar.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-1, -2);
        blp.gravity = Gravity.BOTTOM;
        blp.bottomMargin = UI.dp(a, 40);
        final TextView accept = UI.button(a, "接听", UI.GREEN, 0xFF07120A);
        final TextView hang = UI.button(a, "挂断", UI.RED, 0xFFFFFFFF);
        if (Call.state == Call.RINGING) {
            bar.addView(accept, UI.lp(UI.dp(a, 128), -2));
            LinearLayout.LayoutParams hp = UI.lp(UI.dp(a, 128), -2);
            hp.leftMargin = UI.dp(a, 16);
            bar.addView(hang, hp);
        } else {
            bar.addView(hang, UI.lp(UI.dp(a, 160), -2));
        }
        root.addView(bar, blp);

        UI.press(accept, new Runnable() {
            public void run() {
                if (a.needAudioPermission()) {
                    a.askAudio();
                    a.toast("需要麦克风权限；授权后再点一次接听");
                    return;
                }
                // 视频来电：接听前同样要相机权限，否则接通了画面是空的
                if (Call.kind == Call.VIDEO && a.needCameraPermission()) {
                    a.askCamera();
                    a.toast("视频通话需要相机权限；授权后再点一次接听");
                    return;
                }
                Call.accept();
                a.go("call");
            }
        });
        UI.press(hang, new Runnable() {
            public void run() {
                // 通话中挂断要走 hangup（给对端发终止信号），拨号/响铃阶段才 reject
                Call.hangup();
                a.goTab(0);
            }
        });

        final Handler h = new Handler(Looper.getMainLooper());
        final Runnable tick = new Runnable() {
            public void run() {
                if (!"call".equals(a.lastScreen)) return;
                if (Call.state == Call.ACTIVE) {
                    status.setText((Call.kind == Call.VIDEO ? "视频通话中  " : "语音通话中  ") + Call.mmss());
                    hint.setText("画面与声音走的是同一条直连；没有服务器，也没有第三方");
                } else if (Call.state == Call.RINGING) {
                    status.setText("来电 · " + (Call.kind == Call.VIDEO ? "视频" : "语音"));
                    hint.setText("接听后立刻开始传输声音" + (Call.kind == Call.VIDEO ? "与画面" : ""));
                } else if (Call.state == Call.DIALING) {
                    status.setText(Call.detail.isEmpty() ? "正在呼叫…" : Call.detail);
                    hint.setText("没有服务器：对方必须在线，且两边网络要能互通");
                } else {
                    status.setText(Call.detail.isEmpty() ? "通话已结束" : Call.detail);
                    hint.setText("点「挂断」返回");
                }
                h.postDelayed(this, 300);
            }
        };
        h.post(tick);
        return root;
    }
}
