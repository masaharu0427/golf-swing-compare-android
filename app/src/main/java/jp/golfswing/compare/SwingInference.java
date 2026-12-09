package jp.golfswing.compare;

/** Estimate P1..P10 from a hand trajectory (port of pose.py, without the video and pose parts). */
final class SwingInference {
    static final double SHOULDER_LEVEL = 0.18;

    private SwingInference() {}

    /** Result of {@link #fill}: the frames that were kept and the smoothed hand track. */
    static final class Track {
        final int[] frames;
        final double[][] hands;

        Track(int[] frames, double[][] hands) {
            this.frames = frames;
            this.hands = hands;
        }
    }

    /** Interpolate short gaps and smooth. values rows are NaN where no pose was found. */
    static Track fill(int[] frames, double[][] values, double rate, boolean strict) {
        int n = frames.length;
        int[] good = new int[n];
        int count = 0;
        for (int i = 0; i < n; i++) if (!Double.isNaN(values[i][0])) good[count++] = i;
        int maxGap = strict ? (int) Math.max(4, Math.rint(rate * 0.16)) : (int) Math.max(6, Math.rint(rate * 0.25));
        int largest = 0;
        for (int i = 1; i < count; i++) largest = Math.max(largest, good[i] - good[i - 1]);
        if (count < Math.max(20, n * 0.7) || largest > maxGap) {
            throw new IllegalArgumentException("骨格を十分に検出できませんでした。手動でポジションを設定できます。");
        }
        int first = good[0], last = good[count - 1];
        int length = last - first + 1;
        double[][] hands = new double[length][3];
        for (int axis = 0; axis < 3; axis++) {
            double[] column = new double[length];
            int g = 0;
            for (int i = 0; i < length; i++) {
                int sample = first + i;
                while (g < count - 1 && good[g + 1] <= sample) g++;
                if (good[g] == sample || g == count - 1) {
                    column[i] = values[good[g]][axis];
                } else {
                    double fraction = (double) (sample - good[g]) / (good[g + 1] - good[g]);
                    column[i] = values[good[g]][axis] + fraction * (values[good[g + 1]][axis] - values[good[g]][axis]);
                }
            }
            column = gaussian(column, Math.max(1.0, 0.035 * rate));
            for (int i = 0; i < length; i++) hands[i][axis] = column[i];
        }
        int[] kept = new int[length];
        for (int i = 0; i < length; i++) kept[i] = frames[first + i];
        return new Track(kept, hands);
    }

    /** scipy.ndimage.gaussian_filter1d with mode="reflect" and truncate=4. */
    static double[] gaussian(double[] input, double sigma) {
        int radius = (int) (4.0 * sigma + 0.5);
        double[] weights = new double[2 * radius + 1];
        double sum = 0;
        for (int i = -radius; i <= radius; i++) {
            weights[i + radius] = Math.exp(-0.5 * i * i / (sigma * sigma));
            sum += weights[i + radius];
        }
        for (int i = 0; i < weights.length; i++) weights[i] /= sum;
        int n = input.length;
        double[] output = new double[n];
        for (int i = 0; i < n; i++) {
            double value = 0;
            for (int j = -radius; j <= radius; j++) value += weights[j + radius] * input[reflect(i + j, n)];
            output[i] = value;
        }
        return output;
    }

    private static int reflect(int index, int n) {
        if (n == 1) return 0;
        int period = 2 * n;
        index = Math.floorMod(index, period);
        return index < n ? index : period - 1 - index;
    }

    private static int first(boolean[] mask, int begin, int end) {
        for (int i = Math.max(0, begin); i < Math.min(end, mask.length); i++) if (mask[i]) return i;
        return -1;
    }

    private static int argmin(double[] values, int begin, int end) {
        int best = begin;
        for (int i = begin + 1; i < end; i++) if (values[i] < values[best]) best = i;
        return best;
    }

    /**
     * Return frame numbers of P1..P10. hands[i][1] is the hand height below the shoulder line in
     * torso lengths (positive = lower). Address is about +1, the top about -0.5.
     */
    static int[] infer(int[] indexes, double[][] hands, boolean rear, double rate) {
        int count = indexes.length;
        double[] height = new double[count];
        boolean[] above = new boolean[count];
        boolean[] low = new boolean[count];
        for (int i = 0; i < count; i++) {
            height[i] = hands[i][1];
            above[i] = height[i] < SHOULDER_LEVEL;
            low[i] = height[i] > 0.5;
        }
        double[] speed = new double[count];
        for (int i = 0; i < count; i++) {
            double dx, dy;
            if (count == 1) {
                dx = dy = 0;
            } else if (i == 0) {
                dx = hands[1][0] - hands[0][0]; dy = hands[1][1] - hands[0][1];
            } else if (i == count - 1) {
                dx = hands[i][0] - hands[i - 1][0]; dy = hands[i][1] - hands[i - 1][1];
            } else {
                dx = (hands[i + 1][0] - hands[i - 1][0]) / 2; dy = (hands[i + 1][1] - hands[i - 1][1]) / 2;
            }
            speed[i] = Math.hypot(dx, dy);
        }
        int stillRun = (int) Math.max(2, Math.rint(rate * 0.12));

        int search = 1;
        while (search < count) {
            int rise = first(above, search, count);
            if (rise < 0) break;
            int backDown = first(low, rise, count);
            if (backDown < 0) break;
            search = backDown + 1;
            int top = argmin(height, rise, backDown);

            int best = rise, settled = 0;
            for (int i = rise - 1; i >= 0; i--) {
                if (height[i] > height[best] + 0.02) {
                    best = i;
                    settled = 0;
                } else if (height[i] < height[best] - 0.04) {
                    break;
                } else {
                    settled++;
                    if (settled >= stillRun * 2) break;
                }
            }
            int address = -1;
            for (int i = best; i < rise; i++) if (height[i] >= height[best] - 0.02) address = i;
            if (address < 0) continue;
            double hAddress = height[address], hTop = height[top];
            if (hAddress - hTop < 0.55 || top - address < 4) continue;

            int followRise = first(above, backDown, count);
            if (followRise <= 0) followRise = count;
            double[] weights = rear ? new double[]{0.5, 1.5, 0.10} : new double[]{1, 1.2, 0.05};
            double[] distance = new double[count];
            for (int i = 0; i < count; i++) {
                double total = 0;
                for (int axis = 0; axis < 3; axis++) {
                    double value = (hands[i][axis] - hands[address][axis]) * weights[axis];
                    total += value * value;
                }
                distance[i] = Math.sqrt(total);
            }
            int impact = -1;
            for (int i = top + 1; i < followRise; i++) {
                if (height[i] < hAddress - 0.35) continue;
                if (impact < 0 || distance[i] < distance[impact]) impact = i;
            }
            if (impact < 0) continue;
            if (distance[impact] > 0.85 || impact >= count - 3) continue;

            double level2 = hTop + 0.8 * (hAddress - hTop);
            double level3 = hTop + 0.35 * (hAddress - hTop);
            boolean[] atOrBelow2 = new boolean[count], atOrBelow3 = new boolean[count];
            boolean[] atOrAbove2 = new boolean[count], atOrAbove3 = new boolean[count];
            for (int i = 0; i < count; i++) {
                atOrBelow2[i] = height[i] <= level2;
                atOrBelow3[i] = height[i] <= level3;
                atOrAbove2[i] = height[i] >= level2;
                atOrAbove3[i] = height[i] >= level3;
            }
            int p3 = orElse(first(atOrBelow3, address + 1, top), (address + top) / 2);
            int p2 = orElse(first(atOrBelow2, address + 1, p3), (address + p3) / 2);
            int p5 = orElse(first(atOrAbove3, top + 1, impact), (top + impact) / 2);
            int p6 = orElse(first(atOrAbove2, p5 + 1, impact), (p5 + impact) / 2);
            int p8 = first(atOrBelow2, impact + 1, count);
            int p9 = first(atOrBelow3, (p8 > 0 ? p8 : impact) + 1, count);
            if (p8 < 0 || p9 < 0) continue;

            int followTop = argmin(height, p9, count);
            double fastest = 0;
            for (int i = address; i <= p9 && i < count; i++) fastest = Math.max(fastest, speed[i]);
            int p10 = -1;
            for (int i = p9 + 1; i < count - stillRun + 1 && p10 < 0; i++) {
                boolean still = true;
                for (int j = i; j < i + stillRun; j++) still &= speed[j] < 0.08 * fastest;
                if (still) p10 = i;
            }
            if (p10 < 0 || p10 > followTop + stillRun * 3) p10 = followTop;

            int[] points = {address, p2, p3, top, p5, p6, impact, p8, p9, p10};
            for (int i = 1; i < 10; i++) points[i] = Math.max(points[i], points[i - 1] + 1);
            if (points[9] >= count) continue;
            int[] result = new int[10];
            for (int i = 0; i < 10; i++) result[i] = indexes[points[i]];
            return result;
        }
        throw new IllegalArgumentException("トップとインパクトを推定できませんでした。使用範囲を見直すか、手動で設定してください。");
    }

    private static int orElse(int value, int fallback) { return value > 0 ? value : fallback; }
}
