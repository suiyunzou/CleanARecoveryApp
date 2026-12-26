package com.example.cleanrecovery.recovery;

import android.content.Context;

import android.util.AtomicFile;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class RecoveryResultsStore {
    private static final String FILE_NAME = "latest_recovery_results.json";
    private static final int VERSION = 1;

    public static final class Snapshot {
        public final List<RecoveryItem> items;
        public final RecoveryState.FilterMode filter;
        public final RecoveryType scanType;
        public final boolean scanAllMode;
        public final boolean experimentalMode;
        public final int scannedCount;
        public final int foundCount;

        Snapshot(
                List<RecoveryItem> items,
                RecoveryState.FilterMode filter,
                RecoveryType scanType,
                boolean scanAllMode,
                boolean experimentalMode,
                int scannedCount,
                int foundCount
        ) {
            this.items = items;
            this.filter = filter;
            this.scanType = scanType;
            this.scanAllMode = scanAllMode;
            this.experimentalMode = experimentalMode;
            this.scannedCount = scannedCount;
            this.foundCount = foundCount;
        }
    }

    private RecoveryResultsStore() {
    }

    public static void saveFrom(
            Context context,
            RecoveryState state,
            RecoveryType type,
            boolean allTypes,
            boolean experimental,
            int scanned,
            int found
    ) {
        write(context, snapshotOf(state, type, allTypes, experimental, scanned, found));
    }

    public static Snapshot snapshotOf(RecoveryState state, RecoveryType type, boolean allTypes,
                                      boolean experimental, int scanned, int found) {
        return new Snapshot(new ArrayList<>(state.getAllItems()), state.getFilter(), type,
                allTypes, experimental, scanned, found);
    }

    private static final long MAX_BYTES = 64L * 1024 * 1024;

    /** Retains the existing v1 document, writing one item at a time to a new file. */
    public static synchronized boolean write(Context context, Snapshot snapshot) {
        AtomicFile file = new AtomicFile(resultsFile(context));
        FileOutputStream output = null;
        try {
            output = file.startWrite();
            JsonWriter writer = new JsonWriter(new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8)));
            writer.beginObject();
            writer.name("version").value(VERSION);
            writer.name("filter").value(snapshot.filter.name());
            writer.name("scanType").value(snapshot.scanType == null ? null : snapshot.scanType.name());
            writer.name("scanAllMode").value(snapshot.scanAllMode);
            writer.name("experimentalMode").value(snapshot.experimentalMode);
            writer.name("scannedCount").value(snapshot.scannedCount);
            writer.name("foundCount").value(snapshot.foundCount);
            writer.name("items").beginArray();
            for (RecoveryItem item : snapshot.items) {
                writer.beginObject();
                writer.name("type").value(item.type.name());
                writer.name("name").value(item.name);
                writer.name("path").value(item.path);
                writer.name("size").value(item.size);
                writer.name("modifiedAt").value(item.modifiedAt);
                writer.name("width").value(item.width);
                writer.name("height").value(item.height);
                writer.name("suspectedDeleted").value(item.suspectedDeleted);
                writer.name("sourceKind").value(item.sourceKind.name());
                if (item.sourceFilePath != null) writer.name("sourceFilePath").value(item.sourceFilePath);
                if (item.expectedSha256 != null) writer.name("sha256").value(item.expectedSha256);
                writer.name("recoverable").value(item.sourceEligible);
                writer.name("expiresAt").value(item.expiresAt);
                writer.endObject();
            }
            writer.endArray().endObject();
            writer.flush();
            if (output.getChannel().size() > MAX_BYTES) throw new IOException("Snapshot size limit");
            file.finishWrite(output);
            return true;
        } catch (RuntimeException | IOException failed) {
            if (output != null) file.failWrite(output);
            return false;
        }
    }

    public static synchronized Snapshot read(Context context) {
        AtomicFile file = new AtomicFile(resultsFile(context));
        try (FileInputStream input = file.openRead();
             JsonReader reader = new JsonReader(new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)))) {
            if (input.getChannel().size() > MAX_BYTES) return null;
            ArrayList<RecoveryItem> items = new ArrayList<>();
            JSONObject root = new JSONObject();
            boolean sawItems = false;
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!"items".equals(key)) {
                    readField(reader, key, root);
                    continue;
                }
                if (sawItems) return null;
                sawItems = true;
                reader.beginArray();
                while (reader.hasNext()) {
                    if (items.size() >= RecoveryState.MAX_ITEMS) return null;
                    JSONObject row = new JSONObject();
                    reader.beginObject();
                    while (reader.hasNext()) readField(reader, reader.nextName(), row);
                    reader.endObject();
                    RecoveryItem item = itemFromJson(row);
                    if (item != null) items.add(RecoveryCopier.checked(context, item));
                }
                reader.endArray();
            }
            reader.endObject();
            if (!sawItems || root.optInt("version", VERSION) != VERSION
                    || reader.peek() != JsonToken.END_DOCUMENT) return null;
            return new Snapshot(items,
                    parseFilter(root.optString("filter", RecoveryState.FilterMode.ALL.name())),
                    parseType(root.optString("scanType", "")),
                    root.optBoolean("scanAllMode", false),
                    root.optBoolean("experimentalMode", false),
                    root.optInt("scannedCount", 0),
                    root.optInt("foundCount", items.size()));
        } catch (RuntimeException | JSONException | IOException failed) {
            return null;
        }
    }

    private static void readField(JsonReader reader, String key, JSONObject fields)
            throws IOException, JSONException {
        if (fields.length() > 32) throw new IOException("Invalid field count");
        switch (reader.peek()) {
            case BOOLEAN: fields.put(key, reader.nextBoolean()); break;
            case STRING:
            case NUMBER:
                String value = reader.nextString();
                if (value.length() > 16384) throw new IOException("Invalid field length");
                fields.put(key, value);
                break;
            default: reader.skipValue();
        }
    }

    private static RecoveryItem itemFromJson(JSONObject object) {
        String path = object.optString("path", "");
        if (path.isEmpty()) {
            return null;
        }
        RecoveryType type = parseType(object.optString("type", ""));
        if (type == null) {
            return null;
        }
        String name = object.optString("name", new File(path).getName());
        RecoverySourceKind sourceKind = parseSourceKind(object.optString("sourceKind",
                RecoverySourceKind.VISIBLE_SHARED_FILE.name()));
        boolean recoverable = object.optBoolean("recoverable", true);
        long expiresAt = object.optLong("expiresAt", 0L);
        return new RecoveryItem(
                type,
                name,
                path,
                object.optLong("size", 0L),
                object.optLong("modifiedAt", 0L),
                object.optInt("width", 0),
                object.optInt("height", 0),
                object.optBoolean("suspectedDeleted", false),
                sourceKind,
                recoverable,
                expiresAt,
                object.optString("sourceFilePath", ""),
                object.optString("sha256", "")
        );
    }

    private static RecoveryType parseType(String name) {
        if (name == null || name.isEmpty() || "null".equals(name)) {
            return null;
        }
        try {
            return RecoveryType.valueOf(name);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static RecoveryState.FilterMode parseFilter(String name) {
        try {
            return RecoveryState.FilterMode.valueOf(name);
        } catch (IllegalArgumentException exception) {
            return RecoveryState.FilterMode.ALL;
        }
    }

    private static RecoverySourceKind parseSourceKind(String name) {
        try {
            return RecoverySourceKind.valueOf(name);
        } catch (IllegalArgumentException exception) {
            return RecoverySourceKind.VISIBLE_SHARED_FILE;
        }
    }

    private static File resultsFile(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), FILE_NAME);
    }
}
