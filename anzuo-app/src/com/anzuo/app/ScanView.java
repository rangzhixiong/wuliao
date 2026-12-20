package com.anzuo.app;

import android.content.Context;
import android.graphics.Color;
import android.hardware.Camera;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 相机取景 + 解码。用 Camera1（deprecated 但 API 24~34 都还能用），
 * 避免为了一次扫码去写 Camera2 的会话状态机。
 */
public class ScanView extends FrameLayout implements SurfaceHolder.Callback, Camera.PreviewCallback {

    public interface OnCode {
        void onCode(String text);

        void onCameraError(String why);
    }

    private SurfaceView surface;
    private SurfaceHolder holder;
    private Camera camera;
    private int pw = 640, ph = 480;
    /** 预览需要顺时针旋转多少度才正。竖屏后摄通常是 90 */
    private int displayDeg = 90;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final OnCode cb;
    private volatile boolean stopped = false;
    /** 认出一张码之后先停解码，避免同一次会话里反复触发（相机不关，页面还在） */
    private volatile boolean paused = false;
    private volatile long lastHit = 0;
    private TextView hint;

    public ScanView(Context c, OnCode cb) {
        super(c);
        this.cb = cb;
        surface = new SurfaceView(c);
        addView(surface, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        holder = surface.getHolder();
        holder.addCallback(this);

        hint = new TextView(c);
        hint.setText("把对方的二维码放进取景框");
        hint.setTextColor(0xFFE8EEF7);
        hint.setTextSize(13f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, UI.dp(c, 14), 0, UI.dp(c, 14));
        hint.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        addView(hint, lp);
    }

    public void stop() {
        stopped = true;
        release();
    }

    /** 认出码之后暂停解码：相机继续出画面，但不再回调，直到页面被重建 */
    public void pauseDecode() {
        paused = true;
    }

    private void release() {
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
                camera.stopPreview();
            } catch (Exception e) {
            }
            try {
                camera.release();
            } catch (Exception e) {
            }
            camera = null;
        }
    }

    public void surfaceCreated(SurfaceHolder h) {
        open();
    }

    public void surfaceChanged(SurfaceHolder h, int fmt, int w, int ht) {
        if (camera == null) open();
    }

    public void surfaceDestroyed(SurfaceHolder h) {
        release();
    }

    private void open() {
        if (stopped || camera != null) return;
        try {
            camera = Camera.open();
        } catch (Exception e) {
            cb.onCameraError("打不开相机：" + e.getMessage());
            return;
        }
        try {
            Camera.Parameters p = camera.getParameters();
            p.setPreviewFormat(android.graphics.ImageFormat.NV21);

            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            Camera.Size best = null;
            int bestScore = Integer.MAX_VALUE;
            for (Camera.Size s : sizes) {
                int longSide = Math.max(s.width, s.height);
                int shortSide = Math.min(s.width, s.height);
                if (shortSide < 480) continue;                 // 低于 480 短边，二维码识别率明显下降
                // 首选 720p：16:9 与竖屏全面屏比例最接近，且解码耗时可控。
                // 之前按「面积最接近 640×480」挑，必然挑到 4:3，和竖屏放一起就是拉宽。
                float ratio = longSide / (float) shortSide;
                int score = Math.round(Math.abs(ratio - 16f / 9f) * 1000f)
                        + Math.abs(longSide - 1280) / 8;
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
            if (best != null) {
                pw = best.width;
                ph = best.height;
                p.setPreviewSize(pw, ph);
            }

            List<String> modes = p.getSupportedFocusModes();
            if (modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            try {
                camera.setParameters(p);
            } catch (Exception e) {
                // 某些机型对参数挑剔，退回默认值继续跑
            }
            // 以相机**实际生效**的分辨率为准，否则解码时字节排布会被误读
            Camera.Size real = camera.getParameters().getPreviewSize();
            if (real != null) {
                pw = real.width;
                ph = real.height;
            }

            // 关键修复一：传感器是横着装的，竖屏不转就是逆时针躺着 90°
            displayDeg = calcDisplayOrientation();
            camera.setDisplayOrientation(displayDeg);

            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback(this);
            camera.startPreview();

            // 关键修复二：把画面按原比例撑满并裁切，不再拉伸
            fitSurface();
        } catch (Exception e) {
            Log.w("anzuo", "camera start failed", e);
            release();
            cb.onCameraError("相机启动失败：" + e.getMessage());
        }
    }

    /** 官方公式：后摄转 (orientation − 屏幕角度)，前摄先镜像再取反 */
    private int calcDisplayOrientation() {
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(0, info);
            WindowManager wm = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
            int degrees;
            switch (wm.getDefaultDisplay().getRotation()) {
                case Surface.ROTATION_90:  degrees = 90;  break;
                case Surface.ROTATION_180: degrees = 180; break;
                case Surface.ROTATION_270: degrees = 270; break;
                default:                   degrees = 0;   break;
            }
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                return (360 - (info.orientation + degrees) % 360) % 360;
            }
            return (info.orientation - degrees + 360) % 360;
        } catch (Exception e) {
            return 90;   // 算不出来就按竖屏后摄的常规值
        }
    }

    /**
     * 按预览的真实比例给 SurfaceView 定尺寸（center-crop）：容器比画面宽就撑高裁左右，
     * 比画面窄就撑宽裁上下。**永远不拉伸**——之前 MATCH_PARENT 硬拉，640×480 塞进
     * 竖屏就是横向压扁一大截，「畸变厉害」的根因就在这里。
     */
    private void fitSurface() {
        if (surface == null) return;
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) return;
        // 旋 90°/270° 后，显示宽高与传感器宽高互换
        float ratio = (displayDeg % 180 == 90) ? (float) ph / pw : (float) pw / ph;
        int w, h;
        if (vw / (float) vh > ratio) {   // 容器更宽 → 高度顶满，左右裁掉
            h = vh;
            w = Math.round(h * ratio);
        } else {                          // 容器更高 → 宽度顶满，上下裁掉
            w = vw;
            h = Math.round(w / ratio);
        }
        if (w == lastW && h == lastH) return;
        lastW = w;
        lastH = h;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
    }

    private int lastW, lastH;

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fitSurface();
    }

    public void onPreviewFrame(final byte[] data, Camera cam) {        if (data == null || stopped || paused) return;
        if (System.currentTimeMillis() - lastHit < 1200) return;
        if (!busy.compareAndSet(false, true)) return;
        final int w = pw, h = ph;
        worker.execute(new Runnable() {
            public void run() {
                try {
                    String text = Qr.decode(data, w, h);
                    if (text != null && System.currentTimeMillis() - lastHit > 1200) {
                        lastHit = System.currentTimeMillis();
                        cb.onCode(text);
                    }
                } finally {
                    busy.set(false);
                }
            }
        });
    }

    @Override
    protected void onDetachedFromWindow() {
        stopped = true;
        release();
        worker.shutdownNow();
        super.onDetachedFromWindow();
    }

    static int tint(int c, float a) {
        return Color.argb(Math.round(a * 255), Color.red(c), Color.green(c), Color.blue(c));
    }
}
