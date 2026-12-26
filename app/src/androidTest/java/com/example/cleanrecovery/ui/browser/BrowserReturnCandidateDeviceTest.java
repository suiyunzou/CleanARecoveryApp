package com.example.cleanrecovery.ui.browser;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;

import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.ui.activity.BrowserActivity;
import com.example.cleanrecovery.ui.activity.BrowserDownloadBridge;
import com.example.cleanrecovery.ui.activity.UniversalDownloadActivity;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.cleanrecovery.ui.browser.BrowserSafetyDeviceTest.main;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Loopback only. Intercept the result before any downloader or resolver can start. */
public final class BrowserReturnCandidateDeviceTest {
    @Test public void selectedPageOnlyAndNeverPrivate() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 26);
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        String id = "return-" + UUID.randomUUID();
        BrowserSafetyDeviceTest.Fixture fixture =
                new BrowserSafetyDeviceTest.Fixture(runner.getTargetContext(), id);
        BrowserPrefs prefs = new BrowserPrefs(fixture);
        AtomicReference<Intent> delivered = new AtomicReference<>();
        Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (intent.getComponent() == null || !UniversalDownloadActivity.class.getName()
                        .equals(intent.getComponent().getClassName())) return null;
                delivered.set(intent);
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        try (BrowserRetainedPagesTest.PageServer server = new BrowserRetainedPagesTest.PageServer(id)) {
            BrowserActivity screen = (BrowserActivity) runner.startActivitySync(
                    new Intent(fixture.getBaseContext(), BrowserActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            runner.addMonitor(monitor);
            try {
                Field settings = BrowserActivity.class.getDeclaredField("prefs");
                Field manager = BrowserActivity.class.getDeclaredField("tabs");
                settings.setAccessible(true);
                manager.setAccessible(true);
                Method start = BrowserActivity.class.getDeclaredMethod("openDownloadTab", BrowserDownloadBridge.Request.class);
                Method show = BrowserActivity.class.getDeclaredMethod("showTab", TabManager.Tab.class);
                Method update = BrowserActivity.class.getDeclaredMethod("updateHandoff");
                start.setAccessible(true);
                show.setAccessible(true);
                update.setAccessible(true);
                Constructor<BrowserDownloadBridge.Request> make = BrowserDownloadBridge.Request.class
                        .getDeclaredConstructor(String.class, String.class, String.class);
                make.setAccessible(true);
                BrowserDownloadBridge.Request request = make.newInstance("op", id, server.url(1));
                TabManager tabs = main(() -> (TabManager) manager.get(screen));
                TabManager.Tab original = main(() -> {
                    settings.set(screen, prefs);
                    TabManager.Tab before = tabs.current();
                    start.invoke(screen, request);
                    return before;
                });
                long deadline = SystemClock.elapsedRealtime() + 10_000;
                while (!main(() -> server.url(1).equals(tabs.current().webView.getUrl())
                        && tabs.current().webView.getProgress() == 100
                        && screen.findViewById(R.id.core_browser_return_candidate).isShown())) {
                    assertTrue("The handoff bar never appeared on the loopback page",
                            SystemClock.elapsedRealtime() < deadline);
                    SystemClock.sleep(25);
                }
                main(() -> {
                    TabManager.Tab selected = tabs.current();
                    assertNotSame(original, selected);
                    View action = screen.findViewById(R.id.core_browser_return_candidate);
                    show.invoke(screen, original);
                    assertFalse(action.isShown());
                    show.invoke(screen, selected);
                    prefs.setIncognitoMode(true);
                    update.invoke(screen);
                    assertFalse(action.isShown());
                    action.performClick();
                    assertNull(delivered.get());
                    prefs.setIncognitoMode(false);
                    update.invoke(screen);
                    assertTrue(action.isShown());
                    action.performClick();
                    assertFalse(action.isShown());
                    return null;
                });
                Intent result = delivered.get();
                assertNotNull(result);
                assertNull(result.getData());
                assertNull(result.getClipData());
                assertEquals(1, result.getExtras().size());
                BrowserDownloadBridge.Candidate candidate = BrowserDownloadBridge.takeCandidate(result);
                assertNotNull(candidate);
                assertEquals(server.url(1), candidate.url);
                assertEquals(id, candidate.jobId);
                assertEquals("op", candidate.operation);
                assertNull(BrowserDownloadBridge.takeCandidate(result));
            } finally {
                runner.removeMonitor(monitor);
                main(() -> { screen.finish(); return null; });
                runner.waitForIdleSync();
            }
        } finally {
            fixture.getBaseContext().deleteSharedPreferences(id);
        }
    }
}
