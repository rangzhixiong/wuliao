package com.anzuo.app;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 扫码入链：相机 + 粘贴文本兜底 */
public class ScreenScan {

    /**
     * 当前这一屏的取景器。系统返回键不经过页面里的「‹ 返回」按钮，
     * 所以需要一个地方能找到它并关掉相机——否则相机在后台一直开着，
     * 既费电又让人以为应用还在偷偷用摄像头。
     */
    private static ScanView current;

    static void release() {
        if (current != null) {
            current.stop();
            current = null;
        }
    }

    public static View build(final MainActivity a) {
        FrameLayout root = new FrameLayout(a);
        root.setBackgroundColor(0xFF05070B);

        // —— 取景 ——
        // 用数组持有自己的引用：回调里要 stop() 相机，而回调本身写在构造参数里，
        // 直接引用 view 会被 javac 判为「可能尚未初始化」
        final ScanView[] self = new ScanView[1];
        self[0] = new ScanView(a, new ScanView.OnCode() {
            public void onCode(final String text) {
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        Qr.Join j = Qr.parse(text);
                        if (!Wire.genesis16().equals(j.gen16)) {
                            a.toast(Qr.reason(j.gen16, text));
                            return;
                        }
                        if (self[0] != null) self[0].pauseDecode();   // 先别重复触发，等结果
                        a.join(text);
                    }
                });
            }

            public void onCameraError(final String why) {
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        a.toast(why);
                    }
                });
            }
        });
        final ScanView view = self[0];
        current = view;
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // —— 顶部返回 ——
        LinearLayout top = UI.row(a);
        top.setPadding(UI.dp(a, 16), UI.dp(a, 26), UI.dp(a, 16), UI.dp(a, 10));
        TextView back = UI.tv(a, "‹ 返回", 15f, 0xFFFFFFFF);
        UI.press(back, new Runnable() {
            public void run() {
                a.onBackPressed();   // 和系统返回键走同一条路，栈才不会歪
            }
        });
        top.addView(back, UI.lpW(0, 1f));
        TextView title = UI.tv(a, "扫对方的码入链", 14f, 0xFFE8EEF7);
        top.addView(title);
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // —— 底部：粘贴文本兜底 ——
        LinearLayout bottom = UI.col(a);
        bottom.setPadding(UI.dp(a, 14), UI.dp(a, 12), UI.dp(a, 14), UI.dp(a, 20));
        bottom.setBackgroundColor(0xE60B1220);

        final EditText input = a.input("相机用不了？把对方那段 anzuo:// 文本粘在这里", true);
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
        input.setMinLines(2);
        bottom.addView(input);

        TextView go = UI.button(a, "用这段文本入链", UI.BLUE, 0xFFFFFFFF);
        go.setLayoutParams(UI.mt(-1, -2, 8, a));
        UI.press(go, new Runnable() {
            public void run() {
                String t = input.getText().toString().trim();
                if (t.isEmpty()) {
                    a.toast("先粘贴对方的码文本");
                    return;
                }
                a.hideKeyboard();
                view.stop();
                a.join(t);
            }
        });
        bottom.addView(go);

        // —— 从相册选一张二维码图片 ——
        // 相机对不上焦、屏幕反光、对方只能把码截图发过来，都会卡在「扫不上」这一步。
        // 图片走的是同一个解码器（Qr.decodeImage），认出后和相机一样走 a.join(text)。
        TextView album = UI.button(a, "从相册选一张二维码图片", 0xFF1B2740, 0xFFE8EEF7);
        album.setLayoutParams(UI.mt(-1, -2, 6, a));
        UI.press(album, new Runnable() {
            public void run() {
                view.stop();        // 先关相机：两处同时解码会抢同一个 reader
                a.pickScanImage();
            }
        });
        bottom.addView(album);

        UI.space(bottom, a, 8);
        TextView tip = UI.tv(bottom, "对方要先插上充电并连同一个 WiFi，否则他的设备不会监听端口。",
                11f, UI.MUTED);
        tip.setGravity(Gravity.CENTER);
        bottom.addView(tip);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM;
        root.addView(bottom, blp);

        return root;
    }
}
