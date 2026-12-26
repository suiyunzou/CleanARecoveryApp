package com.example.cleanrecovery.ui.activity;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.music.ui.MusicHomeActivity;
import com.example.cleanrecovery.ui.browser.ViaBottomSheet;
import com.example.cleanrecovery.ui.browser.ViaUi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Default launch destination and explicit switching share one stable module catalog. */
public final class AppStartup {
    public static final String MODULE_HOME = "home", MODULE_MUSIC = "music", MODULE_BROWSER = "browser",
            MODULE_DOWNLOAD = "download", MODULE_SETTINGS = "settings";
    // Keep previous launch shortcuts and their saved order independent of the drawer.
    private static final String[] MODULES = {MODULE_HOME, MODULE_MUSIC, MODULE_BROWSER, MODULE_DOWNLOAD};
    private static final int[] ICONS = {R.drawable.core_ic_recover, R.drawable.core_ic_music,
            R.drawable.core_ic_browser, R.drawable.core_ic_download};
    private static final int[] NAMES = {R.string.core_nav_home_detail, R.string.core_nav_music,
            R.string.core_nav_browse_detail, R.string.core_nav_download_detail};
    private static final String[] DESTINATIONS = {MODULE_HOME, MODULE_MUSIC, MODULE_BROWSER, MODULE_DOWNLOAD, MODULE_SETTINGS};
    private static final int[] DRAWER_ICONS = {R.drawable.core_ic_recover, R.drawable.core_ic_music,
            R.drawable.core_ic_browser, R.drawable.core_ic_download, R.drawable.ic_core_gear};
    private static final int[] DRAWER_IDS = {R.id.core_nav_home, R.id.core_nav_music,
            R.id.core_nav_browser, R.id.core_nav_download, R.id.core_nav_settings};

    private AppStartup() {}
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("app_startup", Context.MODE_PRIVATE); }
    public static String module(Context c) { String value = prefs(c).getString("module", MODULE_HOME); return Arrays.asList(MODULES).contains(value) ? value : MODULE_HOME; }
    public static void setModule(Context c, String module) { prefs(c).edit().putString("module", module).apply(); }
    public static boolean choiceMade(Context c) { return prefs(c).getBoolean("choice_made", false); }
    public static void markChoiceMade(Context c) { prefs(c).edit().putBoolean("choice_made", true).apply(); }
    public static String labelOf(Context c, String module) { int index = Arrays.asList(MODULES).indexOf(module); return c.getString(NAMES[Math.max(0, index)]); }
    public static void maybeShowFirstRunChoice(Activity a) { if (!choiceMade(a)) showPicker(a, true, null); }
    public static void showPicker(Activity a, boolean firstRun, Runnable selected) {
        LinearLayout content = ViaBottomSheet.content(a);
        content.setPadding(ViaUi.dp(a, 20), ViaUi.dp(a, 10), ViaUi.dp(a, 20), ViaUi.dp(a, 16));
        android.graphics.drawable.GradientDrawable sheet = new android.graphics.drawable.GradientDrawable();
        sheet.setCornerRadius(ViaUi.dp(a, 24));
        sheet.setColor(a.getColor(R.color.core_surface));
        content.setBackground(sheet);
        TextView title = ViaBottomSheet.text(a, a.getString(R.string.core_nav_prefs), 20, a.getColor(R.color.core_text));
        title.setPadding(0, ViaUi.dp(a, 10), 0, ViaUi.dp(a, 12));
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        content.addView(title);

        List<String> order = new ArrayList<>();
        for (String value : prefs(a).getString("module_order", "").split(",")) {
            if (Arrays.asList(MODULES).contains(value) && !order.contains(value)) order.add(value);
        }
        for (String value : MODULES) if (!order.contains(value)) order.add(value);
        Set<String> favorites = prefs(a).getStringSet("favorites", java.util.Collections.emptySet());
        order.sort((x, y) -> Boolean.compare(favorites.contains(y), favorites.contains(x)));
        String initial = module(a);
        for (String value : order) {
            int index = Arrays.asList(MODULES).indexOf(value);
            TextView row = ViaBottomSheet.text(a, a.getString(NAMES[index]), 16, a.getColor(R.color.core_text));
            row.setMinHeight(ViaUi.dp(a, 54));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPaddingRelative(ViaUi.dp(a, 6), 0, ViaUi.dp(a, 8), 0);
            row.setBackgroundResource(R.drawable.bg_via_menu_cell);
            row.setCompoundDrawablePadding(ViaUi.dp(a, 14));
            row.setSelected(value.equals(initial));
            row.setCompoundDrawablesRelativeWithIntrinsicBounds(ICONS[index], 0,
                    row.isSelected() ? R.drawable.ic_check_small : 0, 0);
            row.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(a.getColor(R.color.core_accent)));
            row.setTag(value);
            content.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        Dialog dialog = ViaBottomSheet.show(a, content);
        for (int i = 0; i < content.getChildCount(); i++) {
            View row = content.getChildAt(i);
            if (!(row.getTag() instanceof String)) continue;
            String value = (String) row.getTag();
            row.setOnClickListener(view -> {
                setModule(a, value);
                markChoiceMade(a);
                dialog.dismiss();
                if (selected != null) selected.run();
                if (firstRun) routeNow(a, value, false);
            });
        }
        if (firstRun) dialog.setOnDismissListener(d -> { if (!a.isChangingConfigurations()) markChoiceMade(a); });
    }

    private static String current(Activity a) {
        if (a instanceof MusicHomeActivity) return MODULE_MUSIC;
        if (a instanceof BrowserActivity) return MODULE_BROWSER;
        if (a instanceof UniversalDownloadActivity) return MODULE_DOWNLOAD;
        if (a instanceof AboutActivity) return MODULE_SETTINGS;
        if (a instanceof FileBrowserActivity) return "";
        return MODULE_HOME;
    }

    public static void routeIfConfigured(Activity a) { routeNow(a, module(a), false); }

    public static void openDownloads(Activity activity) {
        routeNow(activity, MODULE_DOWNLOAD, true);
    }

    private static void routeNow(Activity a, String module, boolean switching) {
        Class<?> target = MODULE_MUSIC.equals(module) ? MusicHomeActivity.class
                : MODULE_BROWSER.equals(module) ? BrowserActivity.class
                : MODULE_DOWNLOAD.equals(module) ? UniversalDownloadActivity.class
                : MODULE_SETTINGS.equals(module) ? AboutActivity.class : MainActivity.class;
        if (a.getClass() == target || a.isFinishing() || a.isDestroyed()) return;
        Intent intent = new Intent(a, target).putExtra("module_switch", true)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        if (switching) intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        a.startActivity(intent);
        if (switching) a.overridePendingTransition(0, 0);
    }

    /** Only the launcher may follow the preferred module. History, explicit recovery
     * navigation, inbound URLs and a module switch must keep their original destination. */
    public static boolean routeLaunchIfConfigured(Activity activity, Bundle saved) {
        Intent launch = activity.getIntent();
        if (saved != null || launch == null || !Intent.ACTION_MAIN.equals(launch.getAction())
                || !launch.hasCategory(Intent.CATEGORY_LAUNCHER)
                || launch.getBooleanExtra("module_switch", false)
                || launch.hasExtra(MainActivity.EXTRA_SHOW_HOME)
                || launch.hasExtra(MainActivity.EXTRA_SHOW_RESULTS)) return false;
        String target = module(activity);
        if (MODULE_HOME.equals(target)) return false;
        routeNow(activity, target, false);
        activity.finish();
        return true;
    }

    /** Attach no persistent overlay. The side panel exists only while the user is choosing a tool. */
    public static void bindNavigation(Activity activity) {
        View opener = activity.findViewById(R.id.core_nav_open);
        if (opener == null) return;
        // These two screens use the fixed light palette and already configure their own system bars.
        boolean fixedLight = activity instanceof MusicHomeActivity || activity instanceof FileBrowserActivity;
        int background = fixedLight ? R.color.background_app : R.color.core_bg;
        activity.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(activity.getColor(background)));
        View.OnClickListener open = v -> openDrawer(activity, opener);
        opener.setOnClickListener(open);
        View pageOpener = activity.findViewById(R.id.core_nav_open_page);
        if (pageOpener != null) pageOpener.setOnClickListener(open);
        if (!fixedLight) {
            boolean dark = (activity.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            int light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) light |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            View decor = activity.getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(dark ? flags & ~light : flags | light);
            activity.getWindow().setNavigationBarColor(activity.getColor(R.color.core_bg));
        }
    }

    private static void openDrawer(Activity activity, View opener) {
        if (activity.isFinishing() || activity.isDestroyed() || opener.getTag(R.id.core_drawer) != null) return;
        Dialog drawer = new Dialog(activity, R.style.CoreDrawerWindow);
        drawer.setOwnerActivity(activity);
        drawer.setCanceledOnTouchOutside(true);
        drawer.setContentView(R.layout.core_navigation_drawer);
        drawer.findViewById(R.id.core_drawer_close).setOnClickListener(v -> drawer.dismiss());
        Window window = drawer.getWindow();
        if (window == null) return;
        Drawable surface = activity.getDrawable(R.drawable.core_drawer_surface).mutate();
        surface.setAlpha(241);
        window.setBackgroundDrawable(surface);
        window.setGravity(Gravity.START | Gravity.TOP);
        window.setDimAmount(.24f);
        window.setWindowAnimations(R.style.CoreDrawerAnimation);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        window.setTitle(activity.getString(R.string.core_nav_open));
        int screenWidth = activity.getWindow().getDecorView().getWidth();
        if (screenWidth <= 0) screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
        int width = Math.min(ViaUi.dp(activity, 304), Math.round(screenWidth * .82f));
        window.setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT);

        String destination = current(activity);
        for (int i = 0; i < DESTINATIONS.length; i++) {
            String target = DESTINATIONS[i];
            boolean selected = target.equals(destination);
            TextView row = drawer.findViewById(DRAWER_IDS[i]);
            row.setSelected(selected);
            int tint = activity.getColor(selected ? R.color.core_accent : R.color.core_text);
            row.setTextColor(tint);
            if (selected) row.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            row.setCompoundDrawablesRelativeWithIntrinsicBounds(DRAWER_ICONS[i], 0,
                    selected ? R.drawable.ic_check_small : 0, 0);
            row.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(tint));
            row.setOnClickListener(view -> {
                if (!drawer.isShowing()) return;
                if (!selected) window.setWindowAnimations(0);
                drawer.dismiss();
                if (!selected) routeNow(activity, target, true);
            });
        }
        // An activity can be recreated while the panel is open. Keep no reference beyond its window.
        View.OnAttachStateChangeListener detach = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { }
            @Override public void onViewDetachedFromWindow(View v) { if (drawer.isShowing()) drawer.dismiss(); }
        };
        View decor = activity.getWindow().getDecorView();
        drawer.show();
        Runnable releaseBlur = Build.VERSION.SDK_INT >= 31
                ? DrawerBlur.attach(activity, window, surface) : null;
        drawer.setOnDismissListener(unused -> {
            if (releaseBlur != null) releaseBlur.run();
            decor.removeOnAttachStateChangeListener(detach);
            if (opener.getTag(R.id.core_drawer) == drawer) opener.setTag(R.id.core_drawer, null);
        });
        opener.setTag(R.id.core_drawer, drawer);
        decor.addOnAttachStateChangeListener(detach);
    }

    /** Blur only the panel. If the system suspends blur, keep the labels readable over web content. */
    @android.annotation.TargetApi(31)
    private static final class DrawerBlur {
        static Runnable attach(Activity activity, Window window, Drawable surface) {
            WindowManager manager = activity.getWindowManager();
            int radius = ViaUi.dp(activity, 20);
            java.util.function.Consumer<Boolean> changed = enabled -> {
                surface.setAlpha(enabled ? 192 : 241);
                window.setBackgroundBlurRadius(enabled ? radius : 0);
            };
            manager.addCrossWindowBlurEnabledListener(activity.getMainExecutor(), changed);
            return () -> manager.removeCrossWindowBlurEnabledListener(changed);
        }
    }
}
