package com.example.cleanrecovery.recovery;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

public final class RecoveryState {
    static final int MAX_ITEMS = 50_000;

    public enum FilterMode {
        ALL,
        /** Data verified on device — restore or copy will work. */
        RECOVERABLE,
        /** Index/metadata only — the bytes are gone from the device. */
        INDEX_ONLY,
        SYSTEM_TRASH,
        FILES,
        DERIVATIVES,
        FRAGMENTS
    }

    private final ArrayList<RecoveryItem> allItems = new ArrayList<>();
    private final ArrayList<RecoveryItem> visibleItems = new ArrayList<>();
    private final RecoveryDeduper deduper = new RecoveryDeduper();
    private FilterMode currentFilter = FilterMode.ALL;
    private RecoveryType typeFilter;

    public void clear() {
        allItems.clear();
        visibleItems.clear();
        deduper.clear();
        currentFilter = FilterMode.ALL;
        typeFilter = null;
    }

    public boolean addAll(Collection<RecoveryItem> items) {
        if (items == null || items.isEmpty()) {
            return false;
        }

        int added = 0;
        for (RecoveryItem item : items) {
            if (allItems.size() >= MAX_ITEMS) {
                break;
            }
            if (deduper.isDuplicate(item)) {
                continue;
            }
            allItems.add(item);
            if (matchesFilter(item)) {
                visibleItems.add(item);
            }
            added++;
        }
        return added > 0;
    }

    public void setFilter(FilterMode filter) {
        currentFilter = filter;
        rebuildVisibleItems();
    }

    public FilterMode getFilter() {
        return currentFilter;
    }

    public void setTypeFilter(RecoveryType type) {
        typeFilter = type;
        rebuildVisibleItems();
    }

    public RecoveryType getTypeFilter() {
        return typeFilter;
    }

    public List<RecoveryItem> getVisibleItems() {
        return visibleItems;
    }

    public List<RecoveryItem> getAllItems() {
        return Collections.unmodifiableList(allItems);
    }

    public int countByType(RecoveryType type) {
        int count = 0;
        for (RecoveryItem item : allItems) {
            if (item.type == type) {
                count++;
            }
        }
        return count;
    }

    public int countByTypeForFilter(RecoveryType type, FilterMode filter) {
        int count = 0;
        for (RecoveryItem item : allItems) {
            if (item.type == type && matchesStatusFilter(item, filter)) {
                count++;
            }
        }
        return count;
    }

    public int countForFilter(FilterMode filter) {
        int count = 0;
        for (RecoveryItem item : allItems) {
            if (matchesStatusFilter(item, filter)) {
                count++;
            }
        }
        return count;
    }

    public int countRecoverable() {
        int count = 0;
        for (RecoveryItem item : allItems) {
            if (item.recoverable) {
                count++;
            }
        }
        return count;
    }

    public int countIndexOnly() {
        int count = 0;
        for (RecoveryItem item : allItems) {
            if (!item.recoverable) {
                count++;
            }
        }
        return count;
    }

    public int getAllCount() {
        return allItems.size();
    }

    public int getVisibleCount() {
        return visibleItems.size();
    }

    public int getSelectedCount() {
        int selected = 0;
        for (RecoveryItem item : visibleItems) {
            if (item.recoverable && item.selected) {
                selected++;
            }
        }
        return selected;
    }

    public List<RecoveryItem> getSelectedItems() {
        ArrayList<RecoveryItem> selected = new ArrayList<>();
        for (RecoveryItem item : visibleItems) {
            if (item.recoverable && item.selected) {
                selected.add(item);
            }
        }
        return selected;
    }

    public void setAllSelected(boolean selected) {
        for (RecoveryItem item : selected ? visibleItems : allItems) {
            if (!selected || item.recoverable) {
                item.selected = selected;
            }
        }
    }

    /**
     * Drop items that were restored (or otherwise processed) so they no longer
     * appear in results. Returns how many were removed.
     */
    public int removeAll(Collection<RecoveryItem> targets) {
        if (targets == null || targets.isEmpty()) {
            return 0;
        }
        java.util.HashSet<RecoveryItem> targetSet = new java.util.HashSet<>(targets);
        int before = allItems.size();
        // RecoveryItem uses identity equality — items here are the same objects
        // the caller holds.
        allItems.removeAll(targetSet);
        rebuildVisibleItems();
        return before - allItems.size();
    }

    public int getDuplicateSkipCount() {
        return deduper.getDuplicateCount();
    }

    public boolean matchesFilter(RecoveryItem item) {
        if (typeFilter != null && item.type != typeFilter) {
            return false;
        }
        return matchesStatusFilter(item, currentFilter);
    }

    public static FilterMode evidence(RecoveryItem item) {
        if (!item.recoverable) return FilterMode.INDEX_ONLY;
        switch (item.sourceKind) {
            case MEDIASTORE_TRASH:
                return item.path != null && item.path.startsWith("content://") ? FilterMode.SYSTEM_TRASH : FilterMode.FILES;
            case GENERIC_THUMBNAIL:
            case OEM_GALLERY_CACHE:
            case KNOWN_CACHE_BLOB:
                return FilterMode.DERIVATIVES;
            case CARVED_FROM_KNOWN_BLOB:
            case OFFLINE_CARVE:
                return FilterMode.FRAGMENTS;
            default:
                return FilterMode.FILES;
        }
    }

    private boolean matchesStatusFilter(RecoveryItem item, FilterMode filter) {
        if (filter == FilterMode.RECOVERABLE) {
            return item.recoverable;
        }
        return filter == null || filter == FilterMode.ALL || evidence(item) == filter;
    }

    private void rebuildVisibleItems() {
        visibleItems.clear();
        for (RecoveryItem item : allItems) {
            if (matchesFilter(item)) {
                visibleItems.add(item);
            }
        }
    }
}
