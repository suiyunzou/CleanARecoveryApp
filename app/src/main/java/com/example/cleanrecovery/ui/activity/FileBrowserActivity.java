package com.example.cleanrecovery.ui.activity;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recovery.RecoveryOutputPaths;
import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.recycle.RecycleBin;
import com.example.cleanrecovery.recycle.FileOperation;
import com.example.cleanrecovery.util.PathManager;
import com.example.cleanrecovery.ui.adapter.FileBrowserAdapter;
import com.example.cleanrecovery.ui.widget.FileBrowserMime;
import com.example.cleanrecovery.ui.widget.SystemUiHelper;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import com.example.cleanrecovery.ui.widget.GlassToast;

import androidx.appcompat.widget.SearchView;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class FileBrowserActivity extends Activity {
    public static final String EXTRA_INITIAL_PATH = "com.example.cleanrecovery.extra.INITIAL_PATH";
    private static final long DOWNLOAD_HINT_VISIBLE_MS = 5_000L;
    private static final long RECENT_DOWNLOAD_WINDOW_MS = 5L * 60L * 1000L;
    private static final int RECENT_DOWNLOAD_MAX_DEPTH = 4;
    private static final int RECENT_DOWNLOAD_MAX_FILES_SCANNED = 2000;
    private static final int RECENT_DOWNLOAD_MAX_RESULTS = 20;

    private enum SortMode {
        NAME,
        SIZE,
        DATE
    }

    private final ArrayList<FileEntry> entries = new ArrayList<>();
    private final ArrayList<FileEntry> allEntries = new ArrayList<>();
    private FileBrowserAdapter adapter;
    private File currentDir;
    private SortMode sortMode = SortMode.NAME;
    private boolean showHiddenFiles;
    private String filterQuery = "";
    private File suggestedDownloadDir;
    private boolean staticDownloadHintDismissed;
    private String pendingLocatePath;

    private RecyclerView listView;
    private View emptyPanel;
    private TextView emptyLabel;
    private View downloadHintPanel;
    private View downloadHintCopy;
    private TextView downloadHintTitle;
    private TextView downloadHintMessage;
    private TextView downloadHintAction;
    private View downloadHintClose;
    private View moreButton;
    private View toolbar;
    private View multiSelectBar;
    private TextView selectedCountLabel;
    private TextView titleLabel;
    private LinearLayout breadcrumbContainer;
    private HorizontalScrollView breadcrumbScroll;
    private SearchView searchInput;
    // 文件管理 V2：底部操作栏（多选模式）
    private View bottomActionBar;
    private final Handler undoSnackbarHandler = new Handler(Looper.getMainLooper());
    private final Handler downloadHintHandler = new Handler(Looper.getMainLooper());
    private final Handler locateHighlightHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideDownloadHintRunnable = new Runnable() {
        @Override
        public void run() {
            // 展示 5 秒后整条收起，不再残留塌缩芯片；入口保留在右上角菜单「查看最近下载」
            dismissDownloadHint();
        }
    };
    private View undoSnackbarView;
    private final ExecutorService fileOperations = Executors.newSingleThreadExecutor();
    private boolean fileOperationInProgress;
    private volatile boolean stopRequested;
    private volatile int directoryVersion;
    private AlertDialog operationDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SystemUiHelper.apply(this);
        setContentView(R.layout.activity_file_browser);
        AppStartup.bindNavigation(this);

        toolbar = findViewById(R.id.file_browser_toolbar);
        multiSelectBar = findViewById(R.id.file_browser_multiselect_bar);
        selectedCountLabel = findViewById(R.id.file_browser_selected_count);
        titleLabel = findViewById(R.id.file_browser_title);
        emptyPanel = findViewById(R.id.file_browser_empty_panel);
        emptyLabel = findViewById(R.id.file_browser_empty);
        downloadHintPanel = findViewById(R.id.file_browser_download_hint);
        downloadHintCopy = findViewById(R.id.file_browser_download_hint_copy);
        downloadHintTitle = findViewById(R.id.file_browser_download_hint_title);
        downloadHintMessage = findViewById(R.id.file_browser_download_hint_message);
        downloadHintAction = findViewById(R.id.file_browser_download_hint_action);
        downloadHintClose = findViewById(R.id.file_browser_download_hint_close);
        breadcrumbContainer = findViewById(R.id.file_browser_breadcrumb);
        breadcrumbScroll = findViewById(R.id.file_browser_breadcrumb_scroll);
        searchInput = findViewById(R.id.file_browser_search);
        listView = findViewById(R.id.file_browser_list);
        // 文件管理 V2：底部操作栏
        bottomActionBar = findViewById(R.id.file_browser_bottom_action_bar);
        findViewById(R.id.file_browser_batch_move).setOnClickListener(v -> confirmBatchMove());
        findViewById(R.id.file_browser_batch_copy).setOnClickListener(v -> confirmBatchCopy());
        findViewById(R.id.file_browser_batch_share).setOnClickListener(v -> shareSelected());
        findViewById(R.id.file_browser_batch_delete_bottom).setOnClickListener(v -> confirmBatchDelete());

        adapter = new FileBrowserAdapter(entries, new FileBrowserAdapter.Listener() {
            @Override
            public void onEntryClicked(FileEntry entry) {
                handleEntryClick(entry);
            }

            @Override
            public void onEntryLongClicked(FileEntry entry) {
                if (adapter.isMultiSelectMode()) {
                    return;
                }
                showEntryActions(entry);
            }

            @Override
            public void onEntryInfoClicked(FileEntry entry) {
                showEntryDetails(entry);
            }

            @Override
            public void onSelectionChanged(FileEntry entry, boolean selected) {
                Set<String> paths = adapter.getSelectedPaths();
                if (selected) {
                    paths.add(entry.file.getAbsolutePath());
                } else {
                    paths.remove(entry.file.getAbsolutePath());
                }
                adapter.setSelectedPaths(paths);
                updateMultiSelectUi();
            }
        });
        listView.setLayoutManager(new LinearLayoutManager(this));
        listView.setAdapter(adapter);

        downloadHintAction.setOnClickListener(v -> showRecentDownloads());
        downloadHintClose.setOnClickListener(v -> dismissDownloadHint());

        moreButton = findViewById(R.id.file_browser_more);
        moreButton.setOnClickListener(this::showToolbarMenu);
        findViewById(R.id.file_browser_batch_delete).setOnClickListener(v -> confirmBatchDelete());
        findViewById(R.id.file_browser_cancel_select).setOnClickListener(v -> exitMultiSelectMode());

        configureSearchView();

        File initial = resolveInitialDirectory(getIntent().getStringExtra(EXTRA_INITIAL_PATH));
        openDirectory(initial);
    }

    @Override
    protected void onDestroy() {
        downloadHintHandler.removeCallbacks(hideDownloadHintRunnable);
        locateHighlightHandler.removeCallbacksAndMessages(null);
        removeUndoSnackbar();
        directoryVersion++;
        stopRequested = true;
        if (operationDialog != null) operationDialog.dismiss();
        fileOperations.shutdown();
        super.onDestroy();
    }

    private void configureSearchView() {
        searchInput.setIconifiedByDefault(false);
        searchInput.setSubmitButtonEnabled(false);
        searchInput.setQueryHint(getString(R.string.file_browser_search_hint));
        searchInput.setMaxWidth(Integer.MAX_VALUE);

        EditText searchText =
                searchInput.findViewById(androidx.appcompat.R.id.search_src_text);
        if (searchText != null) {
            searchText.setTextColor(getColorCompat(R.color.text_primary));
            searchText.setHintTextColor(getColorCompat(R.color.text_muted));
            searchText.setSingleLine(true);
        }

        searchInput.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override
            public boolean onQueryTextSubmit(String query) {
                searchInput.clearFocus();
                return true;
            }

            @Override
            public boolean onQueryTextChange(String newText) {
                filterQuery = newText == null ? "" : newText.trim().toLowerCase(Locale.US);
                applyFilterAndSort();
                return true;
            }
        });
    }

    private boolean isSearchOpen() {
        return searchInput != null && searchInput.getVisibility() == View.VISIBLE;
    }

    private void openSearch() {
        if (searchInput == null) {
            return;
        }
        searchInput.setVisibility(View.VISIBLE);
        searchInput.post(new Runnable() {
            @Override
            public void run() {
                searchInput.requestFocus();
                EditText searchText =
                        searchInput.findViewById(androidx.appcompat.R.id.search_src_text);
                View focusTarget = searchInput;
                if (searchText != null) {
                    searchText.requestFocus();
                    searchText.setSelection(searchText.length());
                    focusTarget = searchText;
                }
                InputMethodManager imm =
                        (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(focusTarget, InputMethodManager.SHOW_IMPLICIT);
                }
            }
        });
    }

    private void closeSearch() {
        closeSearch(true);
    }

    private void closeSearch(boolean refresh) {
        if (searchInput == null || (!isSearchOpen() && filterQuery.isEmpty())) {
            return;
        }
        boolean hadQuery = !filterQuery.isEmpty();
        filterQuery = "";
        searchInput.setQuery("", false);
        searchInput.clearFocus();
        searchInput.setVisibility(View.GONE);
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
        }
        if (refresh && hadQuery) {
            applyFilterAndSort();
        }
    }

    @Override
    public void onBackPressed() {
        if (isSearchOpen()) {
            closeSearch();
            return;
        }
        if (adapter.isMultiSelectMode()) {
            exitMultiSelectMode();
            return;
        }
        if (currentDir != null && canNavigateUp(currentDir)) {
            navigateUp();
            return;
        }
        super.onBackPressed();
        overridePendingTransition(0, 0);
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }

    public static void open(Activity activity, File directory) {
        Intent intent = new Intent(activity, FileBrowserActivity.class);
        if (directory != null) {
            intent.putExtra(EXTRA_INITIAL_PATH, directory.getAbsolutePath());
        }
        activity.startActivity(intent);
    }

    private File resolveInitialDirectory(String requestedPath) {
        if (requestedPath != null && !requestedPath.isEmpty()) {
            File requested = new File(requestedPath);
            if (requested.isDirectory() && isAccessible(requested)) {
                return requested;
            }
            File parent = requested.getParentFile();
            if (parent != null && parent.isDirectory() && isAccessible(parent)) {
                return parent;
            }
        }
        File recovery = RecoveryOutputPaths.primaryDataRecoveryDir();
        if (!recovery.exists()) {
            recovery.mkdirs();
        }
        if (isAccessible(recovery)) {
            return recovery;
        }
        File external = Environment.getExternalStorageDirectory();
        return isAccessible(external) ? external : recovery;
    }

    private void openDirectory(File directory) {
        if (directory == null || !directory.isDirectory() || !isAccessible(directory)) {
            GlassToast.makeText(this, R.string.file_browser_unreadable, GlassToast.LENGTH_SHORT).show();
            return;
        }
        exitMultiSelectMode();
        closeSearch(false);
        currentDir = directory;
        updateBreadcrumbs();
        reloadEntries();
    }

    private void reloadEntries() {
        int version = ++directoryVersion;
        final File folder = currentDir;
        final boolean hidden = showHiddenFiles;
        allEntries.clear();
        entries.clear();
        adapter.notifyDataSetChanged();
        if (folder == null) {
            updateEmptyState();
            return;
        }
        fileOperations.execute(() -> {
            if (version != directoryVersion) return;
            List<FileEntry> rows = new ArrayList<>();
            File[] children;
            try {
                children = folder.listFiles();
            } catch (SecurityException denied) {
                children = null;
            }
            boolean unreadable = children == null;
            if (children != null) {
                for (File file : children) {
                    if (version != directoryVersion) return;
                    if (!hidden && file.getName().startsWith(".")) continue;
                    if (isAccessible(file)) rows.add(FileEntry.from(file));
                }
            }
            File suggestion = findSuggestedDownloadDir();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || version != directoryVersion) return;
                allEntries.addAll(rows);
                suggestedDownloadDir = suggestion;
                applyFilterAndSort();
                if (unreadable) emptyLabel.setText(R.string.file_browser_unreadable);
            });
        });
    }

    private void applyFilterAndSort() {
        entries.clear();
        for (FileEntry entry : allEntries) {
            if (matchesFilter(entry)) {
                entries.add(entry);
            }
        }
        sortEntries(entries);
        adapter.notifyDataSetChanged();
        updateEmptyState();
        updateDownloadHintPanel();
        locatePendingFileIfNeeded();
    }

    private boolean matchesFilter(FileEntry entry) {
        if (filterQuery.isEmpty()) {
            return true;
        }
        return entry.name.toLowerCase(Locale.US).contains(filterQuery);
    }

    private void updateDownloadHintPanel() {
        if (downloadHintPanel == null) {
            return;
        }
        boolean wasVisible = downloadHintPanel.getVisibility() == View.VISIBLE;
        boolean show = !staticDownloadHintDismissed
                && suggestedDownloadDir != null
                && currentDir != null
                && !isSamePath(currentDir, suggestedDownloadDir);
        downloadHintPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            downloadHintHandler.removeCallbacks(hideDownloadHintRunnable);
            return;
        }
        renderDownloadHintPanel();
        if (!wasVisible) {
            downloadHintHandler.removeCallbacks(hideDownloadHintRunnable);
            downloadHintHandler.postDelayed(hideDownloadHintRunnable, DOWNLOAD_HINT_VISIBLE_MS);
        }
    }

    private void renderDownloadHintPanel() {
        if (downloadHintCopy != null) {
            downloadHintCopy.setVisibility(View.VISIBLE);
        }
        downloadHintClose.setVisibility(View.VISIBLE);
        downloadHintTitle.setText(R.string.file_browser_download_hint_title);
        downloadHintMessage.setText(R.string.core_recovery_recent);
        downloadHintAction.setText(R.string.file_browser_recent_downloads_action);
    }

    private void showRecentDownloads() {
        GlassToast.makeText(this, R.string.file_browser_recent_downloads_scanning, GlassToast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<RecentDownloadCandidate> results = findRecentDownloadCandidates();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing() && !isDestroyed()) showRecentDownloadsDialog(results);
                    }
                });
            }
        }).start();
    }

    private void showRecentDownloadsDialog(final List<RecentDownloadCandidate> results) {
        if (results.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.core_recovery_recent)
                    .setMessage(R.string.file_browser_recent_downloads_empty)
                    .setNegativeButton(android.R.string.ok, null)
                    .show();
            return;
        }

        RecyclerView recyclerView = new RecyclerView(this);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        recyclerView.setClipToPadding(false);
        recyclerView.setPadding(dp(8), dp(8), dp(8), 0);

        final AlertDialog[] dialogRef = new AlertDialog[1];
        recyclerView.setAdapter(new RecentDownloadsAdapter(results, new RecentDownloadsAdapter.Listener() {
            @Override
            public void onRecentDownloadClicked(RecentDownloadCandidate candidate) {
                if (dialogRef[0] != null) {
                    dialogRef[0].dismiss();
                }
                openDirectoryAndLocate(candidate.file);
            }
        }));

        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle(R.string.core_recovery_recent)
                .setView(recyclerView)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialogRef[0].show();
    }

    private List<RecentDownloadCandidate> findRecentDownloadCandidates() {
        long cutoff = System.currentTimeMillis() - RECENT_DOWNLOAD_WINDOW_MS;
        ArrayList<RecentDownloadCandidate> results = new ArrayList<>();
        HashSet<String> visitedDirs = new HashSet<>();
        HashSet<String> emittedFiles = new HashSet<>();
        int[] scannedFiles = {0};

        collectMediaStoreDownloadCandidates(cutoff, emittedFiles, results);
        collectDownloadManagerCandidates(cutoff, emittedFiles, results);
        for (File root : recentDownloadSearchRoots()) {
            if (scannedFiles[0] >= RECENT_DOWNLOAD_MAX_FILES_SCANNED) {
                break;
            }
            scanRecentDownloadFiles(root, 0, cutoff, visitedDirs, emittedFiles, results, scannedFiles);
        }

        Collections.sort(results, new Comparator<RecentDownloadCandidate>() {
            @Override
            public int compare(RecentDownloadCandidate left, RecentDownloadCandidate right) {
                return Long.compare(right.lastModified, left.lastModified);
            }
        });
        if (results.size() > RECENT_DOWNLOAD_MAX_RESULTS) {
            return new ArrayList<>(results.subList(0, RECENT_DOWNLOAD_MAX_RESULTS));
        }
        return results;
    }

    private void collectMediaStoreDownloadCandidates(
            long cutoff,
            Set<String> emittedFiles,
            List<RecentDownloadCandidate> results
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        String[] projection = new String[]{
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE
        };
        String selection = MediaStore.MediaColumns.DATE_MODIFIED + " >= ?";
        String[] selectionArgs = new String[]{String.valueOf(cutoff / 1000L)};
        String sortOrder = MediaStore.MediaColumns.DATE_MODIFIED + " DESC";
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL),
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
            );
            if (cursor == null) {
                return;
            }
            int pathColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATA);
            int modifiedColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
            int mimeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
            while (cursor.moveToNext()) {
                if (results.size() >= RECENT_DOWNLOAD_MAX_RESULTS) {
                    return;
                }
                String path = pathColumn >= 0 ? cursor.getString(pathColumn) : null;
                long modified = modifiedColumn >= 0 ? cursor.getLong(modifiedColumn) * 1000L : 0L;
                String mime = mimeColumn >= 0 ? cursor.getString(mimeColumn) : null;
                if (path != null && !isMediaMime(mime)) {
                    addRecentCandidate(new File(path), cutoff, emittedFiles, results, modified);
                }
            }
        } catch (RuntimeException ignored) {
            // Some vendor MediaStore implementations hide DATA. The filesystem pass remains the fallback.
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    private void collectDownloadManagerCandidates(
            long cutoff,
            Set<String> emittedFiles,
            List<RecentDownloadCandidate> results
    ) {
        DownloadManager manager = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null) {
            return;
        }
        DownloadManager.Query query = new DownloadManager.Query();
        query.setFilterByStatus(DownloadManager.STATUS_SUCCESSFUL);
        Cursor cursor = null;
        try {
            cursor = manager.query(query);
            if (cursor == null) {
                return;
            }
            int uriColumn = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
            int modifiedColumn = cursor.getColumnIndex(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP);
            while (cursor.moveToNext()) {
                if (results.size() >= RECENT_DOWNLOAD_MAX_RESULTS) {
                    return;
                }
                long modified = modifiedColumn >= 0 ? cursor.getLong(modifiedColumn) : 0L;
                if (modified < cutoff) {
                    continue;
                }
                String localUri = uriColumn >= 0 ? cursor.getString(uriColumn) : null;
                File file = fileFromDownloadManagerUri(localUri);
                if (file != null) {
                    addRecentCandidate(file, cutoff, emittedFiles, results, modified);
                }
            }
        } catch (RuntimeException ignored) {
            // DownloadManager visibility is intentionally narrow on modern Android.
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    private List<File> recentDownloadSearchRoots() {
        ArrayList<File> roots = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        File external = Environment.getExternalStorageDirectory();
        addUniqueDirectory(roots, seen, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
        if (external != null) {
            addUniqueDirectory(roots, seen, new File(external, "Download"));
            addUniqueDirectory(roots, seen, new File(external, "Downloads"));
            addUniqueDirectory(roots, seen, new File(external, "Documents"));
            addUniqueDirectory(roots, seen, new File(new File(external, "DataRecovery"), "Downloads"));
        }
        return roots;
    }

    private void scanRecentDownloadFiles(
            File directory,
            int depth,
            long cutoff,
            Set<String> visitedDirs,
            Set<String> emittedFiles,
            List<RecentDownloadCandidate> results,
            int[] scannedFiles
    ) {
        if (directory == null
                || depth > RECENT_DOWNLOAD_MAX_DEPTH
                || scannedFiles[0] >= RECENT_DOWNLOAD_MAX_FILES_SCANNED
                || !directory.isDirectory()
                || !isAccessible(directory)) {
            return;
        }
        String directoryPath = canonicalPath(directory);
        if (!visitedDirs.add(directoryPath)) {
            return;
        }

        File[] children;
        try {
            children = directory.listFiles();
        } catch (SecurityException ignored) {
            return;
        }
        if (children == null) {
            return;
        }

        for (File child : children) {
            if (scannedFiles[0] >= RECENT_DOWNLOAD_MAX_FILES_SCANNED) {
                return;
            }
            if (child.isDirectory()) {
                scanRecentDownloadFiles(child, depth + 1, cutoff, visitedDirs, emittedFiles, results, scannedFiles);
            } else if (child.isFile()) {
                scannedFiles[0]++;
                addRecentCandidate(child, cutoff, emittedFiles, results, child.lastModified());
            }
        }
    }

    private void addRecentCandidate(
            File file,
            long cutoff,
            Set<String> emittedFiles,
            List<RecentDownloadCandidate> results,
            long modified
    ) {
        if (!shouldIncludeRecentDownload(file, cutoff)) {
            return;
        }
        String path = canonicalPath(file);
        if (emittedFiles.add(path)) {
            results.add(new RecentDownloadCandidate(file, modified > 0L ? modified : file.lastModified()));
        }
    }

    private static File fileFromDownloadManagerUri(String localUri) {
        if (localUri == null || localUri.isEmpty()) {
            return null;
        }
        Uri uri = Uri.parse(localUri);
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String path = uri.getPath();
            return path == null ? null : new File(path);
        }
        return null;
    }

    private boolean shouldIncludeRecentDownload(File file, long cutoff) {
        if (file == null || !file.isFile() || !isAccessible(file) || file.lastModified() < cutoff) {
            return false;
        }
        FileBrowserMime.Kind kind = FileBrowserMime.kindFor(file, file.getName(), false);
        return kind != FileBrowserMime.Kind.IMAGE
                && kind != FileBrowserMime.Kind.VIDEO
                && kind != FileBrowserMime.Kind.AUDIO;
    }

    private static boolean isMediaMime(String mime) {
        if (mime == null) {
            return false;
        }
        String lower = mime.toLowerCase(Locale.US);
        return lower.startsWith("image/") || lower.startsWith("video/") || lower.startsWith("audio/");
    }

    private static void addUniqueDirectory(List<File> roots, Set<String> seen, File directory) {
        if (directory == null || !directory.isDirectory() || !isAccessible(directory)) {
            return;
        }
        String path = canonicalPath(directory);
        if (seen.add(path)) {
            roots.add(directory);
        }
    }

    private void openSuggestedDownloadLocation() {
        if (suggestedDownloadDir != null && suggestedDownloadDir.isDirectory() && isAccessible(suggestedDownloadDir)) {
            staticDownloadHintDismissed = true;
            openDirectory(suggestedDownloadDir);
            return;
        }
        GlassToast.makeText(this, R.string.file_browser_download_hint_missing, GlassToast.LENGTH_SHORT).show();
    }

    private void dismissDownloadHint() {
        staticDownloadHintDismissed = true;
        downloadHintHandler.removeCallbacks(hideDownloadHintRunnable);
        updateDownloadHintPanel();
    }

    private File findSuggestedDownloadDir() {
        File external = Environment.getExternalStorageDirectory();
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (downloads != null && downloads.isDirectory() && isAccessible(downloads)) {
            return downloads;
        }
        if (external == null) {
            return null;
        }
        File legacyDownloads = new File(external, "Downloads");
        return legacyDownloads.isDirectory() && isAccessible(legacyDownloads) ? legacyDownloads : null;
    }

    private void openDirectoryAndLocate(File file) {
        File parent = file == null ? null : file.getParentFile();
        if (parent == null || !parent.isDirectory() || !isAccessible(parent)) {
            GlassToast.makeText(this, R.string.file_browser_download_hint_missing, GlassToast.LENGTH_SHORT).show();
            return;
        }
        pendingLocatePath = canonicalPath(file);
        openDirectory(parent);
    }

    private String displayDownloadPath(File directory) {
        File external = Environment.getExternalStorageDirectory();
        if (external != null && isPathAtOrUnder(directory, external)) {
            String base = external.getAbsolutePath();
            String path = directory.getAbsolutePath();
            if (path.equals(base)) {
                return getString(R.string.file_browser_internal_storage);
            }
            if (path.startsWith(base + File.separator)) {
                return getString(R.string.file_browser_internal_storage)
                        + File.separator
                        + path.substring(base.length() + 1);
            }
        }
        return directory.getAbsolutePath();
    }

    private void locatePendingFileIfNeeded() {
        if (pendingLocatePath == null || listView == null || adapter == null) {
            return;
        }
        final String targetPath = pendingLocatePath;
        int targetPosition = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (targetPath.equals(canonicalPath(entries.get(i).file))) {
                targetPosition = i;
                break;
            }
        }
        if (targetPosition < 0) {
            pendingLocatePath = null;
            return;
        }
        final int position = targetPosition;
        final int version = directoryVersion;
        final FileEntry selected = entries.get(position);
        listView.post(new Runnable() {
            @Override
            public void run() {
                if (version != directoryVersion || isFinishing() || isDestroyed()
                        || position >= entries.size() || entries.get(position) != selected) return;
                listView.scrollToPosition(position);
                adapter.setHighlightedPath(entries.get(position).file.getAbsolutePath());
                locateHighlightHandler.removeCallbacksAndMessages(null);
                locateHighlightHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        adapter.setHighlightedPath(null);
                    }
                }, 2500L);
            }
        });
        pendingLocatePath = null;
    }

    private void sortEntries(List<FileEntry> target) {
        Collections.sort(target, new Comparator<FileEntry>() {
            @Override
            public int compare(FileEntry left, FileEntry right) {
                if (left.directory != right.directory) {
                    return left.directory ? -1 : 1;
                }
                switch (sortMode) {
                    case SIZE:
                        int sizeCompare = Long.compare(right.size, left.size);
                        return sizeCompare != 0 ? sizeCompare : left.name.compareToIgnoreCase(right.name);
                    case DATE:
                        int dateCompare = Long.compare(right.lastModified, left.lastModified);
                        return dateCompare != 0 ? dateCompare : left.name.compareToIgnoreCase(right.name);
                    case NAME:
                    default:
                        return left.name.compareToIgnoreCase(right.name);
                }
            }
        });
    }

    private void updateEmptyState() {
        boolean folderEmpty = allEntries.isEmpty();
        boolean noMatches = !folderEmpty && entries.isEmpty();
        boolean showEmpty = folderEmpty || noMatches;
        listView.setVisibility(showEmpty ? View.GONE : View.VISIBLE);
        emptyPanel.setVisibility(showEmpty ? View.VISIBLE : View.GONE);
        if (folderEmpty) {
            emptyLabel.setText(R.string.file_browser_empty);
        } else if (noMatches) {
            emptyLabel.setText(R.string.file_browser_no_matches);
        }
    }

    private void updateBreadcrumbs() {
        breadcrumbContainer.removeAllViews();
        if (currentDir == null) {
            return;
        }
        List<BreadcrumbSegment> segments = buildBreadcrumbSegments(currentDir);
        for (int i = 0; i < segments.size(); i++) {
            BreadcrumbSegment segment = segments.get(i);
            boolean current = i == segments.size() - 1;
            TextView label = new TextView(this);
            label.setText(segment.label);
            label.setTextColor(getColorCompat(current ? R.color.brand_primary_dark : R.color.text_muted));
            label.setTextSize(getResources().getDimension(R.dimen.text_caption) / getResources().getDisplayMetrics().scaledDensity);
            label.setGravity(Gravity.CENTER_VERTICAL);
            label.setMinHeight(dp(32));
            label.setPadding(dp(2), 0, dp(2), 0);
            label.setTypeface(label.getTypeface(), current ? Typeface.BOLD : Typeface.NORMAL);
            label.setClickable(!current);
            label.setFocusable(!current);
            if (!current) {
                final File target = segment.directory;
                label.setOnClickListener(v -> openDirectory(target));
            }
            breadcrumbContainer.addView(label);

            if (!current) {
                TextView separator = new TextView(this);
                separator.setText(" \u203A ");
                separator.setTextColor(getColorCompat(R.color.text_muted));
                separator.setTextSize(getResources().getDimension(R.dimen.text_caption) / getResources().getDisplayMetrics().scaledDensity);
                separator.setGravity(Gravity.CENTER_VERTICAL);
                separator.setMinHeight(dp(32));
                breadcrumbContainer.addView(separator);
            }
        }
        breadcrumbScroll.post(new Runnable() {
            @Override
            public void run() {
                breadcrumbScroll.fullScroll(View.FOCUS_RIGHT);
            }
        });
    }

    private List<BreadcrumbSegment> buildBreadcrumbSegments(File directory) {
        ArrayList<BreadcrumbSegment> segments = new ArrayList<>();
        File root = breadcrumbRoot(directory);
        File cursor = directory;
        while (cursor != null) {
            segments.add(new BreadcrumbSegment(displayNameFor(cursor, root), cursor));
            if (root != null && isSamePath(cursor, root)) {
                break;
            }
            File parent = cursor.getParentFile();
            if (parent == null) {
                break;
            }
            if (root != null) {
                if (!isPathAtOrUnder(parent, root)) {
                    break;
                }
            } else if (!isUnderAllowedRoot(parent)) {
                break;
            }
            cursor = parent;
        }
        java.util.Collections.reverse(segments);
        return segments;
    }

    private static File breadcrumbRoot(File directory) {
        File external = Environment.getExternalStorageDirectory();
        if (external != null && isPathAtOrUnder(directory, external)) {
            return external;
        }
        File recoveryParent = RecoveryOutputPaths.primaryDataRecoveryDir().getParentFile();
        if (recoveryParent != null && isPathAtOrUnder(directory, recoveryParent)) {
            return recoveryParent;
        }
        return nearestAllowedRoot(directory);
    }

    private static File nearestAllowedRoot(File directory) {
        File best = null;
        int bestLength = -1;
        for (File root : allowedRoots()) {
            String rootPath = root.getAbsolutePath();
            if (isPathAtOrUnder(directory, root) && rootPath.length() > bestLength) {
                best = root;
                bestLength = rootPath.length();
            }
        }
        return best;
    }

    private String displayNameFor(File directory, File root) {
        if (root != null && isSamePath(directory, root)) {
            File external = Environment.getExternalStorageDirectory();
            if (external != null && isSamePath(root, external)) {
                return getString(R.string.file_browser_internal_storage);
            }
            String name = root.getName();
            if (name == null || name.isEmpty()) {
                return root.getAbsolutePath();
            }
            return name;
        }
        return directory.getName();
    }

    private static boolean isSamePath(File left, File right) {
        return left != null && right != null && left.getAbsolutePath().equals(right.getAbsolutePath());
    }

    private static boolean isPathAtOrUnder(File child, File root) {
        if (child == null || root == null) {
            return false;
        }
        String childPath = child.getAbsolutePath();
        String rootPath = root.getAbsolutePath();
        return childPath.equals(rootPath) || childPath.startsWith(rootPath + File.separator);
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }

    private void showToolbarMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor, Gravity.END);
        menu.getMenuInflater().inflate(R.menu.menu_file_browser, menu.getMenu());
        menu.getMenu().findItem(R.id.menu_search).setTitle(
                isSearchOpen() ? R.string.file_browser_close_search : R.string.file_browser_search_files);
        boolean writable = canWriteInCurrentDir();
        menu.getMenu().findItem(R.id.menu_new_folder).setEnabled(writable);
        menu.getMenu().findItem(R.id.menu_select_items).setEnabled(writable);
        menu.getMenu().findItem(R.id.menu_sort_name).setChecked(sortMode == SortMode.NAME);
        menu.getMenu().findItem(R.id.menu_sort_size).setChecked(sortMode == SortMode.SIZE);
        menu.getMenu().findItem(R.id.menu_sort_date).setChecked(sortMode == SortMode.DATE);
        menu.getMenu().findItem(R.id.menu_show_hidden).setChecked(showHiddenFiles);
        menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                int id = item.getItemId();
                if (id == R.id.menu_search) {
                    if (isSearchOpen()) {
                        closeSearch();
                    } else {
                        openSearch();
                    }
                    return true;
                }
                if (id == R.id.menu_new_folder) {
                    showCreateFolderDialog();
                    return true;
                }
                if (id == R.id.menu_select_items) {
                    toggleMultiSelectMode();
                    return true;
                }
                if (id == R.id.menu_recycle_bin) {
                    openRecycleBin();
                    return true;
                }
                if (id == R.id.menu_download_locations) {
                    staticDownloadHintDismissed = true;
                    showRecentDownloads();
                    return true;
                }
                if (id == R.id.menu_sort_name) {
                    sortMode = SortMode.NAME;
                    applyFilterAndSort();
                    return true;
                }
                if (id == R.id.menu_sort_size) {
                    sortMode = SortMode.SIZE;
                    applyFilterAndSort();
                    return true;
                }
                if (id == R.id.menu_sort_date) {
                    sortMode = SortMode.DATE;
                    applyFilterAndSort();
                    return true;
                }
                if (id == R.id.menu_show_hidden) {
                    showHiddenFiles = !showHiddenFiles;
                    reloadEntries();
                    return true;
                }
                return false;
            }
        });
        menu.show();
    }

    private void toggleMultiSelectMode() {
        if (adapter.isMultiSelectMode()) {
            exitMultiSelectMode();
        } else {
            enterMultiSelectMode();
        }
    }

    private void enterMultiSelectMode() {
        if (!canWriteInCurrentDir()) {
            GlassToast.makeText(this, R.string.file_browser_not_writable, GlassToast.LENGTH_SHORT).show();
            return;
        }
        closeSearch(false);
        adapter.setMultiSelectMode(true);
        updateMultiSelectUi();
    }

    private void exitMultiSelectMode() {
        adapter.setMultiSelectMode(false);
        updateMultiSelectUi();
    }

    private void updateMultiSelectUi() {
        boolean selecting = adapter.isMultiSelectMode();
        multiSelectBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        toolbar.setVisibility(selecting ? View.GONE : View.VISIBLE);
        // 文件管理 V2：多选时显示底部操作栏
        bottomActionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        if (selecting) {
            titleLabel.setText(getString(R.string.file_browser_selected_count, adapter.getSelectedCount()));
            selectedCountLabel.setText(getString(R.string.file_browser_selected_count, adapter.getSelectedCount()));
            findViewById(R.id.file_browser_batch_delete).setEnabled(adapter.getSelectedCount() > 0);
            boolean hasSelection = adapter.getSelectedCount() > 0;
            findViewById(R.id.file_browser_batch_move).setEnabled(hasSelection);
            findViewById(R.id.file_browser_batch_copy).setEnabled(hasSelection);
            findViewById(R.id.file_browser_batch_share).setEnabled(hasSelection);
            findViewById(R.id.file_browser_batch_delete_bottom).setEnabled(hasSelection);
        } else {
            titleLabel.setText(R.string.file_browser_title);
        }
    }

    private void confirmBatchDelete() {
        preflight(adapter.getSelectedPaths(), FileOperation.Kind.TRASH);
    }

    private void batchDelete(Set<String> selectedPaths) {
        runOperations(selectedPaths, FileOperation.Kind.TRASH, null);
    }

    private void openRecycleBin() {
        Intent intent = new Intent(this, RecycleBinActivity.class);
        startActivity(intent);
    }

    // ==================== 文件管理 V2：批量移动 / 复制 / 分享 ====================

    /** 单文件分享 */
    private void shareSingle(File file) {
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file));
        launchShareIntent(uris);
    }

    /** 批量分享选中项 */
    private void shareSelected() {
        Set<String> selectedPaths = adapter.getSelectedPaths();
        if (selectedPaths.isEmpty()) {
            return;
        }
        ArrayList<Uri> uris = new ArrayList<>();
        for (String path : selectedPaths) {
            File file = new File(path);
            if (file.isFile()) {
                uris.add(FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file));
            }
        }
        if (uris.isEmpty()) {
            GlassToast.makeText(this, R.string.file_browser_share, GlassToast.LENGTH_SHORT).show();
            return;
        }
        launchShareIntent(uris);
        exitMultiSelectMode();
    }

    private void launchShareIntent(ArrayList<Uri> uris) {
        Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
        intent.setType("*/*");
        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.file_browser_share)));
        } catch (ActivityNotFoundException e) {
            GlassToast.makeText(this, R.string.file_browser_share, GlassToast.LENGTH_SHORT).show();
        }
    }

    private void confirmBatchMove() {
        preflight(adapter.getSelectedPaths(), FileOperation.Kind.MOVE);
    }

    private void confirmBatchCopy() {
        preflight(adapter.getSelectedPaths(), FileOperation.Kind.COPY);
    }

    private void preflight(Set<String> selection, FileOperation.Kind kind) {
        if (selection.isEmpty() || currentDir == null || fileOperationInProgress) return;
        int version = directoryVersion;
        Set<String> input = new HashSet<>(selection);
        fileOperationInProgress = true;
        fileOperations.execute(() -> {
            Set<String> supported = new HashSet<>();
            List<String> unsupported = new ArrayList<>();
            for (String path : input) {
                if (version != directoryVersion) break;
                File file = new File(path);
                if (canModify(file) && (file.isFile() || (kind != FileOperation.Kind.COPY
                        && file.isDirectory() && isDirectoryEmpty(file)))) {
                    supported.add(path);
                } else {
                    unsupported.add(file.getName());
                }
            }
            List<File> destinations = kind == FileOperation.Kind.TRASH
                    ? Collections.emptyList() : listMoveDestinations();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                fileOperationInProgress = false;
                if (version != directoryVersion) return;
                if (unsupported.isEmpty()) {
                    chooseOperation(supported, kind, destinations);
                    return;
                }
                AlertDialog.Builder warn = new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.core_recovery_blockedCount, unsupported.size()))
                        .setMessage(getString(R.string.core_recovery_blocked, supported.size(),
                                android.text.TextUtils.join("\n", unsupported.subList(0, Math.min(8, unsupported.size())))))
                        .setNegativeButton(android.R.string.cancel, null);
                if (!supported.isEmpty()) warn.setPositiveButton(R.string.core_recovery_action,
                        (dialog, index) -> chooseOperation(supported, kind, destinations));
                warn.show();
            });
        });
    }

    private void chooseOperation(Set<String> supported, FileOperation.Kind kind, List<File> destinations) {
        if (kind == FileOperation.Kind.TRASH) {
            new AlertDialog.Builder(this).setTitle(R.string.file_browser_delete)
                    .setMessage(getString(R.string.file_browser_batch_delete_confirm, supported.size()))
                    .setPositiveButton(R.string.file_browser_delete, (dialog, which) -> batchDelete(supported))
                    .setNegativeButton(android.R.string.cancel, null).show();
            return;
        }
        if (destinations.isEmpty()) {
            GlassToast.makeText(this, R.string.file_browser_not_writable, GlassToast.LENGTH_SHORT).show();
            return;
        }
        boolean move = kind == FileOperation.Kind.MOVE;
        String[] names = new String[destinations.size()];
        for (int i = 0; i < destinations.size(); i++) names[i] = displayDownloadPath(destinations.get(i));
        new AlertDialog.Builder(this).setTitle(move ? R.string.file_browser_move_to : R.string.file_browser_copy_to)
                .setItems(names, (dialog, which) -> {
                    File destination = destinations.get(which);
                    new AlertDialog.Builder(this).setTitle(move ? R.string.file_browser_move : R.string.file_browser_copy)
                            .setMessage(getString(move ? R.string.file_browser_batch_move_confirm
                                    : R.string.file_browser_batch_copy_confirm, supported.size(), names[which]))
                            .setPositiveButton(android.R.string.ok,
                                    (d, i) -> runOperations(supported, kind, destination))
                            .setNegativeButton(android.R.string.cancel, null).show();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    /** 列出可用的移动/复制目标目录（当前根的子目录 + 公共根） */
    private List<File> listMoveDestinations() {
        ArrayList<File> result = new ArrayList<>();
        File external = Environment.getExternalStorageDirectory();
        if (external != null && isAccessible(external)) {
            result.add(external);
            addSubDirs(result, external, 1);
        }
        return result;
    }

    private void addSubDirs(List<File> out, File dir, int depth) {
        if (depth <= 0 || dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isDirectory() && !c.getName().startsWith(".")) {
                out.add(c);
            }
        }
    }

    private void runOperations(Set<String> selection, FileOperation.Kind kind, File dest) {
        if (dest != null && dest.equals(currentDir)) {
            GlassToast.makeText(this, R.string.file_browser_move_same_dir, GlassToast.LENGTH_SHORT).show();
            return;
        }
        if (fileOperationInProgress) {
            GlassToast.makeText(this, R.string.recycle_operation_busy, GlassToast.LENGTH_SHORT).show();
            return;
        }
        removeUndoSnackbar();
        Set<String> paths = new HashSet<>(selection);
        exitMultiSelectMode();
        fileOperationInProgress = true;
        stopRequested = false;
        operationDialog = new AlertDialog.Builder(this)
                .setMessage(getString(R.string.core_recovery_fileProgress, 0, paths.size()))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> stopRequested = true)
                .setCancelable(false).show();
        fileOperations.execute(() -> {
            List<FileOperation> completed = new ArrayList<>();
            List<String> failedPaths = new ArrayList<>();
            List<String> reasons = new ArrayList<>();
            RecycleBin bin = new RecycleBin();
            int processed = 0;
            long lastUpdate = 0L;
            for (String path : paths) {
                if (stopRequested) break;
                File source = new File(path);
                int reason = 0;
                try {
                    if (!canModify(source)) {
                        reason = R.string.file_browser_not_writable;
                    } else {
                        File target = dest == null ? null : uniqueName(new File(dest, source.getName()));
                        completed.add(FileOperation.perform(bin, kind, source, target));
                    }
                } catch (RecycleBin.CapacityException full) {
                    reason = R.string.recycle_no_capacity;
                } catch (IOException | SecurityException failed) {
                    reason = R.string.recycle_not_completed;
                }
                if (reason != 0) {
                    failedPaths.add(path);
                    reasons.add(source.getName() + "\n" + getString(reason));
                }
                processed++;
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastUpdate >= 200L) {
                    lastUpdate = now;
                    int done = processed;
                    runOnUiThread(() -> {
                        if (operationDialog != null && !isFinishing() && !isDestroyed()) {
                            operationDialog.setMessage(getString(R.string.core_recovery_fileProgress, done, paths.size()));
                        }
                    });
                }
            }
            int unprocessed = paths.size() - processed;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (operationDialog != null) operationDialog.dismiss();
                operationDialog = null;
                fileOperationInProgress = false;
                reloadEntries();
                if (!reasons.isEmpty() || unprocessed > 0) {
                    AlertDialog.Builder details = new AlertDialog.Builder(this)
                            .setTitle(getString(R.string.core_recovery_fileSummary,
                                    completed.size(), reasons.size(), unprocessed))
                            .setNegativeButton(android.R.string.ok, null);
                    if (!reasons.isEmpty()) {
                        details.setItems(reasons.toArray(new String[0]), (dialog, selected) ->
                                preflight(Collections.singleton(failedPaths.get(selected)), kind));
                    }
                    if (!completed.isEmpty()) {
                        details.setPositiveButton(R.string.file_browser_undo, (dialog, key) -> undoOperations(bin, completed));
                    }
                    details.show();
                    return;
                }
                String message = kind == FileOperation.Kind.TRASH
                        ? getString(R.string.file_browser_snackbar_deleted)
                        : getString(kind == FileOperation.Kind.MOVE ? R.string.file_browser_snackbar_moved
                        : R.string.file_browser_snackbar_copied, dest.getName());
                showUndoSnackbar(message, R.string.file_browser_undo, () -> undoOperations(bin, completed));
            });
        });
    }

    private void undoOperations(RecycleBin bin, List<FileOperation> completed) {
        fileOperationInProgress = true;
        fileOperations.execute(() -> {
            int failures = 0;
            for (FileOperation operation : completed) {
                try {
                    operation.undo(bin);
                } catch (IOException | SecurityException conflict) {
                    failures++;
                }
            }
            final int skipped = failures;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                fileOperationInProgress = false;
                reloadEntries();
                String message = skipped == 0 ? getString(R.string.file_browser_snackbar_restored)
                        : getString(R.string.recycle_undo_skipped, skipped);
                GlassToast.makeText(this, message, GlassToast.LENGTH_LONG).show();
            });
        });
    }

    private File uniqueName(File target) {
        if (!target.exists()) return target;
        String name = target.getName();
        int dot = name.lastIndexOf('.');
        String base, ext;
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        } else {
            base = name;
            ext = "";
        }
        int i = 1;
        File candidate;
        do {
            candidate = new File(target.getParentFile(), base + " (" + i + ")" + ext);
            i++;
        } while (candidate.exists());
        return candidate;
    }

    private void handleEntryClick(FileEntry entry) {
        if (entry.directory) {
            openDirectory(entry.file);
            return;
        }
        FileBrowserMime.Kind kind = FileBrowserMime.kindFor(entry.file, entry.name, false);
        if (kind == FileBrowserMime.Kind.APK) {
            installApk(entry.file);
            return;
        }
        if (kind == FileBrowserMime.Kind.VIDEO
                || kind == FileBrowserMime.Kind.IMAGE
                || kind == FileBrowserMime.Kind.AUDIO) {
            openInAppPreview(entry.file, kind);
            return;
        }
        if (kind == FileBrowserMime.Kind.TEXT) {
            TextViewerActivity.open(this, entry.file);
            return;
        }
        openWithExternalApp(entry.file);
    }

    private void installApk(File file) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!getPackageManager().canRequestPackageInstalls()) {
                new AlertDialog.Builder(this)
                        .setTitle(R.string.file_browser_apk_install_blocked_title)
                        .setMessage(R.string.file_browser_apk_install_blocked_message)
                        .setPositiveButton(R.string.file_browser_open_settings, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                                settings.setData(Uri.parse("package:" + getPackageName()));
                                try {
                                    startActivity(settings);
                                } catch (ActivityNotFoundException ignored) {
                                    GlassToast.makeText(
                                            FileBrowserActivity.this,
                                            R.string.file_browser_apk_install_blocked_message,
                                            GlassToast.LENGTH_LONG
                                    ).show();
                                }
                            }
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
                return;
            }
        }
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException exception) {
            showNoAppDialog(file);
        }
    }

    private void openInAppPreview(File file, FileBrowserMime.Kind kind) {
        RecoveryType type = FileBrowserMime.recoveryTypeFor(kind);
        Intent intent = new Intent(this, PreviewActivity.class);
        intent.putExtra(PreviewActivity.EXTRA_PATH, file.getAbsolutePath());
        intent.putExtra(PreviewActivity.EXTRA_NAME, file.getName());
        intent.putExtra(PreviewActivity.EXTRA_TYPE, type.name());
        intent.putExtra(PreviewActivity.EXTRA_SUSPECTED_DELETED, false);
        startActivity(intent);
    }

    private void openWithExternalApp(File file) {
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
        String mime = FileBrowserMime.mimeTypeFor(file, file.getName());
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mime);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.file_browser_open_with)));
        } catch (ActivityNotFoundException exception) {
            showNoAppDialog(file);
        }
    }

    private void showNoAppDialog(File file) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_no_app_title)
                .setMessage(getString(R.string.file_browser_no_app_message, file.getName()))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void showEntryDetails(FileEntry entry) {
        FileBrowserMime.Kind kind = FileBrowserMime.kindFor(entry.file, entry.name, entry.directory);
        String typeLabel = localizedTypeLabel(kind);
        String modified = DateFormat.getMediumDateFormat(this).format(new Date(entry.lastModified))
                + " "
                + DateFormat.getTimeFormat(this).format(new Date(entry.lastModified));
        String size = entry.directory ? "—" : entry.formattedSize();
        String message = getString(R.string.file_browser_detail_name) + ": " + entry.name + "\n"
                + getString(R.string.file_browser_detail_type) + ": " + typeLabel + "\n"
                + getString(R.string.file_browser_detail_size) + ": " + size + "\n"
                + getString(R.string.file_browser_detail_modified) + ": " + modified + "\n"
                + getString(R.string.file_browser_detail_path) + ":\n" + entry.file.getAbsolutePath();
        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_details)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private String localizedTypeLabel(FileBrowserMime.Kind kind) {
        switch (kind) {
            case DIRECTORY:
                return getString(R.string.file_browser_folder);
            case VIDEO:
                return getString(R.string.file_browser_type_video);
            case IMAGE:
                return getString(R.string.file_browser_type_image);
            case AUDIO:
                return getString(R.string.file_browser_type_audio);
            case TEXT:
                return getString(R.string.file_browser_type_text);
            case PDF:
                return getString(R.string.file_browser_type_pdf);
            case ZIP:
                return getString(R.string.file_browser_type_zip);
            case APK:
                return getString(R.string.file_browser_type_apk);
            case DOC:
                return getString(R.string.file_browser_type_doc);
            case XLS:
                return getString(R.string.file_browser_type_xls);
            case PPT:
                return getString(R.string.file_browser_type_ppt);
            case UNKNOWN:
            default:
                return getString(R.string.file_browser_type_file);
        }
    }

    private void showCreateFolderDialog() {
        if (!canWriteInCurrentDir()) {
            GlassToast.makeText(this, R.string.file_browser_not_writable, GlassToast.LENGTH_SHORT).show();
            return;
        }
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint(R.string.file_browser_new_folder_hint);
        int padding = getResources().getDimensionPixelSize(R.dimen.space_md);
        input.setPadding(padding, padding / 2, padding, padding / 2);

        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_new_folder)
                .setView(input)
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        createFolder(input.getText().toString());
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void createFolder(String rawName) {
        if (currentDir == null || !canWriteInCurrentDir()) {
            GlassToast.makeText(this, R.string.file_browser_not_writable, GlassToast.LENGTH_SHORT).show();
            return;
        }
        String name = rawName == null ? "" : rawName.trim();
        if (!FileBrowserMime.isValidName(name)) {
            GlassToast.makeText(this, R.string.file_browser_invalid_name, GlassToast.LENGTH_SHORT).show();
            return;
        }
        File target = new File(currentDir, name);
        if (target.exists()) {
            GlassToast.makeText(this, R.string.file_browser_name_exists, GlassToast.LENGTH_SHORT).show();
            return;
        }
        if (target.mkdir()) {
            reloadEntries();
        } else {
            GlassToast.makeText(this, R.string.file_browser_create_failed, GlassToast.LENGTH_SHORT).show();
        }
    }

    private void showEntryActions(final FileEntry entry) {
        // 文件管理 V2：使用 BottomSheet 替代 AlertDialog，符合现代交互趋势
        final View sheet = getLayoutInflater().inflate(R.layout.bottom_sheet_file_actions, null);
        final BottomSheetHolder holder = new BottomSheetHolder(sheet);
        holder.title.setText(entry.name);

        // 不可修改时隐藏破坏性操作与重命名
        boolean canModify = canModify(entry.file);
        holder.actionRename.setVisibility(canModify ? View.VISIBLE : View.GONE);
        holder.actionDelete.setVisibility(canModify ? View.VISIBLE : View.GONE);
        holder.divider.setVisibility(canModify ? View.VISIBLE : View.GONE);

        final android.app.Dialog dialog = new android.app.Dialog(this,
                android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        dialog.setContentView(sheet);
        dialog.getWindow().setGravity(Gravity.BOTTOM);
        dialog.getWindow().setLayout(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        dialog.setCanceledOnTouchOutside(true);

        holder.actionOpenWith.setVisibility(entry.directory ? View.GONE : View.VISIBLE);
        holder.actionShare.setVisibility(entry.directory ? View.GONE : View.VISIBLE);
        if (canModify) {
            LinearLayout menu = (LinearLayout) sheet;
            addFileAction(menu, dialog, entry, FileOperation.Kind.MOVE, R.string.file_browser_move);
            if (!entry.directory) addFileAction(menu, dialog, entry, FileOperation.Kind.COPY, R.string.file_browser_copy);
        }
        holder.actionOpenWith.setOnClickListener(v -> {
            dialog.dismiss();
            openWithExternalApp(entry.file);
        });
        holder.actionRename.setOnClickListener(v -> {
            dialog.dismiss();
            showRenameDialog(entry);
        });
        holder.actionShare.setOnClickListener(v -> {
            dialog.dismiss();
            shareSingle(entry.file);
        });
        holder.actionDetails.setOnClickListener(v -> {
            dialog.dismiss();
            showEntryDetails(entry);
        });
        holder.actionDelete.setOnClickListener(v -> {
            dialog.dismiss();
            confirmDelete(entry);
        });

        dialog.show();
    }

    private void addFileAction(LinearLayout menu, android.app.Dialog dialog, FileEntry entry,
                               FileOperation.Kind kind, int title) {
        TextView action = new TextView(this);
        action.setText(title);
        action.setTextColor(getColor(R.color.core_accent));
        action.setTextSize(16);
        action.setPadding(dp(20), 0, dp(20), 0);
        action.setGravity(android.view.Gravity.CENTER_VERTICAL);
        action.setOnClickListener(v -> {
            dialog.dismiss();
            preflight(Collections.singleton(entry.file.getAbsolutePath()), kind);
        });
        menu.addView(action, 3, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
    }

    /** BottomSheet 视图持有者，避免重复 findViewById */
    private static final class BottomSheetHolder {
        final TextView title;
        final View actionOpenWith;
        final View actionRename;
        final View actionShare;
        final View actionDetails;
        final View actionDelete;
        final View divider;

        BottomSheetHolder(View root) {
            title = root.findViewById(R.id.bottom_sheet_title);
            actionOpenWith = root.findViewById(R.id.action_open_with);
            actionRename = root.findViewById(R.id.action_rename);
            actionShare = root.findViewById(R.id.action_share);
            actionDetails = root.findViewById(R.id.action_details);
            actionDelete = root.findViewById(R.id.action_delete);
            divider = root.findViewById(R.id.bottom_sheet_divider);
        }
    }

    private void showRenameDialog(final FileEntry entry) {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setText(entry.name);
        input.setSelection(entry.name.length());
        int padding = getResources().getDimensionPixelSize(R.dimen.space_md);
        input.setPadding(padding, padding / 2, padding, padding / 2);

        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_rename)
                .setView(input)
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        renameEntry(entry, input.getText().toString());
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void renameEntry(FileEntry entry, String rawName) {
        if (fileOperationInProgress) {
            GlassToast.makeText(this, R.string.recycle_operation_busy, GlassToast.LENGTH_SHORT).show();
            return;
        }
        String name = rawName == null ? "" : rawName.trim();
        if (!FileBrowserMime.isValidName(name)) {
            GlassToast.makeText(this, R.string.file_browser_invalid_name, GlassToast.LENGTH_SHORT).show();
            return;
        }
        File target = new File(entry.file.getParentFile(), name);
        fileOperationInProgress = true;
        fileOperations.execute(() -> {
            int error = 0;
            try {
                if (!canModify(entry.file)) {
                    error = R.string.file_browser_not_writable;
                } else if (target.exists()) {
                    error = R.string.file_browser_name_exists;
                } else {
                    FileOperation.rename(new RecycleBin(), entry.file, target);
                }
            } catch (IOException | SecurityException failed) {
                error = R.string.file_browser_rename_failed;
            }
            final int message = error;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                fileOperationInProgress = false;
                if (message == 0) reloadEntries();
                else GlassToast.makeText(this, message, GlassToast.LENGTH_SHORT).show();
            });
        });
    }

    private void confirmDelete(final FileEntry entry) {
        if (entry.directory) {
            preflight(Collections.singleton(entry.file.getAbsolutePath()), FileOperation.Kind.TRASH);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_delete)
                .setMessage(getString(R.string.file_browser_delete_confirm, entry.name))
                .setPositiveButton(R.string.file_browser_delete, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        deleteEntry(entry);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void deleteEntry(FileEntry entry) {
        if (!canModify(entry.file)) {
            GlassToast.makeText(this, R.string.file_browser_not_writable, GlassToast.LENGTH_SHORT).show();
            return;
        }
        batchDelete(Collections.singleton(entry.file.getAbsolutePath()));
    }

    /** 文件管理 V2：显示撤销 Snackbar，5 秒内点击撤销则执行 undoAction */
    private void showUndoSnackbar(String message, int actionLabel, final Runnable undoAction) {
        FrameLayout root = findViewById(android.R.id.content);
        if (root == null) {
            GlassToast.makeText(this, message, GlassToast.LENGTH_SHORT).show();
            return;
        }

        removeUndoSnackbar();

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        int horizontalPadding = dp(16);
        int verticalPadding = dp(10);
        bar.setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding);

        GradientDrawable background = new GradientDrawable();
        background.setColor(0xFF263238);
        background.setCornerRadius(dp(6));
        bar.setBackground(background);
        bar.setElevation(dp(6));

        TextView label = new TextView(this);
        label.setText(message);
        label.setTextColor(getColorCompat(R.color.text_on_primary));
        label.setTextSize(14);
        label.setMaxLines(2);
        label.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(label, labelParams);

        Button action = new Button(this);
        action.setText(actionLabel);
        action.setTextColor(getColorCompat(R.color.brand_secondary));
        action.setAllCaps(false);
        action.setBackgroundColor(0x00000000);
        action.setMinWidth(dp(48));
        action.setPadding(dp(12), 0, dp(12), 0);
        bar.addView(action, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)));

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        int margin = dp(16);
        params.setMargins(margin, margin, margin, margin);
        root.addView(bar, params);
        undoSnackbarView = bar;

        Runnable dismissAction = this::removeUndoSnackbar;
        undoSnackbarHandler.postDelayed(dismissAction, 5000);
        action.setOnClickListener(v -> {
            undoSnackbarHandler.removeCallbacks(dismissAction);
            removeUndoSnackbar();
            undoAction.run();
        });
    }

    private void removeUndoSnackbar() {
        undoSnackbarHandler.removeCallbacksAndMessages(null);
        if (undoSnackbarView == null) {
            return;
        }
        View parent = (View) undoSnackbarView.getParent();
        if (parent instanceof FrameLayout) {
            ((FrameLayout) parent).removeView(undoSnackbarView);
        }
        undoSnackbarView = null;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int getColorCompat(int colorRes) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return getColor(colorRes);
        }
        return getResources().getColor(colorRes);
    }

    private static boolean isDirectoryEmpty(File directory) {
        File[] children = directory.listFiles();
        return children != null && children.length == 0;
    }

    private void navigateUp() {
        if (currentDir == null) {
            finish();
            return;
        }
        File parent = currentDir.getParentFile();
        if (parent != null && isAccessible(parent) && isUnderAllowedRoot(parent)) {
            openDirectory(parent);
        } else {
            finish();
        }
    }

    private boolean canNavigateUp(File directory) {
        File parent = directory.getParentFile();
        return parent != null && isAccessible(parent) && isUnderAllowedRoot(parent);
    }

    private boolean canWriteInCurrentDir() {
        return currentDir != null && canModify(currentDir);
    }

    private boolean canModify(File file) {
        File trash = new File(PathManager.appRoot(), PathManager.TRASH_DIR_NAME);
        if (file == null || !isUnderAllowedRoot(file) || isPathAtOrUnder(file, trash)) {
            return false;
        }
        File parent = file.isDirectory() ? file : file.getParentFile();
        return parent != null && parent.canWrite();
    }

    private static boolean isAccessible(File file) {
        try {
            return file != null && file.exists() && file.canRead();
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private static boolean isUnderAllowedRoot(File directory) {
        List<File> roots = allowedRoots();
        for (File root : roots) {
            if (isPathAtOrUnder(directory, root)) {
                return true;
            }
        }
        return false;
    }

    static List<File> allowedRoots() {
        ArrayList<File> roots = new ArrayList<>();
        File external = Environment.getExternalStorageDirectory();
        if (external != null) {
            roots.add(external);
        }
        addPublicRoot(roots, Environment.DIRECTORY_DCIM);
        addPublicRoot(roots, Environment.DIRECTORY_DOWNLOADS);
        addPublicRoot(roots, Environment.DIRECTORY_DOCUMENTS);
        addPublicRoot(roots, Environment.DIRECTORY_PICTURES);
        addPublicRoot(roots, Environment.DIRECTORY_MUSIC);
        addPublicRoot(roots, Environment.DIRECTORY_MOVIES);
        roots.add(RecoveryOutputPaths.primaryDataRecoveryDir());
        return roots;
    }

    private static void addPublicRoot(List<File> roots, String type) {
        File dir = Environment.getExternalStoragePublicDirectory(type);
        if (dir != null) {
            roots.add(dir);
        }
    }

    private static final class BreadcrumbSegment {
        final String label;
        final File directory;

        BreadcrumbSegment(String label, File directory) {
            this.label = label;
            this.directory = directory;
        }
    }

    private final class RecentDownloadsAdapter
            extends RecyclerView.Adapter<RecentDownloadsAdapter.Holder> {
        interface Listener {
            void onRecentDownloadClicked(RecentDownloadCandidate candidate);
        }

        private final List<RecentDownloadCandidate> downloads;
        private final Listener listener;

        RecentDownloadsAdapter(List<RecentDownloadCandidate> downloads, Listener listener) {
            this.downloads = downloads;
            this.listener = listener;
        }

        @Override
        public Holder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_file_browser_entry, parent, false);
            return new Holder(view);
        }

        @Override
        public void onBindViewHolder(Holder holder, int position) {
            holder.bind(downloads.get(position), listener);
        }

        @Override
        public int getItemCount() {
            return downloads.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            private final View checkbox;
            private final ImageView icon;
            private final TextView name;
            private final TextView meta;
            private final ImageButton info;

            Holder(View itemView) {
                super(itemView);
                checkbox = itemView.findViewById(R.id.file_entry_checkbox);
                icon = itemView.findViewById(R.id.file_entry_icon);
                name = itemView.findViewById(R.id.file_entry_name);
                meta = itemView.findViewById(R.id.file_entry_meta);
                info = itemView.findViewById(R.id.file_entry_info);
            }

            void bind(final RecentDownloadCandidate candidate, final Listener listener) {
                checkbox.setVisibility(View.GONE);
                info.setVisibility(View.GONE);
                itemView.setBackgroundResource(R.drawable.bg_card);
                name.setText(candidate.file.getName());
                name.setMaxLines(1);
                icon.setImageResource(iconForRecentDownload(candidate.file));
                icon.clearColorFilter();
                meta.setText(getString(
                        R.string.file_browser_recent_downloads_item_meta,
                        DateFormat.getTimeFormat(FileBrowserActivity.this)
                                .format(new Date(candidate.lastModified)),
                        displayDownloadPath(candidate.file)
                ));
                meta.setMaxLines(2);
                itemView.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        listener.onRecentDownloadClicked(candidate);
                    }
                });
            }
        }
    }

    private static int iconForRecentDownload(File file) {
        FileBrowserMime.Kind kind = FileBrowserMime.kindFor(file, file.getName(), false);
        switch (kind) {
            case TEXT:
                return R.drawable.ic_type_text;
            case PDF:
                return R.drawable.ic_type_pdf;
            case ZIP:
                return R.drawable.ic_type_zip;
            case APK:
                return R.drawable.ic_type_apk;
            case DOC:
                return R.drawable.ic_type_doc;
            case XLS:
                return R.drawable.ic_type_xls;
            case PPT:
                return R.drawable.ic_type_ppt;
            case VIDEO:
                return R.drawable.ic_type_video;
            case IMAGE:
                return R.drawable.ic_type_image;
            case AUDIO:
                return R.drawable.ic_type_audio;
            case DIRECTORY:
                return R.drawable.ic_nav_folder;
            case UNKNOWN:
            default:
                return R.drawable.ic_type_unknown;
        }
    }

    private static final class RecentDownloadCandidate {
        final File file;
        final long lastModified;

        RecentDownloadCandidate(File file, long lastModified) {
            this.file = file;
            this.lastModified = lastModified;
        }
    }

    public static final class FileEntry {
        public final File file;
        public final String name;
        public final boolean directory;
        public final long size;
        public final long lastModified;

        public FileEntry(File file, String name, boolean directory, long size, long lastModified) {
            this.file = file;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.lastModified = lastModified;
        }

        public static FileEntry from(File file) {
            return new FileEntry(
                    file,
                    file.getName(),
                    file.isDirectory(),
                    file.isFile() ? file.length() : 0L,
                    file.lastModified()
            );
        }

        public String formattedSize() {
            if (directory) {
                return "";
            }
            return formatSize(size);
        }

        public String formattedMeta() {
            if (directory) {
                return "";
            }
            return formattedSize();
        }

        private static String formatSize(long bytes) {
            if (bytes < 1024L) {
                return bytes + " B";
            }
            double value = bytes;
            String[] units = {"KB", "MB", "GB", "TB"};
            int index = -1;
            do {
                value = value / 1024.0d;
                index++;
            } while (value >= 1024.0d && index < units.length - 1);
            return String.format(Locale.US, "%.1f %s", value, units[index]);
        }
    }
}
