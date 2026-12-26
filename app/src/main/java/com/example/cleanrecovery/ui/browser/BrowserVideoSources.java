package com.example.cleanrecovery.ui.browser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A read-only element snapshot. Restricted viewing prompts are checked locally, never returned. */
public final class BrowserVideoSources {
    private BrowserVideoSources() {}

    /** Null means unknown or restricted. Only an actual array may be combined with page requests. */
    public static String script() {
        return """
            (function(){
              try {
                const nodes=document.querySelectorAll('video'), out=[];
                if(document.readyState==='loading'||nodes.length>64)return null;
                const prompts=document.querySelectorAll('[role=dialog],[class*=paywall],[class*=login],[class*=mask]');
                for(let i=0;i<Math.min(prompts.length,64);i++){
                  const e=prompts[i];
                  if(e.getClientRects().length&&/(?:登录|付费|开通会员|购买)(?:后|即可|才可|才能|继续|可|完整|视频){0,5}(?:观看|播放)|(?:sign in|subscribe|log in) to (?:continue watching|watch|play)/i.test((e.textContent||'').slice(0,240)))return null;
                }
                for(const v of nodes){
                  const box=v.getBoundingClientRect();
                  if(Math.min(innerWidth,box.right)-Math.max(0,box.left)<16||
                     Math.min(innerHeight,box.bottom)-Math.max(0,box.top)<16)continue;
                  let hidden=false;
                  for(let p=v;p;p=p.parentElement){
                    const style=getComputedStyle(p);
                    if(style.display==='none'||style.visibility!=='visible'||Number(style.opacity)===0){
                      hidden=true;break;
                    }
                    if(p.matches('[data-ad],[data-ad-id],[data-drm],[data-encrypted],[data-paywall],[data-restricted]')||
                       /(^|[ _-])(ad|ads|advert|advertisement|preroll|midroll|paywall|drm|sponsored)([ _-]|$)/i.test(p.id+' '+p.className))
                      return null;
                  }
                  if(hidden)continue;
                  if(v.mediaKeys||v.webkitKeys||v.srcObject)return null;
                  const direct=(v.getAttribute('src')||'').trim()?v.src:'';
                  const current=v.currentSrc||direct;
                  // During src changes WebView may still expose the previous currentSrc.
                  if(direct&&current!==direct)return null;
                  const seen=new Set();
                  function add(url,active,width,height){
                    if(!url||seen.has(url))return;
                    if(url.length>8192||out.length>=12)throw Error();
                    if(!/^(https?:|blob:https?:)/i.test(url))return;
                    seen.add(url);
                    out.push({url:url,playing:active&&!v.paused&&!v.ended,width:width,height:height,
                      duration:Number.isFinite(v.duration)?Math.round(v.duration):0});
                  }
                  add(current,true,v.videoWidth,v.videoHeight);
                  // A blob cannot establish ownership of a network request or an older <source>.
                  if(/^blob:/i.test(current))continue;
                  const alternatives=v.querySelectorAll('source[src]');
                  if(alternatives.length>32)return null;
                  let anchored=!current||!!direct;
                  for(const s of alternatives){
                    if(s.parentElement!==v||!s.getAttribute('src').trim()||/^(audio|text|image)[/]/i.test(s.type))continue;
                    // An explicit src overrides fallback manifests left over from a former player.
                    if(direct&&/[.](?:m3u8|mpd)(?:[?#]|$)/i.test(s.src))continue;
                    if(s.src===current)anchored=true;
                    add(s.src,false,parseInt(s.getAttribute('width'),10)||0,parseInt(s.getAttribute('height'),10)||0);
                  }
                  if(!seen.size||!anchored)return null;
                }
                return nodes.length&&!out.length?null:out;
              }catch(e){return null;}
            })()
            """;
    }

    /** Per-document veto. Keep only bounded hash codes, never request header values. */
    public static final class Restrictions {
        private final Set<Integer> denied = new HashSet<>();
        private boolean overflow;

        public synchronized void observe(String url, boolean blocked, Map<String, String> headers) {
            if (overflow) return;
            if (!blocked && headers != null) {
                for (String key : headers.keySet()) {
                    if ("Authorization".equalsIgnoreCase(key) || "Proxy-Authorization".equalsIgnoreCase(key)
                            || "Cookie".equalsIgnoreCase(key) || "X-Api-Key".equalsIgnoreCase(key)) {
                        blocked = true;
                        break;
                    }
                }
            }
            if (!blocked || !ViaSnifferStateMachine.publicVideoUrl(url, true)) return;
            if (denied.size() >= 256) overflow = true;
            else denied.add(key(url));
        }

        private int key(String url) {
            int end = url.indexOf('#');
            return (end < 0 ? url : url.substring(0, end)).hashCode();
        }

        public synchronized boolean blocked(String url) { return overflow || denied.contains(key(url)); }

        public synchronized void restrictDocument() { overflow = true; }

        public synchronized void clear() {
            denied.clear();
            overflow = false;
        }
    }

    public static final class Source {
        public final String url;
        public final boolean playing;
        public final int width, height, duration;

        private Source(JSONObject object) throws JSONException {
            url = object.getString("url");
            playing = object.getBoolean("playing");
            width = object.getInt("width");
            height = object.getInt("height");
            duration = object.getInt("duration");
        }

        public boolean blob() { return url.startsWith("blob:https://") || url.startsWith("blob:http://"); }

        /** Playlists need an exact match in both the visible element and this document's requests. */
        public boolean playlist() {
            if (blob()) return false;
            String path = java.net.URI.create(url).getPath().toLowerCase(java.util.Locale.ROOT);
            return path.endsWith(".mpd") || path.endsWith(".m3u8");
        }

        public boolean requestedPlaylist(List<ViaSnifferStateMachine.Candidate> candidates) {
            if (!playlist() || !ViaSnifferStateMachine.publicVideoUrl(url, false)) return false;
            for (ViaSnifferStateMachine.Candidate candidate : candidates) {
                if (url.equals(candidate.url()) && !candidate.blockedResponse()
                        && ("mpd".equals(candidate.extension()) || "m3u8".equals(candidate.extension()))) return true;
            }
            return false;
        }

        public String label() {
            String result = playing ? "当前播放" : "页面视频";
            if (width > 0 && height > 0) result += " · " + width + "×" + height;
            if (duration > 0) result += " · " + (duration / 60) + ":" + (duration % 60 < 10 ? "0" : "") + duration % 60;
            return result;
        }
    }

    /** Keep blob identifiers in this short-lived snapshot for change detection only. */
    public static List<Source> parse(String json) {
        if (json == null || json.length() > 104 * 1024) return null;
        try {
            JSONArray data = new JSONArray(json);
            if (data.length() > 12) return null;
            List<Source> result = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                Source source = new Source(data.getJSONObject(i));
                if (source.url.length() > 8192 || source.width < 0 || source.height < 0 || source.duration < 0
                        || (!source.blob() && !ViaSnifferStateMachine.publicVideoUrl(source.url, true))) return null;
                result.add(source);
            }
            result.sort((a, b) -> Boolean.compare(b.playing, a.playing));
            return result;
        } catch (JSONException malformed) {
            return null;
        }
    }

    public static boolean samePlayback(List<Source> before, List<Source> now) {
        if (before == null || now == null || before.size() != now.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            Source a = before.get(i), b = now.get(i);
            if (!a.url.equals(b.url) || a.playing != b.playing) return false;
        }
        return true;
    }
}
