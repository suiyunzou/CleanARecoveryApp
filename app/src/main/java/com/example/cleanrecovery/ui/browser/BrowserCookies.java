package com.example.cleanrecovery.ui.browser;

import android.content.Context;
import android.net.Uri;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.IDN;
import java.nio.charset.StandardCharsets;

/** Domain classification only. A domain scope is never authorization to delete website data. */
public final class BrowserCookies {
    private BrowserCookies() { }

    /** Via b9.b0.r stops at the registrable domain, including PSL wildcard/private exceptions. */
    static List<String> hostScope(Context context, String url) throws IOException {
        String host = Uri.parse(url).getHost();
        if (host == null) return java.util.Collections.emptyList();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        boolean ip = host.indexOf(':') >= 0 || host.matches("[0-9]+(?:\\.[0-9]+){3}");
        if (!ip) host = IDN.toASCII(host).toLowerCase(java.util.Locale.ROOT);
        int keepLabels = ip ? Integer.MAX_VALUE : registrableLabels(context, IDN.toUnicode(host));
        List<String> result = new ArrayList<>();
        while (true) {
            result.add(host); result.add("." + host);
            if (host.split("\\.").length <= keepLabels) break;
            int dot = host.indexOf('.');
            if (dot < 0) break;
            host = host.substring(dot + 1);
        }
        return result;
    }

    private static Set<String> suffixRules;
    private static Set<String> suffixExceptions;

    private static synchronized int registrableLabels(Context context, String host) throws IOException {
        if (suffixRules == null) {
            Set<String> rules = new HashSet<>(), exceptions = new HashSet<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    context.getAssets().open("browser_publicsuffixes.txt"), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith("//")) continue;
                    if (line.startsWith("!")) exceptions.add(line.substring(1)); else rules.add(line);
                }
            }
            suffixRules = rules; suffixExceptions = exceptions;
        }
        String[] labels = host.split("\\.");
        int publicLabels = 1;
        for (int start = 0; start < labels.length; start++) {
            String candidate = android.text.TextUtils.join(".", java.util.Arrays.copyOfRange(labels, start, labels.length));
            if (suffixExceptions.contains(candidate)) return labels.length - start;
            if (suffixRules.contains(candidate)) publicLabels = Math.max(publicLabels, labels.length - start);
            if (start > 0 && suffixRules.contains("*." + candidate)) publicLabels = Math.max(publicLabels, labels.length - start + 1);
        }
        return publicLabels + 1;
    }
}
