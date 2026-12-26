package com.example.cleanrecovery.ui.activity;

import android.app.*;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.example.cleanrecovery.update.GitHubUpdates;
import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AppUpdateActivity extends Activity {
    private TextView status; private Button check,download,install;
    private GitHubUpdates.Release release; private File apk;
    private GitHubUpdates.Release verified;
    private boolean busy, foreground;
    private long generation;
    private AtomicBoolean cancelled = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService worker=java.util.concurrent.Executors.newSingleThreadExecutor();
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);com.example.cleanrecovery.ui.widget.SystemUiHelper.apply(this);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(20),0,dp(20),0);root.setBackgroundColor(0xffFFFFFF);
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(),false);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root,(v,i)->{androidx.core.graphics.Insets b=i.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars());v.setPadding(dp(20)+b.left,b.top,dp(20)+b.right,b.bottom);return i;});
        TextView title=text("‹    检查更新",20);title.setPadding(0,dp(16),0,dp(20));title.setOnClickListener(v->finish());root.addView(title);
        String version="";try{android.content.pm.PackageInfo info=getPackageManager().getPackageInfo(getPackageName(),0);version=info.versionName+"（"+GitHubUpdates.installedCode(this)+"）";}catch(Exception ignored){}
        root.addView(text("当前版本 "+version,16));
        Switch automatic=new Switch(this);automatic.setText("自动检查更新");automatic.setChecked(GitHubUpdates.prefs(this).getBoolean("automatic",true));automatic.setPadding(0,dp(20),0,dp(12));automatic.setOnCheckedChangeListener((b,on)->GitHubUpdates.prefs(this).edit().putBoolean("automatic",on).apply());root.addView(automatic);
        root.addView(text("自动检查成功后每天最多一次，失败后 15 分钟可重试。下载与安装由你确认。",14));
        status=text("更新来源：GitHub Releases",15);status.setPadding(0,dp(24),0,dp(20));
        ScrollView scroll=new ScrollView(this);scroll.addView(status);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        check=button("检查更新",root);check.setOnClickListener(v->check());
        download=button("应用内下载更新",root);download.setVisibility(View.GONE);download.setOnClickListener(v->download());
        install=button("安装更新",root);install.setVisibility(View.GONE);install.setOnClickListener(v->install());
        Button page=button("前往 GitHub 下载",root);page.setOnClickListener(v->openReleasePage());
        setContentView(root);check();
    }
    private void openReleasePage(){
        Uri uri=Uri.parse(release==null?GitHubUpdates.RELEASES+"/latest":release.pageUrl());
        try{startActivity(new Intent(Intent.ACTION_VIEW,uri));}
        catch(android.content.ActivityNotFoundException unavailable){
            try{startActivity(new Intent(this,BrowserActivity.class).setAction(Intent.ACTION_VIEW).setData(uri));}
            catch(Exception e){status.setText("暂时无法打开 GitHub，请稍后重试。");}
        }
    }
    private void revokeInstall() {
        verified = null;
        apk = null;
        install.setEnabled(false);
        install.setVisibility(View.GONE);
    }

    private boolean current(long request) {
        return request == generation && !isFinishing() && !isDestroyed();
    }

    private void setBusy(boolean value) {
        busy = value;
        check.setEnabled(!value);
        download.setEnabled(!value);
        install.setEnabled(!value && verified != null && verified == release && apk != null);
    }

    private void check() {
        long request = ++generation;
        cancelled.set(true);
        release = null;
        revokeInstall();
        download.setVisibility(View.GONE);
        setBusy(true);
        status.setText("正在检查更新…");
        android.content.Context context = getApplicationContext();
        worker.execute(() -> {
            try {
                GitHubUpdates.Release latest = GitHubUpdates.check();
                long installed = GitHubUpdates.installedCode(context);
                runOnUiThread(() -> {
                    if (!current(request)) return;
                    setBusy(false);
                    release = latest;
                    if (latest.code > installed) {
                        String size = String.format(java.util.Locale.ROOT, "%.1f MB", latest.size / 1000000.0);
                        status.setText("发现新版 " + latest.name + "\n安装包 " + size + "\n\n" + latest.notes);
                        download.setVisibility(View.VISIBLE);
                    } else status.setText("当前已是最新版本");
                });
            } catch (Exception error) { failed(request, "检查失败：" + error.getMessage()); }
        });
    }

    private void download() {
        if (busy || release == null || download.getVisibility() != View.VISIBLE) return;
        long request = ++generation;
        GitHubUpdates.Release selected = release;
        AtomicBoolean stopped = new AtomicBoolean();
        cancelled = stopped;
        revokeInstall();
        setBusy(true);
        status.setText("正在下载…");
        android.content.Context context = getApplicationContext();
        worker.execute(() -> {
            try {
                File result = GitHubUpdates.download(context, selected, stopped, percent -> runOnUiThread(() -> {
                    if (current(request) && busy && selected == release)
                        status.setText("正在下载 " + percent + "%\n退出此页可取消下载");
                }));
                runOnUiThread(() -> {
                    if (!current(request) || stopped.get() || selected != release) return;
                    apk = result;
                    verified = selected;
                    setBusy(false);
                    download.setVisibility(View.GONE);
                    install.setVisibility(View.VISIBLE);
                    status.setText("下载完成，完整性、包名、版本和签名校验通过。点击安装继续。");
                });
            } catch (Exception error) { failed(request, "下载失败：" + error.getMessage()); }
        });
    }

    private void install() {
        if (busy || !foreground || verified == null || verified != release || apk == null) return;
        long request = ++generation;
        GitHubUpdates.Release selected = verified;
        File file = apk;
        android.content.Context context = getApplicationContext();
        setBusy(true);
        status.setText("正在核验安装包…");
        worker.execute(() -> {
            try {
                GitHubUpdates.verifyForInstall(context, file, selected);
                runOnUiThread(() -> {
                    if (!current(request) || selected != verified || selected != release || file != apk) return;
                    setBusy(false);
                    status.setText("校验通过，点击安装继续。");
                    if (foreground) launchInstaller(file, request);
                });
            } catch (Exception error) { failed(request, "无法安装：" + error.getMessage()); }
        });
    }

    private void launchInstaller(File file, long request) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                new AlertDialog.Builder(this).setMessage("请允许此应用安装更新，返回后再次点击安装。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("去设置", (dialog, which) -> {
                            if (!current(request) || !foreground) return;
                            try {
                                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + getPackageName())));
                            } catch (RuntimeException unavailable) {
                                status.setText("请在系统设置中允许本应用安装更新，再返回此页。");
                            }
                        }).show();
                return;
            }
            Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (RuntimeException unavailable) { status.setText("无法启动安装程序，请稍后重试。"); }
    }

    private void failed(long request, String message) {
        runOnUiThread(() -> {
            if (!current(request)) return;
            revokeInstall();
            setBusy(false);
            download.setVisibility(release == null ? View.GONE : View.VISIBLE);
            status.setText(message + "\n请检查后重试，也可查看发布页面。");
        });
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
    }

    @Override protected void onPause() {
        foreground = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        generation++;
        cancelled.set(true);
        worker.shutdownNow();
        super.onDestroy();
    }

    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private TextView text(String s,int size){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(0xff333333);return t;}
    private Button button(String s,LinearLayout root){Button b=new Button(this);b.setText(s);root.addView(b,new LinearLayout.LayoutParams(-1,dp(52)));return b;}
}
