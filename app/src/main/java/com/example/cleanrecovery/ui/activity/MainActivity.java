package com.example.cleanrecovery.ui.activity;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recovery.MediaStoreTrashRestorer;
import com.example.cleanrecovery.recovery.RecoveryBatch;
import com.example.cleanrecovery.recovery.PreviewSession;
import com.example.cleanrecovery.recovery.RecoveryCoordinator;
import com.example.cleanrecovery.recovery.RecoveryCopier;
import com.example.cleanrecovery.recovery.RecoveryItem;
import com.example.cleanrecovery.recovery.RecoveryOutputPaths;
import com.example.cleanrecovery.recovery.RecoveryResultsSession;
import com.example.cleanrecovery.recovery.RecoveryResultsStore;
import com.example.cleanrecovery.recovery.RecoveryState;
import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.scan.ScanHistoryStore;
import com.example.cleanrecovery.scan.ScanProgressTracker;
import com.example.cleanrecovery.storage.StorageAccessController;
import com.example.cleanrecovery.ui.adapter.AlgorithmStepAdapter;
import com.example.cleanrecovery.ui.adapter.RecoveryGridAdapter;
import com.example.cleanrecovery.recovery.TrashVault;
import com.example.cleanrecovery.ui.widget.ProgressScanView;
import com.example.cleanrecovery.ui.widget.SystemUiHelper;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import com.example.cleanrecovery.ui.widget.GlassToast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetDialog;

import com.example.cleanrecovery.algorithm.AlgorithmEvent;
import com.example.cleanrecovery.algorithm.AlgorithmRegistry;
import com.example.cleanrecovery.algorithm.RecoveryAlgorithm;
import com.example.cleanrecovery.algorithm.ScanMode;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity implements RecoveryBatch.Listener {
    public static final String EXTRA_SHOW_HOME = "extra_show_home";
    public static final String EXTRA_SHOW_RESULTS = "extra_show_results";

    private final java.util.concurrent.ExecutorService fileWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean deepScan;
    private boolean savedDeepMode;
    private static final int REQUEST_RECOVERY_PREVIEW = 5201;
    private static final int REQUEST_RESTORE_TRASH = 5200;
    private static final long PROGRESS_TICK_MS = 200L;

    private RecoveryState recoveryState = new RecoveryState();
    private final ScanProgressTracker scanProgressTracker = new ScanProgressTracker();
    private final Handler progressHandler = new Handler(Looper.getMainLooper());

    private StorageAccessController storageAccessController;
    private RecoveryCoordinator recoveryCoordinator;
    private RecoveryGridAdapter gridAdapter;
    private RecoveryType currentScanType;
    private boolean scanAllMode;
    private boolean experimentalMode;
    private boolean working;
    private boolean pathExpanded;
    private int lastScannedCount;
    private int lastFoundCount;
    private volatile int historyTicket;
    private boolean historyLoaded;
    private boolean hadStorageAccess;
    private enum StorageAction { FILES, TRASH, SCAN, GRANT_ONLY, SAVE_IMAGE }
    private static final int REQUEST_IMAGE = 5202;
    private FatImageSheet imageSheet;
    private boolean cacheLimit;
    private Bundle pendingAccess;
    private boolean accessReturned;
    private boolean foreground;
    private RecoveryItem deferredSelection;
    private boolean limitReached;
    private boolean partialScan;
    private RecoveryBatch batch;
    private static final class RetainedBatch {
        final RecoveryState state;
        final RecoveryBatch batch;
        final RecoveryType type;
        final int scanned;
        final boolean scanAll, experimental, partial;

        RetainedBatch(MainActivity owner) {
            state = owner.recoveryState;
            batch = owner.batch;
            type = owner.currentScanType;
            scanned = owner.lastScannedCount;
            scanAll = owner.scanAllMode;
            experimental = owner.experimentalMode;
            partial = owner.partialScan;
        }
    }

    private View homePanel;
    private View scanPanel;
    private View resultsPanel;
    private TextView lastScanWhen;
    private BottomSheetDialog scanOptions;
    private ProgressScanView scanParticleView;
    private TextView scanPathToggle;
    private TextView scanCurrentPath;
    private TextView resultsCount;
    private TextView resultsSummaryScope;
    private TextView resultsSummaryDeleted;
    private TextView resultsSummaryOutput;
    private TextView resultsStatusFilterButton;
    private TextView selectedCount;
    private View selectionActionBar;
    private View resultsEmpty;
    private TextView resultsEmptyMessage;
    private RecyclerView resultsGrid;
    private View filterTypeRow;
    private TextView filterTypeAll;
    private TextView filterTypeImages;
    private TextView filterTypeVideos;
    private TextView filterTypeAudio;
    private TextView filterTypeDocuments;
    private RecoveryType currentTypeFilter;
    private View algorithmLogContainer;
    private RecyclerView algorithmLogList;
    private AlgorithmStepAdapter algorithmStepAdapter;

    private String scanCurrentPathValue = "";
    private String runningAlgorithmId;

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            if (!working || scanPanel.getVisibility() != View.VISIBLE) {
                return;
            }
            updateScanProgressUi();
            progressHandler.postDelayed(this, PROGRESS_TICK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (AppStartup.routeLaunchIfConfigured(this, savedInstanceState)) return;
        SystemUiHelper.apply(this);
        setContentView(R.layout.activity_main);
        AppStartup.bindNavigation(this);
        storageAccessController = new StorageAccessController(this);
        hadStorageAccess = storageAccessController.hasStorageAccess();
        if (savedInstanceState != null) {
            pendingAccess = savedInstanceState.getBundle("recovery.access");
            accessReturned = savedInstanceState.getBoolean("recovery.accessReturned");
        }
        recoveryCoordinator = new RecoveryCoordinator(this, createCoordinatorCallback());
        Object retained = getLastNonConfigurationInstance();
        if (retained instanceof RetainedBatch) {
            RetainedBatch previous = (RetainedBatch) retained;
            recoveryState = previous.state;
            batch = previous.batch;
            currentScanType = previous.type;
            lastScannedCount = previous.scanned;
            lastFoundCount = recoveryState.getAllCount();
            scanAllMode = previous.scanAll;
            experimentalMode = previous.experimental;
            partialScan = previous.partial;
            historyLoaded = true;
            currentTypeFilter = recoveryState.getTypeFilter();
        }
        bindViews();
        savedDeepMode = getSharedPreferences(AboutActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(AboutActivity.KEY_DEFAULT_DEEP, false);
        deepScan = savedInstanceState == null ? savedDeepMode
                : savedInstanceState.getBoolean("recovery.deep", savedDeepMode);
        refreshExportReport();
        bindCategoryCards();
        bindActions();
        refreshHome();
        if (retained instanceof RetainedBatch) {
            showPanel(Panel.RESULTS);
            refreshResultList();
            if (batch != null) {
                markBatchWorking(true);
            }
        } else {
            handleNavIntent(getIntent());
            if (savedInstanceState != null && savedInstanceState.getBoolean("recovery.batch")) {
                openResultsTab();
                GlassToast.makeText(this, R.string.core_recovery_process, GlassToast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        pendingAccess = null;
        accessReturned = false;
        if (imageSheet != null) imageSheet.dismiss();
        setIntent(intent);
        handleNavIntent(intent);
    }

    public void requestShowHomeFromNav() {
        showPanel(Panel.HOME);
    }

    public void requestShowResultsFromNav() {
        openResultsTab();
    }

    private void handleNavIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        if (intent.getBooleanExtra(EXTRA_SHOW_RESULTS, false)) {
            intent.removeExtra(EXTRA_SHOW_RESULTS);
            openResultsTab();
            return;
        }
        if (intent.getBooleanExtra(EXTRA_SHOW_HOME, false)) {
            intent.removeExtra(EXTRA_SHOW_HOME);
            showPanel(Panel.HOME);
        }
    }

    private ScanProgressTracker.Phase displayPhase = ScanProgressTracker.Phase.PREPARING;

    private void stopScan() {
        if (!working || scanPanel.getVisibility() != View.VISIBLE) return;
        TextView stop = findViewById(R.id.stop_scan_button);
        stop.setEnabled(false);
        stop.setText(R.string.core_recovery_stopping);
        recoveryCoordinator.cancelCurrentWork();
    }

    @Override
    public void onBackPressed() {
        if (resultsPanel == null) { super.onBackPressed(); return; }
        if (batch != null) {
            new AlertDialog.Builder(this).setMessage(R.string.core_recovery_cancelPending)
                    .setPositiveButton(R.string.button_stop, (dialog, index) -> {
                        if (batch != null) batch.cancelPending();
                    })
                    .setNegativeButton(android.R.string.cancel, null).show();
            return;
        }
        if (resultsPanel.getVisibility() == View.VISIBLE) {
            if (recoveryState.getSelectedCount() > 0) {
                recoveryState.setAllSelected(false);
                gridAdapter.notifyDataSetChanged();
                updateCounters();
                return;
            }
            showPanel(Panel.HOME);
            return;
        }
        if (scanPanel.getVisibility() == View.VISIBLE) {
            stopScan();
            return;
        }
        super.onBackPressed();
    }

    @Override protected void onStart() {
        super.onStart();
        if (recoveryCoordinator == null || isFinishing()) return;
        resumeDelivery();
    }

    private void resumeDelivery() {
        if (foreground) return;
        foreground = true;
        if (batch != null) batch.attach(this);
        if (deferredSelection != null) {
            RecoveryItem item = deferredSelection;
            deferredSelection = null;
            if (!working && recoveryState.getAllItems().contains(item)) {
                confirmRecovery(java.util.Collections.singletonList(item));
            }
        }
    }

    private void pauseDelivery() {
        foreground = false;
        if (batch != null) batch.detach();
    }

    @Override protected void onPause() {
        pauseDelivery();
        super.onPause();
    }

    @Override protected void onStop() {
        pauseDelivery();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (recoveryCoordinator == null || isFinishing()) return;
        resumeDelivery();
        refreshAccessIfChanged();
        boolean configured = getSharedPreferences(AboutActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(AboutActivity.KEY_DEFAULT_DEEP, false);
        if (configured != savedDeepMode) {
            savedDeepMode = configured;
            deepScan = configured;
        }
        refreshHome();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        if (batch == null && PreviewSession.currentItem() == null) return null;
        if (batch != null) batch.detach();
        return new RetainedBatch(this);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("recovery.batch", batch != null);
        out.putBoolean("recovery.deep", deepScan);
        if (pendingAccess != null) {
            out.putBundle("recovery.access", pendingAccess);
            out.putBoolean("recovery.accessReturned", accessReturned);
        }
    }

    @Override
    protected void onDestroy() {
        if (scanOptions != null) scanOptions.dismiss();
        if (imageSheet != null) imageSheet.dismiss();
        if (batch != null) {
            if (isChangingConfigurations()) batch.detach();
            else batch.stopAfterCurrent();
        }
        historyTicket++;
        progressHandler.removeCallbacks(progressTick);
        if (recoveryCoordinator != null) recoveryCoordinator.shutdown();
        fileWorker.shutdown();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_IMAGE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null
                    && !working && !isFinishing() && recoveryCoordinator != null) {
                if (imageSheet != null) imageSheet.dismiss();
                imageSheet = new FatImageSheet(this, fileWorker, data.getData(),
                        () -> askForAccess(StorageAction.SAVE_IMAGE, null, false));
                imageSheet.show();
            }
            return;
        }
        if (requestCode == StorageAccessController.REQUEST_STORAGE) {
            onStorageReturned();
            return;
        }
        if (requestCode == REQUEST_RECOVERY_PREVIEW) {
            RecoveryItem selected = PreviewSession.currentItem();
            boolean valid = data != null && PreviewSession.matches(data.getStringExtra(PreviewActivity.EXTRA_SESSION));
            PreviewSession.clear();
            if (resultCode != RESULT_OK) return;
            if (valid && selected != null && historyLoaded && recoveryState.getAllItems().contains(selected)) {
                if (foreground) confirmRecovery(java.util.Collections.singletonList(selected));
                else deferredSelection = selected;
            } else {
                openResultsTab();
                GlassToast.makeText(this, R.string.core_recovery_process, GlassToast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode == REQUEST_RESTORE_TRASH) {
            if (batch != null) batch.systemResult(resultCode == RESULT_OK, resultCode == RESULT_CANCELED);
        }
    }

    @Override public void requestSystemRestore(PendingIntent request) {
        try {
            startIntentSenderForResult(request.getIntentSender(), REQUEST_RESTORE_TRASH, null, 0, 0, 0);
        } catch (android.content.IntentSender.SendIntentException | RuntimeException failed) {
            batch.systemResult(false, false);
        }
    }

    private void markBatchWorking(boolean active) {
        working = active;
        TextView action = findViewById(R.id.recover_button);
        action.setEnabled(!active);
        action.setText(active ? R.string.core_recovery_saving : R.string.core_recovery_action);
    }

    @Override public void onBatchProgress(int processed, int total) {
        if (isFinishing() || isDestroyed() || batch == null) return;
        TextView action = findViewById(R.id.recover_button);
        action.setText(getString(R.string.core_recovery_batchProgress, processed, total));
    }

    @Override public void onBatchFinished(RecoveryBatch result) {
        if (result != batch || isFinishing() || isDestroyed()) return;
        result.detach();
        batch = null;
        markBatchWorking(false);
        for (RecoveryItem item : result.exported) item.selected = false;
        if (!result.restored.isEmpty()) {
            recoveryState.removeAll(result.restored);
            lastFoundCount = recoveryState.getAllCount();
        }
        saveCurrentResults();
        refreshResultList();
        refreshAccessIfChanged();
        refreshExportReport();
        String message = getString(R.string.core_recovery_mixed,
                result.restored.size(), result.outputs.size(),
                result.failed.size(), result.skipped);
        if (!result.outputs.isEmpty()) {
            java.util.LinkedHashSet<String> folders = new java.util.LinkedHashSet<>();
            for (File output : result.outputs) folders.add(output.getParent());
            message += getString(R.string.core_recovery_destination, android.text.TextUtils.join("\n", folders));
        }
        AlertDialog.Builder summary = new AlertDialog.Builder(this)
                .setTitle(R.string.core_recovery_batchTitle).setMessage(message)
                .setPositiveButton(android.R.string.ok, null);
        if (!result.failed.isEmpty() || !result.outputs.isEmpty() || !result.restored.isEmpty()) {
            summary.setNeutralButton(R.string.core_recovery_details, (d, w) -> showBatchDetails(result));
        }
        if (!result.failed.isEmpty()) {
            summary.setNegativeButton(R.string.core_recovery_retry, (d, w) -> confirmRecovery(result.failed));
        }
        summary.show();
    }

    private void showBatchDetails(RecoveryBatch result) {
        int files = result.outputs.size();
        int failedEnd = files + result.failed.size();
        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return failedEnd + result.restored.size(); }
            @Override public Object getItem(int i) {
                return i < files ? result.outputs.get(i) : i < failedEnd
                        ? result.failed.get(i - files) : result.restored.get(i - failedEnd);
            }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View recycled, android.view.ViewGroup parent) {
                TextView text = recycled instanceof TextView ? (TextView) recycled : new TextView(MainActivity.this);
                int inset = (int) (16 * getResources().getDisplayMetrics().density);
                text.setPadding(inset, inset, inset, inset);
                text.setText(i < files ? result.outputs.get(i).getAbsolutePath()
                        : i < failedEnd ? getString(R.string.core_recovery_failed) + " · " + result.failed.get(i - files).name
                        : getString(R.string.core_recovery_restore) + " · " + result.restored.get(i - failedEnd).name);
                return text;
            }
        };
        new AlertDialog.Builder(this).setTitle(R.string.core_recovery_details)
                .setAdapter(adapter, (dialog, index) -> {
                    if (index < files) FileBrowserActivity.open(this, result.outputs.get(index).getParentFile());
                    else if (index < failedEnd) confirmRecovery(java.util.Collections.singletonList(result.failed.get(index - files)));
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == StorageAccessController.REQUEST_STORAGE) onStorageReturned();
    }

    private void askForAccess(StorageAction action, RecoveryType type, boolean experimental) {
        if (pendingAccess != null) return;
        Bundle plan = new Bundle();
        plan.putString("action", action.name());
        plan.putBoolean("experimental", experimental);
        if (type != null) plan.putString("type", type.name());
        pendingAccess = plan;
        accessReturned = false;
        if (!storageAccessController.requestStorageAccess()) {
            pendingAccess = null;
            if (action == StorageAction.SAVE_IMAGE && imageSheet != null) imageSheet.onStorageResult();
            GlassToast.makeText(this, R.string.storage_access_required, GlassToast.LENGTH_SHORT).show();
        }
    }

    private void onStorageReturned() {
        if (recoveryCoordinator == null || pendingAccess == null || isFinishing()) return;
        accessReturned = true;
        if (foreground) resumeStorageAction();
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        resumeStorageAction();
    }

    private void resumeStorageAction() {
        if (!accessReturned || pendingAccess == null || !foreground || isFinishing()) return;
        Bundle plan = pendingAccess;
        pendingAccess = null;
        accessReturned = false;
        refreshAccessIfChanged();
        String action = plan.getString("action");
        if (StorageAction.SAVE_IMAGE.name().equals(action)) {
            if (imageSheet != null) imageSheet.onStorageResult();
            else GlassToast.makeText(this, R.string.fat_image_reselect, GlassToast.LENGTH_LONG).show();
            return;
        }
        if (working || !storageAccessController.hasStorageAccess()) return;
        if (StorageAction.SCAN.name().equals(action)) {
            String type = plan.getString("type");
            try {
                beginScan(type == null, plan.getBoolean("experimental"),
                        type == null ? null : RecoveryType.valueOf(type));
            } catch (IllegalArgumentException unknownType) {
                // A restored request with a retired type must never expand into a full scan.
                refreshHome();
            }
        } else if (StorageAction.FILES.name().equals(action)) {
            startActivity(new Intent(this, FileBrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } else if (StorageAction.TRASH.name().equals(action)) {
            startActivity(new Intent(this, RecycleBinActivity.class));
        }
    }

    private void refreshExportReport() {
        android.content.Context application = getApplicationContext();
        fileWorker.execute(() -> {
            List<RecoveryCopier.PendingExport> pending = new ArrayList<>();
            int confirmed = RecoveryCopier.reconcileExports(application, pending);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (confirmed > 0 && foreground) GlassToast.makeText(this,
                        getString(R.string.core_recovery_reconciled, confirmed), GlassToast.LENGTH_LONG).show();
                resultsSummaryOutput.setOnClickListener(null);
                resultsSummaryOutput.setVisibility(pending.isEmpty() ? View.GONE : View.VISIBLE);
                if (pending.isEmpty()) return;
                resultsSummaryOutput.setTextColor(resolveColorRes(R.color.core_accent));
                resultsSummaryOutput.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
                resultsSummaryOutput.setGravity(android.view.Gravity.CENTER_VERTICAL);
                resultsSummaryOutput.setText(getString(R.string.core_recovery_pendingDetails, pending.size()));
                resultsSummaryOutput.setOnClickListener(v -> {
                    if (!foreground || isFinishing()) return;
                    android.widget.ArrayAdapter<RecoveryCopier.PendingExport> rows =
                            new android.widget.ArrayAdapter<RecoveryCopier.PendingExport>(this,
                                    android.R.layout.simple_list_item_1, pending) {
                                @Override public View getView(int position, View recycled, android.view.ViewGroup parent) {
                                    TextView label = (TextView) super.getView(position, recycled, parent);
                                    RecoveryCopier.PendingExport item = pending.get(position);
                                    label.setText(item.receipt != null
                                            ? getString(R.string.core_recovery_unreadablePlan, item.receipt)
                                            : getString(item.sealed ? R.string.core_recovery_sealedPlan
                                                    : R.string.core_recovery_unsealedPlan, item.staging, item.target));
                                    return label;
                                }
                            };
                    new AlertDialog.Builder(this).setTitle(resultsSummaryOutput.getText())
                            .setAdapter(rows, null).setPositiveButton(android.R.string.ok, null).show();
                });
            });
        });
    }

    private void bindViews() {
        homePanel = findViewById(R.id.home_panel);
        scanPanel = findViewById(R.id.scan_panel);
        resultsPanel = findViewById(R.id.results_panel);
        lastScanWhen = findViewById(R.id.last_scan_when);
        scanParticleView = findViewById(R.id.scan_particle_view);
        resultsCount = findViewById(R.id.results_count);
        resultsSummaryScope = findViewById(R.id.results_summary_scope);
        resultsSummaryDeleted = findViewById(R.id.results_summary_deleted);
        resultsSummaryOutput = findViewById(R.id.results_summary_output);
        resultsStatusFilterButton = findViewById(R.id.results_status_filter_button);
        selectedCount = findViewById(R.id.selected_count);
        selectionActionBar = findViewById(R.id.selection_action_bar);
        resultsEmpty = findViewById(R.id.results_empty);
        resultsEmptyMessage = findViewById(R.id.results_empty_message);
        resultsGrid = findViewById(R.id.results_grid);
        filterTypeRow = findViewById(R.id.filter_type_row);
        filterTypeAll = findViewById(R.id.filter_type_all);
        filterTypeImages = findViewById(R.id.filter_type_images);
        filterTypeVideos = findViewById(R.id.filter_type_videos);
        filterTypeAudio = findViewById(R.id.filter_type_audio);
        filterTypeDocuments = findViewById(R.id.filter_type_documents);
        algorithmStepAdapter = new AlgorithmStepAdapter(this);
        algorithmLogList = findViewById(R.id.core_recovery_steps);
        algorithmLogList.setLayoutManager(new LinearLayoutManager(this));
        algorithmLogList.setAdapter(algorithmStepAdapter);
        algorithmLogList.setItemAnimator(null);

        gridAdapter = new RecoveryGridAdapter(this, recoveryState.getVisibleItems(), new RecoveryGridAdapter.Listener() {
            @Override
            public void onSelectionChanged() {
                updateCounters();
            }

            @Override
            public void onItemClicked(RecoveryItem item, int position) {
                if (recoveryState.getSelectedCount() > 0) {
                    if (!item.recoverable) return;
                    item.selected = !item.selected;
                    gridAdapter.notifyItemChanged(position);
                    updateCounters();
                    return;
                }
                openPreview(item, position);
            }

            @Override
            public boolean onItemLongClicked(RecoveryItem item, int position) {
                if (!item.recoverable) return true;
                item.selected = !item.selected;
                gridAdapter.notifyItemChanged(position);
                updateCounters();
                return true;
            }
        });
        resultsGrid.setLayoutManager(new LinearLayoutManager(this));
        resultsGrid.setAdapter(gridAdapter);
        resultsGrid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView list, int dx, int dy) {
                LinearLayoutManager layout = (LinearLayoutManager) list.getLayoutManager();
                if (layout != null && dy > 0 && layout.findLastVisibleItemPosition() >= gridAdapter.getItemCount() - 12) {
                    list.post(() -> {
                        if (!working && !isDestroyed() && gridAdapter.showNextPage()) updatePageLabel();
                    });
                }
            }
        });
    }

    private void bindCategoryCards() {
        setupCategoryCard(R.id.card_images, RecoveryType.IMAGE, R.drawable.ic_recovery_image, R.string.type_images);
        setupCategoryCard(R.id.card_videos, RecoveryType.VIDEO, R.drawable.ic_recovery_video, R.string.type_videos);
        setupCategoryCard(R.id.card_audio, RecoveryType.AUDIO, R.drawable.ic_recovery_audio, R.string.type_audio);
        setupCategoryCard(R.id.card_documents, RecoveryType.DOCUMENT, R.drawable.ic_recovery_document, R.string.type_documents);
    }

    private void setupCategoryCard(int id, RecoveryType type, int iconRes, int titleRes) {
        View card = findViewById(id);
        ((ImageView) card.findViewById(R.id.category_icon)).setImageResource(iconRes);
        ((TextView) card.findViewById(R.id.category_title)).setText(titleRes);
        card.setOnClickListener(v -> {
            performLightHaptic(v);
            requestScan(type);
        });
    }

    private void bindActions() {
        findViewById(R.id.core_recovery_folder).setOnClickListener(v -> {
            if (storageAccessController.hasStorageAccess()) startActivity(new Intent(this, FileBrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            else askForAccess(StorageAction.FILES, null, false);
        });
        findViewById(R.id.core_recovery_trash).setOnClickListener(v -> {
            if (!storageAccessController.hasStorageAccess()) askForAccess(StorageAction.TRASH, null, false);
            else startActivity(new Intent(this, RecycleBinActivity.class));
        });
        findViewById(R.id.core_recovery_copies).setOnClickListener(v -> showVault());
        findViewById(R.id.scan_all_button).setOnClickListener(v -> requestScan(null));
        findViewById(R.id.recent_scans_card).setOnClickListener(v -> openResultsTab());
        findViewById(R.id.core_recovery_options).setOnClickListener(v -> showScanOptions());
        findViewById(R.id.stop_scan_button).setOnClickListener(v -> stopScan());
        resultsStatusFilterButton.setOnClickListener(v -> showStatusFilterSheet());
        filterTypeAll.setOnClickListener(v -> setTypeFilter(null));
        filterTypeImages.setOnClickListener(v -> setTypeFilter(RecoveryType.IMAGE));
        filterTypeVideos.setOnClickListener(v -> setTypeFilter(RecoveryType.VIDEO));
        filterTypeAudio.setOnClickListener(v -> setTypeFilter(RecoveryType.AUDIO));
        filterTypeDocuments.setOnClickListener(v -> setTypeFilter(RecoveryType.DOCUMENT));
        findViewById(R.id.select_all_button).setOnClickListener(v -> {
            recoveryState.setAllSelected(true);
            gridAdapter.notifyDataSetChanged();
            updateCounters();
        });
        findViewById(R.id.clear_selection_button).setOnClickListener(v -> {
            recoveryState.setAllSelected(false);
            gridAdapter.notifyDataSetChanged();
            updateCounters();
        });
        findViewById(R.id.recover_button).setOnClickListener(v -> recoverSelected());
        findViewById(R.id.rescan_button).setOnClickListener(v -> {
            if (experimentalMode && scanAllMode) {
                startExperimentalScanAll();
            } else if (scanAllMode) {
                startScanAll();
            } else if (experimentalMode && currentScanType != null) {
                startExperimentalScan(currentScanType);
            } else if (currentScanType != null) {
                startScan(currentScanType);
            } else {
                showPanel(Panel.HOME);
            }
        });
    }

    private void showVault() {
        View button = findViewById(R.id.core_recovery_copies);
        button.setEnabled(false);
        fileWorker.execute(() -> {
            try {
                List<TrashVault.SavedCopy> copies = TrashVault.savedCopies(getApplicationContext());
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    button.setEnabled(true);
                    if (copies.isEmpty()) {
                        GlassToast.makeText(this, R.string.core_recovery_emptyVault, GlassToast.LENGTH_SHORT).show();
                        return;
                    }
                    String[] labels = new String[copies.size()];
                    for (int i = 0; i < labels.length; i++) {
                        TrashVault.SavedCopy copy = copies.get(i);
                        labels[i] = copy.name + "\n" + getString(copy.verified
                                ? R.string.core_recovery_verified : R.string.core_recovery_raw);
                    }
                    new AlertDialog.Builder(this).setTitle(R.string.core_recovery_copies)
                            .setItems(labels, (dialog, which) -> confirmExport(copies.get(which)))
                            .setNegativeButton(android.R.string.cancel, null).show();
                });
            } catch (Exception unavailable) {
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    button.setEnabled(true);
                    GlassToast.makeText(this, R.string.core_recovery_vault_bad, GlassToast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void confirmExport(TrashVault.SavedCopy copy) {
        new AlertDialog.Builder(this).setTitle(copy.name).setMessage(R.string.core_recovery_vault_question)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.recycle_export, (dialog, which) -> {
                    if (!StorageAccessController.canExport(this)) {
                        askForAccess(StorageAction.GRANT_ONLY, null, false);
                        return;
                    }
                    fileWorker.execute(() -> {
                        String result;
                        try {
                            result = copy.export(getApplicationContext()).getAbsolutePath();
                        } catch (Exception failed) {
                            result = getString(R.string.core_recovery_vault_bad);
                        }
                        String message = result;
                        runOnUiThread(() -> {
                            if (!isDestroyed() && !isFinishing())
                                GlassToast.makeText(this, message, GlassToast.LENGTH_LONG).show();
                        });
                    });
                }).show();
    }

    private void refreshHome() {
        ScanHistoryStore.Snapshot snapshot = ScanHistoryStore.read(this);
        if (snapshot.hasScanHistory()) {
            CharSequence when = DateUtils.getRelativeTimeSpanString(
                    snapshot.lastScanTimeMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
            lastScanWhen.setText(getString(R.string.core_recovery_recent_details, when, snapshot.lastFoundCount));
            lastScanWhen.setVisibility(View.VISIBLE);
        } else {
            lastScanWhen.setVisibility(View.GONE);
        }
        updateCategoryCounts(snapshot);
        updateScanLabel();
    }

    private void updateScanLabel() {
        TextView label = findViewById(R.id.core_recovery_scan_label);
        label.setText(deepScan ? R.string.core_recovery_deep : R.string.scan_all_button);
        findViewById(R.id.scan_all_button).setContentDescription(
                getString(deepScan ? R.string.core_recovery_deep : R.string.core_recovery_scanAll));
    }

    private void showScanOptions() {
        if (scanOptions != null) return;
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        scanOptions = sheet;
        View content = getLayoutInflater().inflate(R.layout.sheet_recovery_options, null);
        sheet.setContentView(content);
        sheet.setOnDismissListener(dialog -> {
            if (scanOptions == sheet) scanOptions = null;
        });
        content.findViewById(R.id.core_recovery_close).setOnClickListener(v -> sheet.dismiss());
        androidx.appcompat.widget.SwitchCompat toggle = content.findViewById(R.id.core_recovery_deep);
        toggle.setChecked(deepScan);
        toggle.setOnCheckedChangeListener((button, enabled) -> {
            deepScan = enabled;
            updateScanLabel();
        });

        content.findViewById(R.id.fat_image_pick).setOnClickListener(v -> {
            sheet.dismiss();
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivityForResult(pick, REQUEST_IMAGE);
            } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                GlassToast.makeText(this, R.string.fat_image_missing, GlassToast.LENGTH_SHORT).show();
            }
        });
        TextView permission = content.findViewById(R.id.permission_banner);
        if (storageAccessController.hasStorageAccess()) {
            permission.setText(R.string.storage_permission_badge_on);
            permission.setTextColor(resolveColorRes(R.color.core_text));
            permission.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check_small, 0);
        } else {
            permission.setText(R.string.storage_permission_badge_off);
            permission.setOnClickListener(v -> {
                sheet.dismiss();
                askForAccess(StorageAction.GRANT_ONLY, null, false);
            });
        }
        sheet.show();
        View panel = sheet.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (panel != null) panel.setBackgroundColor(android.graphics.Color.TRANSPARENT);
    }

    private void updateCategoryCounts(ScanHistoryStore.Snapshot snapshot) {
        updateCategoryCount(findViewById(R.id.card_images), snapshot.countForType(RecoveryType.IMAGE));
        updateCategoryCount(findViewById(R.id.card_videos), snapshot.countForType(RecoveryType.VIDEO));
        updateCategoryCount(findViewById(R.id.card_audio), snapshot.countForType(RecoveryType.AUDIO));
        updateCategoryCount(findViewById(R.id.card_documents), snapshot.countForType(RecoveryType.DOCUMENT));
    }

    private void updateCategoryCount(View card, int count) {
        TextView countView = card.findViewById(R.id.category_count);
        countView.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        if (count > 0) countView.setText(getString(R.string.core_recovery_found, count));
    }

    private void startScan(RecoveryType type) {
        beginScan(false, false, type);
    }

    private void startScanAll() {
        beginScan(true, false, null);
    }

    private void startExperimentalScan(RecoveryType type) {
        beginScan(false, true, type);
    }

    private void startExperimentalScanAll() {
        beginScan(true, true, null);
    }

    private void requestScan(RecoveryType type) {
        if (working) return;
        boolean deep = deepScan;
        if (deep && getSharedPreferences(AboutActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(AboutActivity.KEY_DEEP_HINT, true)) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.core_recovery_deep)
                    .setMessage(R.string.core_recovery_warning)
                    .setPositiveButton(R.string.experimental_scan_confirm,
                            (dialog, button) -> beginScan(type == null, true, type))
                    .setNegativeButton(android.R.string.cancel, null).show();
        } else {
            beginScan(type == null, deep, type);
        }
    }

    private void beginScan(boolean allTypes, boolean experimental, RecoveryType type) {
        if (working) {
            return;
        }
        if (!storageAccessController.hasStorageAccess()) {
            askForAccess(StorageAction.SCAN, allTypes ? null : type, experimental);
            return;
        }
        scanAllMode = allTypes;
        experimentalMode = experimental;
        currentScanType = type;
        historyTicket++;
        historyLoaded = true;
        limitReached = false;
        cacheLimit = false;
        partialScan = false;
        currentTypeFilter = null;
        TextView stop = findViewById(R.id.stop_scan_button);
        stop.setEnabled(true);
        stop.setText(R.string.button_stop);
        RecoveryResultsSession.clear();
        recoveryState.clear();
        gridAdapter.resetPage();
        ScanHistoryStore.Snapshot history = ScanHistoryStore.read(this);
        int historicalEstimate = history.lastScannedCount > 0 ? history.lastScannedCount : 10_000;
        scanProgressTracker.reset(historicalEstimate);
        displayPhase = ScanProgressTracker.Phase.PREPARING;
        scanParticleView.setScanPath("");
        lastScannedCount = 0;
        lastFoundCount = 0;
        scanCurrentPathValue = "";
        pathExpanded = false;
        prepareExperimentalAlgorithmLog(type);
        showPanel(Panel.SCAN);
        progressHandler.removeCallbacks(progressTick);
        progressHandler.post(progressTick);
        if (experimental && allTypes) {
            recoveryCoordinator.startExperimentalScanAll();
        } else if (allTypes) {
            recoveryCoordinator.startScanAll();
        } else if (experimental) {
            recoveryCoordinator.startExperimentalScan(type);
        } else {
            recoveryCoordinator.startScan(type);
        }
    }

    private void recoverSelected() {
        if (working) {
            return;
        }
        List<RecoveryItem> selected = recoveryState.getSelectedItems();
        if (selected.isEmpty()) {
            GlassToast.makeText(this, R.string.no_files_selected, GlassToast.LENGTH_SHORT).show();
            return;
        }
        confirmRecovery(selected);
    }

    private void confirmRecovery(List<RecoveryItem> selected) {
        if (working) return;
        RecoveryBatch plan = new RecoveryBatch(this, selected);
        new AlertDialog.Builder(this).setTitle(R.string.core_recovery_title)
                .setMessage(getString(R.string.core_recovery_confirm, plan.system.size(), plan.copies.size()))
                .setPositiveButton(R.string.core_recovery_action, (dialog, index) -> {
                    if (working || !foreground || isFinishing() || isDestroyed()) return;
                    batch = plan;
                    markBatchWorking(true);
                    batch.attach(this);
                    batch.start();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void openPreview(RecoveryItem item, int position) {
        PreviewSession.setItems(recoveryState.getVisibleItems(), position);
        Intent intent = new Intent(this, PreviewActivity.class);
        intent.putExtra(PreviewActivity.EXTRA_PATH, item.path);
        intent.putExtra(PreviewActivity.EXTRA_NAME, item.name);
        intent.putExtra(PreviewActivity.EXTRA_TYPE, item.type.name());
        intent.putExtra(PreviewActivity.EXTRA_SUSPECTED_DELETED, item.suspectedDeleted);
        intent.putExtra(PreviewActivity.EXTRA_SOURCE_KIND, item.sourceKind.name());
        intent.putExtra(PreviewActivity.EXTRA_EXPECTED_LENGTH, item.size);
        intent.putExtra(PreviewActivity.EXTRA_CAN_RECOVER, item.recoverable);
        intent.putExtra(PreviewActivity.EXTRA_SESSION, PreviewSession.id());
        startActivityForResult(intent, REQUEST_RECOVERY_PREVIEW);
    }

    private void openRecoveryFolder() {
        fileWorker.execute(() -> {
            File folder = RecoveryOutputPaths.primaryDataRecoveryDir();
            runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) FileBrowserActivity.open(this, folder);
            });
        });
    }

    private void openResultsTab() {
        if (working) return;
        showPanel(Panel.RESULTS);
        if (historyLoaded) {
            refreshResultList();
            return;
        }
        if (RecoveryResultsSession.hasResults()) {
            applyHistory();
            recheckLoadedSources();
            return;
        }
        int id = ++historyTicket;
        resultsEmpty.setVisibility(View.VISIBLE);
        resultsEmptyMessage.setText(R.string.core_recovery_loading);
        findViewById(R.id.rescan_button).setVisibility(View.GONE);
        fileWorker.execute(() -> {
            RecoveryResultsStore.Snapshot snapshot = RecoveryResultsStore.read(getApplicationContext());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || working || id != historyTicket) return;
                if (snapshot != null && !RecoveryResultsSession.hasResults()) {
                    RecoveryResultsSession.saveFromItems(snapshot.items, snapshot.filter,
                            snapshot.scanType, snapshot.scanAllMode, snapshot.experimentalMode,
                            snapshot.scannedCount, snapshot.foundCount);
                }
                applyHistory();
            });
        });
    }

    private void refreshAccessIfChanged() {
        boolean granted = storageAccessController.hasStorageAccess();
        if (granted == hadStorageAccess || working) return;
        hadStorageAccess = granted;
        if (granted) refreshExportReport();
        if (historyLoaded) {
            recheckLoadedSources();
        } else if (resultsPanel.getVisibility() == View.VISIBLE) {
            openResultsTab();
        }
    }

    /** Check fresh bytes off the UI thread. Never merge a late permission result into a new scan. */
    private void recheckLoadedSources() {
        if (working || !historyLoaded || recoveryState.getAllCount() == 0) return;
        int ticket = ++historyTicket;
        List<RecoveryItem> source = new ArrayList<>(recoveryState.getAllItems());
        fileWorker.execute(() -> {
            List<RecoveryItem> checked = new ArrayList<>(source.size());
            for (RecoveryItem item : source) {
                if (ticket != historyTicket) return;
                checked.add(RecoveryCopier.checked(getApplicationContext(), item));
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || ticket != historyTicket || working
                        || PreviewSession.currentItem() != null || !recoveryState.getAllItems().equals(source)) return;
                for (int i = 0; i < checked.size(); i++) {
                    RecoveryItem item = checked.get(i);
                    item.selected = item.recoverable && source.get(i).selected;
                }
                RecoveryState.FilterMode filter = recoveryState.getFilter();
                recoveryState.clear();
                recoveryState.addAll(checked);
                recoveryState.setFilter(filter);
                recoveryState.setTypeFilter(currentTypeFilter);
                if (!partialScan) RecoveryResultsSession.saveFrom(recoveryState, currentScanType,
                        scanAllMode, experimentalMode, lastScannedCount, lastFoundCount);
                refreshResultList();
            });
        });
    }

    private void applyHistory() {
        historyLoaded = true;
        if (RecoveryResultsSession.hasResults()) {
            RecoveryResultsSession.restoreTo(recoveryState);
            scanAllMode = RecoveryResultsSession.isScanAllMode();
            experimentalMode = RecoveryResultsSession.isExperimentalMode();
            currentScanType = RecoveryResultsSession.getScanType();
            lastScannedCount = RecoveryResultsSession.getScannedCount();
            lastFoundCount = RecoveryResultsSession.getFoundCount();
        }
        refreshResultList();
    }

    private void refreshResultList() {
        gridAdapter.resetPage();
        styleStatusFilterButton();
        styleTypeFilterChips();
        updateResultsSummary();
        updateCounters();
    }

    private void setFilter(RecoveryState.FilterMode mode) {
        recoveryState.setFilter(mode);
        gridAdapter.resetPage();
        styleStatusFilterButton();
        styleTypeFilterChips();
        updateResultsSummary();
        updateCounters();
        updateEmptyState();
    }

    private void setTypeFilter(RecoveryType type) {
        currentTypeFilter = type;
        recoveryState.setTypeFilter(type);
        gridAdapter.resetPage();
        styleTypeFilterChips();
        updateResultsSummary();
        updateCounters();
        updateEmptyState();
    }

    private void styleTypeFilterChips() {
        RecoveryState.FilterMode statusFilter = recoveryState.getFilter();
        styleTypeChip(filterTypeAll, currentTypeFilter == null,
                getString(R.string.filter_all),
                recoveryState.countForFilter(statusFilter));
        styleTypeChip(filterTypeImages, currentTypeFilter == RecoveryType.IMAGE,
                getString(R.string.type_images),
                recoveryState.countByTypeForFilter(RecoveryType.IMAGE, statusFilter));
        styleTypeChip(filterTypeVideos, currentTypeFilter == RecoveryType.VIDEO,
                getString(R.string.type_videos),
                recoveryState.countByTypeForFilter(RecoveryType.VIDEO, statusFilter));
        styleTypeChip(filterTypeAudio, currentTypeFilter == RecoveryType.AUDIO,
                getString(R.string.type_audio),
                recoveryState.countByTypeForFilter(RecoveryType.AUDIO, statusFilter));
        styleTypeChip(filterTypeDocuments, currentTypeFilter == RecoveryType.DOCUMENT,
                getString(R.string.type_documents),
                recoveryState.countByTypeForFilter(RecoveryType.DOCUMENT, statusFilter));
    }

    private void styleTypeChip(TextView chip, boolean active, String label, int count) {
        chip.setText(getString(R.string.results_type_chip_format, label, count));
        chip.setBackgroundResource(active ? R.drawable.bg_results_chip_selected : R.drawable.bg_results_chip_unselected);
        chip.setTextColor(resolveColorRes(active ? R.color.brand_primary_dark : R.color.text_hint));
    }

    private void styleStatusFilterButton() {
        resultsStatusFilterButton.setText(getString(
                R.string.results_status_filter_value,
                labelForStatusFilter(recoveryState.getFilter())));
    }

    private String labelForStatusFilter(RecoveryState.FilterMode filter) {
        switch (filter) {
            case SYSTEM_TRASH: return getString(R.string.core_recovery_original);
            case DERIVATIVES: return getString(R.string.core_recovery_derivative);
            case FILES: return getString(R.string.core_recovery_device);
            case FRAGMENTS: return getString(R.string.core_recovery_slice);
            case INDEX_ONLY: return getString(R.string.core_recovery_clue);
            case RECOVERABLE: return getString(R.string.filter_recoverable);
            default: return getString(R.string.filter_all);
        }
    }

    private void showStatusFilterSheet() {
        RecoveryState.FilterMode[] modes = RecoveryState.FilterMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; ++i) {
            labels[i] = getString(R.string.results_status_filter_option_format,
                    labelForStatusFilter(modes[i]), recoveryState.countForFilter(modes[i]));
        }
        new AlertDialog.Builder(this).setTitle(R.string.core_recovery_source)
                .setSingleChoiceItems(labels, recoveryState.getFilter().ordinal(), (dialog, choice) -> {
                    dialog.dismiss();
                    setFilter(modes[choice]);
                }).show();
    }

    private void updateResultsSummary() {
        int restore = 0, copies = 0, traces = 0;
        for (RecoveryItem item : recoveryState.getVisibleItems()) {
            if (!item.recoverable) traces++;
            else if (MediaStoreTrashRestorer.isMediaStoreRestorable(item)) restore++;
            else copies++;
        }
        resultsSummaryScope.setText(getString(R.string.core_recovery_summary, restore, copies, traces));
        resultsSummaryDeleted.setVisibility(limitReached || partialScan || cacheLimit ? View.VISIBLE : View.GONE);
        resultsSummaryDeleted.setText(limitReached ? R.string.core_recovery_limit
                : partialScan ? R.string.core_recovery_stopped : R.string.core_recovery_parse_limit);
        updatePageLabel();
    }

    private void updatePageLabel() {
        int total = recoveryState.getVisibleCount();
        resultsCount.setVisibility(total < recoveryState.getAllCount() || gridAdapter.getItemCount() < total
                ? View.VISIBLE : View.GONE);
        resultsCount.setText(getString(R.string.core_recovery_more, gridAdapter.getItemCount(), recoveryState.getAllCount()));
    }

    private String currentScanLabel() {
        if (scanAllMode) {
            return getString(R.string.type_all);
        }
        if (currentScanType != null) {
            return getString(currentScanType.labelResId);
        }
        return getString(R.string.type_all);
    }

    private void updateCounters() {
        int selected = recoveryState.getSelectedCount();
        selectedCount.setText(getResources().getQuantityString(R.plurals.selected_count, selected, selected));
        selectionActionBar.setVisibility(selected > 0 ? View.VISIBLE : View.GONE);
        updateEmptyState();
    }

    private void updateEmptyState() {
        boolean empty = recoveryState.getVisibleCount() == 0;
        resultsEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        resultsGrid.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty) {
            boolean neverScanned = !RecoveryResultsSession.hasResults()
                    && !ScanHistoryStore.read(this).hasScanHistory();
            resultsEmptyMessage.setText(neverScanned
                    ? R.string.results_empty_never_scanned
                    : R.string.empty_results_title);
            findViewById(R.id.rescan_button).setVisibility(neverScanned ? View.GONE : View.VISIBLE);
        }
    }

    private void persistScanHistory() {
        ScanHistoryStore.saveScanResult(
                this,
                scanAllMode ? null : currentScanType,
                lastScannedCount,
                lastFoundCount,
                recoveryState.countByType(RecoveryType.IMAGE),
                recoveryState.countByType(RecoveryType.VIDEO),
                recoveryState.countByType(RecoveryType.AUDIO),
                recoveryState.countByType(RecoveryType.DOCUMENT)
        );
        refreshHome();
    }

    private void updateScanTitleForType(RecoveryType type, int typeIndex, int typeCount) {
    }

    private void prepareExperimentalAlgorithmLog(RecoveryType type) {
        ArrayList<AlgorithmStepAdapter.Row> rows = new ArrayList<>();
        List<RecoveryAlgorithm> algorithms = AlgorithmRegistry.runnableForMode(
                experimentalMode ? ScanMode.EXPERIMENTAL_ALL : ScanMode.DEFAULT, type);
        for (RecoveryAlgorithm algorithm : algorithms) {
            rows.add(new AlgorithmStepAdapter.Row(algorithm.id()));
        }
        algorithmStepAdapter.setRows(rows);
        runningAlgorithmId = null;
    }

    private void handleAlgorithmEvent(AlgorithmEvent event) {
        AlgorithmStepAdapter.Row row = algorithmStepAdapter.findRow(event.algorithmId);
        if (row == null) {
            row = new AlgorithmStepAdapter.Row(event.algorithmId);
        }
        switch (event.kind) {
            case ALGORITHM_START:
                row.status = AlgorithmStepAdapter.Status.RUNNING;
                row.processed = 0;
                row.found = 0;
                row.durationMs = 0L;
                runningAlgorithmId = event.algorithmId;
                break;
            case ALGORITHM_END:
                row.status = AlgorithmStepAdapter.Status.COMPLETED;
                row.processed = event.processed;
                row.found = event.found;
                row.durationMs = event.durationMs;
                runningAlgorithmId = null;
                break;
            case ALGORITHM_SKIPPED:
                row.status = AlgorithmStepAdapter.Status.SKIPPED;
                row.reason = null;
                break;
            case ALGORITHM_ERROR:
                row.status = AlgorithmStepAdapter.Status.ERROR;
                row.reason = null;
                runningAlgorithmId = null;
                break;
            default:
                break;
        }
        algorithmStepAdapter.upsertRow(row);
        if (event.kind == AlgorithmEvent.Kind.ALGORITHM_START) {
            algorithmLogList.scrollToPosition(algorithmStepAdapter.positionOf(row));
        }
    }

    private void handleAlgorithmProgress(String algorithmId, int processed, int found) {
        if (runningAlgorithmId == null || !runningAlgorithmId.equals(algorithmId)) {
            return;
        }
        AlgorithmStepAdapter.Row row = algorithmStepAdapter.findRow(runningAlgorithmId);
        if (row == null) {
            return;
        }
        row.processed = processed;
        row.found = found;
        row.status = AlgorithmStepAdapter.Status.RUNNING;
        algorithmStepAdapter.upsertRow(row);
    }

    private void saveCurrentResults() {
        if (partialScan) return;
        RecoveryResultsSession.saveFrom(recoveryState, currentScanType, scanAllMode,
                experimentalMode, lastScannedCount, lastFoundCount);
        RecoveryResultsStore.Snapshot snapshot = RecoveryResultsStore.snapshotOf(recoveryState,
                currentScanType, scanAllMode, experimentalMode, lastScannedCount, lastFoundCount);
        fileWorker.execute(() -> {
            if (!RecoveryResultsStore.write(getApplicationContext(), snapshot)) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) GlassToast.makeText(this,
                            R.string.core_recovery_unsaved, GlassToast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void finishScanUi(int scannedCount, int foundCount) {
        scanProgressTracker.onScanProgress(scannedCount);
        scanProgressTracker.complete();
        displayPhase = ScanProgressTracker.Phase.COMPLETE;
        lastScannedCount = scannedCount;
        lastFoundCount = foundCount;
        saveCurrentResults();
        updateScanProgressUi();
        progressHandler.removeCallbacks(progressTick);
        persistScanHistory();
        gridAdapter.notifyDataSetChanged();
        styleStatusFilterButton();
        styleTypeFilterChips();
        updateResultsSummary();
        updateCounters();
        showPanel(Panel.RESULTS);
    }

    private void updateScanProgressUi() {
        TextView checked = findViewById(R.id.core_recovery_checked);
        checked.setText(getString(R.string.core_recovery_checked, lastScannedCount));
        scanParticleView.setPercent(scanProgressTracker.getPhase() == ScanProgressTracker.Phase.COMPLETE ? 100 : -1);
        scanParticleView.setFoundCount(lastFoundCount);

        ScanProgressTracker.Phase phase = displayPhase;
        if (phase == ScanProgressTracker.Phase.PREPARING) {
            scanParticleView.setPhaseText(getString(R.string.scan_phase_preparing));
            return;
        }
        if (phase == ScanProgressTracker.Phase.COMPLETE) {
            scanParticleView.setPhaseText(getString(R.string.scan_phase_complete));
            return;
        }
        if (phase == ScanProgressTracker.Phase.MEDIASTORE) {
            scanParticleView.setPhaseText(getString(R.string.scan_phase_mediastore));
            return;
        }
        if (phase == ScanProgressTracker.Phase.CACHE) {
            scanParticleView.setPhaseText(getString(R.string.scan_phase_cache));
            return;
        }

        scanParticleView.setPhaseText(getString(R.string.scan_phase_scanning));
    }

    private void showPanel(Panel panel) {
        ((TextView) findViewById(R.id.core_recovery_title)).setText(panel == Panel.RESULTS
                ? R.string.results_title : R.string.core_recovery_title);
        findViewById(R.id.core_recovery_folder).setVisibility(panel == Panel.HOME ? View.VISIBLE : View.GONE);
        resultsStatusFilterButton.setVisibility(panel == Panel.RESULTS ? View.VISIBLE : View.GONE);
        homePanel.setVisibility(panel == Panel.HOME ? View.VISIBLE : View.GONE);
        scanPanel.setVisibility(panel == Panel.SCAN ? View.VISIBLE : View.GONE);
        resultsPanel.setVisibility(panel == Panel.RESULTS ? View.VISIBLE : View.GONE);
        if (scanParticleView != null) {
            if (panel == Panel.SCAN) {
                scanParticleView.start();
            } else {
                scanParticleView.stop();
            }
        }
    }

    private void performLightHaptic(View view) {
        if (view != null) {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
        }
    }

    private int resolveColorRes(int resId) {
        return getResources().getColor(resId, getTheme());
    }

    private RecoveryCoordinator.ScanCallback createCoordinatorCallback() {
        return new RecoveryCoordinator.ScanCallback() {
            @Override
            public void onWorkingChanged(boolean value) {
                working = value;
                findViewById(R.id.recover_button).setEnabled(!value);
            }

            @Override
            public void onPrepareProgress(int countedSoFar, String currentPath) {
                scanProgressTracker.onPrepareProgress(countedSoFar);
                if (currentPath != null && !currentPath.isEmpty()) {
                    scanParticleView.setScanPath(currentPath);
                }
            }

            @Override
            public void onPrepareComplete(int totalEntries) {
                scanProgressTracker.onPrepared(totalEntries);
                updateScanProgressUi();
            }

            @Override
            public void onScanTypeChanged(RecoveryType type, int typeIndex, int typeCount) {
                scanProgressTracker.beginType(typeIndex);
                updateScanTitleForType(type, typeIndex, typeCount);
                updateScanProgressUi();
            }

            @Override
            public void onScanPhaseChanged(ScanProgressTracker.Phase phase) {
                displayPhase = phase;
                if (phase == ScanProgressTracker.Phase.MEDIASTORE) {
                    scanProgressTracker.onMediaStorePhaseStart();
                } else if (phase == ScanProgressTracker.Phase.CACHE) {
                    scanProgressTracker.onCachePhaseStart(0);
                }
                updateScanProgressUi();
            }

            @Override
            public void onPhaseProgress(ScanProgressTracker.Phase phase, int processedCount) {
                if (phase == ScanProgressTracker.Phase.MEDIASTORE) {
                    scanProgressTracker.onMediaStoreProgress(processedCount);
                } else if (phase == ScanProgressTracker.Phase.CACHE) {
                    scanProgressTracker.onCacheProgress(processedCount);
                }
                updateScanProgressUi();
            }

            @Override
            public void onProgress(int scannedCount, int foundCount, String currentPath) {
                lastScannedCount = scannedCount;
                lastFoundCount = Math.max(lastFoundCount, foundCount);
                scanProgressTracker.onScanProgress(scannedCount);
                if (currentPath != null && !currentPath.isEmpty()) {
                    scanParticleView.setScanPath(currentPath);
                }
                updateScanProgressUi();
            }

            @Override
            public void onAlgorithmEvent(AlgorithmEvent event) {
                if (event.kind == AlgorithmEvent.Kind.ALGORITHM_PARTIAL) cacheLimit = true;
                handleAlgorithmEvent(event);
            }

            @Override
            public void onAlgorithmProgress(String algorithmId, int processed, int found) {
                handleAlgorithmProgress(algorithmId, processed, found);
            }

            @Override
            public void onItemsBatch(List<RecoveryItem> items) {
                recoveryState.addAll(items);
                lastFoundCount = recoveryState.getAllCount();
            }

            @Override
            public void onResultLimitReached() {
                limitReached = true;
            }

            @Override
            public void onScanInterrupted(boolean cancelled) {
                partialScan = recoveryState.getAllCount() > 0;
                historyLoaded = partialScan;
                progressHandler.removeCallbacks(progressTick);
                gridAdapter.resetPage();
                showPanel(recoveryState.getAllCount() == 0 ? Panel.HOME : Panel.RESULTS);
                styleStatusFilterButton();
                styleTypeFilterChips();
                updateResultsSummary();
                updateCounters();
                GlassToast.makeText(MainActivity.this, cancelled
                        ? R.string.core_recovery_stopped : R.string.core_recovery_error,
                        GlassToast.LENGTH_LONG).show();
            }

            @Override
            public void onScanComplete(int scannedCount, int foundCount) {
                lastScannedCount = scannedCount;
                lastFoundCount = foundCount;
                finishScanUi(lastScannedCount, lastFoundCount);
            }

            @Override
            public void onRecoverProgress(int successCount, int failedCount) {
                // Keep results visible during recovery.
            }

            @Override
            public void onRecoverComplete(int successCount, int failedCount, File lastOutput) {
                Intent intent = new Intent(MainActivity.this, RecoverCompleteActivity.class);
                intent.putExtra(RecoverCompleteActivity.EXTRA_SUCCESS, successCount);
                intent.putExtra(RecoverCompleteActivity.EXTRA_FAILED, failedCount);
                intent.putExtra(RecoverCompleteActivity.EXTRA_OUTPUT_PATH, lastOutput == null
                        ? RecoveryOutputPaths.primaryDisplayPath()
                        : lastOutput.getParent());
                startActivity(intent);
            }
        };
    }

    private enum Panel {
        HOME,
        SCAN,
        RESULTS
    }
}
