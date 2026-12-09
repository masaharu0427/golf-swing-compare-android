package jp.golfswing.compare;

import java.util.LinkedHashMap;
import java.util.Map;

/** Frame-accurate synchronization on a shared 30 fps output timeline (port of timeline.py). */
final class Timeline {
    static final int FPS = 30;
    static final String[] MODES = {"none", "impact", "key", "all"};
    static final String[] MODE_LABELS = {"同期なし", "インパクト（P7）のみ", "P1・P4・P7・P10", "P1〜P10"};

    /** Source time in seconds for every output frame, per side. */
    final double[][] seconds;
    /** Sync point index -> output frame. */
    final Map<Integer, Integer> anchors;

    private Timeline(double[][] seconds, Map<Integer, Integer> anchors) {
        this.seconds = seconds;
        this.anchors = anchors;
    }

    int length() { return seconds[0].length; }

    static int[] points(String mode) {
        switch (mode) {
            case "impact": return new int[]{6};
            case "key": return new int[]{0, 3, 6, 9};
            case "all": return new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
            default: return new int[0];
        }
    }

    private static int ceil(double value) { return (int) Math.ceil(value - 1e-9); }

    /**
     * @param positions frame numbers of P1..P10 for both sides
     * @param rates     frame rate of each side
     * @param bounds    {first, last} usable frame of each side
     * @param pause     position to hold, or -1
     */
    static Timeline build(int[][] positions, double[] rates, int[][] bounds, String mode, double speed,
                          int pause, int pauseSeconds) {
        int[] points = points(mode);
        double[] start = new double[2], end = new double[2];
        double[][] landmarks = new double[2][10];
        for (int s = 0; s < 2; s++) {
            start[s] = bounds[s][0] / rates[s];
            end[s] = bounds[s][1] / rates[s];
            for (int p = 0; p < 10; p++) landmarks[s][p] = positions[s][p] / rates[s];
        }
        double[][] match = new double[2][points.length];
        for (int s = 0; s < 2; s++) {
            for (int k = 0; k < points.length; k++) {
                match[s][k] = landmarks[s][points[k]];
                if (match[s][k] < start[s] || match[s][k] > end[s]) {
                    throw new IllegalArgumentException("同期ポイントを動画の使用範囲内に設定してください。");
                }
                if (k > 0 && match[s][k] - match[s][k - 1] <= 0) {
                    throw new IllegalArgumentException("同期ポイントを時間順に、異なるコマに設定してください。");
                }
            }
        }

        Map<Integer, Integer> anchors = new LinkedHashMap<>();
        double[][] samples;
        if (points.length <= 1) {
            double[] offsets = new double[2];
            int impactFrame = 0;
            if (points.length == 1) {
                double[] lead = {match[0][0] - start[0], match[1][0] - start[1]};
                impactFrame = ceil(Math.max(lead[0], lead[1]) * FPS / speed);
                for (int s = 0; s < 2; s++) offsets[s] = impactFrame * speed / FPS - lead[s];
                anchors.put(points[0], impactFrame);
            }
            double duration = Math.max(offsets[0] + end[0] - start[0], offsets[1] + end[1] - start[1]);
            int count = Math.max(impactFrame, ceil(duration * FPS / speed)) + 1;
            samples = new double[2][count];
            for (int s = 0; s < 2; s++) {
                for (int t = 0; t < count; t++) {
                    double value = start[s] + t * speed / FPS - offsets[s];
                    samples[s][t] = Math.min(end[s], Math.max(start[s], value));
                }
            }
        } else {
            int last = points.length - 1;
            int before = ceil(Math.max(match[0][0] - start[0], match[1][0] - start[1]) * FPS / speed);
            int after = ceil(Math.max(end[0] - match[0][last], end[1] - match[1][last]) * FPS / speed);
            int[] knots = new int[points.length];
            knots[0] = before;
            for (int k = 1; k < points.length; k++) {
                double mean = ((match[0][k] - match[0][k - 1]) + (match[1][k] - match[1][k - 1])) / 2;
                knots[k] = knots[k - 1] + (int) Math.max(1, Math.rint(mean * FPS / speed));
            }
            for (int k = 0; k < points.length; k++) anchors.put(points[k], knots[k]);
            int count = knots[last] + after + 1;
            samples = new double[2][count];
            double[] x = new double[knots.length];
            for (int k = 0; k < knots.length; k++) x[k] = knots[k];
            for (int s = 0; s < 2; s++) {
                Pchip curve = new Pchip(x, match[s]);
                for (int t = 0; t < count; t++) {
                    if (t < before) {
                        samples[s][t] = Math.max(start[s], match[s][0] + (t - before) * speed / FPS);
                    } else if (t <= knots[last]) {
                        samples[s][t] = curve.value(t);
                    } else {
                        samples[s][t] = Math.min(end[s], match[s][last] + (t - knots[last]) * speed / FPS);
                    }
                }
            }
        }

        if (pause >= 0) {
            if (landmarks[0][pause] < start[0] || landmarks[0][pause] > end[0]) {
                throw new IllegalArgumentException("静止するポジションを左動画の使用範囲内に設定してください。");
            }
            Integer anchored = anchors.get(pause);
            int frame;
            if (anchored != null) {
                frame = anchored;
            } else {
                frame = 0;
                double best = Double.POSITIVE_INFINITY;
                for (int t = 0; t < samples[0].length; t++) {
                    double distance = Math.abs(samples[0][t] - landmarks[0][pause]);
                    if (distance < best) { best = distance; frame = t; }
                }
            }
            int hold = FPS * pauseSeconds;
            int count = samples[0].length;
            double[][] held = new double[2][count + hold];
            for (int s = 0; s < 2; s++) {
                System.arraycopy(samples[s], 0, held[s], 0, frame + 1);
                for (int i = 0; i < hold; i++) held[s][frame + 1 + i] = samples[s][frame];
                System.arraycopy(samples[s], frame + 1, held[s], frame + 1 + hold, count - frame - 1);
            }
            samples = held;
            Map<Integer, Integer> shifted = new LinkedHashMap<>();
            for (Map.Entry<Integer, Integer> entry : anchors.entrySet()) {
                int tick = entry.getValue();
                shifted.put(entry.getKey(), tick + (tick > frame ? hold : 0));
            }
            anchors = shifted;
        }
        return new Timeline(samples, anchors);
    }

    /** Shape-preserving piecewise cubic Hermite interpolation, matching scipy's PchipInterpolator. */
    static final class Pchip {
        private final double[] x, y, d;

        Pchip(double[] x, double[] y) {
            this.x = x;
            this.y = y;
            int n = x.length;
            d = new double[n];
            double[] h = new double[n - 1], m = new double[n - 1];
            for (int k = 0; k < n - 1; k++) {
                h[k] = x[k + 1] - x[k];
                m[k] = (y[k + 1] - y[k]) / h[k];
            }
            if (n == 2) {
                d[0] = d[1] = m[0];
                return;
            }
            for (int k = 1; k < n - 1; k++) {
                double a = m[k - 1], b = m[k];
                if (Math.signum(a) != Math.signum(b) || a == 0 || b == 0) {
                    d[k] = 0;
                } else {
                    double w1 = 2 * h[k] + h[k - 1], w2 = h[k] + 2 * h[k - 1];
                    d[k] = (w1 + w2) / (w1 / a + w2 / b);
                }
            }
            d[0] = edge(h[0], h[1], m[0], m[1]);
            d[n - 1] = edge(h[n - 2], h[n - 3], m[n - 2], m[n - 3]);
        }

        private static double edge(double h0, double h1, double m0, double m1) {
            double value = ((2 * h0 + h1) * m0 - h0 * m1) / (h0 + h1);
            if (Math.signum(value) != Math.signum(m0)) return 0;
            if (Math.signum(m0) != Math.signum(m1) && Math.abs(value) > 3 * Math.abs(m0)) return 3 * m0;
            return value;
        }

        double value(double t) {
            int k = 0;
            while (k < x.length - 2 && t > x[k + 1]) k++;
            double h = x[k + 1] - x[k];
            double s = (t - x[k]) / h;
            double s2 = s * s, s3 = s2 * s;
            double h00 = 2 * s3 - 3 * s2 + 1, h10 = s3 - 2 * s2 + s, h01 = -2 * s3 + 3 * s2, h11 = s3 - s2;
            return h00 * y[k] + h10 * h * d[k] + h01 * y[k + 1] + h11 * h * d[k + 1];
        }
    }
}
