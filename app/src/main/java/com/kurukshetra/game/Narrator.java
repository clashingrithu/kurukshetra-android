package com.kurukshetra.game;

import android.content.Context;
import android.speech.tts.TextToSpeech;

import java.util.Locale;

/** Speaks story captions without doing speech work on the game renderer. */
final class Narrator implements TextToSpeech.OnInitListener {
    private TextToSpeech tts;
    private boolean ready;
    private String pending;

    Narrator(Context context) {
        tts = new TextToSpeech(context.getApplicationContext(), this);
    }

    @Override public synchronized void onInit(int status) {
        if (status != TextToSpeech.SUCCESS || tts == null) return;

        int language = tts.setLanguage(Locale.US);
        if (language == TextToSpeech.LANG_MISSING_DATA
                || language == TextToSpeech.LANG_NOT_SUPPORTED) {
            return;
        }

        tts.setSpeechRate(0.95f);
        tts.setPitch(0.92f);
        ready = true;
        if (pending != null) {
            speakNow(pending);
            pending = null;
        }
    }

    synchronized void speak(String line) {
        if (line == null || line.trim().isEmpty()) return;
        if (!ready || tts == null) {
            pending = line;
            return;
        }
        speakNow(line);
    }

    private void speakNow(String line) {
        if (tts != null) {
            tts.speak(line, TextToSpeech.QUEUE_ADD, null, "story-" + System.nanoTime());
        }
    }

    synchronized void shutdown() {
        ready = false;
        pending = null;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
    }
}
