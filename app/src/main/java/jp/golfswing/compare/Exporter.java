package jp.golfswing.compare;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.IntConsumer;

/** Comparison MP4 and still images (port of render_mp4, repeat_mp4 and render_stills). */
final class Exporter {
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    static final String FOLDER = "GolfCompare";

    private Exporter() {}

    /** Encode the comparison into a temporary MP4 and return it. */
    static File renderMp4(Context context, VideoClip[] clips, Composer composer, Timeline timeline, int repeat,
                          IntConsumer progress) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(AVC, composer.width, composer.height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        long bitrate = Math.max(2_000_000L, (long) composer.width * composer.height * Timeline.FPS / 5);
        format.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(40_000_000L, bitrate));
        format.setInteger(MediaFormat.KEY_FRAME_RATE, Timeline.FPS);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        String encoder = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
        if (encoder == null) {
            throw new IOException("この端末ではこの大きさのMP4を作成できません。出力画質を「標準」にしてお試しください。");
        }
        File single = File.createTempFile("comparison-", ".mp4", context.getCacheDir());
        boolean done = false;
        try {
            try {
                encode(single, clips, composer, timeline, format, encoder, true, progress, repeat > 1 ? 95 : 100);
            } catch (InterruptedException cancelled) {
                throw cancelled;
            } catch (Exception failure) {
                Log.w("GolfCompare", "Sequential export failed; using the compatibility reader.", failure);
                progress.accept(-1);
                encode(single, clips, composer, timeline, format, encoder, false, progress, repeat > 1 ? 95 : 100);
            }
            if (repeat <= 1) {
                done = true;
                return single;
            }
            File repeated = File.createTempFile("comparison-", ".mp4", context.getCacheDir());
            try {
                repeat(single, repeated, repeat, timeline.length() * 1_000_000L / Timeline.FPS);
            } catch (Exception failure) {
                if (!repeated.delete()) repeated.deleteOnExit();
                throw failure;
            }
            progress.accept(100);
            return repeated;
        } finally {
            if (!done && !single.delete()) single.deleteOnExit();
        }
    }

    private static void encode(File file, VideoClip[] clips, Composer composer, Timeline timeline, MediaFormat format,
                               String encoderName, boolean sequential, IntConsumer progress, int share)
            throws Exception {
        int count = timeline.length();
        int[][] indexes = new int[2][count];
        for (int side = 0; side < 2; side++) {
            for (int t = 0; t < count; t++) {
                int index = (int) Math.rint(timeline.seconds[side][t] * clips[side].fps);
                indexes[side][t] = Math.max(0, Math.min(clips[side].frames - 1, index));
            }
        }
        Bitmap backing = Bitmap.createBitmap(composer.width, composer.height, Bitmap.Config.ARGB_8888);
        Bitmap[] current = new Bitmap[2];
        int[] currentIndex = {-1, -1};
        try (VideoClip.FrameReader left = clips[0].openFrames(clips[0].timeUs(indexes[0][0]),
                clips[0].width, clips[0].height, sequential);
             VideoClip.FrameReader right = clips[1].openFrames(clips[1].timeUs(indexes[1][0]),
                     clips[1].width, clips[1].height, sequential);
             Encoder encoder = new Encoder(encoderName, format, file, composer.width, composer.height)) {
            VideoClip.FrameReader[] readers = {left, right};
            Canvas canvas = new Canvas(backing);
            int[] rgb = new int[composer.width * composer.height];
            for (int t = 0; t < count; t++) {
                checkCancelled();
                for (int side = 0; side < 2; side++) {
                    int index = indexes[side][t];
                    if (index == currentIndex[side]) continue;
                    if (index < currentIndex[side]) throw new IOException("Frame order went backwards");
                    Bitmap next = readers[side].frame(clips[side].timeUs(index));
                    if (current[side] != null) current[side].recycle();
                    current[side] = next;
                    currentIndex[side] = index;
                }
                composer.draw(canvas, current);
                backing.getPixels(rgb, 0, composer.width, 0, 0, composer.width, composer.height);
                encoder.convert(rgb);
                encoder.write(t * 1_000_000L / Timeline.FPS, false);
                if (t % 5 == 0 || t == count - 1) progress.accept((t + 1) * share / count);
            }
            encoder.write(count * 1_000_000L / Timeline.FPS, true);
        } finally {
            backing.recycle();
            for (Bitmap bitmap : current) if (bitmap != null) bitmap.recycle();
        }
    }

    /** Play the same comparison several times in a row inside one MP4, without re-encoding. */
    private static void repeat(File source, File target, int times, long loopUs) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            extractor.setDataSource(source.getPath());
            extractor.selectTrack(0);
            MediaFormat format = extractor.getTrackFormat(0);
            int capacity = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                    ? Math.max(1 << 20, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)) : 8 << 20;
            ByteBuffer buffer = ByteBuffer.allocate(capacity);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            muxer = new MediaMuxer(target.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int track = muxer.addTrack(format);
            muxer.start();
            started = true;
            for (int loop = 0; loop < times; loop++) {
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                for (;;) {
                    buffer.clear();
                    int size = extractor.readSampleData(buffer, 0);
                    if (size < 0) break;
                    int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    info.set(0, size, extractor.getSampleTime() + loop * loopUs, flags);
                    muxer.writeSampleData(track, buffer, info);
                    extractor.advance();
                }
            }
        } finally {
            extractor.release();
            if (muxer != null) {
                try {
                    if (started) muxer.stop();
                } finally {
                    muxer.release();
                }
            }
        }
    }

    /** Compose one position of both videos at the export size. */
    static Bitmap still(VideoClip[] clips, Composer composer, int[] frames) {
        Bitmap[] pictures = new Bitmap[2];
        try {
            for (int side = 0; side < 2; side++) {
                try (MediaMetadataRetriever reader = clips[side].open()) {
                    pictures[side] = clips[side].frame(reader, frames[side]);
                } catch (IOException error) {
                    throw new IllegalStateException("動画を開けませんでした。", error);
                }
            }
            return composer.compose(pictures);
        } finally {
            for (Bitmap bitmap : pictures) if (bitmap != null) bitmap.recycle();
        }
    }

    static String timestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    static Uri savePng(Context context, Bitmap bitmap, String name, String subfolder) throws Exception {
        return store(context, name + ".png", "image/png",
                Environment.DIRECTORY_PICTURES + "/" + FOLDER + (subfolder == null ? "" : "/" + subfolder),
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), stream -> {
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw new IOException("画像を保存できませんでした。");
                });
    }

    static Uri saveVideo(Context context, File file) throws Exception {
        return store(context, "golf-comparison_" + timestamp() + ".mp4", "video/mp4",
                Environment.DIRECTORY_MOVIES + "/" + FOLDER,
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), stream -> {
                    try (InputStream input = new FileInputStream(file)) {
                        byte[] buffer = new byte[1 << 16];
                        for (int read; (read = input.read(buffer)) > 0; ) stream.write(buffer, 0, read);
                    }
                });
    }

    private interface Output { void write(OutputStream stream) throws Exception; }

    private static Uri store(Context context, String name, String mime, String folder, Uri collection, Output writer)
            throws Exception {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, values);
        if (uri == null) throw new IOException("保存先を開けませんでした。");
        boolean complete = false;
        try {
            try (OutputStream stream = resolver.openOutputStream(uri)) {
                if (stream == null) throw new IOException("ファイルを開けませんでした。");
                writer.write(stream);
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            complete = true;
            return uri;
        } finally {
            if (!complete) resolver.delete(uri, null, null);
        }
    }

    private static void checkCancelled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    /** H.264 encoder fed with RGB pixels (from GolfSwing-Android). */
    private static final class Encoder implements AutoCloseable {
        private final MediaCodec codec;
        private final MediaMuxer muxer;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final int width, height;
        private final byte[] y, u, v;
        private int track = -1;

        Encoder(String name, MediaFormat format, File file, int width, int height) throws IOException {
            this.width = width;
            this.height = height;
            y = new byte[width * height];
            u = new byte[y.length / 4];
            v = new byte[u.length];
            codec = MediaCodec.createByCodecName(name);
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                muxer = new MediaMuxer(file.toString(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (Exception failure) {
                codec.release();
                throw failure;
            }
        }

        void convert(int[] rgb) {
            for (int row = 0, i = 0, c = 0; row < height; row++) {
                for (int col = 0; col < width; col++, i++) {
                    int pixel = rgb[i], r = Color.red(pixel), g = Color.green(pixel), b = Color.blue(pixel);
                    y[i] = (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
                    if ((row & 1) == 0 && (col & 1) == 0) {
                        int p1 = rgb[i + 1], p2 = rgb[i + width], p3 = rgb[i + width + 1];
                        r = (r + Color.red(p1) + Color.red(p2) + Color.red(p3)) / 4;
                        g = (g + Color.green(p1) + Color.green(p2) + Color.green(p3)) / 4;
                        b = (b + Color.blue(p1) + Color.blue(p2) + Color.blue(p3)) / 4;
                        u[c] = (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                        v[c++] = (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                    }
                }
            }
        }

        void write(long pts, boolean eos) throws Exception {
            int input = -1;
            for (int attempts = 0; input < 0 && attempts < 250; attempts++) {
                checkCancelled();
                input = codec.dequeueInputBuffer(10_000);
                if (input < 0) drain(0);
            }
            if (input < 0) throw new IOException("動画の書き出しがタイムアウトしました。");
            if (eos) {
                codec.queueInputBuffer(input, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                for (int attempts = 0; attempts < 250; attempts++) {
                    checkCancelled();
                    if (drain(10_000)) return;
                }
                throw new IOException("動画の終了を書き込めませんでした。");
            }
            Image image = codec.getInputImage(input);
            if (image == null) throw new IOException("この端末で動画エンコーダーの入力画像を取得できませんでした。");
            Image.Plane[] planes = image.getPlanes();
            copy(planes[0], y, width, height);
            copy(planes[1], u, width / 2, height / 2);
            copy(planes[2], v, width / 2, height / 2);
            codec.queueInputBuffer(input, 0, y.length + u.length + v.length, pts, 0);
            drain(0);
        }

        private static void copy(Image.Plane plane, byte[] data, int width, int height) {
            ByteBuffer buffer = plane.getBuffer();
            int start = buffer.position(), row = plane.getRowStride(), stride = plane.getPixelStride();
            for (int i = 0; i < height; i++) {
                if (stride == 1) {
                    buffer.position(start + i * row);
                    buffer.put(data, i * width, width);
                } else {
                    for (int j = 0; j < width; j++) buffer.put(start + i * row + j * stride, data[i * width + j]);
                }
            }
        }

        private boolean drain(long timeout) {
            for (;;) {
                int index = codec.dequeueOutputBuffer(info, timeout);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    continue;
                }
                if (index < 0) continue;
                ByteBuffer buffer = codec.getOutputBuffer(index);
                if (buffer != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    buffer.position(info.offset);
                    buffer.limit(info.offset + info.size);
                    muxer.writeSampleData(track, buffer, info);
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            }
        }

        @Override public void close() {
            try {
                codec.release();
            } finally {
                try {
                    if (track >= 0) muxer.stop();
                } finally {
                    muxer.release();
                }
            }
        }
    }
}
