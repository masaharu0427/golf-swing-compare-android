package jp.golfswing.compare;

import android.graphics.Bitmap;
import android.util.Log;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Two passes like pose.py: a coarse pass (about 25 samples per second) over the selected range
 * finds the swing, then a dense pass over every frame of the swing refines all ten positions.
 */
final class PoseTracker {
    private static final int COARSE_RATE = 25;
    private static final int DENSE_MAX_RATE = 120;
    private static final float VISIBILITY = 0.45f;
    private static final int DETECT_SIDE = 640;

    private PoseTracker() {}

    static int[] estimate(VideoClip clip, int start, int end, boolean rear, boolean leftHanded,
                          IntConsumer progress) throws Exception {
        int stride = (int) Math.max(1, Math.rint(clip.fps / COARSE_RATE));
        int[] frames = range(start, end, stride);
        if (frames.length < 20) throw new IllegalArgumentException("骨格解析には、スイング全体を含む長めの使用範囲が必要です。");
        double rate = clip.fps / stride;
        SwingInference.Track coarseTrack = SwingInference.fill(frames,
                track(clip, frames, leftHanded, value -> progress.accept(value * 60 / 100)), rate, true);
        int[] coarse = SwingInference.infer(coarseTrack.frames, coarseTrack.hands, rear, rate);

        int denseStride = (int) Math.max(1, Math.rint(clip.fps / DENSE_MAX_RATE));
        int margin = (int) Math.rint(clip.fps * 0.3);
        int first = Math.max(start, coarse[0] - margin), last = Math.min(end, coarse[9] + margin);
        int[] dense = range(first, last, denseStride);
        if (denseStride >= stride || dense.length < 20) {
            progress.accept(100);
            return coarse;
        }
        try {
            double denseRate = clip.fps / denseStride;
            SwingInference.Track denseTrack = SwingInference.fill(dense,
                    track(clip, dense, leftHanded, value -> progress.accept(60 + value * 40 / 100)), denseRate, false);
            int[] refined = SwingInference.infer(denseTrack.frames, denseTrack.hands, rear, denseRate);
            progress.accept(100);
            return refined;
        } catch (IllegalArgumentException ignored) {
            progress.accept(100);
            return coarse;
        }
    }

    private static int[] range(int first, int last, int step) {
        int count = last < first ? 0 : (last - first) / step + 1;
        int[] values = new int[count];
        for (int i = 0; i < count; i++) values[i] = first + i * step;
        return values;
    }

    /** Hand position relative to the shoulders, in torso lengths; NaN rows where no pose was found. */
    private static double[][] track(VideoClip clip, int[] frames, boolean leftHanded, IntConsumer progress)
            throws Exception {
        try {
            return track(clip, frames, leftHanded, progress, true);
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            Log.w("GolfCompare", "Sequential decode failed; using the compatibility reader.", failure);
            return track(clip, frames, leftHanded, progress, false);
        }
    }

    private static double[][] track(VideoClip clip, int[] frames, boolean leftHanded, IntConsumer progress,
                                    boolean sequential) throws Exception {
        int lead = leftHanded ? 16 : 15, trail = leftHanded ? 15 : 16;
        double[][] values = new double[frames.length][3];
        for (double[] row : values) java.util.Arrays.fill(row, Double.NaN);
        double scale = Math.min(1.0, (double) DETECT_SIDE / Math.max(clip.originalWidth, clip.originalHeight));
        int width = Math.max(2, ((int) (clip.originalWidth * scale)) & ~1);
        int height = Math.max(2, ((int) (clip.originalHeight * scale)) & ~1);
        double aspect = (double) width / height;
        BaseOptions base = BaseOptions.builder().setModelAssetPath("pose_landmarker_heavy.task").build();
        PoseLandmarker.PoseLandmarkerOptions options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(base).setRunningMode(RunningMode.VIDEO).setNumPoses(1)
                .setMinPoseDetectionConfidence(.45f).setMinTrackingConfidence(.45f).build();
        long lastMs = -1;
        try (VideoClip.FrameReader reader = clip.openFrames(clip.timeUs(frames[0]), width, height, sequential);
             PoseLandmarker detector = PoseLandmarker.createFromOptions(clip.context, options)) {
            for (int row = 0; row < frames.length; row++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                long timeUs = clip.timeUs(frames[row]);
                long ms = Math.max(lastMs + 1, timeUs / 1000);
                lastMs = ms;
                Bitmap bitmap = reader.frame(timeUs);
                List<List<NormalizedLandmark>> landmarks;
                try (MPImage image = new BitmapImageBuilder(bitmap).build()) {
                    landmarks = detector.detectForVideo(image, ms).landmarks();
                } finally {
                    bitmap.recycle();
                }
                if (row % 5 == 0 || row == frames.length - 1) progress.accept((row + 1) * 100 / frames.length);
                if (landmarks.isEmpty()) continue;
                List<NormalizedLandmark> marks = landmarks.get(0);
                if (marks.size() < 25) continue;
                boolean bodyVisible = true;
                for (int index : new int[]{11, 12, 23, 24}) bodyVisible &= visibility(marks.get(index)) >= VISIBILITY;
                if (!bodyVisible) continue;
                double[] hand = new double[3];
                int hands = 0;
                for (int index : new int[]{lead, trail}) {
                    NormalizedLandmark mark = marks.get(index);
                    if (visibility(mark) < VISIBILITY) continue;
                    double[] point = point(mark, aspect);
                    for (int axis = 0; axis < 3; axis++) hand[axis] += point[axis];
                    hands++;
                }
                if (hands == 0) continue;
                double[] shoulder = mid(point(marks.get(11), aspect), point(marks.get(12), aspect));
                double[] hip = mid(point(marks.get(23), aspect), point(marks.get(24), aspect));
                double torso = Math.max(Math.hypot(shoulder[0] - hip[0], shoulder[1] - hip[1]), 0.03);
                for (int axis = 0; axis < 3; axis++) values[row][axis] = (hand[axis] / hands - shoulder[axis]) / torso;
            }
        }
        return values;
    }

    private static float visibility(NormalizedLandmark mark) {
        return mark.visibility().orElse(1f);
    }

    private static double[] point(NormalizedLandmark mark, double aspect) {
        return new double[]{mark.x() * aspect, mark.y(), mark.z() * aspect};
    }

    private static double[] mid(double[] a, double[] b) {
        return new double[]{(a[0] + b[0]) / 2, (a[1] + b[1]) / 2, (a[2] + b[2]) / 2};
    }
}
