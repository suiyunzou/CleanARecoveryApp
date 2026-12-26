package com.example.cleanrecovery.ui.activity;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.View;
import android.widget.*;
import androidx.core.content.ContextCompat;
import android.app.AlertDialog;
import android.view.Gravity;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.download.YtDlpDownloadService;
import com.example.cleanrecovery.download.YtDlpMedia;
import com.example.cleanrecovery.download.YtDlpDownloadService.State;
import com.example.cleanrecovery.download.YtDlpDownloadService.Phase;
import com.example.cleanrecovery.download.YtDlpDownloadService.Job;
import com.example.cleanrecovery.ui.widget.SystemUiHelper;
import java.io.File;
import java.util.*;

/** Link batches -> per-item format selection -> sequential foreground downloads. */
public final class UniversalDownloadActivity extends Activity {
    public static final String EXTRA_URL = "extra_url";
    private EditText input;
    private TextView start, retry, directory, emptyTitle;
    private ImageButton resolve, update, swap;
    private ImageButton pause, cancel;
    private ImageButton paste, clear;
    private LinearLayout entries;
    private View status, actions;
    private TextView message, progressText, draftNotice, listTitle;
    private String renderedDraft = "", renderedOperation = "";
    private ProgressBar progress;
    private State displayed;
    private int renderedRevision = -1;
    private Intent incoming;
    private String pageOperation, pageJob, pageUrl;
    private AlertDialog pageDialog;
    private String notices = "";
    private boolean initialized, dirty, settingInput;
    private final Runnable saveDraft = () -> {
        if (!dirty || !current(renderedOperation)) return;
        dirty = false;
        String value = input.getText().toString().trim();
        if (!value.equals(displayed.url)) YtDlpDownloadService.rememberDraft(value);
        render();
    };
    private final YtDlpDownloadService.Listener listener = new YtDlpDownloadService.Listener() {
        @Override public void changed() { render(); }
        @Override public void progress(String operation, String stage, int percent,
                                       com.example.cleanrecovery.download.YtDlpTransferProgress transfer) {
            if (!operation.equals(renderedOperation) || displayed.phase != Phase.DOWNLOADING) return;
            if (!displayed.writeFailed && displayed.warning.isEmpty()) message.setText(stage);
            renderProgress(percent, transfer);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved); YtDlpDownloadService.restore(this);
        SystemUiHelper.apply(this); setContentView(R.layout.activity_universal_download);
        AppStartup.bindNavigation(this);
        input = findViewById(R.id.universal_url_input);
        input.setSaveEnabled(false);
        if (saved == null) findViewById(R.id.core_download_root).requestFocus();
        resolve = findViewById(R.id.universal_download_button);
        swap = findViewById(R.id.core_download_swap);
        draftNotice = findViewById(R.id.core_download_draft);
        listTitle = findViewById(R.id.core_download_list_title);
        emptyTitle = findViewById(R.id.core_download_empty_title);
        directory = findViewById(R.id.core_download_directory);
        update = findViewById(R.id.core_download_engine);
        retry = findViewById(R.id.core_download_retry);
        paste = findViewById(R.id.universal_paste_button); clear = findViewById(R.id.universal_clear_button);
        ImageButton webTasks = findViewById(R.id.core_web_downloads);
        webTasks.setOnClickListener(v -> startActivity(new Intent(this, BrowserDownloadsActivity.class)));
        for (ImageButton action : new ImageButton[]{paste, clear, webTasks, update, resolve, swap}) {
            if (Build.VERSION.SDK_INT >= 26) action.setTooltipText(action.getContentDescription());
            else action.setOnLongClickListener(v -> {
                Toast.makeText(this, v.getContentDescription(), Toast.LENGTH_SHORT).show(); return true;
            });
        }
        paste.setOnClickListener(v -> {
            android.content.ClipboardManager clipboard = getSystemService(android.content.ClipboardManager.class);
            android.content.ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) { Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show(); return; }
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            int from = Math.max(0, input.getSelectionStart()), to = Math.max(from, input.getSelectionEnd());
            input.getText().replace(from, to, text == null ? "" : text);
            input.setSelection(input.length());
        });
        clear.setOnClickListener(v -> {
            if (!current(renderedOperation)) return;
            notices = "";
            boolean visibleDraft = !matchesBatch() || displayed.draft.equals(displayed.url);
            setInput("");
            if (visibleDraft) YtDlpDownloadService.rememberDraft("");
            render();
        });
        input.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (settingInput) return;
                notices = "";
                dirty = true;
                input.removeCallbacks(saveDraft);
                input.postDelayed(saveDraft, 450);
                updateInputActions();
            }
            public void afterTextChanged(android.text.Editable text) {}
        });
        start = findViewById(R.id.universal_start_download_button);
        pause = findViewById(R.id.universal_pause_button); cancel = findViewById(R.id.universal_cancel_button);
        entries = findViewById(R.id.universal_quality_card); status = findViewById(R.id.universal_status_card);
        actions = findViewById(R.id.universal_action_buttons); message = findViewById(R.id.universal_status_message);
        progressText = findViewById(R.id.universal_progress_text); progress = findViewById(R.id.universal_progress_bar);
        if (saved == null || saved.getBoolean("pendingInput")) incoming = getIntent();
        if (saved != null) {
            pageOperation = saved.getString("page.operation");
            pageJob = saved.getString("page.job");
            pageUrl = saved.getString("page.url");
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("pendingInput", incoming != null);
        if (pageUrl != null) {
            out.putString("page.operation", pageOperation);
            out.putString("page.job", pageJob);
            out.putString("page.url", pageUrl);
        }
        super.onSaveInstanceState(out);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        incoming = intent;
        render();
    }

    private void setInput(String value) {
        input.removeCallbacks(saveDraft);
        dirty = false;
        settingInput = true;
        input.setText(value);
        input.setSelection(input.length());
        settingInput = false;
    }

    private void receive(Intent intent, State state) {
        BrowserDownloadBridge.Candidate candidate = BrowserDownloadBridge.takeCandidate(intent);
        if (candidate != null) {
            if (pageDialog != null) pageDialog.dismiss();
            pageOperation = candidate.operation;
            pageJob = candidate.jobId;
            pageUrl = candidate.url;
            return;
        }
        boolean shared = Intent.ACTION_SEND.equals(intent.getAction());
        String url = intent.getStringExtra(EXTRA_URL);
        CharSequence text = shared ? intent.getCharSequenceExtra(Intent.EXTRA_TEXT) : null;
        if (text != null) url = text.toString();
        if (url == null && intent.getData() != null) { url = intent.getDataString(); shared = true; }
        if (url == null || url.trim().isEmpty()) return;
        String value = url.trim();
        if (value.length() > 65536) { showError("分享内容过长，请拆分后重试"); return; }
        boolean duplicate = value.equals(state.draft) || value.equals(state.url);
        notices = duplicate ? "这条链接已在当前任务或草稿中" : "";
        setInput(value);
        if (shared || state.deferResolve() || !state.jobs.isEmpty()) {
            YtDlpDownloadService.rememberDraft(value);
            render();
        } else resolve(state.operation());
    }

    private void confirmPage(State state) {
        if (pageUrl == null || pageDialog != null || isFinishing() || isDestroyed()) return;
        String operation = pageOperation, id = pageJob, url = pageUrl;
        Job job = state.pageTarget(operation, id);
        if (job == null) {
            pageUrl = null;
            showError("原任务已变化，未替换任何链接");
            return;
        }
        String source = job.media == null ? Uri.parse(job.url).getHost() : job.media.title;
        boolean replaceCheckpoint = job.hasTwoCheckpoints();
        AlertDialog.Builder prompt = new AlertDialog.Builder(this).setTitle("返回视频下载")
                .setMessage("原条目 · " + source + "\n候选来源 · " + Uri.parse(url).getHost()
                        + (replaceCheckpoint
                        ? "\n\n原任务和当前来源都有断点。新来源解析成功后只放弃当前来源的断点。解析失败时两个断点都保留。"
                        : "\n\n只解析这一项，其他任务和旧断点将保留。确认格式后再开始下载。"))
                .setNegativeButton("返回原批", null)
                .setPositiveButton(replaceCheckpoint ? "解析成功后放弃当前断点" : "解析此来源", (dialog, which) -> {
                    if (YtDlpDownloadService.snapshot().pageTarget(operation, id) == null) {
                        showError("原任务已变化，未替换任何链接");
                        return;
                    }
                    try {
                        ContextCompat.startForegroundService(this,
                                YtDlpDownloadService.resolvePage(this, operation, id, url, replaceCheckpoint));
                    } catch (RuntimeException unavailable) { showError("无法启动解析服务，请稍后重试"); }
                });
        if (replaceCheckpoint) prompt.setNeutralButton("退回最初任务", (d, w) -> returnToOriginal(operation, job));
        pageDialog = prompt.create();
        pageDialog.setOnDismissListener(dialog -> {
            if (pageDialog == dialog) { pageDialog = null; pageUrl = null; }
        });
        pageDialog.show();
    }

    private void returnToOriginal(String operation, Job job) {
        if (!current(operation)) return;
        if (!job.hasTwoCheckpoints()) {
            YtDlpDownloadService.returnToOriginal(operation, job.id);
            return;
        }
        new AlertDialog.Builder(this).setTitle("退回最初任务？")
                .setMessage("将放弃当前页面的下载断点，并恢复最初任务的选择和断点。")
                .setNegativeButton("保留当前任务", null)
                .setPositiveButton("放弃并退回", (d, w) -> YtDlpDownloadService.returnToOriginal(operation, job.id, true))
                .show();
    }

    private boolean current(String operation) {
        if (operation.equals(YtDlpDownloadService.snapshot().operation())) return true;
        render();
        return false;
    }

    // Capture both the action and operation displayed to the user. A stale view cannot target a new batch.
    private void bindControls(String operation, boolean resume) {
        if (renderedOperation.equals(operation)) return;
        renderedOperation = operation;
        resolve.setOnClickListener(v -> resolve(operation));
        swap.setOnClickListener(v -> switchInput(operation));
        draftNotice.setOnClickListener(v -> swap.performClick());
        start.setOnClickListener(v -> {
            if (matchesBatch()) download(operation);
            else showError("链接已修改，请先解析新内容");
        });
        directory.setOnClickListener(v -> chooseDirectory(operation));
        pause.setOnClickListener(v -> {
            if (resume) download(operation);
            else command(operation, YtDlpDownloadService.PAUSE, null);
        });
        cancel.setOnClickListener(v -> confirmCancel(operation));
        update.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(R.string.core_download_engine)
                .setMessage(R.string.core_download_update_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.core_download_engine, (dialog, which) -> {
                    if (current(operation)) command(operation, YtDlpDownloadService.UPDATE, null);
                }).show());
    }
    private AlertDialog cancelDialog;

    private void confirmCancel(String operation) {
        if (!current(operation)) return;
        State active = YtDlpDownloadService.snapshot();
        if (active.phase != Phase.DOWNLOADING && !active.protectedIdle()) {
            command(operation, YtDlpDownloadService.CANCEL, null);
            return;
        }
        int selected = 0;
        ArrayList<String> local = new ArrayList<>();
        for (Job job : active.jobs) if (job.selectedForDiscard()) {
            selected++;
            if (job.local) local.add(job.id);
        }
        if (selected == 0) { showError("请先勾选需要放弃的任务"); return; }
        if (cancelDialog != null) cancelDialog.dismiss();
        cancelDialog = new AlertDialog.Builder(this).setTitle("放弃所选任务？")
                .setMessage("已选 " + selected + " 项，其中 " + local.size() + " 项是待保存的完整成品。"
                        + "确认后将清除所选断点和这些暂存成品。未勾选任务和已保存文件会保留。")
                .setNegativeButton("保留", null)
                .setPositiveButton("确认放弃", (d, w) -> {
                    if (!current(operation)) return;
                    try { startService(YtDlpDownloadService.confirmedCancel(this, operation, local)); }
                    catch (RuntimeException unavailable) { showError("未能取消任务，请重试"); }
                }).show();
    }

    /** Changing the visible links never submits work or replaces the batch's saved choices. */
    private void switchInput(String operation) {
        if (!current(operation) || displayed.blocked || displayed.jobs.isEmpty()) return;
        State active = YtDlpDownloadService.snapshot();
        if (!active.url.equals(displayed.url) || !active.draft.equals(displayed.draft)) {
            render();
            return;
        }
        boolean toDraft = matchesBatch();
        if (toDraft && (active.draft.isEmpty() || active.draft.equals(active.url))) return;
        if (dirty && !toDraft) saveDraft.run();
        if (displayed.draftWriteFailed || !current(operation)) return;
        notices = "";
        setInput(toDraft ? active.draft : active.url);
        updateInputActions();
    }

    private void resolve(String operation) {
        if (!current(operation)) return;
        YtDlpMedia.Input parsed = YtDlpMedia.parseInput(input.getText().toString());
        notices = android.text.TextUtils.join("\n", parsed.notices);
        if (parsed.urls.isEmpty()) {
            draftNotice.setText(notices);
            draftNotice.setVisibility(View.VISIBLE);
            showError("未找到可用的视频链接");
            return;
        }
        String text = android.text.TextUtils.join("\n", parsed.urls);
        setInput(text);
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(input.getWindowToken(), 0);
        input.clearFocus();
        YtDlpDownloadService.rememberDraft(text);
        render();
        if (displayed.deferResolve()) return;
        boolean active = false;
        for (Job job : displayed.jobs) if (job.path == null && displayed.phase != Phase.IDLE) active = true;
        if (active) {
            new AlertDialog.Builder(this).setTitle("保留本批选择？")
                    .setMessage("追加会保留已选格式并跳过重复链接。新建一批会替换当前列表，已保存的文件会保留。")
                    .setPositiveButton("追加", (dialog, which) -> command(operation, YtDlpDownloadService.APPEND, text))
                    .setNegativeButton("新建一批", (dialog, which) -> command(operation, YtDlpDownloadService.RESOLVE, text))
                    .setNeutralButton("取消", null).show();
        } else command(operation, YtDlpDownloadService.RESOLVE, text);
    }

    private void chooseDirectory(String operation) {
        if (!current(operation)) return;
        EditText path = new EditText(this);
        path.setText(displayed.directory);
        path.setTextSize(15);
        path.setMinHeight(dp(52));
        path.setPadding(dp(20), dp(8), dp(20), dp(8));
        path.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        File download = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
        new AlertDialog.Builder(this).setTitle("保存未完成的文件到")
                .setItems(new String[]{"下载文件夹", "影片文件夹", "输入文件夹路径…"}, (d, which) -> {
                    if (which < 2) setDirectory(operation, which == 0 ? download : movies);
                    else new AlertDialog.Builder(this).setTitle("保存目录").setView(path)
                            .setPositiveButton("保存", (dialog, w) -> setDirectory(operation, new File(path.getText().toString().trim())))
                            .setNegativeButton("取消", null).show();
                }).setNegativeButton("取消", null).show();
    }

    private void setDirectory(String operation, File value) {
        if (!YtDlpDownloadService.chooseDirectory(operation, value))
            showError("无法使用该目录，请检查路径或重新选择");
    }

    private void download(String operation) {
        if (!current(operation)) return;
        File configured = YtDlpDownloadService.outputDirectory(this);
        boolean privateDirectory = configured != null && (inside(configured, getFilesDir()) || inside(configured, getCacheDir())
                || inside(configured, getNoBackupFilesDir()) || inside(configured, getExternalFilesDir(null)));
        if (!privateDirectory && Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            showError("请授予文件访问权限，然后点击下载所选条目");
            try { startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()))); }
            catch (Exception ignored) { showError("请在系统设置中授予所有文件访问权限"); }
            return;
        }
        if (!privateDirectory && Build.VERSION.SDK_INT <= 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 31); return;
        }
        command(operation, YtDlpDownloadService.DOWNLOAD, null);
    }
    private boolean inside(File directory, File root) {
        if (root == null) return false;
        try { return directory.getCanonicalPath().equals(root.getCanonicalPath()) || directory.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator); }
        catch (Exception ignored) { return false; }
    }
    private void command(String operation, String action, String value) {
        if (!current(operation)) return;
        Intent intent = YtDlpDownloadService.command(this, action, operation);
        if (YtDlpDownloadService.RESOLVE.equals(action) || YtDlpDownloadService.APPEND.equals(action)) intent.putExtra("url", value);
        try {
            if (YtDlpDownloadService.CANCEL.equals(action) || YtDlpDownloadService.PAUSE.equals(action)) startService(intent);
            else {
                ContextCompat.startForegroundService(this, intent); resolve.setEnabled(false); start.setEnabled(false);
            }
        } catch (Exception error) { showError("无法启动下载服务：" + error.getMessage()); }
    }
    private void render() {
        State state = YtDlpDownloadService.snapshot();
        boolean rebuild = displayed == null || displayed.phase != state.phase
                || renderedRevision != state.revision || !renderedOperation.equals(state.operation());
        boolean newBatch = displayed != null && !displayed.loading && !displayed.url.equals(state.url);
        displayed = state;
        if (state.loading) {
            input.setEnabled(false);
            for (View v : new View[]{resolve, start, update, retry, directory, actions, paste, clear}) v.setEnabled(false);
            start.setVisibility(View.GONE);
            actions.setVisibility(View.GONE);
            retry.setVisibility(View.GONE);
            message.setText("正在核对上次任务…");
            progress.setIndeterminate(true);
            return;
        }
        boolean busy = state.busy();
        boolean protectedIdle = state.protectedIdle();
        if (rebuild && qualityDialog != null) qualityDialog.dismiss();
        boolean draftChanged = !renderedDraft.equals(state.draft);
        if (!initialized || !dirty && (draftChanged && !state.draft.isEmpty() || newBatch || draftChanged && busy)) {
            setInput(state.draft.isEmpty() ? state.url : state.draft);
        }
        initialized = true;
        renderedDraft = state.draft;
        bindControls(state.operation(), protectedIdle);
        if (incoming != null) {
            Intent intent = incoming;
            incoming = null;
            receive(intent, state);
            if (displayed != state) return;
        }
        if (rebuild) {
            renderedRevision = state.revision;
            renderJobs(state);
        }
        directory.setEnabled(!busy && !state.blocked);
        File target = new File(state.directory);
        directory.setText(target.getName().isEmpty() ? state.directory : target.getName());
        if (Build.VERSION.SDK_INT >= 26) directory.setTooltipText(state.directory);
        directory.setContentDescription("保存目录 " + state.directory);
        input.setEnabled(!state.blocked);
        update.setEnabled(!busy && !state.blocked);
        paste.setEnabled(!state.blocked);
        resolve.setContentDescription(getString(state.deferResolve()
                ? R.string.core_download_save_draft : R.string.core_download_resolve));
        resolve.setImageResource(state.deferResolve() ? R.drawable.ic_download_paste : R.drawable.ic_submit_link);
        resolve.setImageTintList(state.deferResolve()
                ? android.content.res.ColorStateList.valueOf(getColor(R.color.core_accent)) : null);
        if (Build.VERSION.SDK_INT >= 26) resolve.setTooltipText(resolve.getContentDescription());
        int pending = 0, local = 0;
        boolean unresolved = false, unknownSize = false;
        for (Job job : state.jobs) {
            if (job.pending()) {
                pending++;
                if (job.local) local++;
                else if (job.choice.incompleteSize) unknownSize = true;
            }
            unresolved |= job.retryable();
        }
        start.setVisibility(pending > 0 && !state.deferResolve() ? View.VISIBLE : View.GONE);
        start.setText("下载所选 · " + pending);
        updateInputActions();
        retry.setVisibility((state.writeFailed || unresolved && state.phase != Phase.IDLE)
                && !busy && !state.blocked ? View.VISIBLE : View.GONE);
        retry.setText(state.writeFailed ? "重存记录" : getString(R.string.core_download_retry));
        retry.setOnClickListener(v -> {
            if (state.writeFailed) YtDlpDownloadService.retryJournal(state.operation());
            else command(state.operation(), YtDlpDownloadService.RETRY_RESOLVE, null);
        });
        retry.setEnabled(!busy);
        status.setVisibility(state.message.isEmpty() && !state.blocked && state.warning.isEmpty()
                && !state.writeFailed && !busy && pending == 0 ? View.GONE : View.VISIBLE);
        String detail = state.writeFailed ? "任务记录写入失败，重启后可能丢失更改，请检查存储空间"
                : !state.warning.isEmpty() ? state.warning : state.message;
        if (!busy && !state.writeFailed && state.warning.isEmpty()) {
            if (state.awaitingRegistration()) detail = "正在登记已保存的文件…";
            else if (local > 0) detail = local == pending ? "成品已暂存，点击继续保存" : local + " 个成品待保存，点击继续";
            else if (protectedIdle && state.phase == Phase.COMPLETE) detail += " · 可重试或取消";
            else if (unknownSize && state.phase == Phase.READY) detail += " · 部分大小未知，下载时检查空间";
        }
        message.setText(detail);
        message.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("任务状态")
                .setMessage(message.getText()).setPositiveButton("知道了", null).show());
        progress.setVisibility(busy || state.phase == Phase.PAUSED && state.transfer != null ? View.VISIBLE : View.GONE);
        renderProgress(state.progress, busy || state.phase == Phase.PAUSED ? state.transfer : null);
        boolean resume = protectedIdle && pending > 0;
        actions.setVisibility(busy || protectedIdle ? View.VISIBLE : View.GONE);
        actions.setEnabled(true);
        pause.setVisibility(state.phase == Phase.DOWNLOADING || resume ? View.VISIBLE : View.GONE);
        pause.setImageResource(resume ? R.drawable.ic_play : R.drawable.ic_pause);
        pause.setContentDescription(resume ? local == pending ? "重试保存" : "继续下载" : "暂停下载");
        cancel.setEnabled(state.phase != Phase.STOPPING);
        if (Build.VERSION.SDK_INT >= 26) { pause.setTooltipText(pause.getContentDescription()); cancel.setTooltipText("取消下载"); }
        confirmPage(state);
    }

    private void renderProgress(int percent, com.example.cleanrecovery.download.YtDlpTransferProgress transfer) {
        progress.setIndeterminate(percent < 0);
        if (percent >= 0) progress.setProgress(percent);
        progressText.setText(transfer == null ? ""
                : android.text.format.Formatter.formatShortFileSize(this, transfer.downloaded) + " / "
                + (transfer.total > 0 ? (transfer.estimated ? "约 " : "") + android.text.format.Formatter.formatShortFileSize(this, transfer.total) : "总大小未知")
                + (percent >= 0 ? "  ·  " + percent + "%" : ""));
        progressText.setVisibility(progressText.length() == 0 ? View.GONE : View.VISIBLE);
    }

    private void renderJobs(State state) {
        entries.removeAllViews();
        listTitle.setVisibility(state.jobs.isEmpty() ? View.GONE : View.VISIBLE);
        listTitle.setText(getString(R.string.core_download_list) + " · " + state.jobs.size());
        String operation = state.operation();
        for (Job job : state.jobs) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.core_group_bg);
            card.setPadding(dp(14), dp(8), dp(14), dp(12));
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.bottomMargin = dp(10);
            entries.addView(card, layout);
            CheckBox title = new CheckBox(this);
            title.setSaveEnabled(false);
            title.setMinHeight(dp(48));
            title.setText(job.media == null ? job.url : job.media.title);
            title.setTextColor(getColor(R.color.core_text)); title.setTextSize(15);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            title.setMaxLines(2); title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setButtonTintList(null);
            title.setButtonDrawable(R.drawable.sel_check_circle);
            title.setChecked(job.checked);
            title.setPadding(dp(6), 0, 0, 0);
            card.addView(title);
            boolean selectable = (job.media != null || job.local) && job.path == null;
            if (!selectable) title.setButtonDrawable((android.graphics.drawable.Drawable) null);
            title.setEnabled(selectable && !state.busy() && !state.blocked);
            title.setOnCheckedChangeListener((v, checked) -> YtDlpDownloadService.select(operation, job.id, checked, null));
            if (job.path != null) {
                TextView result = new TextView(this);
                result.setTextColor(getColor(R.color.core_secondary));
                boolean folderOnly = job.inaccessible || job.moved || !job.verifiedReceipt();
                result.setText(job.inaccessible ? "原目录无法访问，请恢复权限"
                        : !job.verifiedReceipt() ? "旧记录没有校验信息，请在原目录核对"
                        : job.moved ? "文件已移动或内容已变更，请在原目录核对" : job.registered ? "已保存 · 100%" : "文件已写入，正在登记…");
                card.addView(result);
                Button open = secondary(folderOnly ? "查看原目录" : "打开文件");
                open.setOnClickListener(v -> {
                    if (folderOnly) FileBrowserActivity.open(this, new File(job.path).getParentFile());
                    else openFile(operation, job, open);
                });
                card.addView(open);
                continue;
            }
            if (job.canReturn()) {
                Button restore = secondary("返回原任务和断点");
                restore.setEnabled(!state.busy() && !state.blocked);
                restore.setOnClickListener(v -> returnToOriginal(operation, job));
                card.addView(restore);
            }
            if (!job.error.isEmpty()) {
                Button details = secondary(job.error); details.setMaxLines(2);
                details.setEllipsize(android.text.TextUtils.TruncateAt.END);
                details.setTextColor(getColor(R.color.accent_red));
                details.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("未能完成")
                        .setMessage(job.error).setPositiveButton("知道了", null).show()); card.addView(details);
                if (job.webRetry()) {
                    Button browse = secondary("用内置浏览器打开");
                    browse.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.core_ic_browser, 0, 0, 0);
                    browse.setCompoundDrawableTintList(browse.getTextColors());
                    browse.setCompoundDrawablePadding(dp(8));
                    browse.setEnabled(!state.busy() && !state.blocked && !state.awaitingRegistration());
                    browse.setOnClickListener(v -> {
                        if (!current(operation)) return;
                        if (!BrowserDownloadBridge.openBrowser(this, operation, job.id, job.url))
                            showError("无法打开此链接，请检查页面地址后重试");
                    });
                    card.addView(browse);
                }
            }
            if (job.local) {
                TextView local = new TextView(this);
                local.setText(job.checked ? "成品已暂存 · 继续保存时会使用当前目录" : "成品已暂存 · 勾选后可继续保存");
                local.setTextColor(getColor(R.color.core_secondary));
                card.addView(local);
                continue;
            }
            if (job.media == null) continue;
            Button selection = secondary((job.choice == null ? "重新选择画质"
                    : (job.choice.audioOnly ? "音频 · " : "") + friendlyLabel(job.choice.label)) + "  ›");
            selection.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            selection.setPadding(dp(14), dp(6), dp(14), dp(6)); selection.setTag(job.id);
            selection.setContentDescription("选择画质：" + job.media.title);
            selection.setEnabled(!state.busy() && !state.blocked);
            selection.setOnClickListener(v -> showQuality(operation, job));
            card.addView(selection);
        }
    }
    private android.app.Dialog qualityDialog;
    private void showQuality(String operation, Job job) {
        if (job.media == null || !current(operation) || displayed.busy()) return;
        android.app.Dialog dialog = new android.app.Dialog(this);
        qualityDialog = dialog; dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(12), dp(16), dp(8)); card.setBackgroundResource(R.drawable.core_group_bg);
        TextView heading = new TextView(this); heading.setText("选择画质"); heading.setTextSize(16);
        heading.setTypeface(null, android.graphics.Typeface.BOLD); heading.setTextColor(getColor(R.color.core_text));
        heading.setPadding(dp(8), dp(8), dp(8), dp(16)); card.addView(heading);
        RadioGroup group = new RadioGroup(this);
        int selected = -1;
        for (List<YtDlpMedia.Choice> choices : Arrays.asList(job.media.videos, job.media.audios)) for (YtDlpMedia.Choice choice : choices) {
            RadioButton option = radio((choice.audioOnly ? "音频 · " : "") + friendlyLabel(choice.label), choice);
            group.addView(option);
            if (job.choice != null && job.choice.selector.equals(choice.selector)) selected = option.getId();
        }
        group.check(selected);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(false); scroll.addView(group);
        card.addView(scroll, new LinearLayout.LayoutParams(-1,
                Math.min(dp(58) * group.getChildCount(), (int) (getResources().getDisplayMetrics().heightPixels * .55f))));
        Button close = secondary("取消"); close.setGravity(Gravity.CENTER); close.setOnClickListener(v -> dialog.dismiss()); card.addView(close);
        dialog.setContentView(card); dialog.setOnDismissListener(d -> { if (qualityDialog == dialog) qualityDialog = null; });
        for (int i = 0; i < group.getChildCount(); i++) group.getChildAt(i).setOnClickListener(option -> {
            if (current(operation)) {
                dialog.dismiss();
                YtDlpMedia.Choice choice = (YtDlpMedia.Choice) option.getTag();
                if (job.hasCheckpoint() && (job.choice != choice || job.needsFreshSelection())) {
                    new AlertDialog.Builder(this).setTitle(job.needsFreshSelection() ? "重新下载此项？" : "换用新格式？")
                            .setMessage(job.needsFreshSelection() ? "无法确认原音视频轨道，重新下载会清除该条目的旧断点。"
                                    : "新格式需要重新下载，当前条目的旧断点会被清除。")
                            .setNegativeButton("保留断点", null)
                            .setPositiveButton(job.needsFreshSelection() ? "重新下载" : "更换格式",
                                    (d, w) -> YtDlpDownloadService.select(operation, job.id, true, choice)).show();
                } else YtDlpDownloadService.select(operation, job.id, true, choice);
            }
        });
        dialog.show();
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            android.view.WindowManager.LayoutParams params = window.getAttributes();
            params.gravity = android.view.Gravity.BOTTOM; params.y = dp(12); params.dimAmount = .2f;
            window.setAttributes(params); window.setLayout(getResources().getDisplayMetrics().widthPixels - dp(16), -2);
        }
    }
    private RadioButton radio(String label, YtDlpMedia.Choice choice) {
        RadioButton button = new RadioButton(this); button.setId(View.generateViewId()); button.setText(label); button.setTag(choice);
        button.setTextColor(getColor(R.color.core_text)); button.setTextSize(14); button.setMinHeight(dp(48));
        button.setPadding(dp(8), dp(6), dp(8), dp(6)); button.setBackgroundResource(R.drawable.bg_download_choice);
        button.setButtonTintList(new android.content.res.ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{getColor(R.color.core_text), getColor(R.color.core_secondary)}));
        RadioGroup.LayoutParams params = new RadioGroup.LayoutParams(-1, -2); params.bottomMargin = dp(6); button.setLayoutParams(params);
        return button;
    }
    private boolean matchesBatch() {
        return displayed != null && displayed.url.equals(input.getText().toString().trim());
    }
    private void updateInputActions() {
        if (displayed == null) return;
        boolean empty = input.getText().toString().trim().isEmpty();
        boolean enabled = !displayed.blocked && !empty;
        boolean showEmpty = displayed.jobs.isEmpty() && !displayed.busy() && !displayed.blocked
                && !displayed.writeFailed && displayed.message.isEmpty() && displayed.warning.isEmpty();
        findViewById(R.id.core_download_empty).setVisibility(showEmpty ? View.VISIBLE : View.GONE);
        emptyTitle.setText(empty ? R.string.core_download_empty : R.string.core_download_ready);
        boolean same = matchesBatch();
        boolean alternateDraft = !displayed.draft.isEmpty() && !displayed.url.equals(displayed.draft);
        boolean switchable = !displayed.blocked && !displayed.jobs.isEmpty() && !displayed.url.isEmpty()
                && (!same || alternateDraft);
        swap.setVisibility(switchable ? View.VISIBLE : View.GONE);
        swap.setContentDescription(getString(same ? R.string.core_download_to_draft : R.string.core_download_to_batch));
        if (Build.VERSION.SDK_INT >= 26) swap.setTooltipText(swap.getContentDescription());
        resolve.setVisibility(empty || same && alternateDraft ? View.GONE : View.VISIBLE);
        resolve.setEnabled(enabled); resolve.setAlpha(enabled ? 1f : .45f); clear.setEnabled(enabled);
        paste.setVisibility(empty ? View.VISIBLE : View.GONE); clear.setVisibility(empty ? View.GONE : View.VISIBLE);
        start.setEnabled(same && !displayed.deferResolve());
        start.setAlpha(same ? 1f : .45f);
        String text = notices;
        if (displayed.draftWriteFailed) text = getString(R.string.download_draft_failed);
        else if (switchable) text += (text.isEmpty() ? "" : "\n") + swap.getContentDescription();
        else if (!same && !displayed.jobs.isEmpty()) text += (text.isEmpty() ? "" : "\n")
                + (displayed.deferResolve() ? getString(R.string.download_draft_waiting) : "输入已改变，请先解析新链接");
        else if (!displayed.draft.isEmpty()) text += (text.isEmpty() ? "" : "\n") + getString(R.string.download_draft_ready);
        draftNotice.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        draftNotice.setClickable(switchable);
        draftNotice.setFocusable(false);
        draftNotice.setMinHeight(switchable ? dp(48) : 0);
        draftNotice.setGravity(Gravity.CENTER_VERTICAL);
        draftNotice.setText(text);
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private Button secondary(String text) {
        Button button = new Button(this); button.setText(text); button.setTextSize(14); button.setAllCaps(false);
        button.setTextColor(new android.content.res.ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{getColor(R.color.core_secondary), getColor(R.color.core_accent)}));
        button.setBackgroundResource(R.drawable.core_download_action);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setPadding(dp(6), dp(5), dp(6), dp(5));
        button.setMinHeight(dp(48)); button.setStateListAnimator(null);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2); params.topMargin = dp(6); button.setLayoutParams(params);
        return button;
    }
    private String friendlyLabel(String label) {
        return label.replace(" · null", "").replace(" · none", "").replaceAll("avc1[^ ·]*|h264", "H.264").replaceAll("av01[^ ·]*", "AV1")
                .replaceAll("vp09[^ ·]*|vp9", "VP9").replaceAll("hev1[^ ·]*|hvc1[^ ·]*|hevc|bytevc1", "H.265");
    }
    private void openFile(String operation, Job job, Button trigger) {
        trigger.setEnabled(false);
        new Thread(() -> {
            Intent view = new Intent(Intent.ACTION_VIEW);
            try {
                File file = job.readableOutput();
                Uri uri;
                try {
                    uri = androidx.core.content.FileProvider.getUriForFile(
                            getApplicationContext(), getPackageName() + ".fileprovider", file);
                } catch (IllegalArgumentException unsupported) {
                    runOnUiThread(() -> {
                        trigger.setEnabled(true);
                        if (isFinishing() || isDestroyed() || !current(operation)) return;
                        new AlertDialog.Builder(this).setTitle("此存储位置不支持直接打开")
                                .setMessage("文件已核验，可前往原目录查看。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("查看原目录", (d, w) -> FileBrowserActivity.open(this, file.getParentFile()))
                                .show();
                    });
                    return;
                }
                String name = file.getName();
                String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (job.choice != null && job.choice.audioOnly && (mime == null || !mime.startsWith("audio/")))
                    mime = "audio/*";
                if (mime == null || !(mime.startsWith("video/") || mime.startsWith("audio/"))) mime = "video/*";
                view.setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (java.io.IOException | RuntimeException blocked) {
                runOnUiThread(() -> {
                    trigger.setEnabled(true);
                    boolean changed = blocked instanceof YtDlpDownloadService.ChangedOutput;
                    if (changed) YtDlpDownloadService.reportChangedOutput(operation, job);
                    if (isFinishing() || isDestroyed() || !current(operation)) return;
                    showError("成品内容已变更或无法核验，未打开文件，请检查原目录");
                    if (!changed) YtDlpDownloadService.refreshFiles();
                });
                return;
            }
            runOnUiThread(() -> {
                trigger.setEnabled(true);
                if (isFinishing() || isDestroyed() || !current(operation)) return;
                try { startActivity(view); }
                catch (RuntimeException unavailable) { showError("无法打开文件，请检查是否已安装相应播放器"); }
            });
        }, "download-open").start();
    }
    private void showError(String text) { status.setVisibility(View.VISIBLE); message.setText(text); progress.setVisibility(View.GONE); }
    @Override protected void onStart() {
        super.onStart();
        YtDlpDownloadService.listen(listener);
        render();
        YtDlpDownloadService.refreshFiles();
    }
    @Override protected void onDestroy() {
        if (qualityDialog != null) qualityDialog.dismiss();
        if (pageDialog != null) pageDialog.dismiss();
        if (cancelDialog != null) cancelDialog.dismiss();
        super.onDestroy();
    }
    @Override protected void onStop() {
        input.removeCallbacks(saveDraft);
        if (initialized && dirty) saveDraft.run();
        YtDlpDownloadService.unlisten(listener);
        super.onStop();
    }
}
