package com.example.cleanrecovery.music.player;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.widget.TextView;
import android.widget.SeekBar;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.music.MusicApp;
import com.example.cleanrecovery.music.data.SongInfo;
import com.example.cleanrecovery.music.ui.MusicPlayerActivity;
import com.example.cleanrecovery.music.ui.MusicSeekBar;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Local silent PCM only. No account, real track or remote resolver is used. */
@RunWith(AndroidJUnit4.class)
public final class PlaybackSafetyDeviceTest {
    private final Instrumentation inst = InstrumentationRegistry.getInstrumentation();
    private final Context context = inst.getTargetContext();
    private MusicPlayer player;
    private SharedPreferences prefs;
    private File wav;
    private SongInfo song;
    private Activity screen;
    private MusicPlayer.PlayUrlResolver savedResolver;
    private boolean restore;
    private String previousSession;
    private String oldProgressId;
    private Integer oldPosition;
    private Boolean lyricsEnabled;
    private boolean recordGesture;
    private SharedPreferences gesturePrefs;
    private Boolean originalGlass;

    @Before public void prepare() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        prefs = context.getSharedPreferences("music_player_prefs", 0);
        com.example.cleanrecovery.baseline.CoreBaselineDeviceTest.requireEmptyPlayer(prefs);
        previousSession = prefs.getString("last_playback_session", null);
        SharedPreferences checkpoint = context.getSharedPreferences("music_playback_position", 0);
        oldProgressId = checkpoint.getString("session", null);
        oldPosition = checkpoint.contains("ms") ? checkpoint.getInt("ms", 0) : null;
        SharedPreferences lyrics = DesktopLyricsSettings.get(context);
        if (lyrics.contains(DesktopLyricsSettings.ENABLED)) {
            lyricsEnabled = lyrics.getBoolean(DesktopLyricsSettings.ENABLED, false);
        }
        player = onMain(() -> MusicApp.init(context).player);
        assumeTrue(onMain(() -> player.getQueue().isEmpty()));
        Field f = MusicPlayer.class.getDeclaredField("urlResolver");
        f.setAccessible(true);
        savedResolver = (MusicPlayer.PlayUrlResolver) f.get(null);
        restore = true;
        recordGesture = "true".equals(InstrumentationRegistry.getArguments().getString("recordS0"));
        if (recordGesture) {
            gesturePrefs = context.getSharedPreferences(com.example.cleanrecovery.experimental.TiltGlassPrefs.NAME, 0);
            if (gesturePrefs.contains("enabled")) originalGlass = gesturePrefs.getBoolean("enabled", true);
            assertTrue(gesturePrefs.edit().putBoolean("enabled", false).commit());
        }
        wav = File.createTempFile("s0-silence-", ".wav", context.getCacheDir());
        int bytes = 8000 * 2 * 3600;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes()).putInt(36 + bytes).put("WAVEfmt ".getBytes()).putInt(16);
        header.putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        header.put("data".getBytes()).putInt(bytes);
        try (RandomAccessFile file = new RandomAccessFile(wav, "rw")) {
            file.write(header.array());
            file.setLength(bytes + 44L);
        }
        song = new SongInfo();
        song.hash = "";
        song.title = "S0 · 本地播放测试";
        song.artist = "PCM";
        song.duration = 3600;
        song.localPath = wav.getAbsolutePath();
    }

    @After public void finish() throws Exception {
        if (!restore) return;
        if (recordGesture) {
            assertTrue((originalGlass == null ? gesturePrefs.edit().remove("enabled")
                    : gesturePrefs.edit().putBoolean("enabled", originalGlass)).commit());
        }
        onMain(() -> {
            if (screen != null) screen.finish();
            player.clearQueue();
            player.release();
            MusicPlayer.setPlayUrlResolver(savedResolver);
            context.stopService(new Intent(context, MusicService.class));
            return null;
        });
        inst.waitForIdleSync();
        awaitMusicService(false);
        // System UI may still send stop for a just-removed media card. Do not create
        // the next independent session while the system is processing this removal.
        SystemClock.sleep(650);
        inst.waitForIdleSync();
        assertEquals(MusicPlayer.State.IDLE, onMain(player::getState));
        assertTrue(prefs.edit().putString("last_playback_session", previousSession).commit());
        SharedPreferences.Editor checkpoint = context.getSharedPreferences("music_playback_position", 0)
                .edit().putString("session", oldProgressId);
        if (oldPosition == null) checkpoint.remove("ms"); else checkpoint.putInt("ms", oldPosition);
        assertTrue(checkpoint.commit());
        SharedPreferences.Editor settings = DesktopLyricsSettings.get(context).edit();
        if (lyricsEnabled == null) settings.remove(DesktopLyricsSettings.ENABLED);
        else settings.putBoolean(DesktopLyricsSettings.ENABLED, lyricsEnabled);
        assertTrue(settings.commit());
        if (wav != null) assertTrue(wav.delete());
    }

    @Test public void closeWhileResolvingDiscardsTheLateUrlAndRetainsQueue() throws Exception {
        CountDownLatch resolving = new CountDownLatch(1);
        CountDownLatch permitReturn = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        song.localPath = null;
        MusicPlayer.Callback counter = new MusicPlayer.Callback() {
            public void onStateChanged(MusicPlayer.State s) { if (s == MusicPlayer.State.PLAYING) starts.incrementAndGet(); }
            public void onProgressChanged(int current, int total) {}
            public void onSongChanged(SongInfo next) {}
            public void onError(String error) {}
        };
        MusicPlayer.setPlayUrlResolver(s -> {
            resolving.countDown();
            try {
                if (!permitReturn.await(15, TimeUnit.SECONDS)) return null;
                return wav.getAbsolutePath();
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        });
        try {
            onMain(() -> { player.addCallback(counter); player.play(Collections.singletonList(song), 0); return null; });
            assertTrue(resolving.await(5, TimeUnit.SECONDS));
            context.startService(new Intent(context, MusicService.class).setAction(MusicService.ACTION_CLOSE));
            awaitState(MusicPlayer.State.PAUSED);
            permitReturn.countDown();
            Field f = MusicPlayer.class.getDeclaredField("resolverExecutor");
            f.setAccessible(true);
            ((ExecutorService) f.get(player)).submit(() -> {}).get(5, TimeUnit.SECONDS);
            inst.waitForIdleSync();
            SystemClock.sleep(950);
            assertEquals(0, starts.get());
            assertEquals(MusicPlayer.State.PAUSED, onMain(player::getState));
            assertSame(song, onMain(player::currentSong));
            onMain(() -> { player.toggle(); return null; });
            awaitState(MusicPlayer.State.PLAYING);
            assertEquals(1, starts.get());
        } finally {
            permitReturn.countDown();
            onMain(() -> { player.removeCallback(counter); return null; });
        }
    }

    @Test public void pauseDuringPrepareKeepsTheTrackSilent() throws Exception {
        onMain(() -> {
            player.play(Collections.singletonList(song), 0);
            assertEquals(MusicPlayer.State.LOADING, player.getState());
            player.pause();
            return null;
        });
        SystemClock.sleep(1000);
        assertEquals(MusicPlayer.State.PAUSED, onMain(player::getState));
        assertEquals(0, (int) onMain(player::getCurrentPosition));
        assertSame(song, onMain(player::currentSong));
        onMain(() -> { player.resume(); return null; });
        awaitState(MusicPlayer.State.PLAYING);
    }

    @Test public void immediatePauseCompletesPendingForegroundStart() throws Exception {
        onMain(() -> {
            player.play(Collections.singletonList(song), 0);
            player.pause();
            return null;
        });
        inst.waitForIdleSync();
        awaitMusicService(true);
        // Wait past the normal foreground-service deadline without a resume to mask a failed start.
        SystemClock.sleep(12_000);
        assertEquals(MusicPlayer.State.PAUSED, onMain(player::getState));
        assertSame(song, onMain(player::currentSong));
        assertNull(onMain(this::backend));
        android.app.ActivityManager.RunningServiceInfo paused = runningMusicService();
        assertNotNull(paused);
        assertFalse(paused.foreground);
    }

    @Test public void foregroundStartQueuedBeforeCloseDoesNotRestoreNotification() throws Exception {
        onMain(() -> { player.play(Collections.singletonList(song), 0); return null; });
        awaitState(MusicPlayer.State.PLAYING);
        awaitMusicService(true);
        long deadline = SystemClock.elapsedRealtime() + 4000;
        android.app.ActivityManager.RunningServiceInfo playing;
        do {
            playing = runningMusicService();
            if (playing != null && playing.foreground) break;
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        assertNotNull(playing);
        assertTrue("Playback never reached the foreground", playing.foreground);
        Intent stale = MusicService.foregroundIntent(context);
        context.startService(new Intent(context, MusicService.class).setAction(MusicService.ACTION_CLOSE));
        awaitState(MusicPlayer.State.PAUSED);
        awaitMusicService(false);
        if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(stale);
        else context.startService(stale);
        inst.waitForIdleSync();
        SystemClock.sleep(900);
        awaitMusicService(false);
        assertEquals(MusicPlayer.State.PAUSED, onMain(player::getState));
        assertSame(song, onMain(player::currentSong));
        for (android.service.notification.StatusBarNotification active
                : context.getSystemService(android.app.NotificationManager.class).getActiveNotifications()) {
            assertNotEquals("Closed playback notification returned", 1001, active.getId());
        }
    }

    @SuppressWarnings("deprecation")
    private android.app.ActivityManager.RunningServiceInfo runningMusicService() {
        android.app.ActivityManager manager = context.getSystemService(android.app.ActivityManager.class);
        for (android.app.ActivityManager.RunningServiceInfo service : manager.getRunningServices(100)) {
            if (MusicService.class.getName().equals(service.service.getClassName())
                    && service.pid == android.os.Process.myPid() && service.started) return service;
        }
        return null;
    }

    private void awaitMusicService(boolean expected) {
        long deadline = SystemClock.elapsedRealtime() + 4000;
        while ((runningMusicService() != null) != expected && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(30);
        }
        assertEquals("Unexpected MusicService lifecycle", expected, runningMusicService() != null);
    }

    @Test public void closeWinsWhenCompletionIsAlreadyQueued() throws Exception {
        onMain(() -> { player.play(Collections.singletonList(song), 0); return null; });
        awaitState(MusicPlayer.State.PLAYING);
        onMain(() -> {
            // Advance the native backend to EOF while the main looper still owns the close command.
            android.media.MediaPlayer backend = backend();
            backend.seekTo(3_599_800);
            long deadline = SystemClock.elapsedRealtime() + 2500;
            while (backend.isPlaying() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10);
            assertFalse("Expected the native track to finish", backend.isPlaying());
            assertEquals(MusicPlayer.State.PLAYING, player.getState());
            player.pause();
            assertEquals(MusicPlayer.State.PAUSED, player.getState());
            return null;
        });
        inst.waitForIdleSync();
        SystemClock.sleep(1000);
        assertSame(song, onMain(player::currentSong));
        assertEquals(MusicPlayer.State.PAUSED, onMain(player::getState));
        onMain(() -> { player.resume(); return null; });
        awaitState(MusicPlayer.State.PLAYING);
    }

    @Test public void brokenBackendCannotDefeatCloseOrPreventExplicitRetry() throws Exception {
        onMain(() -> { player.play(Collections.singletonList(song), 0); return null; });
        awaitState(MusicPlayer.State.PLAYING);
        onMain(() -> {
            backend().release(); // isPlaying() is now illegal.
            player.pause();
            assertEquals(MusicPlayer.State.PAUSED, player.getState());
            return null;
        });
        SystemClock.sleep(950);
        assertEquals(MusicPlayer.State.PAUSED, onMain(player::getState));
        assertSame(song, onMain(player::currentSong));
        onMain(() -> { player.resume(); return null; });
        awaitState(MusicPlayer.State.PLAYING);
    }

    private android.media.MediaPlayer backend() throws Exception {
        Field field = MusicPlayer.class.getDeclaredField("player");
        field.setAccessible(true);
        return (android.media.MediaPlayer) field.get(player);
    }

    /** Also used by the mixed, isolated download/browser/scan baseline. */
    public MusicPlayer startLocalFixture() throws Exception {
        onMain(() -> { player.play(Collections.singletonList(song), 0); return null; });
        awaitState(MusicPlayer.State.PLAYING);
        return player;
    }

    @Test public void pausedRateAndStaleFocusNeverRestartPlayback() throws Exception {
        startLocalFixture();
        Field field = MusicPlayer.class.getDeclaredField("focus");
        field.setAccessible(true);
        Field holder = MusicAudioFocus.class.getDeclaredField("listener");
        holder.setAccessible(true);
        android.media.AudioManager.OnAudioFocusChangeListener callback = onMain(() ->
                (android.media.AudioManager.OnAudioFocusChangeListener) holder.get(field.get(player)));
        assertNotNull(callback);
        callback.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
        awaitState(MusicPlayer.State.PAUSED);
        callback.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_GAIN);
        awaitState(MusicPlayer.State.PLAYING);
        callback.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
        awaitState(MusicPlayer.State.PAUSED);
        onMain(() -> {
            player.pause();
            player.setPlaybackSpeed(1.25f);
            player.setSleepTimerMinutes(5);
            player.setSleepMode(MusicPlayer.SleepMode.END_OF_SONG);
            assertEquals(MusicPlayer.SleepMode.END_OF_SONG, player.getSleepMode());
            assertFalse(backend().isPlaying());
            return null;
        });
        callback.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_GAIN);
        inst.waitForIdleSync();
        onMain(() -> {
            assertFalse(backend().isPlaying());
            assertEquals(MusicPlayer.State.PAUSED, player.getState());
            player.setSleepMode(MusicPlayer.SleepMode.OFF);
            player.resume();
            assertTrue(backend().isPlaying());
            assertEquals(1.25f, backend().getPlaybackParams().getSpeed(), .02f);
            player.setPlaybackSpeed(1f);
            player.seekTo(12_345);
            assertEquals(12_345, context.getSharedPreferences("music_playback_position", 0).getInt("ms", -1));
            return null;
        });
    }

    @Test public void oneHourTrackRendersMinute48AtEightyPercent() throws Exception {
        long start = SystemClock.elapsedRealtime();
        startLocalFixture();
        long ready = SystemClock.elapsedRealtime() - start;
        screen = inst.startActivitySync(new Intent(context, MusicPlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        assertEquals(3_600_000, (int) onMain(player::getDuration), 1000);
        inst.waitForIdleSync();
        if (recordGesture) {
            assertTrue(onMain(screen::hasWindowFocus));
            Log.i("S0Player", "gestureReady pid=" + android.os.Process.myPid());
            SystemClock.sleep(2100);
        }
        dragSeekBarToEightyPercent();
        long until = SystemClock.elapsedRealtime() + 6000;
        int shown;
        do {
            SystemClock.sleep(60);
            shown = onMain(() -> ((SeekBar) screen.findViewById(R.id.player_seekbar)).getProgress());
        } while ((Math.abs(shown - 800) > 1 || Math.abs(onMain(player::getCurrentPosition) - 2_880_000) > 6000)
                && SystemClock.elapsedRealtime() < until);
        onMain(() -> { player.pause(); return null; });
        int position = onMain(player::getCurrentPosition);
        assertEquals(2_880_000, position, 6000);
        assertEquals(800, shown, 1);
        inst.waitForIdleSync();
        // Allow the player's existing entrance animation to finish before taking the reference.
        SystemClock.sleep(1500);
        inst.waitForIdleSync();
        assertTrue(onMain(screen::hasWindowFocus));
        if (recordGesture) {
            SystemClock.sleep(1400);
            assertTrue(onMain(screen::hasWindowFocus));
            Log.i("S0Player", "gestureDone positionMs=" + position + " shown=" + shown);
            return;
        }
        saveReference("s0-player.png");
        SharedPreferences glass = context.getSharedPreferences(
                com.example.cleanrecovery.experimental.TiltGlassPrefs.NAME, 0);
        boolean present = glass.contains("enabled");
        boolean enabled = glass.getBoolean("enabled", true);
        try {
            // The emulator's fixed inclination blurs the bottom controls. Record a second,
            // opt-out reference without changing the app's defaults or drawing code.
            assertTrue(glass.edit().putBoolean("enabled", false).commit());
            inst.waitForIdleSync();
            SystemClock.sleep(300);
            saveReference("s0-player-clear.png");
        } finally {
            assertTrue((present ? glass.edit().putBoolean("enabled", enabled)
                    : glass.edit().remove("enabled")).commit());
        }
        Log.i("S0Player", "localPlayingMs=" + ready + " positionMs=" + position + " shown=" + shown);
    }

    private void dragSeekBarToEightyPercent() throws Exception {
        float[] points = onMain(() -> {
            MusicSeekBar bar = screen.findViewById(R.id.player_seekbar);
            int[] origin = new int[2];
            bar.getLocationOnScreen(origin);
            assertTrue(screen.hasWindowFocus() && bar.isShown() && bar.getWidth() > 0);
            return new float[] {origin[0] + bar.positionX(0), origin[0] + bar.positionX(.8f),
                    origin[1] + bar.getHeight() / 2f};
        });
        long down = SystemClock.uptimeMillis();
        touch(down, MotionEvent.ACTION_DOWN, points[0], points[2]);
        try {
            for (int i = 1; i <= 8; i++) {
                SystemClock.sleep(recordGesture ? 150 : 25);
                touch(down, MotionEvent.ACTION_MOVE, points[0] + (points[1] - points[0]) * i / 8f, points[2]);
            }
            inst.waitForIdleSync();
            onMain(() -> {
                SeekBar bar = screen.findViewById(R.id.player_seekbar);
                TextView preview = screen.findViewById(R.id.player_seek_preview);
                assertEquals(800, bar.getProgress(), 1);
                assertTrue(preview.isShown());
                int seconds = bar.getProgress() * 3600 / 1000;
                assertEquals(String.format(java.util.Locale.US, "%02d:%02d", seconds / 60, seconds % 60),
                        preview.getText().toString());
                assertTrue("Must only seek on release", player.getCurrentPosition() < 30_000);
                return null;
            });
        } finally {
            touch(down, MotionEvent.ACTION_UP, points[1], points[2]);
        }
        assertFalse(onMain(() -> screen.findViewById(R.id.player_seek_preview).isShown()));
    }

    private void touch(long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        try { inst.sendPointerSync(event); } finally { event.recycle(); }
    }

    private void saveReference(String fileName) throws Exception {
        assertTrue(onMain(screen::hasWindowFocus));
        Bitmap reference = inst.getUiAutomation().takeScreenshot();
        assertNotNull(reference);
        File evidence = new File(context.getExternalFilesDir(null), fileName);
        try (FileOutputStream out = new FileOutputStream(evidence)) {
            assertTrue(reference.compress(Bitmap.CompressFormat.PNG, 100, out));
        } finally { reference.recycle(); }
    }

    private void awaitState(MusicPlayer.State desired) throws Exception {
        long until = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < until) {
            if (onMain(player::getState) == desired) return;
            SystemClock.sleep(20);
        }
        assertEquals(desired, onMain(player::getState));
    }

    private <T> T onMain(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        inst.runOnMainSync(task);
        return task.get();
    }
}
