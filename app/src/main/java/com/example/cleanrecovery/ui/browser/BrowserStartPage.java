package com.example.cleanrecovery.ui.browser;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.example.cleanrecovery.R;

import java.util.Locale;

/** Native start page. It never loads an extra document or contacts a site to draw a shortcut. */
public final class BrowserStartPage {
    private static final int[] SITE_COLORS = {
            0xff1474d9, 0xff008479, 0xff6450ce, 0xffc14d3e, 0xff296697, 0xffae3873
    };
    private final ViewGroup root;
    private final Context context;
    private final BrowserPrefs prefs;
    private boolean dark;
    private GradientDrawable insetBackground;
    private int insetTop, insetBottom;

    public BrowserStartPage(ViewGroup root, BrowserPrefs prefs) {
        this.root = root;
        this.context = root.getContext();
        this.prefs = prefs;
    }

    private int dp(int value) { return ViaUi.dp(context, value); }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private TextView text(int id, int color) {
        TextView view = root.findViewById(id);
        view.setTextColor(color);
        return view;
    }

    private void tint(int id, int color) {
        ImageView view = root.findViewById(id);
        view.setColorFilter(color);
    }

    public void refresh() {
        dark = prefs.nightMode() || (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int primary = dark ? 0xfff5f6fb : 0xff17191e;
        int muted = dark ? 0xffb0bacb : 0xff596476;
        int accent = dark ? 0xff70bdff : 0xff096dce;
        int top = prefs.nightMode() ? Color.BLACK : context.getColor(R.color.core_bg);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, dark ? 0xff141a28 : 0xffeaf0fa, bottomColor()}));

        boolean bookmarks = prefs.homeMode() == 2;
        text(R.id.core_browser_links_title, primary).setText(bookmarks
                ? R.string.core_browser_favorites : R.string.core_browser_quick_access);
        ImageButton add = root.findViewById(R.id.core_browser_add_link);
        add.setContentDescription(context.getString(bookmarks ? R.string.via_bookmarks_add : R.string.via_home_add));
        add.setColorFilter(accent);
        text(R.id.browser_incognito_hint, muted);
        text(R.id.core_browser_privacy_title, primary);
        boolean enabled = prefs.adBlockEnabled();
        long total = prefs.adBlockBlockedCount();
        text(R.id.core_browser_protection_state, primary).setText(enabled
                ? R.string.core_browser_blocking_on : R.string.core_browser_blocking_off);
        text(R.id.core_browser_protection_detail, muted).setText(
                enabled && total > 0 && !prefs.incognitoMode()
                        ? context.getString(R.string.core_browser_blocked, total)
                        : context.getString(R.string.core_browser_block_rules));
        tint(R.id.core_browser_shield, enabled ? accent : muted);
        root.findViewById(R.id.core_browser_protection).setBackground(
                surface(dark ? 0xe12c3342 : 0xdaffffff, 19));
        root.findViewById(R.id.core_browser_address_dock).setBackground(
                surface(dark ? 0xf2353e51 : 0xf7ffffff, 34));
        text(R.id.browser_home_search, primary).setHintTextColor(muted);
        tint(R.id.core_browser_search_icon, muted);
        tint(R.id.core_browser_scan, accent);
    }

    public int bottomColor() { return dark ? 0xff1b263b : 0xffdce8f8; }

    /** Edge-to-edge windows show root padding behind both system bars on Android 15. */
    public void fillSystemInsets(View windowRoot, int top) {
        if (insetBackground == null || insetTop != top || insetBottom != bottomColor()) {
            insetTop = top;
            insetBottom = bottomColor();
            insetBackground = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{insetTop, insetBottom});
        }
        if (windowRoot.getBackground() != insetBackground) windowRoot.setBackground(insetBackground);
    }

    public void addAction(int label, int description, int icon, int color, Runnable action) {
        LinearLayout group = root.findViewById(R.id.core_browser_actions);
        ImageView glyph = new ImageView(context);
        glyph.setImageResource(icon);
        glyph.setColorFilter(Color.WHITE);
        glyph.setPadding(dp(10), dp(10), dp(10), dp(10));
        View item = tile(context.getString(label), glyph, color);
        item.setContentDescription(context.getString(description));
        item.setSelected(icon == R.drawable.core_browser_private && prefs.incognitoMode());
        item.setOnClickListener(v -> action.run());
        group.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    }

    public static String hostTitle(String url) {
        if (TextUtils.isEmpty(url)) return "";
        String host = Uri.parse(url).getHost();
        if (TextUtils.isEmpty(host)) return url;
        return host.startsWith("www.") && host.length() > 4 ? host.substring(4) : host;
    }

    public View site(String title, String url) {
        String host = hostTitle(url);
        String label = TextUtils.isEmpty(title) || title.equals(url) ? host : title.trim();
        if (label.isEmpty()) label = host.isEmpty() ? "?" : host;
        TextView initial = new TextView(context);
        initial.setGravity(Gravity.CENTER);
        initial.setTextColor(Color.WHITE);
        initial.setTextSize(22);
        initial.setTypeface(Typeface.DEFAULT_BOLD);
        initial.setText(label.substring(0, label.offsetByCodePoints(0, 1)).toUpperCase(Locale.ROOT));
        int index = (host.hashCode() & Integer.MAX_VALUE) % SITE_COLORS.length;
        View item = tile(label, initial, SITE_COLORS[index]);
        item.setContentDescription(label);
        return item;
    }

    private LinearLayout tile(String label, View icon, int color) {
        LinearLayout tile = new LinearLayout(context);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setMinimumHeight(dp(80));
        tile.setPadding(0, dp(3), 0, dp(3));
        tile.setBackgroundResource(R.drawable.bg_via_menu_cell);
        tile.setFocusable(true);
        GradientDrawable face = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{androidx.core.graphics.ColorUtils.blendARGB(color, Color.WHITE, .16f), color});
        face.setCornerRadius(dp(14));
        icon.setBackground(face);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(icon, new LinearLayout.LayoutParams(dp(50), dp(50)));
        TextView name = new TextView(context);
        name.setText(label);
        name.setTextSize(13);
        name.setTextColor(dark ? 0xffe3e8f2 : 0xff202633);
        name.setGravity(Gravity.CENTER);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(dp(2), dp(6), dp(2), 0);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(name, new LinearLayout.LayoutParams(-1, -2));
        return tile;
    }
}
