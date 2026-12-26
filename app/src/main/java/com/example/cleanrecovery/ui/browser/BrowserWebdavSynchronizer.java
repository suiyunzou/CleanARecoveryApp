package com.example.cleanrecovery.ui.browser;

import android.content.Context;

/** Manual and stale automatic requests must both fail closed until conflict-aware sync exists. */
public final class BrowserWebdavSynchronizer {
    public static final String PAUSED_REASON = "为防止本地或云端数据被覆盖，同步已暂停。现有配置和数据已保留。";

    private BrowserWebdavSynchronizer() { }

    public static BrowserWebdav.Result sync(Context context) {
        return new BrowserWebdav.Result(false, PAUSED_REASON, -1);
    }
}
