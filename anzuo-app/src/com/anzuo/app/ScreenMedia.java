package com.anzuo.app;

import android.graphics.Bitmap;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;

/** 全屏看图 / 看视频。不调用外部播放器：文件在应用私有目录里，外部应用读不到。 */
public class ScreenMedia {

    public static void show(final MainActivity a, final File f, boolean video) {
        a.pushHistory();       // 全屏预览也算一级，否则返回键会越过聊天页
        FrameLayout root = new FrameLayout(a);
        root.setBackgroundColor(0xFF000000);

        if (video) {
            VideoView vv = new VideoView(a);
            MediaController mc = new MediaController(a);
            vv.setMediaController(mc);
            mc.setAnchorView(vv);
            vv.setVideoURI(Uri.fromFile(f));
            vv.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                public void onPrepared(MediaPlayer mp) {
                    mp.setLooping(false);
                }
            });
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
            lp.gravity = Gravity.CENTER;
            root.addView(vv, lp);
            vv.start();
        } else {
            Bitmap bm = ScreenChat.decode(f, 2000);
            ImageView iv = new ImageView(a);
            iv.setImageBitmap(bm);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
            root.addView(iv, lp);
        }

        TextView back = UI.tv(a, "‹", 28f, 0xFFFFFFFF);
        back.setPadding(UI.dp(a, 16), UI.dp(a, 26), UI.dp(a, 20), UI.dp(a, 10));
        back.setBackground(UI.box(0x66000000, 99, a));
        UI.press(back, new Runnable() {
            public void run() {
                a.onBackPressed();
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2);
        blp.gravity = Gravity.TOP | Gravity.LEFT;
        root.addView(back, blp);

        a.setView(root);
    }
}
