package com.kurukshetra.game;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/** Draws the software-rendered game and handles touch: left = move stick, right = drag to look, button = sword. */
public class GameView extends SurfaceView implements SurfaceHolder.Callback, Runnable {
    private static final int GAME_W = 240;      // lower = faster, higher = sharper

    private Thread thread;
    private volatile boolean running;
    private Game game;
    private final AudioEngine audio = new AudioEngine();
    private final Narrator narrator;
    private String lastNarratedLine = "";
    private Bitmap bmp;
    private final Paint paint = new Paint();
    private final Paint ui = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fpsPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private long fpsWindowStartNanos;
    private int fpsFrames;
    private float displayedFps;
    private final Rect dst = new Rect();
    private final Object lock = new Object();

    private int sw, sh;
    private float joyR, btnX, btnY, btnR;
    private int movePtr = -1, lookPtr = -1, atkPtr = -1;
    private float joyX0, joyY0, joyX, joyY, lastLookX, lookAccum;

    public GameView(Context c) {
        super(c);
        narrator = new Narrator(c);
        getHolder().addCallback(this);
        setFocusable(true);
        paint.setFilterBitmap(false);
    }

    private void newGame() {
        int gh = Math.max(100, Math.min(220, Math.round(GAME_W * (float) sh / sw)));
        game = new Game(GAME_W, gh);
        lastNarratedLine = "";
        bmp = Bitmap.createBitmap(GAME_W, gh, Bitmap.Config.ARGB_8888);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        sw = w; sh = h;
        dst.set(0, 0, w, h);
        float m = Math.min(w, h);
        joyR = m * 0.18f; btnR = m * 0.13f; btnX = w - btnR * 1.9f; btnY = h - btnR * 1.9f;
        if (game == null) newGame();
        if (thread == null) {
            audio.start();
            running = true;
            thread = new Thread(this, "game");
            thread.start();
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        running = false;
        audio.stop();
        if (thread != null) {
            try { thread.join(); } catch (InterruptedException ignored) { }
            thread = null;
        }
    }

    @Override public void run() {
        final double STEP = 1.0 / 30.0;
        long last = System.nanoTime();
        double acc = 0;
        while (running) {
            long now = System.nanoTime();
            acc += (now - last) / 1e9; last = now;
            if (acc > 0.25) acc = 0.25;
            int n = 0;
            while (acc >= STEP) {
                Game.Input in = readInput();
                if (game.finished && in.attack) newGame();      // tap the sword button to play again
                game.tick(in);
                speakStoryCaption();
                audio.update(game, Math.abs(in.move) + Math.abs(in.strafe) > 0.05f);
                acc -= STEP; n++;
            }
            if (n == 0) {
                try { Thread.sleep(3); } catch (InterruptedException ignored) { }
                continue;
            }
            game.render();
            bmp.setPixels(game.fb, 0, game.W, 0, 0, game.W, game.H);
            Canvas c = null;
            SurfaceHolder h = getHolder();
            try {
                c = h.lockCanvas();
                if (c != null) {
                    c.drawBitmap(bmp, null, dst, paint);
                    drawControls(c);
                    drawFps(c);
                }
            } finally {
                if (c != null) h.unlockCanvasAndPost(c);
            }
        }
    }

    private void drawFps(Canvas c) {
        long now = System.nanoTime();
        if (fpsWindowStartNanos == 0L) fpsWindowStartNanos = now;
        fpsFrames++;
        long elapsed = now - fpsWindowStartNanos;
        if (elapsed >= 1_000_000_000L) {
            displayedFps = fpsFrames * 1_000_000_000f / elapsed;
            fpsFrames = 0;
            fpsWindowStartNanos = now;
        }

        fpsPaint.setColor(0xEEFFFFFF);
        fpsPaint.setTextSize(Math.max(18f, Math.min(sw, sh) * 0.035f));
        fpsPaint.setShadowLayer(3f, 1f, 1f, 0xCC000000);
        c.drawText("FPS: " + Math.round(displayedFps), 16f, fpsPaint.getTextSize() + 12f, fpsPaint);
        fpsPaint.clearShadowLayer();
    }

    private void speakStoryCaption() {
        if (game.vA <= 0.08f) return;
        String line = (game.vTop + " " + game.vBot).trim().replaceAll("\\s+", " ");
        if (line.isEmpty() || line.equals(lastNarratedLine)) return;
        lastNarratedLine = line;
        narrator.speak(line);
    }

    void release() {
        narrator.shutdown();
        audio.stop();
    }

    private Game.Input readInput() {
        Game.Input in = new Game.Input();
        synchronized (lock) {
            if (movePtr != -1) {
                float dx = (joyX - joyX0) / joyR, dy = (joyY - joyY0) / joyR;
                float len = (float) Math.sqrt(dx * dx + dy * dy);
                if (len > 1) { dx /= len; dy /= len; len = 1; }
                if (len > 0.15f) { in.strafe = dx; in.move = -dy; }
            }
            in.look = lookAccum; lookAccum = 0;
            in.attack = atkPtr != -1;
        }
        return in;
    }

    private void drawControls(Canvas c) {
        ui.setStyle(Paint.Style.STROKE);
        ui.setStrokeWidth(4);
        ui.setColor(0x66FFFFFF);
        float cx = movePtr != -1 ? joyX0 : sw * 0.15f, cy = movePtr != -1 ? joyY0 : sh * 0.72f;
        c.drawCircle(cx, cy, joyR, ui);
        float kx = cx, ky = cy;
        if (movePtr != -1) {
            float dx = joyX - joyX0, dy = joyY - joyY0;
            float len = (float) Math.sqrt(dx * dx + dy * dy);
            if (len > joyR) { dx *= joyR / len; dy *= joyR / len; }
            kx = joyX0 + dx; ky = joyY0 + dy;
        }
        ui.setStyle(Paint.Style.FILL);
        ui.setColor(0x55FFFFFF);
        c.drawCircle(kx, ky, joyR * 0.4f, ui);
        ui.setColor(atkPtr != -1 ? 0xAAE03020 : 0x77B02015);
        c.drawCircle(btnX, btnY, btnR, ui);
        ui.setColor(0xDDFFFFFF);
        ui.setTextAlign(Paint.Align.CENTER);
        ui.setTextSize(btnR * 0.38f);
        c.drawText("SWORD", btnX, btnY + btnR * 0.13f, ui);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        synchronized (lock) {
            int a = e.getActionMasked(), idx = e.getActionIndex();
            switch (a) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int id = e.getPointerId(idx);
                    float x = e.getX(idx), y = e.getY(idx);
                    float dx = x - btnX, dy = y - btnY;
                    if (dx * dx + dy * dy <= btnR * btnR * 1.7f && atkPtr == -1) atkPtr = id;
                    else if (x < sw / 2f) { if (movePtr == -1) { movePtr = id; joyX0 = joyX = x; joyY0 = joyY = y; } }
                    else if (lookPtr == -1) { lookPtr = id; lastLookX = x; }
                    break;
                }
                case MotionEvent.ACTION_MOVE:
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        int id = e.getPointerId(i);
                        float x = e.getX(i), y = e.getY(i);
                        if (id == movePtr) { joyX = x; joyY = y; }
                        else if (id == lookPtr) { lookAccum += (x - lastLookX) / sw * 4.0f; lastLookX = x; }
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP: {
                    int id = e.getPointerId(idx);
                    if (id == movePtr) movePtr = -1;
                    if (id == lookPtr) lookPtr = -1;
                    if (id == atkPtr) atkPtr = -1;
                    break;
                }
                case MotionEvent.ACTION_CANCEL:
                    movePtr = lookPtr = atkPtr = -1;
                    break;
                default: break;
            }
        }
        return true;
    }
}
