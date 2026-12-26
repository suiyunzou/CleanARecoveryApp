package com.example.cleanrecovery.download;

import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure metadata/selection layer. Never interprets user text as command arguments. */
public final class YtDlpMedia {
    public final String title;
    final String mediaId;
    public final double durationSeconds;
    public final List<Choice> videos;
    public final List<Choice> audios;

    public static final class Choice {
        public final String selector, label, format;
        public final int height;
        public final boolean audioOnly;
        /** Includes a separate audio track when the selector asks for one. */
        public final long sourceBytes;
        final long exactBytes;
        final String rateField;
        public final boolean incompleteSize;
        Choice(String selector, String label, int height, boolean audioOnly) {
            this(selector, label, height, audioOnly, "");
        }
        Choice(String selector, String label, int height, boolean audioOnly, String format) {
            this(selector, label, height, audioOnly, format, 0, true, 0, "");
        }
        Choice(String selector, String label, int height, boolean audioOnly, String format,
               long sourceBytes, boolean incompleteSize, long exactBytes, String rateField) {
            this.selector = selector; this.label = label; this.height = height; this.audioOnly = audioOnly;
            this.format = format;
            this.sourceBytes = Math.max(0, sourceBytes);
            this.incompleteSize = incompleteSize || sourceBytes <= 0;
            this.exactBytes = Math.max(0, exactBytes);
            this.rateField = rateField;
        }
        private static final String PARTNER = ":paired@";

        // The format fingerprint is also recorded as the requested selection in older journals.
        // Preserve it as a single value so a changed audio partner invalidates the entire pair.
        private static String pair(JSONObject audio) {
            return PARTNER + audio.optString("format_id") + ":" + Math.max(0, audio.optLong("filesize"))
                    + ":" + (audio.optDouble("abr", 0) > 0 ? "abr" : "tbr") + ":" + dimensions(audio);
        }

        Choice companion() {
            int at = format.indexOf(PARTNER);
            if (!selector.endsWith("+bestaudio") || at < 0) return null;
            String[] fields = format.substring(at + PARTNER.length()).split(":", 4);
            if (fields.length != 4 || !fields[0].matches("[A-Za-z0-9_.-]+")
                    || !fields[1].matches("[0-9]+") || fields[3].split(":", -1).length < 11)
                throw new IllegalArgumentException("请重新选择可用音轨");
            return new Choice(fields[0], "", 0, true, fields[3], 0, true, Long.parseLong(fields[1]), fields[2]);
        }

        /** Filter the engine's fresh extraction in the same request, before it opens an old .part. */
        String guardedSelector() {
            boolean separate = selector.endsWith("+bestaudio");
            String id = separate ? selector.substring(0, selector.indexOf('+')) : selector;
            if (!id.matches("[A-Za-z0-9_.-]+")) throw new IllegalArgumentException("请重新选择格式");
            // yt-dlp casts an unquoted numeric filter to float, but format_id is always a string.
            StringBuilder filter = new StringBuilder("best*[format_id=\"").append(id).append("\"]");
            if (height > 0) filter.append("[height=").append(height).append(']');
            if (exactBytes > 0) filter.append("[filesize=").append(exactBytes).append(']');
            String[] attr = format.split(":", -1);
            if (attr.length >= 8) {
                if (attr[0].matches("[1-9][0-9]*")) filter.append("[width=").append(attr[0]).append(']');
                if (attr[2].matches("[0-9]+([.][0-9]+)?") && Double.parseDouble(attr[2]) > 0)
                    filter.append("[fps=").append(attr[2]).append(']');
                String[] keys = {"ext", "vcodec", "acodec", "language", "dynamic_range"};
                for (int index = 0; index < keys.length; index++) {
                    String value = attr[3 + index];
                    if (!"null".equals(value) && value.matches("[A-Za-z0-9_.-]+"))
                        filter.append('[').append(keys[index]).append("=\"").append(value).append("\"]");
                }
                if (audioOnly && attr.length >= 11) {
                    if (attr[9].matches("[1-9][0-9]*")) filter.append("[audio_channels=").append(attr[9]).append(']');
                    if (attr[10].matches("[1-9][0-9]*")) filter.append("[asr=").append(attr[10]).append(']');
                }
                if (audioOnly && attr.length >= 11 && attr[8].matches("audio@[1-9][0-9]*")
                        && ("abr".equals(rateField) || "tbr".equals(rateField))) {
                    long rate = Long.parseLong(attr[8].substring(6));
                    filter.append('[').append(rateField).append('>').append(rate - 1).append(']')
                            .append('[').append(rateField).append('<').append(rate + 1).append(']');
                }
            }
            if (!separate) return filter.toString();
            Choice audio = companion();
            return filter.append('+').append(audio == null ? "bestaudio" : audio.guardedSelector()).toString();
        }

        boolean sameFormat(Choice next) {
            return selector.equals(next.selector) && audioOnly == next.audioOnly && height == next.height
                    && (exactBytes == 0 || exactBytes == next.exactBytes)
                    && (format.isEmpty() || format.equals(next.format)
                    || audioOnly && !format.contains(":audio@") && next.format.startsWith(format + ":audio@"));
        }
    }

    private YtDlpMedia(String title, List<Choice> videos, List<Choice> audios, double durationSeconds, String mediaId) {
        this.title = title;
        this.mediaId = mediaId.matches("[A-Za-z0-9_.-]{1,128}") && !"null".equals(mediaId) ? mediaId : "";
        this.durationSeconds = durationSeconds;
        this.videos = Collections.unmodifiableList(videos);
        this.audios = Collections.unmodifiableList(audios);
    }

    /** Persist selections only, never signed stream URLs or cookies. */
    public JSONObject toJson() throws Exception {
        JSONObject json = new JSONObject().put("title", title).put("duration", durationSeconds).put("mediaId", mediaId);
        JSONArray choices = new JSONArray();
        for (List<Choice> list : java.util.Arrays.asList(videos, audios)) for (Choice c : list)
            choices.put(new JSONObject().put("selector", c.selector).put("label", c.label).put("height", c.height)
                    .put("audio", c.audioOnly).put("format", c.format)
                    .put("sourceBytes", c.sourceBytes).put("incompleteSize", c.incompleteSize)
                    .put("exactBytes", c.exactBytes).put("rateField", c.rateField));
        return json.put("choices", choices);
    }
    public static YtDlpMedia restore(JSONObject json) throws Exception {
        List<Choice> videos = new ArrayList<>(), audios = new ArrayList<>();
        JSONArray choices = json.getJSONArray("choices");
        for (int i = 0; i < choices.length(); i++) {
            JSONObject c = choices.getJSONObject(i);
            String selector = c.getString("selector");
            if (!selector.matches("[A-Za-z0-9_.-]+(\\+bestaudio)?")) throw new IllegalArgumentException("Invalid saved format");
            Choice choice = new Choice(selector, c.getString("label"), c.getInt("height"), c.getBoolean("audio"),
                    c.optString("format"), c.optLong("sourceBytes"), c.optBoolean("incompleteSize", true),
                    c.optLong("exactBytes"), c.optString("rateField"));
            (choice.audioOnly ? audios : videos).add(choice);
        }
        if (videos.isEmpty() && audios.isEmpty()) throw new IllegalArgumentException("未保存可选格式");
        return new YtDlpMedia(json.getString("title"), videos, audios, json.optDouble("duration", 0), json.optString("mediaId"));
    }

    public static String normalizeUrl(String input) {
        String value = input == null ? "" : input.trim();
        Matcher match = Pattern.compile("https?://[^\\s<>\\\"，。！）】]+", Pattern.CASE_INSENSITIVE).matcher(value);
        if (match.find()) value = match.group();
        else if (!value.contains("://") && !value.contains(" ")) value = "https://" + value;
        while (value.endsWith(")") || value.endsWith("。")) value = value.substring(0, value.length() - 1);
        try {
            URI uri = new URI(value);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || !uri.getHost().contains(".") || uri.getUserInfo() != null)
                throw new IllegalArgumentException();
            return uri.toASCIIString();
        } catch (Exception error) { throw new IllegalArgumentException("请输入有效的视频链接，也可以粘贴分享文案"); }
    }

    /** Per-link feedback belongs to the draft, not to the transferable batch. */
    public static final class Input {
        public final List<String> urls = new ArrayList<>();
        public final List<String> notices = new ArrayList<>();
        private boolean overflow;
    }
    private static final Pattern LINK = Pattern.compile(
            "(?i)(?:https?://|(?<![\\w@.:/])[a-z][a-z0-9+.-]{0,20}://)[^\\s<>\\\"，。！？；、（）【】《》“”]*"
            + "|(?<![\\w@.:/])(?:[a-z0-9_-]{1,63}\\.){1,32}[a-z]{2,63}\\b(?:[:/?#][^\\s<>\\\"，。！？；、（）【】《》“”]*)?");

    public static Input parseInput(String input) {
        Input result = new Input();
        String text = input == null ? "" : input.trim();
        int number = 0;
        for (String line : text.split("\\r?\\n")) {
            Matcher links = LINK.matcher(line.replaceAll("(?i)[,;](?=https?://)", " "));
            boolean found = false;
            while (links.find()) {
                found = true;
                String token = links.group().replaceAll("[.,;!\\])]+$", "");
                String prefix = "第 " + (++number) + " 条";
                try {
                    String url = normalizeUrl(token);
                    if (result.urls.contains(url)) result.notices.add(prefix + "重复，已合并");
                    else if (result.urls.size() >= 20) {
                        result.overflow = true;
                        result.notices.add(prefix + "超出 20 条，请另建一批");
                    } else result.urls.add(url);
                } catch (IllegalArgumentException invalid) {
                    result.notices.add(prefix + "链接无效，已跳过");
                }
            }
            if (!found && !line.trim().isEmpty()) result.notices.add("第 " + (++number) + " 条未识别到链接");
        }
        return result;
    }

    public static List<String> normalizeUrls(String input) {
        Input parsed = parseInput(input);
        if (parsed.overflow) throw new IllegalArgumentException("每批最多 20 个链接，请分批添加");
        if (parsed.urls.isEmpty()) throw new IllegalArgumentException("请输入有效的视频链接，也可以粘贴分享文案");
        return Collections.unmodifiableList(parsed.urls);
    }

    public static YtDlpMedia parse(String json) throws Exception {
        JSONObject info = new JSONObject(json);
        if (info.has("entries")) throw new IllegalArgumentException("请粘贴单个视频链接，暂不下载整个合集");
        if (info.optBoolean("is_live")) throw new IllegalArgumentException("暂不支持正在直播的链接");
        JSONArray formats = info.optJSONArray("formats");
        if (formats == null) formats = new JSONArray().put(info);
        List<JSONObject> usable = new ArrayList<>();
        double duration = info.optDouble("duration", 0);
        long audioBytes = 0;
        boolean hasAudio = false, unknownAudio = false;
        List<JSONObject> audioTracks = new ArrayList<>();
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.getJSONObject(i);
            String id = f.optString("format_id");
            if (!id.matches("[A-Za-z0-9_.-]+") || f.optBoolean("has_drm") || f.optString("url").isEmpty()) continue;
            String protocol = f.optString("protocol");
            if (protocol.contains("mhtml") || "images".equals(f.optString("ext"))) continue;
            usable.add(f);
            if ("none".equals(f.optString("vcodec")) && codec(f, "acodec")) {
                hasAudio = true;
                audioTracks.add(f);
                // If there is no reliable partner, budget the largest eligible track.
                long bytes = estimatedBytes(f, duration);
                unknownAudio |= bytes == 0;
                audioBytes = Math.max(audioBytes, bytes);
            }
        }
        JSONObject partner = selectedAudio(info.optJSONArray("requested_formats"), audioTracks);
        if (partner != null) {
            audioBytes = estimatedBytes(partner, duration);
            unknownAudio = audioBytes == 0;
        }
        // Keep the best bitrate for each resolution/codec/fps, while retaining codec alternatives.
        Map<String, JSONObject> grouped = new LinkedHashMap<>();
        for (JSONObject f : usable) {
            String key = dimensions(f);
            if (!codec(f, "vcodec") && codec(f, "acodec")) {
                long rate = audioBitrate(f);
                if (rate <= 0) key += ":unknown:" + f.optString("format_id");
            }
            JSONObject previous = grouped.get(key);
            if (previous == null || sourceRank(f) > sourceRank(previous)
                    || sourceRank(f) == sourceRank(previous) && f.optDouble("tbr", 0) > previous.optDouble("tbr", 0)) grouped.put(key, f);
        }
        List<Choice> videos = new ArrayList<>(), audios = new ArrayList<>();
        for (JSONObject f : grouped.values()) {
            boolean video = codec(f, "vcodec"), audio = codec(f, "acodec");
            if (!video && !audio) continue;
            String id = f.getString("format_id"), ext = f.optString("ext", "");
            int height = f.optInt("height");
            double fps = f.optDouble("fps", 0);
            long bytes = estimatedBytes(f, duration);
            if (video) {
                if (!audio && !hasAudio) continue; // Never offer an accidentally silent download.
                String selector = id + (audio ? "" : "+bestaudio");
                int width = f.optInt("width");
                String note = f.optString("format_note", "").trim();
                if (note.isEmpty() || "null".equalsIgnoreCase(note)) note = "分辨率未知";
                String label = (width > 0 && height > width ? width + "×" + height
                        : height > 0 ? height + "p" : note)
                        + (fps > 0 ? " " + (fps == (int) fps ? String.valueOf((int) fps) : String.valueOf(fps)) + "fps" : "") + " · " + ext
                        + attribute(f, "vcodec") + (audio ? attribute(f, "acodec") : "")
                        + attribute(f, "language") + attribute(f, "dynamic_range")
                        + (width > 0 && height > 0 && height <= width ? " · " + width + "×" + height : "")
                        + (audio ? "" : " · 含音轨")
                        + ("absent".equals(f.optString("shu_watermark")) ? " · 无水印" : "");
                long total = audio ? bytes : YtDlpSpace.add(bytes, audioBytes);
                boolean incomplete = bytes <= 0 || !audio && unknownAudio;
                String identity = dimensions(f) + (!audio && partner != null ? Choice.pair(partner) : "");
                videos.add(new Choice(selector, label + size(total, incomplete), height, false, identity, total, incomplete,
                        f.optLong("filesize"), ""));
            } else {
                long bitrate = audioBitrate(f);
                String label = ext + (bitrate > 0 ? " · " + bitrate + " kbps" : "") + size(bytes, bytes == 0);
                audios.add(new Choice(id, label + attribute(f, "language") + attribute(f, "acodec"),
                        0, true, dimensions(f), bytes, bytes == 0, f.optLong("filesize"),
                        f.optDouble("abr", 0) > 0 ? "abr" : "tbr"));
            }
        }
        videos.sort(Comparator.comparingInt((Choice c) -> c.height).reversed());
        audios.sort(Comparator.comparingLong((Choice c) -> c.sourceBytes).reversed());
        if (videos.isEmpty() && audios.isEmpty()) throw new IllegalArgumentException("未找到可下载的音视频，请换用公开链接或更新下载引擎");
        return new YtDlpMedia(info.optString("title", "媒体"), videos, audios, duration, info.optString("id"));
    }

    private static JSONObject selectedAudio(JSONArray requested, List<JSONObject> audioTracks) {
        if (audioTracks.size() == 1) return audioTracks.get(0);
        if (requested == null) return null;
        JSONObject selected = null;
        for (int i = 0; i < requested.length(); i++) {
            JSONObject item = requested.optJSONObject(i);
            if (item == null || !"none".equals(item.optString("vcodec"))) continue;
            for (JSONObject track : audioTracks) {
                if (!track.optString("format_id").equals(item.optString("format_id"))) continue;
                if (selected != null) return null;
                selected = track;
            }
        }
        return selected;
    }

    private static String dimensions(JSONObject f) {
        String key = f.optInt("width") + ":" + f.optInt("height") + ":" + f.optDouble("fps", 0)
                + ":" + f.optString("ext") + ":" + f.optString("vcodec") + ":" + f.optString("acodec")
                + ":" + f.optString("language") + ":" + f.optString("dynamic_range");
        if (!codec(f, "vcodec") && codec(f, "acodec")) {
            key += ":audio@" + audioBitrate(f) + ":" + f.optInt("audio_channels") + ":" + f.optInt("asr");
        }
        return key;
    }

    private static String attribute(JSONObject f, String key) {
        String item = f.optString(key, "");
        return item.isEmpty() || "null".equals(item) ? "" : " · " + item;
    }

    private static boolean codec(JSONObject f, String key) {
        // yt-dlp uses explicit "none" for an absent track. Missing/null means unknown,
        // which is normal for direct MP4 and HLS media playlists without CODECS metadata.
        return !"none".equals(f.optString(key, ""));
    }
    private static int sourceRank(JSONObject format) {
        String mark = format.optString("shu_watermark");
        return "absent".equals(mark) ? 1 : "present".equals(mark) ? -1 : 0;
    }
    private static long audioBitrate(JSONObject format) {
        double abr = format.optDouble("abr", 0);
        return Math.round(abr > 0 ? abr : format.optDouble("tbr", 0));
    }
    private static long estimatedBytes(JSONObject f, double duration) {
        long bytes = f.optLong("filesize");
        if (bytes <= 0) bytes = f.optLong("filesize_approx");
        if (bytes > 0) return bytes;
        double kbps = f.optDouble("tbr", 0);
        if (kbps <= 0) kbps = Math.max(0, f.optDouble("abr", 0)) + Math.max(0, f.optDouble("vbr", 0));
        return duration > 0 && kbps > 0 ? (long) Math.ceil(duration * kbps * 125d) : 0;
    }
    private static String size(long bytes, boolean incomplete) {
        return incomplete ? " · 大小未知" : String.format(Locale.ROOT, " · 约 %.1f MB", bytes / 1048576d);
    }
}
