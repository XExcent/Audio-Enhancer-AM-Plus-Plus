package com.excent.audioenhancer.ui.chrome;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.widget.TextView;

/**
 * Overlay drawable rendering the iOS 17.7 {@code SingIndicatorView} glyph composition:
 * <ul>
 *   <li>5 dp glyph margin on all four sides (matching iOS 5 pt padding).</li>
 *   <li>3 dp soft mask shadow ({@code shadowOpacity: 0.6 -> 0}) and 24 dp feathered white sweep
 *       ({@code L = W + 24 - 5 dp}) composited via {@code saveLayer} + {@code SRC_IN} only while
 *       the sweep or shadow is active ({@code 0..5 s}).</li>
 *   <li>Zero-layer, zero-allocation crisp direct {@code drawText} during steady state and steady exit.</li>
 * </ul>
 */
public final class SingIosBadgeDrawable extends Drawable {
    private static final float MARGIN_DP = 5f;
    private static final float FEATHER_DP = 24f;
    private static final float SHADOW_RADIUS_DP = 3f;

    private final String title;
    private final int baseColor;
    private final int baseAlpha;
    private final int baseRgb;
    private final float padPx;
    private final float featherPx;
    private final float shadowRadiusPx;
    private final float textWidth;
    private final float lineHeight;
    private final float baseline;
    private final float containerWidth;
    private final float sweepLength;
    private final Paint basePaint;
    private final Paint maskPaint;
    private final Paint fillPaint;
    private final Paint layerPaint;
    private final LinearGradient sweepGradient;
    private final Matrix shaderMatrix;
    private final RectF layerRect;

    private SingBadgeTransitionStateMachine.Frame frame = SingBadgeTransitionStateMachine.Frame.HIDDEN;

    public SingIosBadgeDrawable(TextView source, String title, float density, int baseColor) {
        this.title = title != null ? title : "";
        float d = density > 0f ? density : 1f;
        this.padPx = MARGIN_DP * d;
        this.featherPx = FEATHER_DP * d;
        this.shadowRadiusPx = SHADOW_RADIUS_DP * d;
        this.baseColor = baseColor;
        this.baseAlpha = (baseColor >>> 24) & 0xFF;
        this.baseRgb = baseColor & 0x00FFFFFF;

        this.basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        this.basePaint.setTypeface(source.getTypeface());
        this.basePaint.setTextSize(source.getTextSize());
        this.basePaint.setColor(baseColor);
        this.basePaint.setTextAlign(Paint.Align.CENTER);

        this.maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        this.maskPaint.setTypeface(source.getTypeface());
        this.maskPaint.setTextSize(source.getTextSize());
        this.maskPaint.setColor(Color.WHITE);
        this.maskPaint.setTextAlign(Paint.Align.CENTER);

        this.fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        this.fillPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));

        this.layerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        this.shaderMatrix = new Matrix();

        this.textWidth = basePaint.measureText(this.title);
        this.lineHeight = basePaint.descent() - basePaint.ascent();
        this.baseline = -(basePaint.ascent() + basePaint.descent()) * 0.5f;
        this.containerWidth = textWidth + 2f * padPx;
        this.sweepLength = containerWidth + featherPx - padPx;

        this.sweepGradient = new LinearGradient(
                0f, 0f, featherPx, 0f, Color.WHITE, baseColor, Shader.TileMode.CLAMP);

        float halfW = containerWidth * 0.5f + shadowRadiusPx;
        float halfH = lineHeight * 0.5f + padPx + shadowRadiusPx;
        this.layerRect = new RectF(-halfW, -halfH, halfW, halfH);
    }

    public void updateFrame(SingBadgeTransitionStateMachine.Frame next) {
        SingBadgeTransitionStateMachine.Frame resolved =
                next != null ? next : SingBadgeTransitionStateMachine.Frame.HIDDEN;
        if (resolved.equals(this.frame)) return;
        this.frame = resolved;
        invalidateSelf();
    }

    public SingBadgeTransitionStateMachine.Frame currentFrame() {
        return frame;
    }

    @Override
    public void draw(Canvas canvas) {
        SingBadgeTransitionStateMachine.Frame f = this.frame;
        Rect b = getBounds();
        if (!f.visible() || f.rootAlpha() <= 0.001f || b.isEmpty() || textWidth <= 0f || lineHeight <= 0f) {
            return;
        }
        float fit = Math.min(1f, Math.min(b.width() / textWidth, b.height() / lineHeight));
        float totalScale = fit * f.rootScale();

        int save = canvas.save();
        canvas.translate(b.exactCenterX(), b.exactCenterY());
        canvas.scale(totalScale, totalScale);

        boolean needsComposite = f.sweepAlpha() > 0.001f || f.shadowOpacity() > 0.001f;
        if (!needsComposite) {
            int alpha = Math.max(0, Math.min(255, Math.round(baseAlpha * f.rootAlpha())));
            if (alpha > 0) {
                basePaint.setColor((alpha << 24) | baseRgb);
                canvas.drawText(title, 0f, baseline, basePaint);
            }
            canvas.restoreToCount(save);
            return;
        }

        int rootByte = Math.max(0, Math.min(255, Math.round(f.rootAlpha() * 255f)));
        layerPaint.setAlpha(rootByte);
        int layer = canvas.saveLayer(layerRect, layerPaint);

        int shadowByte = Math.max(0, Math.min(255, Math.round(f.shadowOpacity() * 255f)));
        if (shadowByte > 0) {
            maskPaint.setShadowLayer(shadowRadiusPx, 0f, 0f, Color.argb(shadowByte, 255, 255, 255));
        } else {
            maskPaint.clearShadowLayer();
        }
        canvas.drawText(title, 0f, baseline, maskPaint);

        if (f.sweepAlpha() > 0.001f && f.sweepProgress() < 0.999f) {
            float sweepX = -sweepLength * (1f - f.sweepProgress());
            float edge0 = -containerWidth * 0.5f + sweepX + (sweepLength - featherPx);
            shaderMatrix.setTranslate(edge0, 0f);
            sweepGradient.setLocalMatrix(shaderMatrix);
            fillPaint.setShader(sweepGradient);
            fillPaint.setColor(Color.WHITE);
        } else {
            fillPaint.setShader(null);
            fillPaint.setColor(blendWhiteOverBase(f.sweepAlpha()));
        }
        canvas.drawRect(layerRect, fillPaint);

        canvas.restoreToCount(layer);
        canvas.restoreToCount(save);
    }

    private int blendWhiteOverBase(float sweepAlpha) {
        float s = Math.max(0f, Math.min(1f, sweepAlpha));
        if (s <= 0f) return baseColor;
        if (s >= 1f) return Color.WHITE;
        float ba = baseAlpha / 255f;
        float outA = s + ba * (1f - s);
        if (outA <= 0f) return Color.TRANSPARENT;
        int br = (baseColor >>> 16) & 0xFF;
        int bg = (baseColor >>> 8) & 0xFF;
        int bb = baseColor & 0xFF;
        int r = Math.round((255f * s + br * ba * (1f - s)) / outA);
        int g = Math.round((255f * s + bg * ba * (1f - s)) / outA);
        int b = Math.round((255f * s + bb * ba * (1f - s)) / outA);
        int a = Math.round(outA * 255f);
        return Color.argb(clampByte(a), clampByte(r), clampByte(g), clampByte(b));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    @Override
    public void setAlpha(int alpha) {
        layerPaint.setAlpha(clampByte(alpha));
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
        basePaint.setColorFilter(filter);
        fillPaint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
