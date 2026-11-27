package com.example.aisightmobile;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Text-to-speech with TWO lanes, like the Pi build:
 *   say()          routine announcements. If anything is already being said they are DROPPED (stale news is worse
 *                  than none), and they never cut anything off.
 *   sayPriority()  command confirmations, alerts, OCR results. Interrupts routine speech, but queues behind other
 *                  priority speech so two alerts never cut each other off.
 * The old code used QUEUE_FLUSH for both, so a routine "chair, 2 m" could cut a "Camera disconnected" mid-sentence.
 */
final class SpeechOutput {
    interface Listener {
        void onReady(boolean ok);
        /** The phone has no voice for the chosen language; speech falls back to English. */
        void onLanguageMissing(boolean filipino);
    }

    private final AppSettings settings;
    private final Listener listener;
    private TextToSpeech tts;
    private volatile boolean ready;
    private final AtomicInteger counter = new AtomicInteger();
    /** utterance id -> {startedAt, isPriority} for everything queued or speaking */
    private final Map<String, long[]> live = new ConcurrentHashMap<>();

    SpeechOutput(Context context, AppSettings settings, Listener listener) {
        this.settings = settings;
        this.listener = listener;
        tts = new TextToSpeech(context.getApplicationContext(), status -> {
            ready = status == TextToSpeech.SUCCESS;
            if (ready) {
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { }
                    @Override public void onDone(String id) { finish(id); }
                    @Override public void onError(String id) { finish(id); }
                    @Override public void onStop(String id, boolean interrupted) { finish(id); }
                });
                configure();
            }
            listener.onReady(ready);
        });
    }

    boolean isReady() { return ready; }

    /** Re-apply language / voice / speed after a setting changed. */
    void configure() {
        if (!ready) return;
        boolean fil = settings.filipino;
        Locale wanted = fil ? new Locale("fil", "PH") : Locale.US;
        int result = tts.setLanguage(wanted);
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale.US);
            listener.onLanguageMissing(fil);
        }
        boolean female = !"male".equals(settings.gender);
        float rate = "slow".equals(settings.speed) ? 0.78f : "fast".equals(settings.speed) ? 1.2f : 1.0f;
        tts.setSpeechRate(rate);

        boolean realVoice = pickVoice(female);
        // Shifting the pitch of a voice of the WRONG gender is what made "male" sound bad. So: if we found (or the user
        // chose) a real voice, leave its pitch alone; only fall back to a small shift when nothing better exists.
        tts.setPitch(realVoice ? 1.0f : (female ? 1.05f : 0.86f));
    }

    /** A voice the phone can use right now (offline, right language). */
    static final class VoiceInfo {
        final String name;     // the engine's id, e.g. "en-us-x-iom-local"
        final String label;    // what the user sees
        VoiceInfo(String name, String label) { this.name = name; this.label = label; }
    }

    private boolean languageMatches(Voice v) {
        String lang = v.getLocale().getLanguage();
        return settings.filipino ? ("fil".equals(lang) || "tl".equals(lang)) : "en".equals(lang);
    }

    /** Offline voices for the current language, best quality first. */
    private List<Voice> usableVoices() {
        List<Voice> usable = new ArrayList<>();
        try {
            Set<Voice> all = tts.getVoices();
            if (all == null) return usable;
            for (Voice v : all) if (languageMatches(v) && !v.isNetworkConnectionRequired()) usable.add(v);
        } catch (RuntimeException ignored) {
            // some engines throw from getVoices()
        }
        Collections.sort(usable, (a, b) -> a.getQuality() != b.getQuality()
                ? b.getQuality() - a.getQuality() : a.getName().compareTo(b.getName()));
        return usable;
    }

    /** For the "Choose a voice" list. Names of the real voices are opaque codes, so they're numbered; the user previews. */
    List<VoiceInfo> listVoices() {
        List<VoiceInfo> out = new ArrayList<>();
        if (!ready) return out;
        int n = 0;
        for (Voice v : usableVoices()) {
            n++;
            String hint = guessGender(v);
            String label = "Voice " + n + "  ·  " + v.getLocale().getDisplayName()
                    + (v.getQuality() >= Voice.QUALITY_HIGH ? "  ·  high quality" : "")
                    + (hint.isEmpty() ? "" : "  ·  " + hint);
            out.add(new VoiceInfo(v.getName(), label));
        }
        return out;
    }

    /** "female" / "male" if the engine's own name says so, else "" (most Google voices are just codes). */
    private static String guessGender(Voice v) {
        String name = v.getName().toLowerCase(Locale.US);
        if (name.contains("female") || name.contains("-f-") || name.contains("#female")) return "female";
        if (name.contains("male") || name.contains("-m-") || name.contains("#male")) return "male";
        return "";
    }

    /** @return true when a real voice was selected (chosen by the user, or matched by name), so pitch can stay natural. */
    private boolean pickVoice(boolean female) {
        try {
            List<Voice> usable = usableVoices();
            String chosen = settings.voiceName;
            if (!chosen.isEmpty()) {
                for (Voice v : usable) if (v.getName().equals(chosen)) { tts.setVoice(v); return true; }
            }
            for (Voice v : usable) {                            // automatic: best voice that says it is the right gender
                String g = guessGender(v);
                if (g.equals(female ? "female" : "male")) { tts.setVoice(v); return true; }
            }
        } catch (RuntimeException ignored) {
            // fall through to the default voice
        }
        return false;
    }

    private float volumeValue() {
        switch (settings.volume) {
            case "low": return 0.45f;
            case "high": return 1.0f;
            default: return 0.8f;
        }
    }

    /** Routine announcement: dropped if the phone is already talking. @return false if it was dropped. */
    boolean say(String text) {
        if (!ready || text == null || text.isEmpty()) return false;
        purgeStale();
        if (!live.isEmpty()) return false;
        speak(text, TextToSpeech.QUEUE_ADD, false);
        return true;
    }

    /** Important: interrupts routine speech, waits behind other priority speech. */
    void sayPriority(String text) {
        if (!ready || text == null || text.isEmpty()) return;
        purgeStale();
        boolean priorityBusy = false;
        for (long[] v : live.values()) if (v[1] == 1) { priorityBusy = true; break; }
        speak(text, priorityBusy ? TextToSpeech.QUEUE_ADD : TextToSpeech.QUEUE_FLUSH, true);
    }

    private void speak(String text, int mode, boolean priority) {
        String id = (priority ? "p-" : "a-") + counter.incrementAndGet();
        live.put(id, new long[]{SystemClock.elapsedRealtime(), priority ? 1 : 0});
        Bundle params = new Bundle();
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volumeValue());
        if (tts.speak(text, mode, params, id) != TextToSpeech.SUCCESS) live.remove(id);
    }

    private void finish(String id) { if (id != null) live.remove(id); }

    /** If an engine never reports completion, don't stay silent forever. */
    private void purgeStale() {
        long now = SystemClock.elapsedRealtime();
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, long[]> e : live.entrySet()) if (now - e.getValue()[0] > 20_000) stale.add(e.getKey());
        for (String k : stale) live.remove(k);
    }

    void stopAll() {
        if (ready) tts.stop();
        live.clear();
    }

    void shutdown() {
        ready = false;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
    }
}
