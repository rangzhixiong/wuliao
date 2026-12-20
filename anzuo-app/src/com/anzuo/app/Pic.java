package com.anzuo.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 头像的画法：圆角裁切 + 中心裁切缩放（D71）。
 *
 * 为什么不用 ImageView + setImageBitmap：头像在每个列表里都是不同尺寸
 * （32 / 34 / 38 / 40 / 42 / 52 / 88 dp），按尺寸预先压一遍会白白多出六七张位图。
 * 这里把原图做成 BitmapShader，在 draw 的时候按当前边界缩放——一张图，任意尺寸。
 *
 * 中心裁切是硬要求：用户从相册挑的图几乎都不是正方形，直接拉成正方形会把脸压扁。
 */
public class Pic extends Drawable {

    /** 几十 KB 的图解码后约 256 KB，48 张大致 12 MB，够用也不再涨 */
    private static final int CACHE = 48;

    /** 访问序 LinkedHashMap 当 LRU 用：比引一个第三方库省事 */
    private static final Map<String, Bitmap> cache =
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > CACHE;
                }
            };

    /** 按哈希解码一次，之后一直留在内存里 */
    public static Bitmap bitmap(File f, String key) {
        if (f == null || !f.exists() || f.length() == 0) return null;
        synchronized (cache) {
            Bitmap b = cache.get(key);
            if (b != null && !b.isRecycled()) return b;
        }
        Bitmap b;
        try {
            b = BitmapFactory.decodeFile(f.getPath());
        } catch (Exception e) {
            return null;
        }
        if (b == null) return null;
        synchronized (cache) {
            cache.put(key, b);
        }
        return b;
    }

    /** 头像换了以后旧位图要放掉，否则一直占着内存还显示旧图 */
    public static void forget(String key) {
        if (key == null) return;
        synchronized (cache) {
            cache.remove(key);
        }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Matrix matrix = new Matrix();
    private final BitmapShader shader;
    private final int bw, bh;
    private final float cornerFrac;
    private float radius;

    public Pic(Bitmap bm, boolean circle) {
        this(bm, circle ? 0.5f : 0.22f);
    }

    /** cornerFrac：圆角半径占边长的比例（0.06 ≈ 朋友圈九宫格的 4dp） */
    public Pic(Bitmap bm, float cornerFrac) {
        this.cornerFrac = Math.max(0f, Math.min(0.5f, cornerFrac));
        this.bw = Math.max(1, bm.getWidth());
        this.bh = Math.max(1, bm.getHeight());
        this.shader = new BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        paint.setShader(shader);
    }

    @Override
    protected void onBoundsChange(Rect b) {
        rect.set(b);
        // 中心裁切：短边铺满，长边居中裁掉，绝不拉伸
        float k = Math.max(b.width() / (float) bw, b.height() / (float) bh);
        float dx = b.left + (b.width() - bw * k) / 2f;
        float dy = b.top + (b.height() - bh * k) / 2f;
        matrix.setScale(k, k);
        matrix.postTranslate(dx, dy);
        shader.setLocalMatrix(matrix);
        radius = b.width() * cornerFrac;
    }

    @Override
    public void draw(Canvas canvas) {
        canvas.drawRoundRect(rect, radius, radius, paint);
    }

    @Override
    public int getIntrinsicWidth() {
        return bw;
    }

    @Override
    public int getIntrinsicHeight() {
        return bh;
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(android.graphics.ColorFilter cf) {
        paint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return android.graphics.PixelFormat.TRANSLUCENT;
    }
}
