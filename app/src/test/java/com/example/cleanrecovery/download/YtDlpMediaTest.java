package com.example.cleanrecovery.download;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class YtDlpMediaTest {
    @Test public void onlyCctvDirectFilesUseTheGenericExtractor() {
        assertTrue(YtDlpEngine.isCctvMp4("https://cdn.cctv.cn/video/file.mp4?quality=480"));
        assertTrue(YtDlpEngine.isCctvMp4("https://CDN.CCTV.COM:443/a.MP4"));
        for (String url : new String[] { "https://www.yangshipin.cn/video/home?vid=example",
                "https://tv.cctv.com/page.html?next=file.mp4", "https://cdn.cctv.cn/a.mp4/index.m3u8",
                "https://cdn.cctv.cn/a.mpd", "https://fakecctv.cn/test.mp4", "https://cdn.cctv.cn.example.org/v.mp4",
                "https://cdn.cctv.cn:8443/v.mp4", "http://cdn.cctv.cn/a.mp4", "https://example.org/v.mp4" }) {
            assertFalse(url, YtDlpEngine.isCctvMp4(url));
        }
    }

    @Test public void watermarkFreeWinsOnlyWithinSameQualityAndSurvivesRestore() throws Exception {
        YtDlpMedia info = media(format("web", "avc1", "none", 720).put("tbr", 2000),
                format("bili_tv_clean", "avc1", "none", 720).put("tbr", 1000).put("shu_watermark", "absent"),
                format("hd", "avc1", "none", 1080), format("audio", "none", "aac", 0));
        assertEquals(2, info.videos.size());
        assertEquals("hd+bestaudio", info.videos.get(0).selector);
        assertEquals("bili_tv_clean+bestaudio", info.videos.get(1).selector);
        assertTrue(info.videos.get(1).label.contains("无水印"));
        assertFalse(info.videos.get(0).label.contains("无水印"));
        assertEquals(info.videos.get(1).label, YtDlpMedia.restore(info.toJson()).videos.get(1).label);
    }
    @Test public void missingCleanSourceKeepsOrdinaryDownloadAndUnknownIsNotLabelled() throws Exception {
        YtDlpMedia info = media(format("marked", "avc1", "aac", 720).put("tbr", 2000).put("shu_watermark", "present"),
                format("unknown", "avc1", "aac", 720).put("tbr", 1000));
        assertEquals("unknown", info.videos.get(0).selector);
        assertFalse(info.videos.get(0).label.contains("无水印"));
        assertEquals("marked", media(format("marked", "avc1", "aac", 720).put("shu_watermark", "present")).videos.get(0).selector);
    }
    @Test public void portraitLabelsShowActualDimensions() throws Exception {
        YtDlpMedia info = media(format("portrait", "h264", "aac", 1280).put("width", 720));
        assertTrue(info.videos.get(0).label.startsWith("720×1280"));
        assertEquals(1280, info.videos.get(0).height);
    }
    private JSONObject format(String id, String video, String audio, int height) throws Exception {
        return new JSONObject().put("format_id", id).put("url", "https://cdn.example.org/video")
                .put("vcodec", video).put("acodec", audio).put("height", height).put("ext", "mp4");
    }
    private YtDlpMedia media(JSONObject... formats) throws Exception {
        JSONArray array = new JSONArray(); for (JSONObject f : formats) array.put(f);
        return YtDlpMedia.parse(new JSONObject().put("title", "测试").put("formats", array).toString());
    }
    @Test public void sharedDouyinTextExtractsOnlyLink() {
        assertEquals("https://v.douyin.com/Ab12/", YtDlpMedia.normalizeUrl("3.2 复制打开抖音 https://v.douyin.com/Ab12/ 看视频"));
        assertEquals("https://www.bilibili.com/video/BV123", YtDlpMedia.normalizeUrl("www.bilibili.com/video/BV123"));
    }
    @Test public void rejectsNonWebInputAndCredentials() {
        for (String value : new String[]{"", "--exec rm", "file:///sdcard/test", "ftp://example.org/video", "https://user:pass@example.org/"}) {
            try { YtDlpMedia.normalizeUrl(value); fail(value); } catch (IllegalArgumentException expected) { }
        }
    }
    @Test public void dashAddsAudioWithoutFallingBackToDifferentVideoQuality() throws Exception {
        YtDlpMedia info = media(format("137", "avc1", "none", 1080), format("140", "none", "mp4a", 0), format("18", "avc1", "mp4a", 360));
        assertEquals("137+bestaudio", info.videos.get(0).selector);
        assertEquals("18", info.videos.get(1).selector);
        assertEquals("140", info.audios.get(0).selector);
    }
    @Test public void dashBudgetsSelectedVideoAndOneAudioTrackWithoutCollapsingRates() throws Exception {
        YtDlpMedia info = media(format("main", "avc1", "none", 1080).put("filesize", 900),
                format("lo", "none", "aac", 0).put("abr", 96).put("filesize", 50),
                format("hi", "none", "aac", 0).put("abr", 192).put("filesize_approx", 100),
                format("duplicate", "none", "aac", 0).put("abr", 192).put("filesize", 100));
        assertEquals(2, info.audios.size());
        YtDlpMedia.Choice restored = YtDlpMedia.restore(info.toJson()).videos.get(0);
        assertEquals(1000, restored.sourceBytes);
        assertFalse(restored.incompleteSize);
        YtDlpMedia.Choice unknown = media(format("video", "avc1", "none", 720).put("filesize", 900),
                format("audio", "none", "aac", 0)).videos.get(0);
        assertEquals(900, unknown.sourceBytes);
        assertTrue(unknown.incompleteSize);
        JSONObject saved = info.toJson();
        saved.getJSONArray("choices").getJSONObject(0).remove("sourceBytes");
        assertTrue(YtDlpMedia.restore(saved).videos.get(0).incompleteSize);
    }

    @Test public void spaceBudgetIncludesPublicationAndGuardsUnknownAndHugeInputs() {
        long reserve = YtDlpSpace.RESERVE;
        YtDlpSpace.Budget shared = new YtDlpSpace.Budget(800, 1000, true, true);
        assertEquals(reserve + 800 + 1050 + 1050, shared.work);
        YtDlpSpace.Budget split = new YtDlpSpace.Budget(800, 1000, true, false);
        assertEquals(reserve + 800 + 1050, split.work);
        assertEquals(reserve + 1050, split.target);
        assertEquals(reserve + 1800, new YtDlpSpace.Budget(800, 1000, false, true).work);
        assertEquals(reserve, new YtDlpSpace.Budget(0, 0, false, true).work);
        assertEquals(Long.MAX_VALUE, new YtDlpSpace.Budget(0, Long.MAX_VALUE, true, true).work);
        String text = YtDlpDownloadService.publicLinkMessage("Please sign in using cookies");
        assertTrue(text.contains("公开链接"));
        assertFalse(text.contains("完成登录"));
    }

    @Test public void publicSiteErrorsExplainWhatTheBrowserCanRetry() {
        YtDlpDownloadService.Job job = new YtDlpDownloadService.Job("https://example.org/video", null);
        job.error = YtDlpDownloadService.publicLinkMessage("Unsupported URL: https://example.org/video");
        assertTrue(job.error.contains("暂不支持此页面"));
        assertFalse(job.error.contains("example.org"));
        assertTrue(job.webRetry());
        job.error = YtDlpDownloadService.publicLinkMessage("HTTP Error 403: Forbidden");
        assertTrue(job.error.contains("403"));
        assertTrue(job.webRetry());
        job.error = YtDlpDownloadService.publicLinkMessage("Connection reset by peer");
        assertTrue(job.error.contains("网络连接失败"));
        assertTrue(job.webRetry());
        job.error = YtDlpDownloadService.publicLinkMessage("Sign in to confirm you’re not a bot");
        assertTrue(job.error.contains("不会使用浏览器登录状态"));
        assertTrue(job.webRetry());
        job.error = YtDlpDownloadService.publicLinkMessage("This video is DRM protected");
        assertFalse(job.webRetry());
        job.error = YtDlpDownloadService.publicLinkMessage("HTTP Error 429: Too Many Requests");
        assertFalse(job.webRetry());
    }

    @Test public void insufficientSpaceOffersCheckpointRetryWithoutReparsing() throws Exception {
        java.io.File limited = new java.io.File("fixture") {
            @Override public long getUsableSpace() { return YtDlpSpace.RESERVE + 1024; }
        };
        YtDlpSpace.requireTarget(limited, 1024);
        YtDlpDownloadService.Job job = new YtDlpDownloadService.Job("https://example.org/video", limited);
        job.resolved(media(format("main", "avc1", "aac", 720)));
        job.attempted = true;
        try {
            YtDlpSpace.requireTarget(limited, 1025);
            fail("The output would use the reserve");
        } catch (java.io.IOException expected) { job.error = expected.getMessage(); }
        assertTrue(job.pending());
        assertTrue(job.hasCheckpoint());
        assertFalse(job.retryable());
        assertFalse(job.webRetry());
    }

    @Test public void formatGuardRejectsReusedIdsWithoutFallingBackOrLosingCheckpoint() throws Exception {
        YtDlpMedia initial = media(format("video", "avc1", "none", 1080).put("width", 1920).put("filesize", 123456).put("fps", 29.97),
                format("140", "none", "aac", 0).put("abr", 192).put("audio_channels", 2).put("asr", 48000));
        YtDlpMedia restored = YtDlpMedia.restore(initial.toJson());
        String filter = restored.videos.get(0).guardedSelector();
        assertTrue(filter.contains("[format_id=\"video\"]"));
        assertTrue(filter.contains("[height=1080]"));
        assertTrue(filter.contains("[width=1920]"));
        assertTrue(filter.contains("[vcodec=\"avc1\"]"));
        assertTrue(filter.contains("[filesize=123456]"));
        assertTrue(filter.contains("[fps=29.97]"));
        assertTrue(filter.contains("+best*[format_id=\"140\"]"));
        assertTrue(filter.contains("[audio_channels=2]"));
        assertTrue(filter.contains("[asr=48000]"));
        assertFalse(filter.contains("/"));
        assertTrue(restored.audios.get(0).guardedSelector().contains("[abr>191][abr<193]"));
        YtDlpDownloadService.Job job = new YtDlpDownloadService.Job("https://example.org/item", new java.io.File("fixture"));
        job.resolved(restored);
        job.attempted = true;
        job.resolved(media(format("video", "avc1", "none", 1080).put("width", 1920).put("filesize", 111111).put("fps", 29.97),
                format("140", "none", "aac", 0).put("abr", 192).put("audio_channels", 2).put("asr", 48000)));
        assertTrue(job.hasCheckpoint());
        assertNull(job.choice);
        assertEquals("video+bestaudio", job.requested.selector);
    }

    @Test public void onlyTheMatchedCompleteTrackCanLowerTheSpaceThreshold() throws Exception {
        JSONObject video = format("137", "avc1", "none", 1080).put("filesize", 900);
        JSONObject track = format("140", "none", "aac", 0).put("filesize", 100).put("ext", "m4a");
        JSONObject other = format("141", "none", "aac", 0).put("filesize", 150).put("ext", "m4a");
        JSONObject response = new JSONObject().put("id", "abc").put("title", "Test")
                .put("formats", new JSONArray().put(video).put(track).put(other));
        assertNull(YtDlpMedia.parse(response.toString()).videos.get(0).companion());
        response.put("requested_formats", new JSONArray().put(video).put(track));
        YtDlpMedia media = YtDlpMedia.restore(YtDlpMedia.parse(response.toString()).toJson());
        YtDlpMedia.Choice choice = media.videos.get(0);
        assertEquals("140", choice.companion().selector);
        assertEquals(1000, choice.sourceBytes);
        org.junit.rules.TemporaryFolder temporary = new org.junit.rules.TemporaryFolder();
        temporary.create();
        try {
            java.io.File dir = temporary.getRoot();
            java.nio.file.Files.write(temporary.newFile("Test [abc] [137+141].f137.mp4").toPath(), new byte[900]);
            java.nio.file.Files.write(temporary.newFile("unrelated.part").toPath(), new byte[900]);
            assertEquals(0, YtDlpSpace.reusableBytes(dir, media, choice));
            java.io.File completed = temporary.newFile("Test [abc] [137+140].f137.mp4");
            java.nio.file.Files.write(completed.toPath(), new byte[899]);
            try {
                YtDlpSpace.reusableBytes(dir, media, choice);
                fail("Never merge a truncated track");
            } catch (java.io.IOException expected) {
                assertEquals(YtDlpDownloadService.UNBOUND_TRACK, expected.getMessage());
                assertEquals(899, completed.length());
            }
            java.nio.file.Files.write(completed.toPath(), new byte[900]);
            long reusable = YtDlpSpace.reusableBytes(dir, media, choice);
            assertEquals(900, reusable);
            YtDlpSpace.Budget budget = new YtDlpSpace.Budget(choice.sourceBytes - reusable, choice.sourceBytes, true, true);
            assertEquals(YtDlpSpace.RESERVE + 2200, budget.work);
            assertEquals(YtDlpSpace.RESERVE + 1050, budget.target);
            assertTrue(new YtDlpSpace.Budget(1000, 1000, true, true).work > budget.work);
        } finally { temporary.delete(); }
    }

    @Test public void preservesDifferentCodecsAtSameResolution() throws Exception {
        YtDlpMedia info = media(format("137", "avc1", "aac", 1080), format("248", "vp9", "opus", 1080));
        assertEquals(2, info.videos.size());
        assertTrue(info.videos.get(1).label.contains("vp9"));
    }
    @Test public void doesNotOfferSilentVideoOrDrmOrStoryboards() throws Exception {
        YtDlpMedia info = media(format("video", "avc1", "none", 1080), format("drm", "avc1", "aac", 2160).put("has_drm", true),
                format("board", "mhtml", "none", 100).put("protocol", "mhtml"), format("ok", "avc1", "aac", 360));
        assertEquals(1, info.videos.size()); assertEquals("ok", info.videos.get(0).selector);
    }
    @Test public void supportsAudioOnlyAndRejectsEmptyFormats() throws Exception {
        assertTrue(media(format("audio", "none", "opus", 0)).videos.isEmpty());
        try { media(); fail(); } catch (IllegalArgumentException expected) { }
    }
    @Test public void rejectsPlaylistAndLiveStream() throws Exception {
        for (String json : new String[]{"{\"entries\":[]}", "{\"is_live\":true}"}) {
            try { YtDlpMedia.parse(json); fail(); } catch (IllegalArgumentException expected) { }
        }
    }
    @Test public void batchesDeduplicateSharedLinksAndLimitCount() {
        assertEquals(2, YtDlpMedia.normalizeUrls("分享 https://youtu.be/one\nhttps://youtu.be/two\nhttps://youtu.be/one").size());
        StringBuilder links = new StringBuilder(); for (int i = 0; i < 21; i++) links.append("https://youtu.be/").append(i).append('\n');
        try { YtDlpMedia.normalizeUrls(links.toString()); fail(); } catch (IllegalArgumentException expected) { }
    }
    @Test public void acceptsMixedInputWithoutDroppingInvalidDuplicateOrOverflowFeedback() {
        StringBuilder input = new StringBuilder("分享 https://host.test/1，host.test/2,https://host.test/1\nftp://host.test/no");
        for (int i = 3; i <= 21; i++) input.append("\nhttps://host.test/").append(i).append("。");
        YtDlpMedia.Input result = YtDlpMedia.parseInput(input.toString());
        assertEquals(20, result.urls.size());
        assertEquals("https://host.test/2", result.urls.get(1));
        assertEquals("https://host.test/20", result.urls.get(19));
        assertEquals(3, result.notices.size());
        assertTrue(result.notices.get(0).contains("重复"));
        assertTrue(result.notices.get(1).contains("无效"));
        assertTrue(result.notices.get(2).contains("超出"));
    }

    @Test public void formatIdentityAndMissingAudioSurviveResolutionRetry() throws Exception {
        YtDlpMedia first = media(format("main", "avc1", "aac", 1080).put("width", 720),
                format("wide", "avc1", "aac", 1080).put("width", 1920),
                format("hdr", "avc1", "aac", 1080).put("width", 1920).put("dynamic_range", "HDR"),
                format("audio", "none", "aac", 0).put("language", "zh"));
        assertEquals(3, first.videos.size());
        assertTrue(first.audios.get(0).label.contains("zh"));
        YtDlpDownloadService.Job job = new YtDlpDownloadService.Job("test", null);
        job.choice = first.audios.get(0);
        job.resolved(media(format("audio", "avc1", "aac", 1080), format("other", "none", "aac", 0)));
        assertNull(job.choice);
        assertFalse(job.pending());
        assertFalse(job.error.isEmpty());
        YtDlpDownloadService.State batch = new YtDlpDownloadService.State();
        batch.jobs.add(job);
        batch.jobs.add(new YtDlpDownloadService.Job("pending", null));
        assertEquals("解析完成：成功 0，失败 1，待处理 1", batch.summary(true));
        job.resolved(YtDlpMedia.restore(first.toJson()));
        assertTrue(job.choice.audioOnly);
        assertEquals("audio", job.choice.selector);
        job.checked = false;
        assertFalse(job.pending());
        assertEquals("解析完成：成功 1，失败 0，待处理 1", batch.summary(true));
    }

    @Test public void journalRetainsExactChoicesButNoSignedUrls() throws Exception {
        YtDlpMedia original = media(format("137", "avc1", "none", 1080), format("140", "none", "mp4a", 0));
        String saved = original.toJson().toString(); assertFalse(saved.contains("cdn.example.org"));
        YtDlpMedia restored = YtDlpMedia.restore(new JSONObject(saved));
        assertEquals(original.videos.get(0).selector, restored.videos.get(0).selector);
        assertEquals(original.audios.get(0).selector, restored.audios.get(0).selector);
    }
    @Test public void unknownCodecsDoNotHideDirectMp4AndHls() throws Exception {
        JSONObject generic = new JSONObject().put("format_id", "mp4").put("url", "https://example.org/test.mp4").put("ext", "mp4");
        assertEquals("mp4", media(generic).videos.get(0).selector);
        assertEquals("分辨率未知 · mp4 · 大小未知", media(generic).videos.get(0).label);
        generic.put("url", "https://example.org/play/42").put("format_note", JSONObject.NULL);
        assertEquals("分辨率未知 · mp4 · 大小未知", media(generic).videos.get(0).label);
        generic.put("format_id", "hls").put("protocol", "m3u8_native").put("vcodec", JSONObject.NULL).put("acodec", JSONObject.NULL);
        assertEquals("hls", media(generic).videos.get(0).selector);
    }
}
