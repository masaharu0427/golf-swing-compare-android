package jp.golfswing.compare;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import java.util.ArrayList;
import java.util.List;

/** Draws the two videos side by side with the optional caption strip (port of video.py Composer). */
final class Composer {
    static final int BACKGROUND = Color.rgb(16, 19, 23);
    static final String[] LABELS = {"レッスン前", "レッスン後"};

    /** Zoom, position, shooting date and comment of one side. */
    static final class Layout {
        final double zoom;
        final int x, y;
        final String date, comment;

        Layout(double zoom, int x, int y, String date, String comment) {
            this.zoom = zoom;
            this.x = x;
            this.y = y;
            this.date = date == null ? "" : date;
            this.comment = comment == null ? "" : comment;
        }
    }

    final int panelWidth, panelHeight, stripHeight;
    final int width, height;
    private final Layout[] layouts;
    private final boolean caption;
    private final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);

    /**
     * @param limit panel box: {640, 540} for the standard size, {960, 960} for high quality.
     *              Sizes are rounded so the whole picture suits hardware video encoders.
     */
    Composer(VideoClip[] clips, int[] limit, Layout[] layouts, boolean caption) {
        int sourceWidth = Math.max(clips[0].width, clips[1].width);
        int sourceHeight = Math.max(clips[0].height, clips[1].height);
        double scale = Math.min(1, Math.min((double) limit[0] / sourceWidth, (double) limit[1] / sourceHeight));
        panelWidth = Math.max(16, ((int) (sourceWidth * scale)) / 8 * 8);
        panelHeight = Math.max(16, ((int) (sourceHeight * scale)) / 16 * 16);
        this.layouts = layouts;
        this.caption = caption;
        stripHeight = caption ? (textSize() * 6 + 15) / 16 * 16 : 0;
        width = panelWidth * 2;
        height = panelHeight + stripHeight;
    }

    private int textSize() {
        return Math.max(10, Math.min(34, Math.min(panelWidth / 20, panelHeight / 12)));
    }

    Bitmap compose(Bitmap[] frames) {
        Bitmap output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        draw(new Canvas(output), frames);
        return output;
    }

    void draw(Canvas canvas, Bitmap[] frames) {
        canvas.drawColor(BACKGROUND);
        for (int side = 0; side < 2; side++) {
            Bitmap frame = frames[side];
            Layout layout = layouts[side];
            int left = side * panelWidth;
            double scale = Math.min((double) panelWidth / frame.getWidth(), (double) panelHeight / frame.getHeight())
                    * layout.zoom;
            int scaledWidth = Math.max(1, (int) Math.round(frame.getWidth() * scale));
            int scaledHeight = Math.max(1, (int) Math.round(frame.getHeight() * scale));
            int x = (panelWidth - scaledWidth) / 2;
            int y = (panelHeight - scaledHeight) / 2;
            // Move at any zoom: when the video overflows the frame, ±100 reaches its edges;
            // otherwise ±100 moves it by a quarter of the frame, so the two golfers can be lined up.
            double roomX = Math.max(Math.abs(panelWidth - scaledWidth), panelWidth * 0.5);
            double roomY = Math.max(Math.abs(panelHeight - scaledHeight), panelHeight * 0.5);
            x += (int) Math.round(roomX * layout.x / 200.0);
            y += (int) Math.round(roomY * layout.y / 200.0);
            canvas.save();
            canvas.clipRect(left, 0, left + panelWidth, panelHeight);
            canvas.drawBitmap(frame, null, new RectF(left + x, y, left + x + scaledWidth, y + scaledHeight), filter);
            canvas.restore();
        }
        if (caption) drawStrip(canvas);
    }

    private void drawStrip(Canvas canvas) {
        int textSize = textSize();
        Paint fill = new Paint();
        fill.setColor(Color.parseColor("#202633"));
        canvas.drawRect(0, panelHeight, width, height, fill);
        Paint divider = new Paint();
        divider.setColor(Color.parseColor("#101319"));
        divider.setStrokeWidth(2);
        canvas.drawLine(panelWidth, panelHeight, panelWidth, height, divider);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setTextSize(textSize);
        text.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        float ascent = -text.ascent();
        float room = panelWidth - textSize;
        for (int side = 0; side < 2; side++) {
            Layout layout = layouts[side];
            List<String> lines = new ArrayList<>();
            lines.add(LABELS[side] + (layout.date.isEmpty() ? "" : "  " + layout.date));
            String remaining = layout.comment;
            for (int row = 0; row < 2 && !remaining.isEmpty(); row++) {
                int end = 0;
                while (end < remaining.length() && text.measureText(remaining, 0, end + 1) <= room) end++;
                end = Math.max(1, end);
                lines.add(remaining.substring(0, end));
                remaining = remaining.substring(end);
            }
            if (!remaining.isEmpty()) {
                String line = lines.get(lines.size() - 1);
                while (!line.isEmpty() && text.measureText(line + "…") > room) line = line.substring(0, line.length() - 1);
                lines.set(lines.size() - 1, line + "…");
            }
            for (int row = 0; row < lines.size(); row++) {
                text.setColor(row == 0 ? Color.parseColor("#4FD9C2") : Color.parseColor("#F0F4F8"));
                canvas.drawText(lines.get(row), side * panelWidth + textSize / 2f,
                        panelHeight + textSize / 2f + row * textSize * 1.7f + ascent, text);
            }
        }
    }
}
