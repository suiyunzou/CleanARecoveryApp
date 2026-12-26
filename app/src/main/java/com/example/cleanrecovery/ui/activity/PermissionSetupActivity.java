package com.example.cleanrecovery.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.scan.ScanHistoryStore;
import com.example.cleanrecovery.ui.browser.ViaUi;
import com.example.cleanrecovery.ui.widget.SystemUiHelper;

/** The legacy onboarding entry is now opened explicitly from desktop lyric settings only. */
public abstract class PermissionSetupActivity extends Activity {
    private static final int SPECIAL = 4202;
    private ImageView permissionIcon;
    private TextView action, status, skip;
    private boolean busy, completed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        SystemUiHelper.apply(this);
        if (state != null) {
            busy = state.getBoolean("busy");
            completed = state.getBoolean("completed");
        }
        LinearLayout page = com.example.cleanrecovery.ui.browser.ViaBottomSheet.content(this);
        page.setPadding(ViaUi.dp(this, 24), ViaUi.dp(this, 16), ViaUi.dp(this, 24), ViaUi.dp(this, 20));
        LinearLayout.LayoutParams handleParams = (LinearLayout.LayoutParams) page.getChildAt(0).getLayoutParams();
        handleParams.bottomMargin = ViaUi.dp(this, 16);
        page.getChildAt(0).setLayoutParams(handleParams);
        LinearLayout titleRow = new LinearLayout(this); titleRow.setGravity(Gravity.CENTER_VERTICAL);
        permissionIcon = new ImageView(this); permissionIcon.setColorFilter(ViaUi.ACCENT);
        permissionIcon.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(ViaUi.dp(this, 24), ViaUi.dp(this, 24));
        iconParams.setMarginEnd(ViaUi.dp(this, 12)); titleRow.addView(permissionIcon, iconParams);
        heading = text("权限设置", 20, ViaUi.TEXT);
        heading.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        titleRow.addView(heading, new LinearLayout.LayoutParams(0, -2, 1)); page.addView(titleRow);
        intro = text("", 14, ViaUi.TEXT_SUB); intro.setTextColor(0xFF888888); intro.setPadding(0, ViaUi.dp(this, 8), 0, ViaUi.dp(this, 4)); page.addView(intro);
        status = text("", 12, ViaUi.TEXT_SUB); status.setTextColor(0xFF888888); status.setPadding(0, ViaUi.dp(this, 8), 0, ViaUi.dp(this, 12)); page.addView(status);
        action = com.example.cleanrecovery.ui.browser.ViaBottomSheet.button(this, "开始授权", true);
        action.setOnClickListener(v -> {
            if (busy) return;
            if (completed || Settings.canDrawOverlays(this)) { finishSetup(); return; }
            busy = true;
            render();
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())), SPECIAL);
            } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                busy = false;
                render();
                status.setText(R.string.core_overlay_manual);
            }
        }); page.addView(action, new LinearLayout.LayoutParams(-1, -2));
        skip = com.example.cleanrecovery.ui.browser.ViaBottomSheet.outlineButton(this, "暂不开启");
        skip.setOnClickListener(v -> { if (!busy) finishSetup(); });
        LinearLayout.LayoutParams skipParams = new LinearLayout.LayoutParams(-1, -2);
        skipParams.topMargin = ViaUi.dp(this, 8); page.addView(skip, skipParams);
        setContentView(com.example.cleanrecovery.ui.browser.ViaBottomSheet.scroll(this, page, .5f));
        com.example.cleanrecovery.ui.browser.ViaBottomSheet.configure(this, getWindow()); render();
    }

    private TextView heading, intro;
    private TextView text(String value, int size, int color) {
        return com.example.cleanrecovery.ui.browser.ViaBottomSheet.text(this, value, size, color);
    }
    private void render() {
        boolean allowed = Settings.canDrawOverlays(this);
        boolean done = completed || allowed;
        heading.setText(R.string.core_overlay_title);
        intro.setText(R.string.core_overlay_explain);
        permissionIcon.setImageResource(allowed ? R.drawable.ic_check_small : R.drawable.ic_more_desktop_lyrics);
        status.setText(busy ? R.string.core_overlay_wait : allowed ? R.string.core_overlay_on : R.string.core_overlay_off);
        action.setText(done ? R.string.core_overlay_done : busy ? R.string.core_overlay_wait : R.string.core_overlay_request);
        action.setEnabled(!busy);
        action.setAlpha(busy ? .55f : 1f);
        skip.setText(R.string.core_overlay_skip);
        skip.setEnabled(!busy);
        skip.setVisibility(done ? android.view.View.GONE : android.view.View.VISIBLE);
    }
    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == SPECIAL) {
            busy = false;
            completed = true;
            render();
        }
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("busy", busy);
        out.putBoolean("completed", completed);
        super.onSaveInstanceState(out);
    }
    private void finishSetup() { ScanHistoryStore.setOnboardingComplete(this); setResult(RESULT_OK); finish(); }
    @Override public void onBackPressed() { if (!busy) finishSetup(); }
}
