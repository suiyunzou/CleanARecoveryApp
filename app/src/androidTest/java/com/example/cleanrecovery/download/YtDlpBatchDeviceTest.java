package com.example.cleanrecovery.download;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import com.example.cleanrecovery.experiment.RecoveryCandidate;
import com.example.cleanrecovery.experiment.cache.CacheProfileScanner;
import com.example.cleanrecovery.music.data.SongInfo;
import com.example.cleanrecovery.music.player.MusicPlayer;
import com.example.cleanrecovery.music.player.PlaybackSafetyDeviceTest;
import com.example.cleanrecovery.ui.activity.BrowserActivity;
import com.example.cleanrecovery.ui.activity.BrowserDownloadBridge;
import com.example.cleanrecovery.ui.browser.BrowserPrefs;
import java.util.concurrent.atomic.AtomicReference;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.widget.RadioButton;
import android.view.View;
import android.view.ViewGroup;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.ui.activity.UniversalDownloadActivity;
import org.junit.Test;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Exercises the real activity and service without opening a production journal, preference or workspace. */
public class YtDlpBatchDeviceTest {
    final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    final Context context = instrumentation.getTargetContext();

    @Test public void realThreePlatformBatchSelectsQualityAndDownloads() throws Exception {
        isolated(fixture -> {
            Activity activity = launch("https://youtu.be/jNQXAC9IVRw\nhttps://www.bilibili.com/video/BV1GJ411x7h7?p=1\nhttps://www.iesdouyin.com/share/video/6982497745948921092/");
            try {
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 240000);
                onMain(() -> {
                    assertEquals(3, YtDlpDownloadService.state().jobs.size());
                    for (YtDlpDownloadService.Job job : YtDlpDownloadService.state().jobs) {
                        assertEquals(job.url + ": " + job.error, "", job.error);
                        assertNotNull(job.media);
                        YtDlpMedia.Choice choice = job.media.videos.get(job.media.videos.size() - 1);
                        RadioButton button = popupChoice(activity, job, choice);
                        assertNotNull("Actual per-video quality control", button);
                        button.performClick();
                        assertSame(choice, job.choice);
                    }
                    activity.findViewById(R.id.universal_start_download_button).performClick();
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 360000);
                List<YtDlpDownloadService.Job> jobs = new ArrayList<>();
                onMain(() -> jobs.addAll(YtDlpDownloadService.state().jobs));
                for (YtDlpDownloadService.Job job : jobs) {
                    assertEquals(job.url + ": " + job.error, "", job.error);
                    assertNotNull(job.url, job.path);
                    android.media.MediaExtractor extractor = new android.media.MediaExtractor();
                    boolean video = false, audio = false; long duration = 0; int height = 0;
                    try {
                        extractor.setDataSource(job.path);
                        for (int i = 0; i < extractor.getTrackCount(); i++) {
                            android.media.MediaFormat format = extractor.getTrackFormat(i);
                            String mime = format.getString(android.media.MediaFormat.KEY_MIME);
                            video |= mime != null && mime.startsWith("video/");
                            audio |= mime != null && mime.startsWith("audio/");
                            if (format.containsKey("height")) height = format.getInteger("height");
                            if (format.containsKey("durationUs")) duration = Math.max(duration, format.getLong("durationUs"));
                        }
                    } finally { extractor.release(); }
                    assertTrue(video); assertTrue(audio); assertEquals(job.choice.height, height);
                    assertTrue(duration >= job.media.durationSeconds * 980000);
                    android.util.Log.i("YtDlpAcceptance", "Batch verified " + job.url + " " + job.choice.selector + " height=" + height + " durationUs=" + duration);
                }
            } finally { onMain(activity::finish); }
        });
    }

    private View findText(ViewGroup root, String text) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) child).getText())) return child;
            if (child instanceof ViewGroup) { View found = findText((ViewGroup) child, text); if (found != null) return found; }
        }
        return null;
    }

    private RadioButton popupChoice(Activity activity, YtDlpDownloadService.Job job, YtDlpMedia.Choice choice) {
        View trigger = activity.findViewById(R.id.universal_quality_card).findViewWithTag(job.id);
        assertNotNull(trigger); trigger.performClick();
        for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) if (root instanceof ViewGroup) {
            RadioButton found = choiceButton((ViewGroup) root, choice);
            if (found != null) return found;
        }
        return null;
    }

    @Test public void compactInputAndQualityPopup() throws Exception {
        isolated(fixture -> {
            Activity activity = launch(null);
            android.content.ClipData[] previousClip = {null};
            onMain(() -> previousClip[0] = context.getSystemService(android.content.ClipboardManager.class).getPrimaryClip());
            try {
                onMain(() -> {
                    android.widget.EditText input = activity.findViewById(R.id.universal_url_input);
                    input.setText("");
                    assertFalse(activity.findViewById(R.id.universal_download_button).isEnabled());
                    assertEquals(View.VISIBLE, activity.findViewById(R.id.universal_paste_button).getVisibility());
                    assertEquals(View.GONE, activity.findViewById(R.id.universal_clear_button).getVisibility());
                    context.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(android.content.ClipData.newPlainText("link", fixture.url("stream.mpd")));
                    activity.findViewById(R.id.universal_paste_button).performClick();
                    assertEquals(fixture.url("stream.mpd"), input.getText().toString());
                    assertEquals(input.length(), input.getSelectionStart());
                    assertEquals(View.GONE, activity.findViewById(R.id.universal_paste_button).getVisibility());
                    assertEquals(View.VISIBLE, activity.findViewById(R.id.universal_clear_button).getVisibility());
                    activity.findViewById(R.id.universal_clear_button).performClick();
                    assertEquals("", input.getText().toString());
                    input.setText(fixture.url("stream.mpd")); activity.findViewById(R.id.universal_download_button).performClick();
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                onMain(() -> {
                    YtDlpDownloadService.Job job = YtDlpDownloadService.state().jobs.get(0);
                    assertNull(choiceButton((ViewGroup) activity.findViewById(R.id.universal_quality_card), job.choice));
                    RadioButton audio = popupChoice(activity, job, job.media.audios.get(0));
                    assertNotNull(audio);
                });
                instrumentation.waitForIdleSync(); Thread.sleep(3500);
                android.graphics.Bitmap screen = instrumentation.getUiAutomation().takeScreenshot();
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(evidence, "download-quality-ui.png"))) {
                    assertTrue(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
                } finally { screen.recycle(); }
                onMain(() -> {
                    for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) if (root instanceof ViewGroup) {
                        RadioButton option = choiceButton((ViewGroup) root, YtDlpDownloadService.state().jobs.get(0).media.audios.get(0));
                        if (option != null) { option.performClick(); break; }
                    }
                    assertTrue(YtDlpDownloadService.state().jobs.get(0).choice.audioOnly);
                });
            } finally { onMain(() -> {
                android.content.ClipboardManager manager = context.getSystemService(android.content.ClipboardManager.class);
                if (previousClip[0] == null) manager.clearPrimaryClip(); else manager.setPrimaryClip(previousClip[0]);
                activity.finish();
            }); }
        });
    }

    private RadioButton choiceButton(ViewGroup parent, YtDlpMedia.Choice choice) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof RadioButton && child.getTag() == choice) return (RadioButton) child;
            if (child instanceof ViewGroup) {
                RadioButton found = choiceButton((ViewGroup) child, choice);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test public void batchUiSelectsAudioAndContinuesAfterOneFailedLink() throws Exception {
        isolated(fixture -> {
            Activity activity = launch(fixture.url("sample.mp4") + "\n" + fixture.url("missing.mp4") + "\n" + fixture.url("sample.mp3"));
            try {
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                onMain(() -> {
                    assertEquals(3, YtDlpDownloadService.state().jobs.size());
                    assertFalse(YtDlpDownloadService.state().jobs.get(1).error.isEmpty());
                    assertTrue(YtDlpDownloadService.state().jobs.get(2).choice.audioOnly);
                    android.widget.EditText input = activity.findViewById(R.id.universal_url_input);
                    View swap = activity.findViewById(R.id.core_download_swap);
                    View start = activity.findViewById(R.id.universal_start_download_button);
                    String links = input.getText().toString();
                    String draft = fixture.url("next.mp4");
                    input.setText(draft);
                    assertFalse(start.isEnabled());
                    assertEquals(View.VISIBLE, swap.getVisibility());
                    assertTrue(swap.performClick());
                    assertEquals(links, input.getText().toString());
                    assertTrue(start.isEnabled());
                    assertEquals(draft, YtDlpDownloadService.state().draft);
                    assertTrue(swap.performClick());
                    assertEquals(draft, input.getText().toString());
                    assertTrue(activity.findViewById(R.id.universal_clear_button).performClick());
                    assertEquals("", input.getText().toString());
                    assertTrue(swap.performClick());
                    assertEquals(links, input.getText().toString());
                    assertTrue(start.isEnabled());
                    assertTrue(YtDlpDownloadService.state().jobs.get(2).choice.audioOnly);
                    assertTrue(start.performClick());
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
                List<String> paths = new ArrayList<>();
                onMain(() -> {
                    assertTrue(YtDlpDownloadService.state().message.contains("成功 2，失败 1"));
                    for (YtDlpDownloadService.Job job : YtDlpDownloadService.state().jobs) if (job.path != null) paths.add(job.path);
                });
                assertEquals(2, paths.size());
                YtDlpFixtureTest.assertMedia(new File(paths.get(0)), true, true);
                YtDlpFixtureTest.assertMedia(new File(paths.get(1)), false, true);
                fixture.repairMissing = true;
                onMain(() -> context.startForegroundService(YtDlpDownloadService.command(context, YtDlpDownloadService.RETRY_RESOLVE)));
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                onMain(() -> {
                    assertEquals(paths.get(0), YtDlpDownloadService.state().jobs.get(0).path);
                    assertTrue(YtDlpDownloadService.state().jobs.get(1).error.isEmpty());
                    activity.findViewById(R.id.universal_start_download_button).performClick();
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
                onMain(() -> assertTrue(YtDlpDownloadService.state().message.contains("成功 3，失败 0")));
            } finally { onMain(activity::finish); }
        });
    }

    @Test public void selectingAudioFromDashDownloadsOnlyAudio() throws Exception {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 26);
        isolated(Run.OPEN, fixture -> {
            Activity activity = launch(fixture.url("stream.mpd"));
            try {
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                onMain(() -> {
                    YtDlpDownloadService.Job job = YtDlpDownloadService.state().jobs.get(0);
                    RadioButton audio = popupChoice(activity, job, job.media.audios.get(0));
                    assertNotNull("Audio option visible in the actual screen", audio); audio.performClick();
                    assertTrue(YtDlpDownloadService.state().jobs.get(0).choice.audioOnly);
                    activity.findViewById(R.id.universal_start_download_button).performClick();
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
                String[] path = {null}; onMain(() -> path[0] = YtDlpDownloadService.state().jobs.get(0).path);
                assertNotNull(path[0]); YtDlpFixtureTest.assertMedia(new File(path[0]), false, true);
                AtomicReference<Intent> opened = new AtomicReference<>();
                Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
                    @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                        if (!Intent.ACTION_VIEW.equals(intent.getAction())) return null;
                        opened.set(new Intent(intent));
                        return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
                    }
                };
                instrumentation.addMonitor(monitor);
                try {
                    onMain(() -> {
                        View open = findText((ViewGroup) activity.findViewById(R.id.universal_quality_card), "打开文件");
                        assertNotNull(open); open.performClick();
                    });
                    await(() -> opened.get() != null, 10000);
                    Intent view = opened.get();
                    assertEquals(androidx.core.content.FileProvider.getUriForFile(context,
                            context.getPackageName() + ".fileprovider", new File(path[0])), view.getData());
                    assertTrue(view.getType().startsWith("audio/"));
                    assertTrue((view.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
                    assertEquals(0, view.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } finally { instrumentation.removeMonitor(monitor); }

            } finally { onMain(activity::finish); }
        });
    }

    @Test public void pauseReopenResumeUsesRangeAndDoesNotOverwrite() throws Exception {
        isolated(fixture -> {
            Activity activity = launch(fixture.url("sample.mp4"));
            try {
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                fixture.slow = true;
                onMain(() -> activity.findViewById(R.id.universal_start_download_button).performClick());
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.DOWNLOADING && YtDlpDownloadService.state().progress > 1, 30000);
                onMain(() -> activity.findViewById(R.id.universal_pause_button).performClick());
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.PAUSED, 15000);
                onMain(() -> {
                    assertNotNull(YtDlpDownloadService.state().transfer);
                    assertTrue(YtDlpDownloadService.state().transfer.downloaded > 0);
                    assertTrue(YtDlpDownloadService.state().transfer.total > 0);
                    assertTrue(((android.widget.TextView) activity.findViewById(R.id.universal_progress_text)).getText().toString().contains(" / "));
                });
                instrumentation.waitForIdleSync();
                android.graphics.Bitmap screenshot = instrumentation.getUiAutomation().takeScreenshot();
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(evidence, "download-progress-ui.png"))) {
                    screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
                } finally { screenshot.recycle(); }
                onMain(activity::finish);
                Activity reopened = launch(null);
                try {
                    fixture.slow = false;
                    onMain(() -> reopened.findViewById(R.id.universal_pause_button).performClick());
                    await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
                    String[] path = {null}; onMain(() -> path[0] = YtDlpDownloadService.state().jobs.get(0).path);
                    assertNotNull(path[0]); YtDlpFixtureTest.assertMedia(new File(path[0]), true, true);
                    assertTrue("Resume requests a nonzero byte range", fixture.requests.stream().anyMatch(r -> r.matches("sample.mp4 bytes=[1-9][0-9]*-.*")));
                    byte[] original = Files.readAllBytes(new File(path[0]).toPath());
                    // A second batch downloading the same item must allocate a separate output file.
                    onMain(() -> {
                        ((android.widget.EditText) reopened.findViewById(R.id.universal_url_input)).setText(fixture.url("sample.mp4"));
                        reopened.findViewById(R.id.universal_download_button).performClick();
                    });
                    await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                    onMain(() -> reopened.findViewById(R.id.universal_start_download_button).performClick());
                    await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
                    onMain(() -> assertNotEquals(path[0], YtDlpDownloadService.state().jobs.get(0).path));
                    assertArrayEquals(original, Files.readAllBytes(new File(path[0]).toPath()));
                } finally { onMain(reopened::finish); }
            } finally { onMain(activity::finish); }
        });
    }
    private static RadioButton audioButton(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof RadioButton && child.getTag() instanceof YtDlpMedia.Choice && ((YtDlpMedia.Choice) child.getTag()).audioOnly) return (RadioButton) child;
            if (child instanceof ViewGroup) { RadioButton result = audioButton((ViewGroup) child); if (result != null) return result; }
        }
        return null;
    }
    private void confirmDiscard(Activity screen) {
        screen.findViewById(R.id.universal_cancel_button).performClick();
        for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) if (root instanceof ViewGroup) {
            View accept = findText((ViewGroup) root, "确认放弃");
            if (accept != null) { accept.performClick(); return; }
        }
        fail("Expected a confirmation before discarding selected tasks");
    }

    @Test public void cancelRemovesPartialFilesWithoutReportingSuccess() throws Exception {
        isolated(fixture -> {
            Activity activity = launch(fixture.url("sample.mp4"));
            try {
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                File[] work = {null}; onMain(() -> work[0] = YtDlpDownloadService.state().jobs.get(0).work);
                fixture.slow = true;
                onMain(() -> activity.findViewById(R.id.universal_start_download_button).performClick());
                await(() -> YtDlpDownloadService.state().progress > 1, 30000);
                onMain(() -> confirmDiscard(activity));
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.IDLE, 15000);
                onMain(() -> assertNull(YtDlpDownloadService.state().jobs.get(0).path));
                await(() -> !work[0].exists(), 15000);
                assertFalse("Cancelled job removes its own temporary directory", work[0].exists());
                assertEquals(0, storage.output().listFiles().length);
            } finally { onMain(activity::finish); }
        });
    }
    @Test public void continuousLocalPlaybackDuringOfflineTools() throws Exception {
        assumeTrue("Isolated S0 installation required",
                "true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        BrowserPrefs prefs = new BrowserPrefs(context);
        assumeTrue("Requires offline browser defaults", prefs.exitClearFlags().isEmpty()
                && prefs.adBlockSubUpdateInterval() == 0 && prefs.homeMode() == 0);
        SharedPreferences browser = context.getSharedPreferences("via_browser_prefs", 0);
        SharedPreferences updates = context.getSharedPreferences("app_updates", 0);
        SharedPreferences.Editor previous = browser.edit().putString("session_tabs", browser.getString("session_tabs", null));
        for (String key : new String[]{"restore_tabs", "session_selected_tab"}) {
            if (browser.contains(key)) previous.putInt(key, browser.getInt(key, 0)); else previous.remove(key);
        }
        if (browser.contains("incognito_mode")) previous.putBoolean("incognito_mode", prefs.incognitoMode());
        else previous.remove("incognito_mode");
        SharedPreferences.Editor previousUpdates = updates.edit();
        if (updates.contains("automatic")) previousUpdates.putBoolean("automatic", updates.getBoolean("automatic", false));
        else previousUpdates.remove("automatic");

        PlaybackSafetyDeviceTest audio = new PlaybackSafetyDeviceTest();
        audio.prepare();
        try (AutoCloseable restoreBrowser = () -> assertTrue(previous.commit());
             AutoCloseable restoreUpdates = () -> assertTrue(previousUpdates.commit());
             AutoCloseable releaseAudio = audio::finish) {
            assertTrue(updates.edit().putBoolean("automatic", false).commit());
            assertTrue(browser.edit().putInt("restore_tabs", 0).putBoolean("incognito_mode", true).commit());
            isolated(fixture -> {
                Activity download = launch(fixture.url("sample.mp4"));
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
                File sample = new File(YtDlpFixtureContext.directory(new File(root, ".thumbnails")), "sample.png");
                Bitmap image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
                try (java.io.OutputStream out = Files.newOutputStream(sample.toPath())) {
                    assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, out));
                } finally { image.recycle(); }

                MusicPlayer player = audio.startLocalFixture();
                SongInfo[] expected = {null};
                AtomicReference<String> fault = new AtomicReference<>();
                MusicPlayer.Callback watch = new MusicPlayer.Callback() {
                    public void onStateChanged(MusicPlayer.State state) {
                        if (state != MusicPlayer.State.PLAYING) fault.compareAndSet(null, state.name());
                    }
                    public void onSongChanged(SongInfo song) {
                        if (song != expected[0]) fault.compareAndSet(null, "unexpected song");
                    }
                    public void onProgressChanged(int current, int total) {}
                    public void onError(String reason) { fault.compareAndSet(null, "playback error"); }
                };
                long start = SystemClock.elapsedRealtime();
                int[] positions = new int[6];
                onMain(() -> {
                    expected[0] = player.currentSong();
                    assertNotNull(expected[0]);
                    assertNotNull(expected[0].localPath);
                    assertEquals(MusicPlayer.State.PLAYING, player.getState());
                    positions[0] = player.getCurrentPosition();
                    player.addCallback(watch);
                });
                try (AutoCloseable detach = () -> onMain(() -> player.removeCallback(watch))) {
                    fixture.slow = true;
                    onMain(() -> download.findViewById(R.id.universal_start_download_button).performClick());
                    await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.DOWNLOADING
                            && YtDlpDownloadService.state().progress > 1, 30000);
                    Activity page = trackedLaunch(new Intent(context, BrowserActivity.class)
                            .putExtra("url", "about:blank").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    long overlap = SystemClock.elapsedRealtime();
                    onMain(() -> {
                        assertFalse(page.isFinishing());
                        assertEquals(YtDlpDownloadService.Phase.DOWNLOADING, YtDlpDownloadService.state().phase);
                    });
                    List<RecoveryCandidate> hits = new CacheProfileScanner().scanFile(sample, null);
                    assertEquals(1, hits.size());
                    assertEquals(sample.getAbsolutePath(), hits.get(0).sourceUriOrPath);
                    assertEquals("image/png", hits.get(0).mimeDetected);
                    onMain(() -> assertEquals(YtDlpDownloadService.Phase.DOWNLOADING, YtDlpDownloadService.state().phase));
                    for (int i = 1; i <= 4; i++) {
                        int at = i;
                        SystemClock.sleep(250);
                        onMain(() -> {
                            assertNull(fault.get());
                            assertEquals(MusicPlayer.State.PLAYING, player.getState());
                            assertSame(expected[0], player.currentSong());
                            positions[at] = player.getCurrentPosition();
                            assertTrue(positions[at] > positions[at - 1]);
                        });
                    }
                    onMain(page::finish);
                    long pageMs = SystemClock.elapsedRealtime() - overlap;
                    await(() -> page.isDestroyed() && YtDlpDownloadService.state().phase
                            == YtDlpDownloadService.Phase.COMPLETE, 90000);
                    SystemClock.sleep(300);
                    onMain(() -> {
                        assertEquals(1, YtDlpDownloadService.state().jobs.size());
                        assertNotNull(YtDlpDownloadService.state().jobs.get(0).path);
                        assertNull(fault.get());
                        assertSame(expected[0], player.currentSong());
                        assertEquals(MusicPlayer.State.PLAYING, player.getState());
                        positions[5] = player.getCurrentPosition();
                        assertTrue(positions[5] > positions[4]);
                    });
                    android.util.Log.i("S0Capacity", "mixed localVideo=1 blankPageMs=" + pageMs
                            + " cacheHits=1 interruptions=0 elapsedMs=" + (SystemClock.elapsedRealtime() - start)
                            + " playbackMs=" + java.util.Arrays.toString(positions));
                }
            });
        }
    }

    @Test public void confirmedBrowserReturnReplacesOnlyTheFailedJob() throws Exception {
        isolated(fixture -> {
            File first = YtDlpFixtureContext.directory(storage.newWork());
            File second = YtDlpFixtureContext.directory(storage.newWork());
            File prior = new File(first, "prior.part"), untouched = new File(second, "other.part");
            Files.write(prior.toPath(), new byte[]{1, 2});
            Files.write(untouched.toPath(), new byte[]{3, 4});
            YtDlpDownloadService.State batch = new YtDlpDownloadService.State();
            batch.directory = storage.output().getAbsolutePath();
            batch.phase = YtDlpDownloadService.Phase.PAUSED;
            YtDlpDownloadService.Job failed = new YtDlpDownloadService.Job(fixture.url("missing.mp4"), first);
            failed.directory = batch.directory;
            failed.error = "站点要求网页验证";
            failed.attempted = true;
            YtDlpDownloadService.Job other = new YtDlpDownloadService.Job(fixture.url("sample.mp3"), second);
            other.directory = batch.directory;
            other.attempted = true;
            other.resolved(YtDlpMedia.parse("{\"format_id\":\"other\",\"url\":\"local\"}"));
            batch.jobs.add(failed);
            batch.jobs.add(other);
            YtDlpJournal.write(storage, batch);

            Activity screen = launch(null);
            AtomicReference<BrowserDownloadBridge.Request> request = new AtomicReference<>();
            AtomicReference<String> operation = new AtomicReference<>();
            Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
                @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                    if (intent.getComponent() == null
                            || !BrowserActivity.class.getName().equals(intent.getComponent().getClassName())) return null;
                    request.set(BrowserDownloadBridge.takeRequest(intent));
                    return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
                }
            };
            instrumentation.addMonitor(monitor);
            try {
                onMain(() -> {
                    operation.set(YtDlpDownloadService.state().operation());
                    View open = findText(screen.findViewById(R.id.universal_quality_card), "用内置浏览器打开");
                    assertNotNull(open);
                    open.performClick();
                    assertNotNull(request.get());
                    assertEquals(failed.url, request.get().url);
                });
            } finally { instrumentation.removeMonitor(monitor); }
            String page = fixture.url("sample.mp4");
            onMain(() -> {
                assertTrue(BrowserDownloadBridge.returnCandidate(screen, request.get(), page, false));
                assertFalse(BrowserDownloadBridge.returnCandidate(screen, request.get(), page, false));
            });
            AtomicReference<View> confirm = new AtomicReference<>();
            await(() -> {
                for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) if (root instanceof ViewGroup) {
                    View button = findText((ViewGroup) root, "解析此来源");
                    if (button != null) { confirm.set(button); return true; }
                }
                return false;
            }, 10000);
            assertTrue("The handoff cannot start a request", fixture.requests.isEmpty());
            onMain(() -> {
                assertEquals(failed.url, YtDlpDownloadService.state().jobs.get(0).url);
                confirm.get().performClick();
            });
            await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
            onMain(() -> {
                YtDlpDownloadService.State state = YtDlpDownloadService.state();
                assertNull(state.pageTarget(operation.get(), failed.id));
                assertEquals(2, state.jobs.size());
                YtDlpDownloadService.Job replaced = state.jobs.get(0);
                assertEquals(failed.id, replaced.id);
                assertEquals(page, replaced.url);
                assertEquals(batch.directory, replaced.directory);
                assertNotEquals(first, replaced.work);
                assertNotNull(replaced.choice);
                assertNull(replaced.path);
                assertEquals(second, state.jobs.get(1).work);
                assertEquals("other", state.jobs.get(1).choice.selector);
                assertTrue(state.jobs.get(1).hasCheckpoint());
            });
            assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(prior.toPath()));
            assertArrayEquals(new byte[]{3, 4}, Files.readAllBytes(untouched.toPath()));
            assertTrue(fixture.requests.stream().allMatch(r -> r.startsWith("sample.mp4 ")));
            onMain(() -> {
                YtDlpDownloadService.State state = YtDlpDownloadService.state();
                assertTrue(state.jobs.get(0).canReturn());
                YtDlpDownloadService.returnToOriginal(state.operation(), failed.id);
                assertEquals(first, state.jobs.get(0).work);
                assertEquals(failed.url, state.jobs.get(0).url);
                assertEquals(second, state.jobs.get(1).work);
            });
        });
    }

    @Test public void failedBrowserReturnAndCancelKeepUncheckedCheckpointAndDraft() throws Exception {
        isolated(fixture -> {
            YtDlpDownloadService.State batch = new YtDlpDownloadService.State();
            batch.phase = YtDlpDownloadService.Phase.PAUSED;
            batch.directory = storage.output().getAbsolutePath();
            YtDlpDownloadService.Job first = new YtDlpDownloadService.Job(
                    fixture.url("original.mp4"), YtDlpFixtureContext.directory(storage.newWork()));
            YtDlpDownloadService.Job second = new YtDlpDownloadService.Job(
                    fixture.url("sample.mp3"), YtDlpFixtureContext.directory(storage.newWork()));
            for (YtDlpDownloadService.Job job : new YtDlpDownloadService.Job[]{first, second}) {
                job.directory = batch.directory;
                job.attempted = true;
                job.resolved(YtDlpMedia.parse("{\"format_id\":\"original\",\"url\":\"local\"}"));
                Files.write(new File(job.work, "old.part").toPath(), new byte[]{1, 2});
                batch.jobs.add(job);
            }
            first.error = "网页验证";
            second.checked = false;
            YtDlpJournal.write(storage, batch);
            String draft = fixture.url("draft.mp4");
            storage.writeDraft(draft);
            Activity screen = launch(null);
            AtomicReference<String> previous = new AtomicReference<>();
            onMain(() -> {
                YtDlpDownloadService.State state = YtDlpDownloadService.state();
                assertEquals(draft, ((android.widget.EditText) screen.findViewById(R.id.universal_url_input)).getText().toString());
                previous.set(state.operation());
                context.startForegroundService(YtDlpDownloadService.resolvePage(context, state.operation(),
                        first.id, fixture.url("missing.mp4")));
            });
            await(() -> !previous.get().equals(YtDlpDownloadService.state().operation())
                    && YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.PAUSED, 90000);
            onMain(() -> {
                YtDlpDownloadService.State state = YtDlpDownloadService.state();
                assertEquals(first.url, state.jobs.get(0).url);
                assertEquals(first.work, state.jobs.get(0).work);
                assertEquals("original", state.jobs.get(0).choice.selector);
                confirmDiscard(screen);
            });
            await(() -> !first.work.exists(), 15000);
            onMain(() -> {
                YtDlpDownloadService.State state = YtDlpDownloadService.state();
                assertEquals(YtDlpDownloadService.Phase.PAUSED, state.phase);
                assertEquals("original", state.jobs.get(1).choice.selector);
                assertEquals(second.work, state.jobs.get(1).work);
                assertFalse(state.jobs.get(1).checked);
            });
            assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(new File(second.work, "old.part").toPath()));
            assertEquals(draft, storage.draft());
        });
    }

    @Test public void restartKeepsChosenDirectoryAndUncheckedDeliveryAfterCancel() throws Exception {
        isolated(fixture -> {
            File older = YtDlpFixtureContext.directory(new File(storage.output(), "old"));
            File latest = YtDlpFixtureContext.directory(new File(storage.output(), "latest"));
            File chosen = YtDlpFixtureContext.directory(new File(storage.output(), "chosen"));
            YtDlpDownloadService.State batch = new YtDlpDownloadService.State();
            batch.phase = YtDlpDownloadService.Phase.PAUSED;
            batch.directory = latest.getPath();
            YtDlpDownloadService.Job current = new YtDlpDownloadService.Job(fixture.url("a.mp4"), storage.newWork());
            YtDlpDownloadService.Job original = new YtDlpDownloadService.Job(fixture.url("b.mp4"), storage.newWork());
            YtDlpDownloadService.Job local = new YtDlpDownloadService.Job(fixture.url("c.mp4"), storage.newWork());
            for (YtDlpDownloadService.Job job : new YtDlpDownloadService.Job[]{current, original, local}) {
                YtDlpFixtureContext.directory(job.work);
                job.directory = older.getPath();
                job.attempted = true;
                job.resolved(YtDlpMedia.parse("{\"format_id\":\"saved\",\"url\":\"local\"}"));
            }
            original.id = current.id;
            current.previous = original;
            Files.write(new File(current.work, "current.part").toPath(), new byte[]{1});
            Files.write(new File(original.work, "original.part").toPath(), new byte[]{2});
            File source = new File(local.work, "complete.mp4");
            Files.write(source.toPath(), new byte[]{3, 4, 5});
            YtDlpDelivery.prepare(local.work, source);
            batch.jobs.add(current);
            batch.jobs.add(local);
            YtDlpJournal.write(storage, batch);
            Activity screen = launch(null);
            onMain(() -> {
                YtDlpDownloadService.State live = YtDlpDownloadService.state();
                assertEquals(latest.getPath(), live.jobs.get(0).previous.directory);
                assertEquals(latest.getPath(), live.jobs.get(1).directory);
                assertTrue(live.jobs.get(1).local);
                assertTrue(YtDlpDownloadService.chooseDirectory(live.operation(), chosen));
                assertEquals(chosen.getPath(), live.jobs.get(0).previous.directory);
                YtDlpDownloadService.select(live.operation(), local.id, false, live.jobs.get(1).choice);
                assertTrue(live.jobs.get(1).checked);
                YtDlpDownloadService.select(live.operation(), local.id, false, null);
                assertFalse(live.jobs.get(1).checked);
                confirmDiscard(screen);
            });
            await(() -> !current.work.exists(), 15000);
            assertTrue(source.isFile());
            onMain(() -> {
                YtDlpDownloadService.State live = YtDlpDownloadService.state();
                assertEquals(original.work, live.jobs.get(0).work);
                assertEquals(chosen.getPath(), live.jobs.get(0).directory);
                assertTrue(live.jobs.get(1).local);
                YtDlpDownloadService.select(live.operation(), current.id, false, null);
                YtDlpDownloadService.select(live.operation(), local.id, true, null);
                screen.findViewById(R.id.universal_pause_button).performClick();
            });
            await(() -> !YtDlpDownloadService.state().busy() && YtDlpDownloadService.state().jobs.get(1).registered, 15000);
            File published = new File(chosen, "complete.mp4");
            assertArrayEquals(new byte[]{3, 4, 5}, Files.readAllBytes(published.toPath()));
            Files.write(published.toPath(), new byte[]{3, 4, 6});
            onMain(() -> {
                YtDlpDownloadService.Job inspected = YtDlpDownloadService.snapshot().jobs.get(1);
                YtDlpDownloadService.reportChangedOutput("stale-operation", inspected);
                assertFalse(YtDlpDownloadService.state().jobs.get(1).moved);
                View open = findText(screen.findViewById(R.id.universal_quality_card), "打开文件");
                assertNotNull(open);
                open.performClick();
            });
            await(() -> YtDlpDownloadService.state().jobs.get(1).moved, 10000);
            onMain(() -> {
                assertTrue(YtDlpDownloadService.state().jobs.get(1).contentChanged());
                assertNotNull(findText(screen.findViewById(R.id.universal_quality_card), "查看原目录"));
                assertNull(findText(screen.findViewById(R.id.universal_quality_card), "已保存 · 100%"));
            });
            assertEquals(0, older.list().length);
            assertEquals(0, latest.list().length);
            assertTrue(fixture.requests.isEmpty());
        });
    }

    @Test public void localDeliveryReconcilesPublicationAndPreservesOtherJobs() throws Exception {
        isolated(fixture -> {
            File work = YtDlpFixtureContext.directory(storage.newWork());
            File source = new File(work, "sample.mp4");
            try (java.io.InputStream input = instrumentation.getContext().getAssets().open("ytdlp/sample.mp4")) {
                Files.copy(input, source.toPath());
            }
            YtDlpDownloadService.State state = new YtDlpDownloadService.State();
            state.directory = storage.output().getAbsolutePath();
            state.phase = YtDlpDownloadService.Phase.DOWNLOADING;
            YtDlpDownloadService.Job job = new YtDlpDownloadService.Job(fixture.url("sample.mp4"), work);
            job.directory = state.directory;
            job.attempted = true;
            job.resolved(YtDlpMedia.parse("{\"title\":\"test\",\"format_id\":\"item\",\"url\":\"local\"}"));
            state.jobs.add(job);
            YtDlpDownloadService.Job other = new YtDlpDownloadService.Job(fixture.url("sample.mp3"), storage.newWork());
            other.checked = false;
            other.directory = state.directory;
            state.jobs.add(other);
            YtDlpJournal.write(storage, state);

            File blocked = new File(storage.output(), "not-a-directory");
            assertTrue(blocked.createNewFile());
            YtDlpDelivery delivery = YtDlpDelivery.prepare(work, source);
            try { delivery.publish(blocked); fail("Expected an unwritable directory"); }
            catch (java.io.IOException expected) { assertTrue(source.isFile()); }
            assertTrue(YtDlpJournal.read(storage).jobs.get(0).local);
            File dir = YtDlpFixtureContext.directory(new File(storage.output(), "chosen"));
            File occupied = new File(dir, source.getName());
            Files.write(occupied.toPath(), new byte[]{1, 2, 3});
            File saved = YtDlpDelivery.open(work).publish(dir);
            assertNotEquals(occupied, saved);
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(occupied.toPath()));
            YtDlpFixtureTest.assertMedia(saved, true, true);

            // The journal intentionally still predates the move. Opening it twice must reconcile one target.
            org.json.JSONObject raw = new org.json.JSONObject(new String(storage.journal().readFully(),
                    java.nio.charset.StandardCharsets.UTF_8));
            org.json.JSONArray jobs = raw.getJSONArray("jobs");
            jobs.put(jobs.get(1));
            jobs.put(1, new org.json.JSONObject().put("url", "not a link"));
            Files.write(storage.journal().getBaseFile().toPath(),
                    raw.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            YtDlpDownloadService.State recovered = YtDlpJournal.read(storage);
            assertFalse(recovered.blocked);
            assertFalse(recovered.warning.isEmpty());
            assertEquals(2, recovered.jobs.size());
            assertEquals(saved.getAbsolutePath(), recovered.jobs.get(0).path);
            assertFalse(recovered.jobs.get(1).checked);
            assertEquals(saved, YtDlpDelivery.open(work).publish(dir));
            assertEquals(2, dir.listFiles().length);
            YtDlpJournal.write(storage, recovered);
            YtDlpDownloadService.Job checkedFile = YtDlpJournal.read(storage).jobs.get(0);
            assertEquals(saved, checkedFile.readableOutput());
            try (java.io.RandomAccessFile replacement = new java.io.RandomAccessFile(saved, "rw")) {
                int value = replacement.read();
                replacement.seek(0);
                replacement.write(value ^ 1);
            }
            try {
                checkedFile.readableOutput();
                fail("An equal-length replacement must not be opened");
            } catch (java.io.IOException expected) { assertTrue(saved.isFile()); }
            File moved = new File(dir, "moved.mp4");
            Files.move(saved.toPath(), moved.toPath());
            YtDlpDownloadService.State checked = YtDlpJournal.read(storage);
            assertTrue(checked.jobs.get(0).moved);
            assertEquals("本批下载结束：成功 0，失败 1，待处理 1", checked.summary(false));
            assertTrue(fixture.requests.isEmpty());
        });
    }

    @Test public void twentyLocalLinksKeepEveryResult() throws Exception {
        isolated(fixture -> {
            List<String> links = new ArrayList<>();
            for (int i = 0; i < 20; i++) links.add(fixture.url("sample.mp4?slot=" + i));
            long start = SystemClock.elapsedRealtime();
            Activity activity = launch(android.text.TextUtils.join("\n", links));
            try {
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 300000);
                long ready = SystemClock.elapsedRealtime();
                onMain(() -> {
                    assertEquals(20, YtDlpDownloadService.state().jobs.size());
                    for (YtDlpDownloadService.Job job : YtDlpDownloadService.state().jobs) {
                        assertEquals("", job.error);
                        assertNotNull(job.choice);
                    }
                    activity.findViewById(R.id.universal_start_download_button).performClick();
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 300000);
                long finish = SystemClock.elapsedRealtime();
                java.util.Set<String> outputs = new java.util.HashSet<>();
                onMain(() -> {
                    for (YtDlpDownloadService.Job job : YtDlpDownloadService.state().jobs) {
                        assertEquals("", job.error);
                        assertNotNull(job.path);
                        assertTrue(outputs.add(job.path));
                    }
                });
                assertEquals(20, outputs.size());
                for (String output : outputs) YtDlpFixtureTest.assertMedia(new File(output), true, true);
                android.util.Log.i("YtDlpAcceptance", "20 local items resolveMs=" + (ready - start)
                        + " downloadMs=" + (finish - ready) + " verified=" + outputs.size());
            } finally { onMain(activity::finish); }
        });
    }

    @Test public void pausedShareKeepsBatchAndIgnoresStaleCommands() throws Exception {
        isolated(fixture -> {
            prepareShare(fixture);
            resumeAndVerify(fixture);
        });
    }

    /** Invoke twice with the same downloadRestartId, stopping the target process between methods. */
    @Test public void preparePausedProcessRestart() throws Exception { isolated(Run.PREPARE, this::prepareShare); }
    @Test public void resumeAfterProcessRestart() throws Exception { isolated(Run.RESUME, this::resumeAndVerify); }

    @Test public void failedResumeStillOwnsCheckpointUntilExplicitCancel() throws Exception {
        isolated(fixture -> {
            prepareShare(fixture);
            File partial = pausedPart();
            Activity screen = launch(null);
            try {
                fixture.failMp4 = true;
                onMain(() -> {
                    screen.findViewById(R.id.universal_clear_button).performClick();
                    screen.findViewById(R.id.universal_pause_button).performClick();
                });
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
                onMain(() -> {
                    assertTrue(YtDlpDownloadService.state().protectedIdle());
                    assertFalse(YtDlpDownloadService.state().jobs.get(0).error.isEmpty());
                    assertTrue(screen.findViewById(R.id.universal_pause_button).isShown());
                    assertTrue(screen.findViewById(R.id.universal_cancel_button).isShown());
                });
            } finally { onMain(screen::finish); }
            Activity shared = launch(fixture.url("sample.mp3"));
            try {
                onMain(() -> {
                    assertEquals(fixture.url("sample.mp4"), YtDlpDownloadService.state().url);
                    assertEquals(fixture.url("sample.mp3"), YtDlpDownloadService.state().draft);
                    assertTrue(YtDlpDownloadService.state().protectedIdle());
                });
                assertArrayEquals(Files.readAllBytes(new File(root, "checkpoint.bin").toPath()), Files.readAllBytes(partial.toPath()));
                onMain(() -> confirmDiscard(shared));
                await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.IDLE, 15000);
                await(() -> !partial.exists(), 15000);
                assertFalse(partial.exists());
                assertEquals(fixture.url("sample.mp3"), storage.draft());
            } finally { onMain(shared::finish); }
        });
    }

    private Intent duplicatePause, staleCancel, staleResolve, staleDownload;
    private File pausedPart() {
        File[] work = {null};
        onMain(() -> {
            YtDlpDownloadService.State state = YtDlpDownloadService.state();
            assertEquals(YtDlpDownloadService.Phase.PAUSED, state.phase);
            assertEquals(1, state.jobs.size());
            work[0] = state.jobs.get(0).work;
        });
        assertNotNull(work[0]);
        File[] files = work[0].listFiles((dir, name) -> name.endsWith(".part"));
        assertNotNull(files);
        assertEquals("Paused direct MP4 must own one partial file", 1, files.length);
        assertTrue(files[0].length() > 0);
        return files[0];
    }

    private void prepareShare(YtDlpFixtureTest.Fixture fixture) throws Exception {
        String a = fixture.url("sample.mp4"), b = fixture.url("sample.mp3");
        Activity activity = launch(a);
        try {
            await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.READY, 90000);
            fixture.slow = true;
            onMain(() -> activity.findViewById(R.id.universal_start_download_button).performClick());
            await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.DOWNLOADING
                    && YtDlpDownloadService.state().progress > 1, 30000);
            onMain(() -> {
                duplicatePause = YtDlpDownloadService.command(context, YtDlpDownloadService.PAUSE);
                staleCancel = YtDlpDownloadService.command(context, YtDlpDownloadService.CANCEL);
                staleResolve = YtDlpDownloadService.command(context, YtDlpDownloadService.RESOLVE).putExtra("url", a);
                staleDownload = YtDlpDownloadService.command(context, YtDlpDownloadService.DOWNLOAD);
                activity.findViewById(R.id.universal_pause_button).performClick();
            });
            await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.PAUSED, 15000);
            File partial = pausedPart();
            restart.setProperty("part", partial.getAbsolutePath());
            Files.write(new File(root, "checkpoint.bin").toPath(), Files.readAllBytes(partial.toPath()));
            onMain(() -> {
                restart.setProperty("selector", YtDlpDownloadService.state().jobs.get(0).choice.selector);
                context.startService(duplicatePause);
                context.startService(duplicatePause);
            });
        } finally { onMain(activity::finish); }

        Intent share = new Intent(context, UniversalDownloadActivity.class).setAction(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, b).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity shared = trackedLaunch(share);
        try {
            checkPausedDraft(shared, a, b);
            // Submit B again through both paths. The service must protect A even without the UI check.
            onMain(() -> {
                shared.findViewById(R.id.universal_download_button).performClick();
                assertEquals(b, YtDlpDownloadService.state().draft);
                shared.findViewById(R.id.universal_clear_button).performClick();
                assertEquals("", YtDlpDownloadService.state().draft);
                context.startForegroundService(staleResolve);
                context.startForegroundService(staleDownload);
                context.startForegroundService(YtDlpDownloadService.command(context, YtDlpDownloadService.RESOLVE)
                        .putExtra("url", b));
            });
            await(() -> b.equals(YtDlpDownloadService.state().draft), 15000);
            checkPausedDraft(shared, a, b);
            assertFalse("B must not start in the background", fixture.requests.stream().anyMatch(req -> req.startsWith("sample.mp3 ")));
        } finally { onMain(shared::finish); }
    }

    private void checkPausedDraft(Activity screen, String a, String b) throws Exception {
        onMain(() -> {
            YtDlpDownloadService.State state = YtDlpDownloadService.state();
            assertEquals(a, state.url);
            assertEquals(a, state.jobs.get(0).url);
            assertEquals(restart.getProperty("selector"), state.jobs.get(0).choice.selector);
            assertEquals(b, state.draft);
            assertFalse(state.draftWriteFailed);
            assertEquals(b, ((android.widget.EditText) screen.findViewById(R.id.universal_url_input)).getText().toString());
        });
        assertEquals(b, storage.draft());
        File current = pausedPart();
        assertEquals(restart.getProperty("part"), current.getAbsolutePath());
        assertArrayEquals(Files.readAllBytes(new File(root, "checkpoint.bin").toPath()), Files.readAllBytes(current.toPath()));
    }

    private void resumeAndVerify(YtDlpFixtureTest.Fixture fixture) throws Exception {
        Activity screen = launch(null);
        try {
            checkPausedDraft(screen, fixture.url("sample.mp4"), fixture.url("sample.mp3"));
            long bytes = pausedPart().length();
            fixture.slow = true;
            onMain(() -> screen.findViewById(R.id.universal_pause_button).performClick());
            await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.DOWNLOADING, 15000);
            if (staleCancel != null) onMain(() -> {
                context.startService(duplicatePause);
                context.startService(staleCancel);
            });
            fixture.slow = false;
            await(() -> YtDlpDownloadService.state().phase == YtDlpDownloadService.Phase.COMPLETE, 90000);
            String[] path = {null};
            onMain(() -> {
                assertEquals(fixture.url("sample.mp3"), YtDlpDownloadService.state().draft);
                assertEquals(1, YtDlpDownloadService.state().jobs.size());
                YtDlpDownloadService.Job job = YtDlpDownloadService.state().jobs.get(0);
                assertEquals("", job.error);
                path[0] = job.path;
            });
            assertNotNull(path[0]);
            assertEquals(storage.output().getCanonicalFile(), new File(path[0]).getCanonicalFile().getParentFile());
            YtDlpFixtureTest.assertMedia(new File(path[0]), true, true);
            assertTrue("Resume must start at the checkpoint", fixture.requests.stream()
                    .anyMatch(req -> req.startsWith("sample.mp4 bytes=" + bytes + "-")));
            android.util.Log.i("YtDlpAcceptance", "Resumed at " + bytes + " bytes, verified video, audio and duration");
        } finally { onMain(screen::finish); }
    }

    private Activity launch(String urls) throws Exception {
        Intent intent = new Intent(context, UniversalDownloadActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (urls != null) intent.putExtra(UniversalDownloadActivity.EXTRA_URL, urls);
        return trackedLaunch(intent);
    }

    private final List<Activity> launched = new ArrayList<>();
    private Activity trackedLaunch(Intent intent) throws Exception {
        Activity screen = instrumentation.startActivitySync(intent);
        launched.add(screen);
        if (screen instanceof UniversalDownloadActivity) await(() -> !YtDlpDownloadService.state().loading, 15000);
        return screen;
    }
    private void onMain(Runnable action) {
        Throwable[] failure = {null};
        instrumentation.runOnMainSync(() -> {
            try { action.run(); } catch (Throwable error) { failure[0] = error; }
        });
        if (failure[0] != null) throw new AssertionError("Main thread check failed", failure[0]);
    }
    private void await(BooleanSupplier condition, long timeout) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < end) {
            boolean[] result = {false}; onMain(() -> result[0] = condition.getAsBoolean()); if (result[0]) return;
            Thread.sleep(100);
        }
        String[] message = {""}; onMain(() -> message[0] = YtDlpDownloadService.state().phase + ": " + YtDlpDownloadService.state().message);
        fail("Timed out: " + message[0]);
    }
    private interface TestBody { void run(YtDlpFixtureTest.Fixture fixture) throws Exception; }
    private enum Run { SINGLE, OPEN, PREPARE, RESUME }
    private File root, evidence;
    private YtDlpStorage storage;
    private final java.util.Properties restart = new java.util.Properties();

    private void isolated(TestBody body) throws Exception { isolated(Run.SINGLE, body); }

    private void isolated(Run run, TestBody body) throws Exception {
        String id = run == Run.SINGLE || run == Run.OPEN ? UUID.randomUUID().toString().replace("-", "")
                : InstrumentationRegistry.getArguments().getString("downloadRestartId");
        assumeTrue("Restart tests need a dedicated downloadRestartId", id != null);
        assertTrue("Use a new 32-character lowercase hex id per pair", id.matches("[a-f0-9]{32}"));

        // Check both sources before binding state, launching an activity or opening any journal.
        YtDlpStorage production = new YtDlpStorage(context);
        boolean[] idle = {false};
        onMain(() -> idle[0] = YtDlpDownloadService.unused());
        assumeTrue("Refusing to touch a device with a previous batch or draft", idle[0] && !production.hasSavedData());
        // Android may alias /data/user/0 to /data/data. Trust only the Context-provided parent.
        // The single file-open test needs a provider-supported path. Intercept the intent before launch.
        File parent = run == Run.OPEN ? new File(context.getCacheDir().getCanonicalFile(), "share")
                : context.getNoBackupFilesDir().getCanonicalFile();
        File base = new File(parent, "download-fixture-batches");
        assertEquals(base.getAbsolutePath(), base.getCanonicalPath());
        YtDlpFixtureContext.directory(base);
        root = new File(base, id);
        assertEquals(root.getAbsolutePath(), root.getCanonicalPath());
        File marker = new File(root, "restart.properties");
        int port = 0;
        if (run == Run.RESUME) {
            assertTrue("Run preparePausedProcessRestart first", marker.isFile());
            try (java.io.InputStream input = Files.newInputStream(marker.toPath())) { restart.load(input); }
            assertNotEquals("A new target process is mandatory", android.os.Process.myPid(),
                    Integer.parseInt(restart.getProperty("pid")));
            port = Integer.parseInt(restart.getProperty("port"));
            assertTrue(port > 0 && port <= 65535);
        } else {
            assertTrue("Fixture folder must be new", root.mkdir());
            seedUntouchedFiles();
        }
        verifyUntouchedFiles();
        YtDlpFixtureContext isolated = new YtDlpFixtureContext(context, new File(root, "active"));
        storage = new YtDlpStorage(isolated);
        YtDlpFixtureContext.directory(storage.output());
        evidence = YtDlpFixtureContext.directory(new File(isolated.getExternalFilesDir(null), id));
        android.util.Log.i("YtDlpAcceptance", "Fixture " + id + " process " + android.os.Process.myPid());
        onMain(() -> YtDlpDownloadService.bindIsolatedStorage(storage));
        // Resource order preserves the test failure and attaches any teardown errors as suppressed.
        try (AutoCloseable release = () -> releaseFixture(production);
             YtDlpFixtureTest.Fixture fixture = new YtDlpFixtureTest.Fixture(port)) {
            body.run(fixture);
            if (run == Run.PREPARE) {
                restart.setProperty("pid", String.valueOf(android.os.Process.myPid()));
                restart.setProperty("port", String.valueOf(fixture.server.getLocalPort()));
                try (java.io.OutputStream out = Files.newOutputStream(marker.toPath())) { restart.store(out, null); }
            }
        }
        // Keep failed runs and restart checkpoints. Only remove our own fully released run.
        if (run != Run.PREPARE) YtDlpFixtureTest.delete(root);
    }

    private void releaseFixture(YtDlpStorage production) throws Exception {
        onMain(() -> {
            YtDlpDownloadService.requireOwner(storage);
            if (DownloadCommandPolicy.running(YtDlpDownloadService.state().phase))
                context.startService(YtDlpDownloadService.command(context, YtDlpDownloadService.CANCEL));
            for (Activity screen : launched)
                if (!screen.isDestroyed() && !screen.isFinishing()) screen.finish();
        });
        // A temporarily idle main queue does not mean onStop/onDestroy have arrived from system_server.
        await(() -> {
            for (Activity screen : launched) if (!screen.isDestroyed()) return false;
            return YtDlpDownloadService.releaseWhenIdle(storage);
        }, 15000);
        launched.clear();
        verifyUntouchedFiles();
        assertFalse("Production journal or workspace was created", production.hasSavedData());
        android.util.Log.i("YtDlpAcceptance", "Released isolated download session, original data unchanged");
    }

    private File sentinel(String relative) { return new File(new File(root, "untouched"), relative); }
    private static final String PREVIOUS_WORK = "12345678-1234-1234-1234-123456789012";
    private static final String PREVIOUS_PART = "media-downloads/" + PREVIOUS_WORK + "/original.mp4.part";
    private static final byte[] PREVIOUS_STATE = ("{\"phase\":\"PAUSED\",\"jobs\":[{\"url\":\"https://example.invalid/a\","
            + "\"work\":\"" + PREVIOUS_WORK + "\"}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] PREVIOUS_BYTES = {9, 3, 6, 1, 5};

    private void seedUntouchedFiles() throws Exception {
        YtDlpFixtureContext.directory(sentinel(PREVIOUS_PART).getParentFile());
        Files.write(sentinel("media-download-state.json").toPath(), PREVIOUS_STATE);
        Files.write(sentinel(PREVIOUS_PART).toPath(), PREVIOUS_BYTES);
        Files.write(sentinel("original-output.mp4").toPath(), PREVIOUS_BYTES);
    }

    private void verifyUntouchedFiles() throws Exception {
        assertTrue(YtDlpStorage.hasSavedData(sentinel("")));
        assertArrayEquals(PREVIOUS_STATE, Files.readAllBytes(sentinel("media-download-state.json").toPath()));
        assertArrayEquals(PREVIOUS_BYTES, Files.readAllBytes(sentinel(PREVIOUS_PART).toPath()));
        assertArrayEquals(PREVIOUS_BYTES, Files.readAllBytes(sentinel("original-output.mp4").toPath()));
    }
}
