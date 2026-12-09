package jp.golfswing.compare;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import java.io.File;

/**
 * A video copied into the app's own storage. Frame numbers are counted on a constant frame rate
 * (the average rate of the file, at most 120 fps), like the normalized clip of the web version.
 */
final class VideoClip {
    static final int MAX_SECONDS = 30;
    static final int MAX_DECODE_SIDE = 960;

    final Context context;
    final File file;
    final Uri uri;
    final String name;
    final int width, height;                 // decode size in display orientation (long side <= 960)
    final int originalWidth, originalHeight; // display orientation
    final int rotation;
    final double fps;
    final int frames;
    final long durationUs;

    VideoClip(Context context, File file, String name) {
        this.context = context.getApplicationContext();
        this.file = file;
        this.uri = Uri.fromFile(file);
        this.name = name == null ? "" : name;
        long count;
        long durationMs;
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            reader.setDataSource(file.getPath());
            if (!"yes".equals(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))) {
                throw new IllegalArgumentException("動画として読み込めませんでした。スマホやカメラで撮影した動画ファイルを選んでください。");
            }
            durationMs = parse(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            int sourceWidth = (int) parse(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int sourceHeight = (int) parse(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            String rotationValue = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            rotation = rotationValue == null ? 0 : Math.floorMod(Integer.parseInt(rotationValue), 360);
            boolean swapped = rotation == 90 || rotation == 270;
            originalWidth = swapped ? sourceHeight : sourceWidth;
            originalHeight = swapped ? sourceWidth : sourceHeight;
            count = parse(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT));
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("動画として読み込めませんでした。スマホやカメラで撮影した動画ファイルを選んでください。", error);
        }
        if (durationMs <= 0 || originalWidth <= 0 || originalHeight <= 0) {
            throw new IllegalArgumentException("動画の長さや大きさを読み取れませんでした。");
        }
        if (durationMs > MAX_SECONDS * 1000L + 500) {
            throw new IllegalArgumentException("1本あたり30秒以内の動画を選んでください。使う部分だけを切り出してからお試しください。");
        }
        if ((long) originalWidth * originalHeight > 3840L * 2160 || Math.max(originalWidth, originalHeight) > 4096) {
            throw new IllegalArgumentException("最大4Kまでの動画を選んでください。");
        }
        double rate = count > 0 ? count * 1000.0 / durationMs : readFrameRate(file);
        if (!Double.isFinite(rate) || rate < 1) rate = readFrameRate(file);
        fps = Math.min(120, rate);
        frames = (int) Math.max(1, count > 0 && rate <= 120 ? count : Math.floor(durationMs * fps / 1000));
        if (frames < 10) throw new IllegalArgumentException("映像を読み込めませんでした。10コマ以上の動画を選んでください。");
        durationUs = durationMs * 1000;
        double scale = Math.min(1.0, (double) MAX_DECODE_SIDE / Math.max(originalWidth, originalHeight));
        width = Math.max(2, ((int) (originalWidth * scale)) & ~1);
        height = Math.max(2, ((int) (originalHeight * scale)) & ~1);
    }

    private static long parse(String value) {
        if (value == null) return 0;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private static double readFrameRate(File file) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getPath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/") && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    return Math.max(1, format.getInteger(MediaFormat.KEY_FRAME_RATE));
                }
            }
        } catch (Exception ignored) {
            // Fall back to 30 fps.
        } finally {
            extractor.release();
        }
        return 30;
    }

    /** Presentation time of a frame number. */
    long timeUs(int frame) {
        return Math.max(0, Math.min(durationUs - 1, Math.round(frame * 1_000_000.0 / fps)));
    }

    MediaMetadataRetriever open() {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(file.getPath());
            return reader;
        } catch (RuntimeException error) {
            try { reader.close(); } catch (Exception ignored) { }
            throw error;
        }
    }

    /** One frame at the decode size, for previews and stills. */
    Bitmap frame(MediaMetadataRetriever reader, int frame) {
        return frameAtTime(reader, timeUs(frame), width, height);
    }

    static Bitmap frameAtTime(MediaMetadataRetriever reader, long timeUs, int width, int height) {
        Bitmap bitmap = reader.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, width, height);
        if (bitmap == null) throw new IllegalStateException("映像のコマを取得できませんでした。");
        if (bitmap.getWidth() == width && bitmap.getHeight() == height
                && bitmap.getConfig() == Bitmap.Config.ARGB_8888) return bitmap;
        Bitmap resized = Bitmap.createScaledBitmap(bitmap, width, height, true);
        if (resized.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap copy = resized.copy(Bitmap.Config.ARGB_8888, false);
            if (resized != bitmap) resized.recycle();
            resized = copy;
        }
        if (resized != bitmap) bitmap.recycle();
        return resized;
    }

    /** Frames in increasing time order; the fast reader decodes sequentially, the other seeks each frame. */
    FrameReader openFrames(long startUs, int width, int height, boolean sequential) throws Exception {
        if (sequential) return new SequentialFrames(this, startUs, width, height);
        MediaMetadataRetriever reader = open();
        return new FrameReader() {
            @Override public Bitmap frame(long timeUs) { return frameAtTime(reader, timeUs, width, height); }
            @Override public void close() throws Exception { reader.close(); }
        };
    }

    interface FrameReader extends AutoCloseable {
        /** A new bitmap the caller owns. Times must not decrease. */
        Bitmap frame(long timeUs) throws Exception;
    }
}
