package com.kurukshetra.game;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Lightweight procedural audio for Kurukshetra.
 * Audio is rendered on its own thread; game/render code only queues small events.
 */
final class AudioEngine {
    private static final int RATE = 22050;
    private static final int FRAMES = 512;
    private static final int SWING = 1, CLASH = 2, HIT = 3, FOOTSTEP = 4,
            ENEMY_HIT = 5, WATER_STEP = 6, DEATH = 7, VICTORY = 8;

    private static final class Event {
        final int type;
        final float pan, gain;
        Event(int type, float pan, float gain) {
            this.type = type; this.pan = pan; this.gain = gain;
        }
    }
    private static final class Voice {
        int type, age, length;
        float phase, pan, gain, frequency;
    }

    private final ConcurrentLinkedQueue<Event> events = new ConcurrentLinkedQueue<>();
    private final ArrayList<Voice> voices = new ArrayList<>();
    private volatile boolean running;
    private volatile int scene;
    private Thread thread;
    private AudioTrack track;
    private int lastPhase = -1, lastHp = 100, footTicks, lastAttackT, lastDeadTimer;
    private float lastX, lastZ;
    private long noiseState = 0x1234abcdL;

    void start() {
        if (running) return;
        int min = AudioTrack.getMinBufferSize(RATE,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return;
        try {
            track = new AudioTrack(AudioManager.STREAM_MUSIC, RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, FRAMES * 4), AudioTrack.MODE_STREAM);
            track.play();
            running = true;
            thread = new Thread(this::audioLoop, "kurukshetra-audio");
            thread.setDaemon(true);
            thread.start();
        } catch (Exception e) {
            running = false;
            if (track != null) { track.release(); track = null; }
        }
    }

    void stop() {
        running = false;
        if (thread != null) {
            try { thread.join(500); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        if (track != null) {
            try { track.pause(); track.flush(); } catch (Exception ignored) { }
            track.release();
            track = null;
        }
        events.clear();
        voices.clear();
    }

    /** Called after each game tick. It never performs audio I/O. */
    void update(Game g, boolean moving) {
        if (!running) return;
        if (g.phase != lastPhase) {
            lastPhase = g.phase;
            scene = g.phase;
            if (g.phase == 2) enqueue(CLASH, 0, 0, g.yaw);
            if (g.phase == 3) enqueue(VICTORY, g.px, g.pz, g.yaw);
        }
        if (g.attackT > 0 && lastAttackT == 0) enqueue(SWING, 0, 0, g.yaw);
        if (g.attackT == 7 && lastAttackT != 7) {
            Game.Soldier nearest = null;
            float best = Float.MAX_VALUE;
            for (Game.Soldier soldier : g.soldiers) {
                if (!soldier.alive) continue;
                float dx = soldier.x - g.px, dz = soldier.z - g.pz;
                float d2 = dx * dx + dz * dz;
                if (d2 < best) { best = d2; nearest = soldier; }
            }
            if (nearest != null && best < 2.8f * 2.8f)
                enqueue(HIT, nearest.x, nearest.z, g.yaw);
        }
        if (g.hp < lastHp) {
            Game.Soldier nearest = null;
            float best = Float.MAX_VALUE;
            for (Game.Soldier soldier : g.soldiers) {
                if (!soldier.alive) continue;
                float dx = soldier.x - g.px, dz = soldier.z - g.pz;
                float d2 = dx * dx + dz * dz;
                if (d2 < best) { best = d2; nearest = soldier; }
            }
            if (nearest != null) enqueue(ENEMY_HIT, nearest.x, nearest.z, g.yaw);
        }
        if (g.deadTimer > 0 && lastDeadTimer == 0) enqueue(DEATH, g.px, g.pz, g.yaw);
        lastDeadTimer = g.deadTimer;
        lastHp = g.hp;
        lastAttackT = g.attackT;

        if (moving && (g.phase == 1 || g.phase == 2)) {
            if (++footTicks >= (g.wading > 0.5f ? 16 : 12)) {
                footTicks = 0;
                enqueue(g.wading > 0.5f ? WATER_STEP : FOOTSTEP, g.px, g.pz, g.yaw);
            }
        } else footTicks = 0;
        lastX = g.px; lastZ = g.pz;
    }

    private void enqueue(int type, float sourceX, float sourceZ, float yaw) {
        float dx = sourceX - lastX, dz = sourceZ - lastZ;
        float distance = (float)Math.sqrt(dx * dx + dz * dz);
        float bearing = (float)Math.atan2(dx, dz) - yaw;
        float pan = (float)Math.sin(bearing);
        float gain = 1.0f / (1.0f + distance * 0.35f);
        events.offer(new Event(type, pan, gain));
    }

    private float noise() {
        noiseState = noiseState * 6364136223846793005L + 1442695040888963407L;
        return ((noiseState >>> 40) / 8388608.0f) - 1.0f;
    }

    private void audioLoop() {
        short[] pcm = new short[FRAMES * 2];
        float ambiencePhase = 0, ambiencePhase2 = 0, musicPhase1 = 0, musicPhase2 = 0, musicPhase3 = 0;
        while (running) {
            for (int i = 0; i < FRAMES; i++) {
                Event e;
                while ((e = events.poll()) != null) {
                    Voice v = new Voice();
                    v.type = e.type; v.pan = e.pan; v.gain = e.gain;
                    switch (v.type) {
                        case SWING: v.length = 5000; v.frequency = 310; break;
                        case CLASH: v.length = 8500; v.frequency = 95; break;
                        case HIT: v.length = 6500; v.frequency = 72; break;
                        case FOOTSTEP: v.length = 3000; v.frequency = 58; break;
                        case WATER_STEP: v.length = 4200; v.frequency = 115; break;
                        case VICTORY: v.length = 24000; v.frequency = 440; break;
                        case ENEMY_HIT: v.length = 7000; v.frequency = 125; break;
                        default: v.length = 18000; v.frequency = 55; break;
                    }
                    if (voices.size() < 20) voices.add(v);
                }

                float left = 0, right = 0;
                float ambience = scene == 0 || scene == 5 ? 0.10f : 0.22f;
                ambiencePhase += 2.0f * (float)Math.PI * 54 / RATE;
                ambiencePhase2 += 2.0f * (float)Math.PI * 81 / RATE;
                float wind = (float)Math.sin(ambiencePhase) * 0.035f
                        + (float)Math.sin(ambiencePhase2) * 0.018f + noise() * 0.025f;
                float fire = (scene == 1 || scene == 2 || scene == 3 || scene == 4)
                        ? Math.max(0, noise() - 0.72f) * 0.12f : 0;
                float bed = (wind + fire) * ambience;
                // A quiet synthesized drone changes harmony when combat begins.
                float musicGain = scene == 2 ? 0.075f : (scene == 0 || scene == 5 ? 0.025f : 0.045f);
                float root = scene == 2 ? 73.42f : 55.0f;
                musicPhase1 += 2.0f * (float)Math.PI * root / RATE;
                musicPhase2 += 2.0f * (float)Math.PI * root * 1.5f / RATE;
                musicPhase3 += 2.0f * (float)Math.PI * root * 2.0f / RATE;
                float drone = ((float)Math.sin(musicPhase1) * 0.55f
                        + (float)Math.sin(musicPhase2) * 0.25f
                        + (float)Math.sin(musicPhase3) * 0.12f) * musicGain;
                left += bed + drone; right += bed + drone;

                for (int j = voices.size() - 1; j >= 0; j--) {
                    Voice v = voices.get(j);
                    float t = v.age / (float)v.length;
                    float env = (1.0f - t) * (1.0f - t);
                    float n = noise();
                    float wave;
                    if (v.type == SWING) {
                        float f = v.frequency + 900 * (1 - t);
                        v.phase += 2 * Math.PI * f / RATE;
                        wave = (float)Math.sin(v.phase) * 0.45f + n * 0.25f;
                    } else if (v.type == FOOTSTEP || v.type == WATER_STEP) {
                        v.phase += 2 * Math.PI * v.frequency / RATE;
                        wave = (float)Math.sin(v.phase) * 0.65f + n * (v.type == WATER_STEP ? 0.35f : 0.12f);
                    } else if (v.type == VICTORY) {
                        v.phase += 2 * Math.PI * (v.frequency + 220 * t) / RATE;
                        wave = (float)Math.sin(v.phase) * 0.45f + (float)Math.sin(v.phase * 1.5) * 0.18f;
                    } else {
                        v.phase += 2 * Math.PI * (v.frequency * (1 - 0.45f * t)) / RATE;
                        wave = (float)Math.sin(v.phase) * 0.55f + n * 0.55f;
                    }
                    float sample = wave * env * v.gain * 0.42f;
                    float l = (1 - v.pan) * 0.5f, r = (1 + v.pan) * 0.5f;
                    left += sample * l; right += sample * r;
                    if (++v.age >= v.length) voices.remove(j);
                }
                pcm[i * 2] = (short)(Math.max(-1, Math.min(1, left)) * 32767);
                pcm[i * 2 + 1] = (short)(Math.max(-1, Math.min(1, right)) * 32767);
            }
            if (running && track != null) {
                try { track.write(pcm, 0, pcm.length); }
                catch (IllegalStateException ignored) { running = false; }
            }
        }
    }
}
