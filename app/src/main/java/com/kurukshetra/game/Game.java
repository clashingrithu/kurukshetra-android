package com.kurukshetra.game;

import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** KURUKSHETRA - Part 1: The Dream. Pure Java software renderer + game logic (no Android classes). */
public class Game {

    public static class Input { public float move, strafe, turn, look; public boolean attack; }

    static final class V3 {
        final float x, y, z;
        V3(float x, float y, float z) { this.x = x; this.y = y; this.z = z; }
    }
    static final class Pyre { float x, z, phase; }
    static final class Box { float cx, cy, cz, hx, hy, hz, yaw, r, g, b; }
    static final class Soldier { float x, z, yaw, walk; int hp, cd, atk, flash; boolean alive; }
    static final class Drop { float x, y, z, vx, vy, vz, size; }

    static final float PI = (float) Math.PI, ZNEAR = 0.1f;

    // ---------- math ----------
    static float clamp01(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
    static float mixf(float a, float b, float t) { return a + (b - a) * t; }
    static float smooth(float t) { t = clamp01(t); return t * t * (3 - 2 * t); }
    static float wrapPi(float a) { while (a > PI) a -= 2 * PI; while (a < -PI) a += 2 * PI; return a; }
    static float sin(float a) { return (float) Math.sin(a); }
    static float cos(float a) { return (float) Math.cos(a); }
    static float sqrt(float a) { return (float) Math.sqrt(a); }
    static float exp(float a) { return (float) Math.exp(a); }
    static float pow(float a, float b) { return (float) Math.pow(a, b); }
    static float hypot(float a, float b) { return (float) Math.sqrt(a * a + b * b); }
    static final float[] SINT = new float[4096];
    static { for (int i = 0; i < 4096; i++) SINT[i] = (float) Math.sin(i * 2.0 * Math.PI / 4096.0); }
    static float fsin(float a) { return SINT[(int) (a * 651.8986f) & 4095]; }      // fast sine (table)
    static final float[] POW04 = new float[257];
    static { for (int i = 0; i <= 256; i++) POW04[i] = (float) Math.pow(i / 256.0, 0.4); }
    static final float[] FOGT = new float[2401];
    static { for (int i = 0; i <= 2400; i++) FOGT[i] = (float) (1.0 - Math.exp(-(i / 4.0) * 0.018)); }

    static float hash2(int x, int y) {
        int h = x * 374761393 + y * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        h ^= h >>> 16;
        return (h & 0xFFFFFF) / 16777215.0f;
    }
    static float vnoise(float x, float y) {
        int xi = (int) Math.floor(x), yi = (int) Math.floor(y);
        float fx = x - xi, fy = y - yi;
        fx = fx * fx * (3 - 2 * fx); fy = fy * fy * (3 - 2 * fy);
        float a = hash2(xi, yi), b = hash2(xi + 1, yi), c = hash2(xi, yi + 1), d = hash2(xi + 1, yi + 1);
        return mixf(mixf(a, b, fx), mixf(c, d, fx), fy);
    }
    int rs = 12345;
    float rnd() { rs = rs * 1664525 + 1013904223; return (rs >>> 8) / 16777216.0f; }

    // ---------- state ----------
    public final int W, H;
    public final int[] fb;
    final float[] img, depth;
    float focal, T;
    float camX = 0, camY = 1.7f, camZ = 0, fx = 0, fz = 1, rx = 1, rz = 0;
    float wading = 0, whiteFade = 0, hurt = 0, beamBoost = 0;
    float sunX, sunY, sunZ;
    static final float BX = 0, BY = 0, BZ = 45;
    static final float FOG0 = 0.62f, FOG1 = 0.20f, FOG2 = 0.10f;

    final ArrayList<Pyre> pyres = new ArrayList<>();
    float[] pyX, pyZ, pyPh, pyF; int nPy;
    final ArrayList<Box> boxes = new ArrayList<>();
    final ArrayList<Soldier> soldiers = new ArrayList<>();
    final ArrayList<Drop> drops = new ArrayList<>();

    int phase = 0, pt = 0, tickN = 0, deadTimer = 0;   // 0 intro, 1 walk, 2 fight, 3 victory, 4 look+voice, 5 end
    float px = 0, pz = 0, yaw = 2.4f, yawStart = 0, bobY = 0;
    int hp = 100, attackT = 0;
    float blood = 0, lowerT = 0;
    public boolean godMode = false, finished = false;
    float poseRoll = 0.25f, poseLean = 0.55f, poseX = 0.42f, poseY = -0.50f, poseZ = 0.85f;
    String vTop = "", vBot = ""; float vA = 0; float vr = 1.0f, vg = 0.9f, vb = 0.6f;

    // scratch (avoid garbage in hot loops)
    final float[] L = new float[3], C = new float[3], tc = new float[3], sw = new float[3];
    final float[][] outp = new float[8][3], cvv = new float[4][3];
    final float[] sx = new float[8], sy = new float[8], si = new float[8];
    final float[] dxs, dys;
    final float[] tmTable = new float[3072], powTable = new float[1024];
    final Box tmpBox = new Box();

    // ---------- multi-core helper ----------
    interface Band { void run(int y0, int y1, int worker); }
    static final int NT = Integer.getInteger("kur.threads", Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
    static final ExecutorService POOL = NT > 1 ? Executors.newFixedThreadPool(NT, r -> { Thread t = new Thread(r, "render"); t.setDaemon(true); return t; }) : null;
    final float[][] wL = new float[NT][3], wC = new float[NT][3];

    void runBands(final Band band) {
        if (POOL == null) { band.run(0, H, 0); return; }
        ArrayList<Future<?>> fs = new ArrayList<>();
        for (int k = 0; k < NT; k++) {
            final int w = k, y0 = H * k / NT, y1 = H * (k + 1) / NT;
            fs.add(POOL.submit((Callable<Object>) () -> { band.run(y0, y1, w); return null; }));
        }
        try { for (Future<?> f : fs) f.get(); } catch (Exception e) { throw new RuntimeException(e); }
    }

    public Game(int w, int h) {
        W = w; H = h;
        fb = new int[W * H]; img = new float[W * H * 3]; depth = new float[W * H];
        float l = sqrt(0.25f * 0.25f + 0.18f * 0.18f + 0.9f * 0.9f);
        sunX = 0.25f / l; sunY = 0.18f / l; sunZ = 0.9f / l;
        focal = (W / 2.0f) / (float) Math.tan(45.0f * PI / 180.0f);
        dxs = new float[W]; dys = new float[H];
        for (int x = 0; x < W; x++) dxs[x] = (x + 0.5f - W / 2.0f) / focal;
        for (int y = 0; y < H; y++) dys[y] = -(y + 0.5f - H / 2.0f) / focal;
        for (int i = 0; i < tmTable.length; i++) tmTable[i] = 1.0f - exp(-1.3f * (i / 256.0f));
        for (int i = 0; i < powTable.length; i++) powTable[i] = pow(i / 1023.0f, 0.85f);
        buildScene();
        nPy = pyres.size();
        pyX = new float[nPy]; pyZ = new float[nPy]; pyPh = new float[nPy]; pyF = new float[nPy];
        for (int i = 0; i < nPy; i++) { pyX[i] = pyres.get(i).x; pyZ[i] = pyres.get(i).z; pyPh[i] = pyres.get(i).phase; }
        updateCam();
    }

    // ---------- world ----------
    static float riverZ(float x) { return 16 + 2.5f * sin(x * 0.12f) + 1.5f * sin(x * 0.31f + 1); }
    static float riverHalf(float x) { return 4.5f + sin(x * 0.2f); }
    static boolean inRiver(float x, float z) { return Math.abs(z - riverZ(x)) < riverHalf(x); }

    void lightAt(float[] L, float x, float y, float z, float nx, float ny, float nz) {
        float nd = Math.max(0.0f, nx * sunX + ny * sunY + nz * sunZ);
        float r = 0.45f + 0.9f * nd, g = 0.22f + 0.378f * nd, b = 0.20f + 0.198f * nd;
        for (int i = 0; i < nPy; i++) {
            float dx = pyX[i] - x, dy = 1 - y, dz = pyZ[i] - z;
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > 2500) continue;
            float nl = 0.4f + 0.6f * Math.max(0.0f, (nx * dx + ny * dy + nz * dz) / sqrt(d2 + 0.001f));
            float k = 2.4f * pyF[i] * nl / (1.0f + 0.12f * d2);
            r += k; g += 0.5f * k; b += 0.15f * k;
        }
        float bx = BX - x, by = BY + 4 - y, bz = BZ - z;
        float k = 3.0f / (1.0f + 0.03f * (bx * bx + by * by + bz * bz));
        L[0] = r + k; L[1] = g + 0.9f * k; L[2] = b + 0.6f * k;
    }

    void skyColor(float[] C, float dx, float dy, float dz) {
        float h = clamp01(dy), m = POW04[(int) (h * 256.0f)];
        float r = mixf(FOG0, 0.10f, m), g = mixf(FOG1, 0.02f, m), b = mixf(FOG2, 0.05f, m);
        float s = Math.max(0.0f, dx * sunX + dy * sunY + dz * sunZ);
        float s2 = s * s, s4 = s2 * s2, s8 = s4 * s4, s16 = s8 * s8, s32 = s16 * s16;
        float k = s32 * s8 * 0.8f;
        r += k; g += 0.5f * k; b += 0.2f * k;
        if (s > 0.9993f) { r += 2.5f; g += 1.6f; b += 0.9f; }
        C[0] = r; C[1] = g; C[2] = b;
    }

    void floorColor(float[] L, float[] C, float x, float z) {
        float rz0 = riverZ(x), hw = riverHalf(x);
        float dist = Math.abs(z - rz0);
        float n1 = vnoise(x * 0.3f, z * 0.3f);
        float ddx = x - camX, ddz = z - camZ;
        float n2 = (ddx * ddx + ddz * ddz > 300.0f) ? 0.5f : vnoise(x * 2.5f, z * 2.5f);   // fine sand detail only up close
        float rip = 0.5f + 0.5f * fsin(x * 1.1f + z * 0.6f + n1 * 7.0f);
        // Floor lighting uses a cheap ambient + distant focal-light approximation.
        // Full lightAt() loops over every pyre and performs a square root per pixel;
        // doing that for the entire floor dominated the software-rendering frame time.
        float nd = Math.max(0.0f, sunY);
        float lr = 0.45f + 0.9f * nd;
        float lg = 0.22f + 0.378f * nd;
        float lb = 0.20f + 0.198f * nd;
        float bx = BX - x, bz = BZ - z;
        float glow = 3.0f / (1.0f + 0.03f * (bx * bx + 16.0f + bz * bz));
        lr += glow; lg += 0.9f * glow; lb += 0.6f * glow;
        if (dist < hw) {   // river of blood
            float flow = vnoise(x * 0.7f - T * 0.015f, z * 1.8f);
            float gn = vnoise(x * 3.5f - T * 0.06f, z * 3.5f), gn2 = gn * gn;
            float glint = gn2 * gn2 * gn;
            float a = 0.5f + flow;
            float r = 0.30f * a * lr, g = 0.015f * a * lg, b = 0.02f * a * lb;
            float dc = hypot(x - camX, z - camZ);
            float ring = dc > 12 ? 0 : Math.max(0.0f, fsin(dc * 5.0f - T * 0.17f)) * exp(-dc * 0.35f);
            float wr = wading * ring * 0.8f;
            C[0] = r + 0.9f * glint * 0.9f + 0.12f + 0.5f * wr;
            C[1] = g + 0.25f * glint * 0.9f + 0.02f + 0.08f * wr;
            C[2] = b + 0.12f * glint * 0.9f + 0.02f + 0.05f * wr;
            return;
        }
        float k0 = 0.62f + 0.25f * n1 + 0.10f * n2 + 0.13f * rip;
        float r = 0.82f * k0, g = 0.64f * k0, b = 0.40f * k0;
        float k = clamp01(1.0f - (dist - hw) / 1.6f) * 0.85f;
        r = mixf(r, 0.28f, k); g = mixf(g, 0.08f, k); b = mixf(b, 0.06f, k);
        C[0] = r * lr; C[1] = g * lg; C[2] = b * lb;
    }

    // ---------- camera / raster ----------
    void toCam(float x, float y, float z) {
        float dx = x - camX, dy = y - camY, dz = z - camZ;
        tc[0] = dx * rx + dz * rz; tc[1] = dy; tc[2] = dx * fx + dz * fz;
    }

    static float edge(float ax, float ay, float bx, float by, float qx, float qy) {
        return (qx - ax) * (by - ay) - (qy - ay) * (bx - ax);
    }

    void triangle(int a, int b, int c, float cr, float cg, float cb) {
        float ax = sx[a], ay = sy[a], bx = sx[b], by = sy[b], cx = sx[c], cy = sy[c];
        float area = edge(ax, ay, bx, by, cx, cy);
        if (area == 0) return;
        float inv = 1.0f / area;
        int x0 = Math.max(0, (int) Math.floor(Math.min(ax, Math.min(bx, cx))));
        int x1 = Math.min(W - 1, (int) Math.ceil(Math.max(ax, Math.max(bx, cx))));
        int y0 = Math.max(0, (int) Math.floor(Math.min(ay, Math.min(by, cy))));
        int y1 = Math.min(H - 1, (int) Math.ceil(Math.max(ay, Math.max(by, cy))));
        float ia = si[a], ib = si[b], ic = si[c];
        for (int y = y0; y <= y1; y++)
            for (int x = x0; x <= x1; x++) {
                float qx = x + 0.5f, qy = y + 0.5f;
                float w0 = edge(bx, by, cx, cy, qx, qy) * inv;
                float w1 = edge(cx, cy, ax, ay, qx, qy) * inv;
                float w2 = edge(ax, ay, bx, by, qx, qy) * inv;
                if (w0 < 0 || w1 < 0 || w2 < 0) continue;
                float iz = w0 * ia + w1 * ib + w2 * ic;
                int i = y * W + x;
                if (iz > depth[i]) { depth[i] = iz; img[i * 3] = cr; img[i * 3 + 1] = cg; img[i * 3 + 2] = cb; }
            }
    }

    void drawPoly(float[][] cv, int n, float cr, float cg, float cb) {
        int m = 0;
        for (int i = 0; i < n; i++) {
            float[] a = cv[i], b = cv[(i + 1) % n];
            boolean ina = a[2] >= ZNEAR, inb = b[2] >= ZNEAR;
            if (ina) { outp[m][0] = a[0]; outp[m][1] = a[1]; outp[m][2] = a[2]; m++; }
            if (ina != inb) {
                float t = (ZNEAR - a[2]) / (b[2] - a[2]);
                outp[m][0] = mixf(a[0], b[0], t); outp[m][1] = mixf(a[1], b[1], t); outp[m][2] = ZNEAR; m++;
            }
        }
        if (m < 3) return;
        for (int i = 0; i < m; i++) {
            sx[i] = W / 2.0f + outp[i][0] / outp[i][2] * focal;
            sy[i] = H / 2.0f - outp[i][1] / outp[i][2] * focal;
            si[i] = 1.0f / outp[i][2];
        }
        for (int i = 1; i + 1 < m; i++) triangle(0, i, i + 1, cr, cg, cb);
    }

    static final float[][] CN = {{0,0,1},{0,0,-1},{1,0,0},{-1,0,0},{0,1,0},{0,-1,0}};
    static final float[][][] CV = {
        {{-1,-1,1},{1,-1,1},{1,1,1},{-1,1,1}},
        {{1,-1,-1},{-1,-1,-1},{-1,1,-1},{1,1,-1}},
        {{1,-1,1},{1,-1,-1},{1,1,-1},{1,1,1}},
        {{-1,-1,-1},{-1,-1,1},{-1,1,1},{-1,1,-1}},
        {{-1,1,1},{1,1,1},{1,1,-1},{-1,1,-1}},
        {{-1,-1,-1},{1,-1,-1},{1,-1,1},{-1,-1,1}},
    };
    final float[][] wv = new float[4][3];

    void drawBox(Box b) {
        toCam(b.cx, b.cy, b.cz);
        if (tc[2] < -3.0f || tc[2] > 130.0f) return;
        float c = cos(b.yaw), s = sin(b.yaw);
        for (int f = 0; f < 6; f++) {
            float nx = CN[f][0], nz = CN[f][2];
            float wnx = nx * c + nz * s, wny = CN[f][1], wnz = -nx * s + nz * c;
            float ctx = 0, cty = 0, ctz = 0;
            for (int i = 0; i < 4; i++) {
                float lx = CV[f][i][0] * b.hx, ly = CV[f][i][1] * b.hy, lz = CV[f][i][2] * b.hz;
                wv[i][0] = lx * c + lz * s + b.cx; wv[i][1] = ly + b.cy; wv[i][2] = -lx * s + lz * c + b.cz;
                ctx += wv[i][0] * 0.25f; cty += wv[i][1] * 0.25f; ctz += wv[i][2] * 0.25f;
            }
            if (wnx * (ctx - camX) + wny * (cty - camY) + wnz * (ctz - camZ) >= 0) continue;
            lightAt(L, ctx, cty, ctz, wnx, wny, wnz);
            float cr = b.r * L[0], cg = b.g * L[1], cb = b.b * L[2];
            toCam(ctx, cty, ctz);
            float fog = 1.0f - exp(-Math.max(0.0f, tc[2]) * 0.018f);
            cr = mixf(cr, FOG0, fog); cg = mixf(cg, FOG1, fog); cb = mixf(cb, FOG2, fog);
            for (int i = 0; i < 4; i++) {
                toCam(wv[i][0], wv[i][1], wv[i][2]);
                cvv[i][0] = tc[0]; cvv[i][1] = tc[1]; cvv[i][2] = tc[2];
            }
            drawPoly(cvv, 4, cr, cg, cb);
        }
    }

    void splat(float wx, float wy, float wz, float size, float cr, float cg, float cb, float alpha, boolean solid) {
        toCam(wx, wy, wz);
        float cz = tc[2];
        if (cz < ZNEAR) return;
        float sxp = W / 2.0f + tc[0] / cz * focal, syp = H / 2.0f - tc[1] / cz * focal;
        float rad = Math.max(0.7f, size / cz * focal), iz = 1.0f / cz;
        int x0 = Math.max(0, (int) Math.floor(sxp - rad)), x1 = Math.min(W - 1, (int) Math.ceil(sxp + rad));
        int y0 = Math.max(0, (int) Math.floor(syp - rad)), y1 = Math.min(H - 1, (int) Math.ceil(syp + rad));
        for (int y = y0; y <= y1; y++)
            for (int x = x0; x <= x1; x++) {
                int i = y * W + x;
                if (depth[i] > iz) continue;
                float dx = (x + 0.5f - sxp) / rad, dy = (y + 0.5f - syp) / rad;
                float d2 = dx * dx + dy * dy;
                if (d2 > 1) continue;
                float f = (1 - d2); f *= f * alpha;
                if (solid) {
                    float t = clamp01(f);
                    img[i * 3] = mixf(img[i * 3], cr, t); img[i * 3 + 1] = mixf(img[i * 3 + 1], cg, t); img[i * 3 + 2] = mixf(img[i * 3 + 2], cb, t);
                } else {
                    img[i * 3] += cr * f; img[i * 3 + 1] += cg * f; img[i * 3 + 2] += cb * f;
                }
            }
    }

    void drawFlames() {
        for (int p = 0; p < pyres.size(); p++) {
            Pyre py = pyres.get(p);
            for (int k = 0; k < 20; k++) {
                float s1 = hash2(p * 131 + k, 7), s2 = hash2(k * 17 + 3, p), s3 = hash2(k, p * 5 + 11);
                boolean ember = (k % 5 == 0);
                float u = (T * (ember ? 0.012f : 0.035f) + s1) % 1.0f;
                float shrink = 1 - 0.6f * u;
                float wx = py.x + (s2 - 0.5f) * 1.6f * shrink + 0.15f * sin(T * 0.4f + s1 * 20);
                float wy = 0.7f + u * (ember ? 7.0f : 2.4f);
                float wz = py.z + (s3 - 0.5f) * 1.2f * shrink;
                if (ember) splat(wx, wy, wz, 0.05f, 1.0f, 0.6f, 0.2f, 1.5f, false);
                else splat(wx, wy, wz, 0.55f * (1 - u) + 0.12f, 1.0f, 0.8f - 0.6f * u, 0.25f - 0.2f * u, 0.8f, false);
            }
        }
    }

    // ---------- soldiers ----------
    void part(Soldier s, float lx, float ly, float lz, float hx, float hy, float hz, float r, float g, float b) {
        if (s.flash > 0) {
            float t = s.flash / 6.0f * 0.8f;
            r = mixf(r, 1.0f, t); g = mixf(g, 0.35f, t); b = mixf(b, 0.25f, t);
        }
        float c = cos(s.yaw), sn = sin(s.yaw);
        Box bx = tmpBox;
        bx.cx = s.x + lx * c + lz * sn; bx.cy = ly; bx.cz = s.z - lx * sn + lz * c;
        bx.hx = hx; bx.hy = hy; bx.hz = hz; bx.yaw = s.yaw; bx.r = r; bx.g = g; bx.b = b;
        drawBox(bx);
    }

    void drawSoldier(Soldier s) {
        float bob = 0.03f * sin(s.walk), th = 0;
        if (s.atk > 0) {
            float u = (16 - s.atk) / 16.0f;
            if (u < 0.45f) th = -0.35f * u / 0.45f;
            else if (u < 0.6f) th = -0.35f + 1.15f * (u - 0.45f) / 0.15f;
            else th = 0.8f * (1 - (u - 0.6f) / 0.4f);
        }
        part(s, 0, 0.45f, 0, 0.20f, 0.45f, 0.13f, 0.38f, 0.10f, 0.07f);
        part(s, 0, 0.88f, 0, 0.30f, 0.12f, 0.19f, 0.38f, 0.10f, 0.07f);
        part(s, 0, 1.22f + bob, 0, 0.28f, 0.35f, 0.17f, 0.60f, 0.45f, 0.18f);
        part(s, 0, 1.78f + bob, 0, 0.13f, 0.15f, 0.13f, 0.45f, 0.30f, 0.22f);
        part(s, 0, 1.97f + bob, 0, 0.15f, 0.06f, 0.15f, 0.60f, 0.45f, 0.18f);
        part(s, 0, 2.10f + bob, -0.03f, 0.03f, 0.07f, 0.10f, 0.7f, 0.1f, 0.08f);
        part(s, -0.38f, 1.15f, 0.20f, 0.05f, 0.36f, 0.26f, 0.60f, 0.45f, 0.18f);
        part(s, 0.38f, 1.25f, 0.30f + th, 0.025f, 0.025f, 0.85f, 0.30f, 0.20f, 0.10f);
        part(s, 0.38f, 1.25f, 1.20f + th, 0.035f, 0.035f, 0.10f, 0.72f, 0.72f, 0.78f);
    }

    void addBox(float x, float y, float z, float hx, float hy, float hz, float yw, float r, float g, float b) {
        Box bx = new Box();
        bx.cx = x; bx.cy = y; bx.cz = z; bx.hx = hx; bx.hy = hy; bx.hz = hz; bx.yaw = yw; bx.r = r; bx.g = g; bx.b = b;
        boxes.add(bx);
    }

    static final float[][] PAL = {{0.55f,0.50f,0.42f},{0.25f,0.20f,0.20f},{0.50f,0.35f,0.15f},{0.60f,0.12f,0.10f}};
    void addCorpse(float x, float z, float y, float yw) {
        float[] cl = PAL[(int) (rnd() * 4) % 4];
        float c = cos(yw), s = sin(yw);
        addBox(x, y + 0.13f, z, 0.35f, 0.13f, 0.25f, yw, cl[0], cl[1], cl[2]);
        addBox(x - 0.65f * c, y + 0.10f, z + 0.65f * s, 0.40f, 0.10f, 0.18f, yw, 0.45f, 0.30f, 0.22f);
        addBox(x + 0.55f * c, y + 0.14f, z - 0.55f * s, 0.15f, 0.15f, 0.15f, yw, 0.40f, 0.26f, 0.18f);
    }

    void addPyre(float x, float z) {
        Pyre p = new Pyre(); p.x = x; p.z = z; p.phase = rnd() * 6.28f; pyres.add(p);
        for (int i = -1; i <= 1; i++) {
            addBox(x, 0.15f, z + i * 0.6f, 1.1f, 0.15f, 0.14f, 0, 0.16f, 0.09f, 0.05f);
            addBox(x + i * 0.6f, 0.45f, z, 0.14f, 0.15f, 1.1f, 0, 0.16f, 0.09f, 0.05f);
        }
        addBox(x, 0.74f, z, 0.85f, 0.13f, 0.26f, 0, 0.75f, 0.68f, 0.55f);
        addBox(x + 1.0f, 0.76f, z, 0.16f, 0.16f, 0.16f, 0, 0.40f, 0.26f, 0.18f);
    }

    void buildScene() {
        int placed = 0;
        while (placed < 14) {
            float a = rnd() * 6.2832f, r = 7 + rnd() * 42;
            float x = cos(a) * r, z = sin(a) * r;
            if (Math.abs(z - riverZ(x)) < riverHalf(x) + 3) continue;
            if (hypot(x - BX, z - BZ) < 10) continue;
            if (Math.abs(x) < 2.5f && z > 0) continue;
            addPyre(x, z); placed++;
        }
        int c = 0;
        while (c < 70) {
            float a = rnd() * 6.2832f, r = 5 + rnd() * 50;
            float yw = rnd() * 6.2832f;
            float x = cos(a) * r, z = sin(a) * r;
            boolean near = false;
            for (Pyre py : pyres) if (hypot(x - py.x, z - py.z) < 2.5f) near = true;
            if (near) continue;
            if (Math.abs(x) < 1.5f && z > 0) continue;
            addCorpse(x, z, inRiver(x, z) ? 0.04f : 0.0f, yw);
            c++;
        }
    }

    // ---------- first-person sword ----------
    void swordToCam(float lx, float ly, float lz) {
        float c = cos(poseRoll), s = sin(poseRoll);
        float ax = lx * c - ly * s, ay = lx * s + ly * c, az = lz;
        float c2 = cos(poseLean), s2 = sin(poseLean);
        sw[0] = ax + poseX; sw[1] = ay * c2 - az * s2 + poseY; sw[2] = ay * s2 + az * c2 + poseZ;
    }
    static final float[] SHADE = {0.75f, 0.45f, 0.95f, 0.50f, 1.0f, 0.40f};
    void swordBox(float cx, float cy, float cz, float hx, float hy, float hz, float r, float g, float b) {
        for (int f = 0; f < 6; f++) {
            for (int i = 0; i < 4; i++) {
                swordToCam(cx + CV[f][i][0] * hx, cy + CV[f][i][1] * hy, cz + CV[f][i][2] * hz);
                cvv[i][0] = sw[0]; cvv[i][1] = sw[1]; cvv[i][2] = sw[2];
            }
            float sh = SHADE[f];
            drawPoly(cvv, 4, r * sh, g * sh * 0.85f, b * sh * 0.75f);
        }
    }
    void drawSword() {
        java.util.Arrays.fill(depth, 0.0f);   // weapon is drawn over everything
        swordBox(0, -0.50f, 0, 0.05f, 0.32f, 0.05f, 0.30f, 0.16f, 0.10f);
        swordBox(0, -0.10f, 0, 0.05f, 0.08f, 0.05f, 0.45f, 0.30f, 0.22f);
        swordBox(0, -0.02f, 0, 0.03f, 0.10f, 0.03f, 0.25f, 0.12f, 0.06f);
        swordBox(0, 0.06f, 0, 0.13f, 0.025f, 0.04f, 0.85f, 0.65f, 0.2f);
        for (int i = 0; i < 4; i++) {
            float w = clamp01(blood * (0.6f + 0.4f * i / 3.0f) * 1.25f);
            swordBox(0, 0.20f + 0.30f * i, 0, 0.045f, 0.15f, 0.012f,
                     mixf(0.80f, 0.45f, w), mixf(0.82f, 0.03f, w), mixf(0.90f, 0.03f, w));
        }
    }

    // ---------- text / HUD ----------
    static final String[][] FONT = {
        {"01110","10001","10001","11111","10001","10001","10001"},{"11110","10001","10001","11110","10001","10001","11110"},
        {"01110","10001","10000","10000","10000","10001","01110"},{"11110","10001","10001","10001","10001","10001","11110"},
        {"11111","10000","10000","11110","10000","10000","11111"},{"11111","10000","10000","11110","10000","10000","10000"},
        {"01110","10001","10000","10111","10001","10001","01111"},{"10001","10001","10001","11111","10001","10001","10001"},
        {"01110","00100","00100","00100","00100","00100","01110"},{"00111","00010","00010","00010","00010","10010","01100"},
        {"10001","10010","10100","11000","10100","10010","10001"},{"10000","10000","10000","10000","10000","10000","11111"},
        {"10001","11011","10101","10101","10001","10001","10001"},{"10001","11001","10101","10011","10001","10001","10001"},
        {"01110","10001","10001","10001","10001","10001","01110"},{"11110","10001","10001","11110","10000","10000","10000"},
        {"01110","10001","10001","10001","10101","10010","01101"},{"11110","10001","10001","11110","10100","10010","10001"},
        {"01111","10000","10000","01110","00001","00001","11110"},{"11111","00100","00100","00100","00100","00100","00100"},
        {"10001","10001","10001","10001","10001","10001","01110"},{"10001","10001","10001","10001","10001","01010","00100"},
        {"10001","10001","10001","10101","10101","11011","10001"},{"10001","10001","01010","00100","01010","10001","10001"},
        {"10001","10001","01010","00100","00100","00100","00100"},{"11111","00001","00010","00100","01000","10000","11111"},
        {"01110","10001","00001","00010","00100","00000","00100"},{"00000","00000","00000","00000","00000","00000","00100"},
    };

    void blendPix(int x, int y, float r, float g, float b, float a) {
        if (x < 0 || x >= W || y < 0 || y >= H) return;
        int p = fb[y * W + x];
        float pr = (p >> 16) & 255, pg = (p >> 8) & 255, pb = p & 255;
        pr += (r * 255 - pr) * a; pg += (g * 255 - pg) * a; pb += (b * 255 - pb) * a;
        fb[y * W + x] = 0xFF000000 | ((int) (clamp01(pr / 255) * 255) << 16) | ((int) (clamp01(pg / 255) * 255) << 8) | (int) (clamp01(pb / 255) * 255);
    }

    int drawText(String s, int y0, int maxScale, float cr, float cg, float cb, float a) {
        if (s.isEmpty() || a <= 0.001f) return 1;
        int cap = Math.max(1, Math.round(maxScale * H / 240.0f));
        int sc = Math.max(1, Math.min(cap, (W - 12) / (s.length() * 6)));
        int tw = s.length() * 6 * sc - sc, x0 = (W - tw) / 2;
        for (int pass = 0; pass < 2; pass++) {
            int off = pass == 0 ? Math.max(1, sc / 2) : 0, cx = x0;
            for (int ci = 0; ci < s.length(); ci++) {
                char ch = s.charAt(ci);
                int gi = (ch >= 'A' && ch <= 'Z') ? ch - 'A' : ch == '?' ? 26 : ch == '.' ? 27 : -1;
                if (gi >= 0)
                    for (int r = 0; r < 7; r++)
                        for (int c = 0; c < 5; c++) {
                            if (FONT[gi][r].charAt(c) != '1') continue;
                            for (int dy = 0; dy < sc; dy++)
                                for (int dx = 0; dx < sc; dx++) {
                                    int x = cx + c * sc + dx + off, y = y0 + r * sc + dy + off;
                                    if (pass == 0) blendPix(x, y, 0, 0, 0, a * 0.7f);
                                    else blendPix(x, y, cr, cg, cb, a);
                                }
                        }
                cx += 6 * sc;
            }
        }
        return sc;
    }

    void drawBar(int x0, int y0, int w, int h, float frac) {
        for (int y = y0 - 1; y <= y0 + h; y++) for (int x = x0 - 1; x <= x0 + w; x++) blendPix(x, y, 0, 0, 0, 0.7f);
        for (int y = y0; y < y0 + h; y++) for (int x = x0; x < x0 + (int) (w * frac); x++) blendPix(x, y, 0.8f, 0.1f, 0.08f, 1.0f);
    }

    // ---------- frame ----------
    void finalizeFrame() { runBands((a, b, w) -> finalizeBand(a, b)); }

    void finalizeBand(int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            float dy = (y - H / 2.0f) / (H / 2.0f);
            for (int x = 0; x < W; x++) {
                float dx = (x - W / 2.0f) / (W / 2.0f);
                float vig = 1.0f - 0.45f * (dx * dx + dy * dy) * 0.5f;
                int i = y * W + x, out = 0xFF;
                for (int k = 0; k < 3; k++) {
                    float c = img[i * 3 + k];
                    int ti = (int) (c * 256.0f);
                    float v = ti >= tmTable.length ? 1.0f : (ti < 0 ? 0 : tmTable[ti]);
                    v = powTable[(int) (clamp01(v * vig) * 1023.0f)];
                    if (k == 0) v += hurt * 0.35f; else v *= (1 - hurt * 0.45f);
                    v = mixf(clamp01(v), 1.0f, whiteFade);
                    out = (out << 8) | (int) (clamp01(v) * 255);
                }
                fb[i] = out;
            }
        }
    }

    void skyAndFloor(int y0, int y1, float[] LL, float[] CC) {
        for (int y = y0; y < y1; y++) {
            float dy = dys[y];
            for (int x = 0; x < W; x++) {
                float dx = dxs[x];
                float dX = rx * dx + fx, dZ = rz * dx + fz;
                int i = y * W + x;
                if (dy < -1e-4f) {
                    float t = -camY / dy;
                    if (t < 600) {
                        floorColor(LL, CC, camX + dX * t, camZ + dZ * t);
                        float f = FOGT[(int) (t * 4.0f)];
                        img[i * 3] = CC[0] + (FOG0 - CC[0]) * f; img[i * 3 + 1] = CC[1] + (FOG1 - CC[1]) * f; img[i * 3 + 2] = CC[2] + (FOG2 - CC[2]) * f;
                        depth[i] = 1.0f / t;
                        continue;
                    }
                }
                float l = sqrt(dX * dX + dy * dy + dZ * dZ);
                skyColor(CC, dX / l, dy / l, dZ / l);
                img[i * 3] = CC[0]; img[i * 3 + 1] = CC[1]; img[i * 3 + 2] = CC[2];
                depth[i] = 0;
            }
        }
    }

    public void render() {
        for (int i = 0; i < nPy; i++) pyF[i] = 1.0f + 0.25f * sin(T * 0.3f + pyPh[i] * 7);
        runBands((a, b, w) -> skyAndFloor(a, b, wL[w], wC[w]));
        for (int i = 0; i < boxes.size(); i++) drawBox(boxes.get(i));
        for (int i = 0; i < soldiers.size(); i++) if (soldiers.get(i).alive) drawSoldier(soldiers.get(i));
        drawFlames();
        for (int i = 0; i < drops.size(); i++) {
            Drop d = drops.get(i);
            splat(d.x, d.y, d.z, d.size * 1.5f, 0.40f, 0.01f, 0.01f, 2.5f, true);
        }
        if (wading > 0.3f)
            for (int k = 0; k < 24; k++) {
                float s1 = hash2(k * 7 + tickN, 3), s2 = hash2(k, tickN * 3 + 1), s3 = hash2(tickN + k * 13, 9);
                float a = 0.5f + s1 * 1.5f, b = (s2 - 0.5f) * 2.0f;
                splat(camX + fx * a + rx * b, 0.05f + s3 * 0.5f, camZ + fz * a + rz * b, 0.05f, 0.9f, 0.15f, 0.10f, 1.2f * wading, false);
            }
        // beam of light
        float bx = BX - camX, bz = BZ - camZ;
        for (int y = 0; y < H; y++) {
            float dy = dys[y];
            for (int x = 0; x < W; x++) {
                float dx = dxs[x], dX = rx * dx + fx, dZ = rz * dx + fz;
                float dl2 = dX * dX + dZ * dZ;
                float s = (bx * dX + bz * dZ) / dl2;
                if (s <= 0) continue;
                int i = y * W + x;
                if (depth[i] > 1.0f / s) continue;
                float yy = camY + dy * s;
                if (yy <= 0) continue;
                float qx = dX * s - bx, qz = dZ * s - bz, d2 = qx * qx + qz * qz;
                if (d2 > 60) continue;
                float inten = (exp(-d2 / 0.6f) * 1.6f + exp(-d2 / 7.0f) * 0.4f) * clamp01(yy / 3.0f);
                inten *= 1.0f + 0.6f * beamBoost;
                img[i * 3] += 1.0f * inten; img[i * 3 + 1] += 0.88f * inten; img[i * 3 + 2] += 0.6f * inten;
            }
        }
        drawSword();
        finalizeFrame();
        float tr = vr, tg = vg, tb = vb;
        if (whiteFade > 0.6f) { tr = 0.45f; tg = 0.05f; tb = 0.05f; }
        int sc = drawText(vTop, phase == 5 ? (int) (H * 0.45f) : (int) (H * 0.12f), phase == 4 ? 3 : 4, tr, tg, tb, vA);
        drawText(vBot, (int) (H * 0.12f) + 9 * sc, 3, tr, tg, tb, vA);
        if (phase == 1 && pt < 400)
            drawText("STICK MOVE   DRAG LOOK   TAP SWORD", H - 4 - 8 * Math.max(1, Math.round(H / 240.0f)), 1, 1, 1, 1, clamp01((400 - pt) / 60.0f));
        if (phase == 2 || phase == 3) drawBar(8, 8, W / 4, Math.max(4, H / 40), Math.max(0, hp) / 100.0f);
    }

    // ---------- game logic ----------
    void updateCam() {
        fx = sin(yaw); fz = cos(yaw); rx = cos(yaw); rz = -sin(yaw);
        camX = px; camY = 1.7f - 0.15f * wading + bobY + hurt * 0.04f * sin(T * 2.0f); camZ = pz;
    }

    void bloodBurst(float x, float y, float z, int n, float spd) {
        for (int i = 0; i < n; i++) {
            Drop d = new Drop();
            d.x = x; d.y = y; d.z = z;
            d.vx = (rnd() - 0.5f) * spd; d.vy = 0.04f + rnd() * spd * 0.8f; d.vz = (rnd() - 0.5f) * spd;
            d.size = 0.03f + rnd() * 0.04f;
            drops.add(d);
        }
    }

    void startFight() {
        phase = 2; pt = 0; soldiers.clear();
        float[][] sp = {{-6, 41}, {6, 41}, {-3, 47}, {3, 47}};
        for (int i = 0; i < 4; i++) {
            Soldier s = new Soldier();
            s.x = sp[i][0]; s.z = sp[i][1]; s.yaw = 3.14f; s.hp = 3; s.cd = 20 + i * 12; s.alive = true;
            soldiers.add(s);
        }
    }

    void doHit() {
        float fxx = sin(yaw), fzz = cos(yaw);
        for (Soldier s : soldiers) {
            if (!s.alive) continue;
            float dx = s.x - px, dz = s.z - pz, d = hypot(dx, dz);
            if (d > 2.8f || (dx * fxx + dz * fzz) / Math.max(d, 0.01f) < 0.35f) continue;
            s.hp--; s.flash = 6;
            s.x += dx / d * 0.5f; s.z += dz / d * 0.5f;
            bloodBurst(s.x, 1.3f, s.z, 10, 0.18f);
            if (s.hp <= 0) {
                s.alive = false;
                addCorpse(s.x, s.z, 0, s.yaw);
                bloodBurst(s.x, 1.0f, s.z, 26, 0.28f);
                blood = Math.min(1.0f, blood + 0.34f);
            }
        }
    }

    static float env(int t, int a, int b) {
        if (t < a || t > b) return 0;
        return clamp01(sin(PI * (t - a) / (float) (b - a)) * 2.5f);
    }

    public void tick(Input in0) {
        tickN++; T = tickN; pt++;
        boolean control = (phase == 1 || phase == 2) && deadTimer == 0;
        float inMove = 0, inStrafe = 0, inTurn = 0, inLook = 0; boolean inAtk = false;
        if (control) { inMove = in0.move; inStrafe = in0.strafe; inTurn = in0.turn; inLook = in0.look; inAtk = in0.attack; }
        vTop = ""; vBot = ""; vA = 0; vr = 1.0f; vg = 0.9f; vb = 0.6f; beamBoost = 0;

        if (phase == 0) {
            yaw = mixf(2.4f, 0.0f, smooth(pt / 60.0f));
            vTop = "COME HERE"; vA = env(pt, 0, 60);
            if (pt >= 60) { phase = 1; pt = 0; }
        }
        boolean moving = false;
        if (control) {
            yaw += inTurn * 0.055f + inLook;
            float f0 = sin(yaw), f1 = cos(yaw), r0 = cos(yaw), r1 = -sin(yaw);
            float sp = inRiver(px, pz) ? 0.085f : 0.16f;
            px += (f0 * inMove + r0 * inStrafe) * sp;
            pz += (f1 * inMove + r1 * inStrafe) * sp;
            moving = Math.abs(inMove) + Math.abs(inStrafe) > 0.01f;
        }
        px = Math.max(-45.0f, Math.min(45.0f, px));
        pz = Math.max(-45.0f, Math.min(52.0f, pz));
        for (Pyre py : pyres) {
            float dx = px - py.x, dz = pz - py.z, d = hypot(dx, dz);
            if (d < 1.7f && d > 0.001f) { px = py.x + dx / d * 1.7f; pz = py.z + dz / d * 1.7f; }
        }
        wading += ((inRiver(px, pz) ? 1.0f : 0.0f) - wading) * 0.15f;
        bobY = moving ? 0.04f * sin(T * 0.35f) : bobY * 0.8f;
        hurt *= 0.9f;

        if (phase == 1) {
            float ph = (float) (pt % 140);
            vTop = "COME HERE"; vA = ph < 100 ? sin(PI * ph / 100.0f) : 0.0f;
            beamBoost = vA;
            if (pz > BZ - 17) startFight();
        }

        if (attackT > 0) {
            attackT++;
            if (attackT == 7) doHit();
            if (attackT > 16) attackT = 0;
        } else if (inAtk) attackT = 1;

        if (phase == 2) {
            if (pt < 100) { vTop = "SOLDIERS OF THIS LAND"; vA = env(pt, 0, 100); vr = 1; vg = 0.75f; vb = 0.6f; }
            if (deadTimer == 0) {
                int alive = 0;
                for (int i = 0; i < soldiers.size(); i++) {
                    Soldier s = soldiers.get(i);
                    if (!s.alive) continue;
                    alive++;
                    float dx = px - s.x, dz = pz - s.z, d = Math.max(0.01f, hypot(dx, dz));
                    s.yaw = (float) Math.atan2(dx, dz);
                    if (s.flash > 0) s.flash--;
                    if (s.cd > 0) s.cd--;
                    if (s.atk > 0) {
                        s.atk--;
                        if (s.atk == 7 && d < 2.5f) { if (!godMode) hp -= 10; hurt = 1.0f; }
                    } else if (d > 1.7f) {
                        s.x += dx / d * 0.075f; s.z += dz / d * 0.075f; s.walk += 0.4f;
                    } else if (s.cd == 0) { s.atk = 16; s.cd = 40 + (i * 9) % 20; }
                    for (int j = 0; j < soldiers.size(); j++) {
                        Soldier o = soldiers.get(j);
                        if (j == i || !o.alive) continue;
                        float ox = s.x - o.x, oz = s.z - o.z, od = hypot(ox, oz);
                        if (od < 1.1f && od > 0.001f) { s.x += ox / od * 0.04f; s.z += oz / od * 0.04f; }
                    }
                }
                if (alive == 0) { phase = 3; pt = 0; }
                if (hp <= 0) deadTimer = 1;
            }
        }
        if (deadTimer > 0) {
            deadTimer++;
            vTop = "YOU FELL"; vA = clamp01(deadTimer / 15.0f); vr = 1; vg = 0.3f; vb = 0.25f;
            if (deadTimer > 75) { hp = 100; px = 0; pz = BZ - 17.5f; deadTimer = 0; attackT = 0; startFight(); }
        }

        if (phase == 3 && pt >= 50) { phase = 4; pt = 0; yawStart = yaw; }
        if (phase == 4) {
            yaw = yawStart + 2 * PI * smooth(pt / 440.0f);
            if (pt >= 60 && pt <= 210) { vTop = "SO THIS IS WHAT"; vBot = "YOU GAINED?"; vA = env(pt, 60, 210); beamBoost = vA; }
            if (pt >= 240 && pt <= 410) { vTop = "BLOOD AND CORPSES."; vA = env(pt, 240, 410); beamBoost = vA; }
            if (pt >= 440) { phase = 5; pt = 0; }
        }
        if (phase == 5) {
            whiteFade = clamp01(pt / 90.0f);
            if (pt > 110) { vTop = "END OF PART ONE"; vA = clamp01((pt - 110) / 30.0f); }
            if (pt > 260) finished = true;
        }

        updateCam();

        lowerT += ((phase >= 3 ? 1.0f : 0.0f) - lowerT) * 0.06f;
        float tRoll = mixf(0.25f, 0.10f, lowerT), tLean = mixf(0.55f, 1.75f, lowerT);
        float tX = mixf(0.42f, 0.38f, lowerT), tY = mixf(-0.50f, -0.55f, lowerT), tZ = mixf(0.85f, 0.80f, lowerT);
        if (attackT > 0) {
            float p = attackT / 16.0f;
            if (p < 0.3f) {
                float e = smooth(p / 0.3f);
                tRoll = mixf(0.25f, -0.9f, e); tLean = mixf(0.55f, 0.35f, e);
                tX = mixf(0.42f, 0.6f, e); tY = mixf(-0.5f, -0.35f, e);
            } else {
                float q = (p - 0.3f) / 0.7f, e = 1 - (1 - q) * (1 - q);
                tRoll = mixf(-0.9f, 1.6f, e); tLean = mixf(0.35f, 0.9f, e);
                tX = mixf(0.6f, -0.15f, e); tY = mixf(-0.35f, -0.55f, e);
            }
        }
        float k = attackT > 0 ? 0.7f : 0.2f;
        poseRoll += (tRoll - poseRoll) * k; poseLean += (tLean - poseLean) * k;
        poseX += (tX - poseX) * k; poseY += (tY - poseY) * k; poseZ += (tZ - poseZ) * k;

        if (blood > 0) {
            swordToCam(0, 1.25f, 0);
            float tx = camX + rx * sw[0] + fx * sw[2], ty = camY + sw[1], tz = camZ + rz * sw[0] + fz * sw[2];
            int every = Math.max(2, (int) (10 - 7 * blood));
            if (tickN % every == 0) addDrop(tx, ty, tz, 0, -0.01f, 0);
            if (attackT >= 6 && attackT <= 12)
                for (int i = 0; i < 2; i++) {
                    float a = -0.10f - rnd() * 0.08f, b = 0.04f + rnd() * 0.05f;
                    addDrop(tx, ty, tz, rx * a + fx * b, rnd() * 0.03f, rz * a + fz * b);
                }
        }
        for (int i = drops.size() - 1; i >= 0; i--) {
            Drop d = drops.get(i);
            d.vy -= 0.014f; d.x += d.vx; d.y += d.vy; d.z += d.vz;
            if (d.y < 0.03f) drops.remove(i);
        }
    }

    void addDrop(float x, float y, float z, float vx, float vy, float vz) {
        Drop d = new Drop(); d.x = x; d.y = y; d.z = z; d.vx = vx; d.vy = vy; d.vz = vz; d.size = 0.03f; drops.add(d);
    }
}
