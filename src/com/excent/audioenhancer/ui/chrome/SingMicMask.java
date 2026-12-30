package com.excent.audioenhancer.ui.chrome;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import com.excent.audioenhancer.ui.chrome.SingMicStateMachine.Star;

/** One-time contour split. No bitmap, drawable mutation, or path construction during draw. */
final class SingMicMask {
    private final Paint cut = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mic = new Path();
    private final Path left = new Path(), right = new Path(), bottom = new Path();

    SingMicMask(String data) {
        String[] parts = data.split("Z");
        if (parts.length != 6) throw new IllegalArgumentException("unexpected vocal contours");
        // Reject reordered paths. The three microphone contours include a negative space.
        append(bottom, parts[0], 17.684f, 23.105f);
        append(mic, parts[1], 19.27f, 10.106f);
        append(right, parts[2], 23.985f, 17.886f);
        append(mic, parts[3], 18.593f, 14.421f);
        append(left, parts[4], 12.069f, 9.724f);
        append(mic, parts[5], 23.415f, 8.109f);
        mic.setFillType(Path.FillType.EVEN_ODD);
        cut.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
    }

    // The verified XML uses only absolute M/L/C with explicit command letters.
    private static void append(Path path, String contour, float x, float y) {
        if (!contour.startsWith("M")) throw new IllegalArgumentException();
        for (String part : contour.split("(?=[MLC])")) {
            String[] tokens = part.substring(1).split("[, ]+");
            int count = part.charAt(0) == 'C' ? 6 : 2;
            if (tokens.length != count) throw new IllegalArgumentException();
            float[] v = new float[count];
            for (int i = 0; i < count; i++) {
                v[i] = Float.parseFloat(tokens[i]);
                if (!(v[i] >= 0 && v[i] <= 36)) throw new IllegalArgumentException();
            }
            switch (part.charAt(0)) {
                case 'M' -> {
                    if (v[0] != x || v[1] != y) throw new IllegalArgumentException();
                    path.moveTo(x, y);
                }
                case 'L' -> path.lineTo(v[0], v[1]);
                case 'C' -> path.cubicTo(v[0], v[1], v[2], v[3], v[4], v[5]);
                default -> throw new IllegalArgumentException();
            }
        }
        path.close();
    }

    void draw(Canvas canvas, Rect bounds, SingMicStateMachine frame) {
        // View.draw already drew the gradient into the host's isolated layer.
        // An empty saveLayer here would have no destination for DST_OUT.
        int save = canvas.save();
        try {
            canvas.translate(bounds.exactCenterX(), bounds.exactCenterY());
            float scale = frame.scale() / 36f;
            canvas.scale(bounds.width() * scale, bounds.height() * scale);
            canvas.translate(-18, -18);
            cut.setAlpha(255);
            int body = canvas.save();
            float pulse = frame.bodyScale();
            canvas.translate(18, 18);
            canvas.scale(pulse, pulse);
            canvas.translate(-18, -18);
            canvas.drawPath(mic, cut);
            canvas.restoreToCount(body);
            drawStar(canvas, frame, Star.LEFT, left);
            drawStar(canvas, frame, Star.RIGHT, right);
            drawStar(canvas, frame, Star.BOTTOM, bottom);
            if (frame.elapsed() < SingMicStateMachine.ON_MS) {
                drawPose(canvas, Star.LEFT, left, frame.incoming(Star.LEFT));
                drawPose(canvas, Star.RIGHT, right, frame.incoming(Star.RIGHT));
                drawPose(canvas, Star.BOTTOM, bottom, frame.incoming(Star.BOTTOM));
            }
        } finally {
            canvas.restoreToCount(save);
        }
    }

    private void drawStar(Canvas canvas, SingMicStateMachine frame, Star star, Path path) {
        drawPose(canvas, star, path, frame.outgoing(star));
    }

    private void drawPose(Canvas canvas, Star star, Path path, SingMicStateMachine.Pose pose) {
        if (pose == null) return;
        int alpha = Math.round(255 * pose.opacity());
        if (alpha == 0) return;
        int save = canvas.save();
        canvas.translate(pose.x(), pose.y());
        canvas.rotate(pose.degrees());
        canvas.scale(pose.scale(), pose.scale());
        canvas.translate(-star.x, -star.y);
        cut.setAlpha(alpha);
        canvas.drawPath(path, cut);
        canvas.restoreToCount(save);
    }
}
