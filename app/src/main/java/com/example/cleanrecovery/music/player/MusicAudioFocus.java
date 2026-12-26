package com.example.cleanrecovery.music.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import androidx.core.content.ContextCompat;

/** Main-thread focus owner. A released listener can never resume a later playback request. */
final class MusicAudioFocus {
    interface Events {
        void pauseTemporarily();
        void resumeAfterInterruption();
        void stopForOutputChange();
    }

    private final Handler main;
    private final Events events;
    private Context app;
    private AudioManager audio;
    private AudioManager.OnAudioFocusChangeListener listener;
    private AudioFocusRequest request;
    private BroadcastReceiver unplug;
    private long generation;
    private boolean interrupted;

    MusicAudioFocus(Handler main, Events events) {
        this.main = main;
        this.events = events;
    }

    boolean acquire(Context context) {
        if (listener != null && !interrupted) return true;
        release();
        app = context.getApplicationContext();
        audio = app.getSystemService(AudioManager.class);
        if (audio == null) return false;
        long owner = ++generation;
        listener = change -> main.post(() -> {
            if (generation == owner) onChange(change);
        });
        try {
            int granted;
            if (Build.VERSION.SDK_INT >= 26) {
                request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setOnAudioFocusChangeListener(listener, main)
                        .setWillPauseWhenDucked(true).build();
                granted = audio.requestAudioFocus(request);
            } else {
                granted = audio.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
            if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                release();
                return false;
            }
            unplug = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (generation == owner && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                        events.stopForOutputChange();
                    }
                }
            };
            ContextCompat.registerReceiver(app, unplug, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            return true;
        } catch (RuntimeException denied) {
            release();
            return false;
        }
    }

    private void onChange(int change) {
        if (listener == null) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            events.stopForOutputChange();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (!interrupted) {
                interrupted = true;
                events.pauseTemporarily();
            }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN && interrupted) {
            interrupted = false;
            events.resumeAfterInterruption();
        }
    }

    void release() {
        generation++;
        interrupted = false;
        if (unplug != null) {
            try { app.unregisterReceiver(unplug); } catch (IllegalArgumentException ignored) {}
            unplug = null;
        }
        if (audio != null && listener != null) {
            try {
                if (Build.VERSION.SDK_INT >= 26 && request != null) audio.abandonAudioFocusRequest(request);
                else audio.abandonAudioFocus(listener);
            } catch (RuntimeException ignored) {
                // The callbacks are already invalidated, including on audio-service death.
            }
        }
        listener = null;
        request = null;
    }
}
