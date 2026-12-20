package com.quickchat.app;

import java.util.Arrays;

/**
 * Finds a sheet of paper / a document in a small grey image (pure Java, no OpenCV).
 * Idea: split the picture into "bright" and "dark" with Otsu, take the biggest blob, and look at its
 * four extreme corners. The blob must be big enough, fairly rectangular and must not run off the picture.
 */
public final class DocScanner {
    private DocScanner() {
    }

    /** @return corners {x0,y0,...} as TL, TR, BR, BL in grid pixels, or null when no document is seen. */
    public static float[] detect(byte[] g, int w, int h) {
        if (w < 16 || h < 16) return null;
        int[] blur = blur(g, w, h);
        int[] grad = gradient(blur, w, h);
        int t = otsu(blur);
        float[] best = null;
        float bestScore = 0f;
        // several thresholds (shadow / uneven light moves the paper's real edge), bright and dark paper
        int[] offs = {0, -18, 18, -36};
        for (int pol = 0; pol < 2; pol++) {
            boolean bright = pol == 0;
            for (int off : offs) {
                int th = Math.max(8, Math.min(247, t + off));
                boolean[] mask = new boolean[w * h];
                for (int i = 0; i < mask.length; i++) mask[i] = bright ? blur[i] > th : blur[i] <= th;
                Cand c = biggestBlob(mask, grad, w, h);
                if (c == null) continue;
                float score = c.score * (bright ? 1f : 0.85f);
                if (score > bestScore) {
                    bestScore = score;
                    best = c.quad;
                }
            }
        }
        return best;
    }

    private static int[] blur(byte[] g, int w, int h) {
        int[] tmp = new int[w * h];
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int a = g[y * w + Math.max(0, x - 1)] & 0xFF, b = g[y * w + x] & 0xFF,
                        c = g[y * w + Math.min(w - 1, x + 1)] & 0xFF;
                tmp[y * w + x] = a + 2 * b + c;
            }
        }
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - 1), y1 = Math.min(h - 1, y + 1);
            for (int x = 0; x < w; x++) {
                out[y * w + x] = (tmp[y0 * w + x] + 2 * tmp[y * w + x] + tmp[y1 * w + x]) >> 4;
            }
        }
        return out;
    }

    /** Sobel magnitude / 4 (0..~255): how sharp the brightness changes at each pixel. */
    private static int[] gradient(int[] v, int w, int h) {
        int[] o = new int[w * h];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                int gx = -v[i - w - 1] + v[i - w + 1] - 2 * v[i - 1] + 2 * v[i + 1] - v[i + w - 1] + v[i + w + 1];
                int gy = -v[i - w - 1] - 2 * v[i - w] - v[i - w + 1] + v[i + w - 1] + 2 * v[i + w] + v[i + w + 1];
                o[i] = (Math.abs(gx) + Math.abs(gy)) >> 2;
            }
        }
        return o;
    }

    private static int otsu(int[] v) {
        int[] hist = new int[256];
        for (int a : v) hist[a]++;
        long total = v.length, sum = 0;
        for (int i = 0; i < 256; i++) sum += (long) i * hist[i];
        long wb = 0, sb = 0;
        double max = -1;
        int th = 128;
        for (int i = 0; i < 256; i++) {
            wb += hist[i];
            if (wb == 0) continue;
            long wf = total - wb;
            if (wf == 0) break;
            sb += (long) i * hist[i];
            double mb = (double) sb / wb, mf = (double) (sum - sb) / wf;
            double between = (double) wb * wf * (mb - mf) * (mb - mf);
            if (between > max) {
                max = between;
                th = i;
            }
        }
        return th;
    }

    private static final class Cand {
        float[] quad;
        float score;
    }

    private static Cand biggestBlob(boolean[] mask, int[] grad, int w, int h) {
        boolean[] seen = new boolean[w * h];
        int[] stack = new int[w * h];
        int[] best = null;
        int bestN = 0;
        int[] cur = new int[w * h];
        for (int s = 0; s < mask.length; s++) {
            if (!mask[s] || seen[s]) continue;
            int sp = 0, n = 0;
            stack[sp++] = s;
            seen[s] = true;
            while (sp > 0) {
                int p = stack[--sp];
                cur[n++] = p;
                int x = p % w, y = p / w;
                if (x > 0 && mask[p - 1] && !seen[p - 1]) { seen[p - 1] = true; stack[sp++] = p - 1; }
                if (x < w - 1 && mask[p + 1] && !seen[p + 1]) { seen[p + 1] = true; stack[sp++] = p + 1; }
                if (y > 0 && mask[p - w] && !seen[p - w]) { seen[p - w] = true; stack[sp++] = p - w; }
                if (y < h - 1 && mask[p + w] && !seen[p + w]) { seen[p + w] = true; stack[sp++] = p + w; }
            }
            if (n > bestN) {
                bestN = n;
                best = Arrays.copyOf(cur, n);
            }
        }
        if (best == null || bestN < w * h * 0.12f) return null;

        boolean[] in = new boolean[w * h];
        for (int p : best) in[p] = true;
        // how much of the blob sits on the picture edge (a wall / table behind everything does)
        int onEdge = 0;
        int[] bx = new int[best.length], by = new int[best.length];
        int bn = 0;
        for (int p : best) {
            int x = p % w, y = p / w;
            boolean frame = x == 0 || y == 0 || x == w - 1 || y == h - 1;
            if (frame) onEdge++;
            if (frame || !in[p - 1] || !in[p + 1] || !in[p - w] || !in[p + w]) {
                bx[bn] = x;
                by[bn] = y;
                bn++;
            }
        }
        if (onEdge > 0.22f * 2 * (w + h)) return null;
        if (bn < 8) return null;

        // convex hull of the outline, squeezed to the 4 corners that keep the most area
        float[] hull = hull(bx, by, bn);
        if (hull.length < 6) return null;
        float[] q = fourCorners(hull);
        if (q == null) return null;
        q = order(q);
        // each side is re-fitted through the outline pixels along it: sharper, rounded / clipped corners come out right
        q = refine(q, bx, by, bn, w, h);

        float quadArea = area(q);
        float frame = (float) w * h;
        if (quadArea < frame * 0.15f || quadArea > frame * 0.95f) return null;
        float fill = bestN / quadArea;                       // paper fills its own quad almost completely
        if (fill < 0.80f || fill > 1.15f) return null;
        if (!convex(q)) return null;
        float minEdge = Math.min(w, h) * 0.18f;
        for (int i = 0; i < 4; i++) {
            if (dist(q, i, (i + 1) % 4) < minEdge) return null;
        }
        // opposite sides must be about equally long (rejects triangles / odd shapes)
        float a = dist(q, 0, 1), b = dist(q, 3, 2), c = dist(q, 0, 3), d = dist(q, 1, 2);
        if (Math.min(a, b) / Math.max(a, b) < 0.55f || Math.min(c, d) / Math.max(c, d) < 0.55f) return null;
        // corners of a sheet are close to right angles even with some perspective
        for (int i = 0; i < 4; i++) {
            float ang = angle(q, (i + 3) % 4, i, (i + 1) % 4);
            if (ang < 55f || ang > 125f) return null;
        }
        // a real sheet has a visible edge along its sides (sides lying on the picture border count as seen)
        float[] sup = edgeSupport(q, grad, w, h);
        float sMin = 1f, sAvg = 0f;
        for (float v : sup) {
            sMin = Math.min(sMin, v);
            sAvg += v / 4f;
        }
        if (sAvg < 0.55f || sMin < 0.25f) return null;

        Cand r = new Cand();
        r.quad = q;
        r.score = quadArea / frame * Math.min(1f, fill) * (0.4f + 0.6f * sAvg);
        return r;
    }

    // ---------------------------------------------------------------- geometry helpers

    private static float[] hull(int[] xs, int[] ys, int n) {
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> xs[a] != xs[b] ? Integer.compare(xs[a], xs[b]) : Integer.compare(ys[a], ys[b]));
        int[] st = new int[2 * n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            while (k >= 2 && cross(xs, ys, st[k - 2], st[k - 1], idx[i]) <= 0) k--;
            st[k++] = idx[i];
        }
        for (int i = n - 2, t = k + 1; i >= 0; i--) {
            while (k >= t && cross(xs, ys, st[k - 2], st[k - 1], idx[i]) <= 0) k--;
            st[k++] = idx[i];
        }
        k--;     // last point equals the first
        if (k < 3) return new float[0];
        float[] o = new float[k * 2];
        for (int i = 0; i < k; i++) {
            o[i * 2] = xs[st[i]];
            o[i * 2 + 1] = ys[st[i]];
        }
        return o;
    }

    private static long cross(int[] xs, int[] ys, int o, int a, int b) {
        return (long) (xs[a] - xs[o]) * (ys[b] - ys[o]) - (long) (ys[a] - ys[o]) * (xs[b] - xs[o]);
    }

    /**
     * Convex polygon -> quadrilateral. Repeatedly drops the vertex whose removal loses the least area; then the
     * sides left are extended until they meet (so a clipped / rounded corner is put back where it belongs).
     */
    private static float[] fourCorners(float[] hull) {
        int n = hull.length / 2;
        float[] px = new float[n], py = new float[n];
        for (int i = 0; i < n; i++) {
            px[i] = hull[i * 2];
            py[i] = hull[i * 2 + 1];
        }
        // drop near-collinear vertices first, keeps the loop short
        while (n > 4) {
            int worst = -1;
            float least = Float.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                int a = (i + n - 1) % n, b = (i + 1) % n;
                float tri = Math.abs((px[i] - px[a]) * (py[b] - py[a]) - (px[b] - px[a]) * (py[i] - py[a])) / 2f;
                if (tri < least) {
                    least = tri;
                    worst = i;
                }
            }
            for (int i = worst; i < n - 1; i++) {
                px[i] = px[i + 1];
                py[i] = py[i + 1];
            }
            n--;
        }
        if (n < 4) return null;
        float[] q = new float[8];
        for (int i = 0; i < 4; i++) {
            q[i * 2] = px[i];
            q[i * 2 + 1] = py[i];
        }
        return q;
    }

    /** Re-fits each side through the outline pixels lying along it and intersects neighbouring sides. */
    private static float[] refine(float[] q, int[] bx, int[] by, int bn, int w, int h) {
        float diag = (float) Math.sqrt((double) w * w + (double) h * h);
        float band = Math.max(2f, diag * 0.025f);
        float[][] line = new float[4][];            // point (x, y) and direction (dx, dy)
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float x0 = q[i * 2], y0 = q[i * 2 + 1], x1 = q[j * 2], y1 = q[j * 2 + 1];
            float dx = x1 - x0, dy = y1 - y0;
            float len = (float) Math.sqrt(dx * dx + dy * dy);
            if (len < 1f) return q;
            dx /= len;
            dy /= len;
            double sx = 0, sy = 0;
            int cnt = 0;
            for (int k = 0; k < bn; k++) {
                float rx = bx[k] - x0, ry = by[k] - y0;
                float along = rx * dx + ry * dy, off = -rx * dy + ry * dx;
                if (along < len * 0.08f || along > len * 0.92f || Math.abs(off) > band) continue;
                sx += bx[k];
                sy += by[k];
                cnt++;
            }
            if (cnt < 6) return q;
            double mx = sx / cnt, my = sy / cnt, sxx = 0, syy = 0, sxy = 0;
            for (int k = 0; k < bn; k++) {
                float rx = bx[k] - x0, ry = by[k] - y0;
                float along = rx * dx + ry * dy, off = -rx * dy + ry * dx;
                if (along < len * 0.08f || along > len * 0.92f || Math.abs(off) > band) continue;
                double ux = bx[k] - mx, uy = by[k] - my;
                sxx += ux * ux;
                syy += uy * uy;
                sxy += ux * uy;
            }
            double th = 0.5 * Math.atan2(2 * sxy, sxx - syy);
            float ldx = (float) Math.cos(th), ldy = (float) Math.sin(th);
            if (ldx * dx + ldy * dy < 0) {
                ldx = -ldx;
                ldy = -ldy;
            }
            line[i] = new float[]{(float) mx, (float) my, ldx, ldy};
        }
        float[] o = new float[8];
        for (int i = 0; i < 4; i++) {
            float[] a = line[(i + 3) % 4], b = line[i];     // the two sides that meet in corner i
            float det = a[2] * b[3] - a[3] * b[2];
            if (Math.abs(det) < 0.2f) return q;               // nearly parallel
            float t = ((b[0] - a[0]) * b[3] - (b[1] - a[1]) * b[2]) / det;
            float cx = a[0] + a[2] * t, cy = a[1] + a[3] * t;
            if (Math.hypot(cx - q[i * 2], cy - q[i * 2 + 1]) > diag * 0.08f) return q;
            o[i * 2] = Math.max(0, Math.min(w - 1, cx));
            o[i * 2 + 1] = Math.max(0, Math.min(h - 1, cy));
        }
        return o;
    }

    /** Per side 0..1: share of sample points along it that sit on a clear brightness edge (or on the picture border). */
    private static float[] edgeSupport(float[] q, int[] grad, int w, int h) {
        float[] r = new float[4];
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float x0 = q[i * 2], y0 = q[i * 2 + 1], x1 = q[j * 2], y1 = q[j * 2 + 1];
            int steps = Math.max(12, (int) (dist(q, i, j) / 2f));
            int ok = 0, tot = 0;
            for (int s = 1; s < steps; s++) {
                float u = 0.06f + 0.88f * s / steps;
                float x = x0 + (x1 - x0) * u, y = y0 + (y1 - y0) * u;
                tot++;
                if (x < 3 || y < 3 || x > w - 4 || y > h - 4) {
                    ok++;
                    continue;
                }
                int best = 0;
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        best = Math.max(best, grad[Math.round(y + dy) * w + Math.round(x + dx)]);
                    }
                }
                if (best >= 14) ok++;
            }
            r[i] = tot == 0 ? 0f : (float) ok / tot;
        }
        return r;
    }

    private static float angle(float[] q, int a, int b, int c) {
        float ux = q[a * 2] - q[b * 2], uy = q[a * 2 + 1] - q[b * 2 + 1];
        float vx = q[c * 2] - q[b * 2], vy = q[c * 2 + 1] - q[b * 2 + 1];
        float d = (ux * vx + uy * vy) / ((float) Math.sqrt(ux * ux + uy * uy) * (float) Math.sqrt(vx * vx + vy * vy) + 1e-6f);
        return (float) Math.toDegrees(Math.acos(Math.max(-1f, Math.min(1f, d))));
    }

    private static float dist(float[] q, int i, int j) {
        float dx = q[i * 2] - q[j * 2], dy = q[i * 2 + 1] - q[j * 2 + 1];
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float area(float[] q) {
        float s = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            s += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1];
        }
        return Math.abs(s) / 2f;
    }

    private static boolean convex(float[] q) {
        int sign = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4, k = (i + 2) % 4;
            float cr = (q[j * 2] - q[i * 2]) * (q[k * 2 + 1] - q[j * 2 + 1])
                    - (q[j * 2 + 1] - q[i * 2 + 1]) * (q[k * 2] - q[j * 2]);
            int s = cr > 0 ? 1 : cr < 0 ? -1 : 0;
            if (s == 0) return false;
            if (sign == 0) sign = s;
            else if (s != sign) return false;
        }
        return true;
    }

    /** Grid-pixel corners of a sensor-orientation image -> 0..1 corners of the upright picture (TL, TR, BR, BL). */
    public static float[] toUpright(float[] q, int gw, int gh, int rotation) {
        float[] o = new float[8];
        for (int i = 0; i < 4; i++) {
            float u = (q[i * 2] + 0.5f) / gw, v = (q[i * 2 + 1] + 0.5f) / gh;
            float x, y;
            switch (((rotation % 360) + 360) % 360) {
                case 90: x = 1f - v; y = u; break;
                case 180: x = 1f - u; y = 1f - v; break;
                case 270: x = v; y = 1f - u; break;
                default: x = u; y = v;
            }
            o[i * 2] = x;
            o[i * 2 + 1] = y;
        }
        return order(o);
    }

    /** Grid-pixel corners of an already upright image -> 0..1 corners. */
    public static float[] normalize(float[] q, int gw, int gh) {
        float[] o = new float[8];
        for (int i = 0; i < 4; i++) {
            o[i * 2] = (q[i * 2] + 0.5f) / gw;
            o[i * 2 + 1] = (q[i * 2 + 1] + 0.5f) / gh;
        }
        return order(o);
    }

    /** Re-orders four corners as TL, TR, BR, BL. */
    public static float[] order(float[] p) {
        int tl = 0, br = 0, tr = 0, bl = 0;
        for (int i = 1; i < 4; i++) {
            if (p[i * 2] + p[i * 2 + 1] < p[tl * 2] + p[tl * 2 + 1]) tl = i;
            if (p[i * 2] + p[i * 2 + 1] > p[br * 2] + p[br * 2 + 1]) br = i;
            if (p[i * 2] - p[i * 2 + 1] > p[tr * 2] - p[tr * 2 + 1]) tr = i;
            if (p[i * 2] - p[i * 2 + 1] < p[bl * 2] - p[bl * 2 + 1]) bl = i;
        }
        int[] idx = {tl, tr, br, bl};
        float[] o = new float[8];
        for (int i = 0; i < 4; i++) {
            o[i * 2] = p[idx[i] * 2];
            o[i * 2 + 1] = p[idx[i] * 2 + 1];
        }
        return o;
    }

    /** True when every corner moved less than [tol] (0..1 units) between two frames. */
    public static boolean close(float[] a, float[] b, float tol) {
        for (int i = 0; i < 8; i++) if (Math.abs(a[i] - b[i]) > tol) return false;
        return true;
    }
}
