package com.eddyizm.tempus.ui.activity;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.session.MediaBrowser;
import androidx.media3.session.SessionToken;

import com.eddyizm.tempus.App;
import com.eddyizm.tempus.R;
import com.eddyizm.tempus.repository.SongRepository;
import com.eddyizm.tempus.service.MediaManager;
import com.eddyizm.tempus.service.MediaService;
import com.eddyizm.tempus.subsonic.base.ApiResponse;
import com.eddyizm.tempus.subsonic.models.Child;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * Mixed smart shuffle: alternates songs from the library (played by Tempus' normal player)
 * with recommendations from ListenBrainz Radio that are not in the library. Those are played
 * with YouTube's official embedded player (IFrame API), video included. The screen has to
 * stay open for the mix to move on by itself.
 */
public class MixedShuffleActivity extends AppCompatActivity {
    private static final String TAG = "MixedShuffle";
    public static final String PREF_YOUTUBE_API_KEY = "youtube_api_key";
    private static final int LOCAL_PER_RECOMMENDATION = 2;

    /** One entry of the mix: either a library song or a recommendation. */
    private static class MixItem {
        final Child song;
        final String title;
        final String artist;
        String mbid;
        String videoId;

        MixItem(Child song) {
            this.song = song;
            this.title = song.getTitle();
            this.artist = song.getArtist();
        }

        MixItem(String title, String artist) {
            this.song = null;
            this.title = title;
            this.artist = artist;
        }

        boolean isLocal() {
            return song != null;
        }
    }

    private final List<MixItem> items = new ArrayList<>();
    private int current = -1;
    private String expectedLocalId;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient();
    private final SongRepository songRepository = new SongRepository();

    private ListenableFuture<MediaBrowser> browserFuture;
    private Player.Listener playerListener;

    private TextView status;
    private TextView nowTitle;
    private TextView nowSource;
    private TextView upNext;
    private WebView youtube;
    private ProgressBar progress;
    private Button download;
    private Button openYoutube;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildLayout();
        setTitle(R.string.mixed_shuffle_title);

        browserFuture = new MediaBrowser.Builder(this,
                new SessionToken(this, new ComponentName(this, MediaService.class))).buildAsync();
        browserFuture.addListener(this::attachPlayerListener, MoreExecutors.directExecutor());

        loadMix();
    }

    @Override
    protected void onDestroy() {
        try {
            if (browserFuture != null && browserFuture.isDone() && playerListener != null) {
                browserFuture.get().removeListener(playerListener);
            }
        } catch (Exception ignored) {
        }
        if (browserFuture != null) MediaBrowser.releaseFuture(browserFuture);
        if (youtube != null) youtube.destroy();
        io.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- layout

    @SuppressLint("SetJavaScriptEnabled")
    private void buildLayout() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        status = new TextView(this);
        status.setText(R.string.mixed_shuffle_loading);
        root.addView(status);

        progress = new ProgressBar(this);
        root.addView(progress);

        nowTitle = new TextView(this);
        nowTitle.setTextSize(20);
        nowTitle.setPadding(0, pad, 0, 0);
        root.addView(nowTitle);

        nowSource = new TextView(this);
        root.addView(nowSource);

        youtube = new WebView(this);
        WebSettings ws = youtube.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        youtube.setWebChromeClient(new WebChromeClient());
        youtube.addJavascriptInterface(new YouTubeBridge(), "TempusBridge");
        int width = getResources().getDisplayMetrics().widthPixels - 2 * pad;
        LinearLayout.LayoutParams ytParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, width * 9 / 16);
        ytParams.topMargin = pad;
        youtube.setLayoutParams(ytParams);
        youtube.setVisibility(android.view.View.GONE);
        root.addView(youtube);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_HORIZONTAL);
        buttons.setPadding(0, pad, 0, 0);
        Button prev = new Button(this);
        prev.setText(R.string.mixed_shuffle_previous);
        prev.setOnClickListener(v -> playAt(current - 1));
        Button next = new Button(this);
        next.setText(R.string.mixed_shuffle_next);
        next.setOnClickListener(v -> playAt(current + 1));
        buttons.addView(prev);
        buttons.addView(next);
        root.addView(buttons);

        LinearLayout extra = new LinearLayout(this);
        extra.setOrientation(LinearLayout.HORIZONTAL);
        extra.setGravity(Gravity.CENTER_HORIZONTAL);
        download = new Button(this);
        download.setText(R.string.mixed_shuffle_download);
        // Placeholder: downloading is not implemented yet.
        download.setOnClickListener(v -> Toast.makeText(this, R.string.mixed_shuffle_download_soon, Toast.LENGTH_SHORT).show());
        openYoutube = new Button(this);
        openYoutube.setText(R.string.mixed_shuffle_open_youtube);
        openYoutube.setOnClickListener(v -> openInYouTube());
        extra.addView(download);
        extra.addView(openYoutube);
        root.addView(extra);

        upNext = new TextView(this);
        upNext.setPadding(0, pad, 0, 0);
        root.addView(upNext);

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ---------------------------------------------------------------- building the mix

    private void loadMix() {
        songRepository.getSmartShuffle(12, 2).observe(this, songs -> {
            if (songs == null || songs.isEmpty()) {
                status.setText(R.string.mixed_shuffle_empty);
                progress.setVisibility(android.view.View.GONE);
                return;
            }
            Set<String> artists = new LinkedHashSet<>();
            for (Child s : songs) {
                if (!TextUtils.isEmpty(s.getArtist())) artists.add(s.getArtist());
                if (artists.size() >= 5) break;
            }
            Set<String> owned = new HashSet<>();
            for (Child s : songs) owned.add(key(s.getTitle(), s.getArtist()));
            io.execute(() -> {
                List<MixItem> recs = fetchRecommendations(new ArrayList<>(artists), owned);
                main.post(() -> onMixReady(songs, recs));
            });
        });
    }

    private void onMixReady(List<Child> songs, List<MixItem> recs) {
        int r = 0;
        for (int i = 0; i < songs.size(); i++) {
            items.add(new MixItem(songs.get(i)));
            if ((i + 1) % LOCAL_PER_RECOMMENDATION == 0 && r < recs.size()) {
                items.add(recs.get(r++));
            }
        }
        progress.setVisibility(android.view.View.GONE);
        status.setText(getString(R.string.mixed_shuffle_summary, songs.size(), r));
        if (recs.isEmpty()) {
            Toast.makeText(this, R.string.mixed_shuffle_no_recommendations, Toast.LENGTH_LONG).show();
        }
        playAt(0);
    }

    /** Runs on the io thread. */
    private List<MixItem> fetchRecommendations(List<String> artists, Set<String> owned) {
        List<MixItem> result = new ArrayList<>();
        Set<String> seen = new HashSet<>(owned);
        for (String artist : artists) {
            try {
                HttpUrl url = HttpUrl.parse("https://api.listenbrainz.org/1/explore/lb-radio").newBuilder()
                        .addQueryParameter("prompt", "artist:(" + artist + ")")
                        .addQueryParameter("mode", "easy")
                        .build();
                String body = get(url);
                if (body == null) continue;
                JsonObject playlist = JsonParser.parseString(body).getAsJsonObject()
                        .getAsJsonObject("payload").getAsJsonObject("jspf").getAsJsonObject("playlist");
                JsonArray tracks = playlist.getAsJsonArray("track");
                if (tracks == null) continue;
                List<MixItem> fromArtist = new ArrayList<>();
                for (JsonElement el : tracks) {
                    JsonObject t = el.getAsJsonObject();
                    String title = string(t, "title");
                    String creator = string(t, "creator");
                    if (title == null || creator == null) continue;
                    // Only songs by other artists, so the mix brings something new.
                    if (creator.equalsIgnoreCase(artist)) continue;
                    String k = key(title, creator);
                    if (seen.add(k)) {
                        MixItem rec = new MixItem(title, creator);
                        rec.mbid = recordingMbid(t.get("identifier"));
                        fromArtist.add(rec);
                    }
                }
                Collections.shuffle(fromArtist);
                int added = 0;
                boolean hasKey = !TextUtils.isEmpty(youtubeApiKey());
                int checked = 0;
                for (MixItem item : fromArtist) {
                    if (added >= 3 || checked >= 8) break;
                    if (isInLibrary(item)) continue;
                    checked++;
                    // Without an API key, only songs whose YouTube video is listed on MusicBrainz can be played.
                    item.videoId = youtubeFromMusicBrainz(item.mbid);
                    if (item.videoId == null && !hasKey) continue;
                    result.add(item);
                    added++;
                }
            } catch (Exception e) {
                Log.w(TAG, "ListenBrainz radio failed for " + artist, e);
            }
        }
        Collections.shuffle(result);
        return result;
    }

    /** Runs on the io thread: asks the server whether a song with this title and artist exists. */
    private boolean isInLibrary(MixItem item) {
        try {
            Response<ApiResponse> r = App.getSubsonicClientInstance(false).getSearchingClient()
                    .search3(item.title + " " + item.artist, 5, 0, 0, 0, 0, 0).execute();
            if (!r.isSuccessful() || r.body() == null || r.body().getSubsonicResponse().getSearchResult3() == null)
                return false;
            List<Child> found = r.body().getSubsonicResponse().getSearchResult3().getSongs();
            if (found == null) return false;
            for (Child c : found) {
                if (key(c.getTitle(), c.getArtist()).equals(key(item.title, item.artist))) return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "Library lookup failed", e);
        }
        return false;
    }

    private static final java.util.regex.Pattern MBID = java.util.regex.Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final java.util.regex.Pattern YOUTUBE_ID = java.util.regex.Pattern.compile(
            "(?:youtube\\.com/watch\\?(?:.*&)?v=|youtu\\.be/|youtube\\.com/embed/)([A-Za-z0-9_-]{11})");
    private long lastMusicBrainzCall = 0;

    /** JSPF identifier can be a string or an array of MusicBrainz recording URLs. */
    private static String recordingMbid(JsonElement identifier) {
        if (identifier == null) return null;
        String text = identifier.toString();
        java.util.regex.Matcher m = MBID.matcher(text);
        return m.find() ? m.group() : null;
    }

    /**
     * Looks up the recording on MusicBrainz and returns the YouTube video linked to it, if any.
     * MusicBrainz asks for at most one request per second and a descriptive User-Agent. Runs on the io thread.
     */
    private String youtubeFromMusicBrainz(String mbid) {
        if (mbid == null) return null;
        long wait = 1100 - (System.currentTimeMillis() - lastMusicBrainzCall);
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException e) { return null; }
        }
        lastMusicBrainzCall = System.currentTimeMillis();
        HttpUrl url = HttpUrl.parse("https://musicbrainz.org/ws/2/recording/" + mbid).newBuilder()
                .addQueryParameter("inc", "url-rels")
                .addQueryParameter("fmt", "json")
                .build();
        String body = get(url);
        if (body == null) return null;
        try {
            JsonArray relations = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("relations");
            if (relations == null) return null;
            for (JsonElement rel : relations) {
                JsonObject o = rel.getAsJsonObject();
                if (!o.has("url")) continue;
                String resource = string(o.getAsJsonObject("url"), "resource");
                if (resource == null) continue;
                java.util.regex.Matcher m = YOUTUBE_ID.matcher(resource);
                if (m.find()) return m.group(1);
            }
        } catch (Exception e) {
            Log.w(TAG, "MusicBrainz lookup failed", e);
        }
        return null;
    }

    private static String youtubeApiKey() {
        return App.getInstance().getPreferences().getString(PREF_YOUTUBE_API_KEY, "").trim();
    }

    private String get(HttpUrl url) {
        Request request = new Request.Builder().url(url)
                .header("User-Agent", "TempusMixedShuffle/1.0 ( https://github.com/eddyizm/tempus )")
                .build();
        try (okhttp3.Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) return null;
            return response.body().string();
        } catch (Exception e) {
            Log.w(TAG, "GET failed: " + url.host(), e);
            return null;
        }
    }

    private static String string(JsonObject o, String name) {
        JsonElement e = o.get(name);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static String key(String title, String artist) {
        return ((title == null ? "" : title) + "|" + (artist == null ? "" : artist)).toLowerCase(Locale.ROOT).trim();
    }

    // ---------------------------------------------------------------- playback

    private void playAt(int index) {
        if (index < 0 || index >= items.size()) {
            if (index >= items.size() && !items.isEmpty()) {
                status.setText(R.string.mixed_shuffle_finished);
            }
            return;
        }
        current = index;
        MixItem item = items.get(index);
        nowTitle.setText(item.title);
        updateUpNext();

        if (item.isLocal()) {
            stopYouTube();
            nowSource.setText(getString(R.string.mixed_shuffle_from_library, item.artist));
            download.setVisibility(android.view.View.GONE);
            openYoutube.setVisibility(android.view.View.GONE);
            expectedLocalId = item.song.getId();
            MediaManager.startQueue(browserFuture, Collections.singletonList(item.song), 0);
        } else {
            expectedLocalId = null;
            pauseLibraryPlayer();
            nowSource.setText(getString(R.string.mixed_shuffle_recommended, item.artist));
            download.setVisibility(android.view.View.VISIBLE);
            openYoutube.setVisibility(android.view.View.VISIBLE);
            playRecommendation(item);
        }
    }

    private void updateUpNext() {
        StringBuilder sb = new StringBuilder(getString(R.string.mixed_shuffle_up_next)).append('\n');
        for (int i = current + 1; i < Math.min(items.size(), current + 6); i++) {
            MixItem it = items.get(i);
            sb.append(it.isLocal() ? "♪ " : "▶ ").append(it.title).append(" · ").append(it.artist).append('\n');
        }
        upNext.setText(sb.toString());
    }

    private void playRecommendation(MixItem item) {
        if (item.videoId != null) {
            showYouTube(item.videoId);
            return;
        }
        String apiKey = youtubeApiKey();
        if (TextUtils.isEmpty(apiKey)) {
            youtube.setVisibility(android.view.View.GONE);
            nowSource.append("\n" + getString(R.string.mixed_shuffle_no_api_key));
            return;
        }
        final int index = current;
        io.execute(() -> {
            String id = searchYouTube(item.title + " " + item.artist, apiKey);
            main.post(() -> {
                if (current != index) return;
                if (id == null) {
                    Toast.makeText(this, R.string.mixed_shuffle_not_found, Toast.LENGTH_SHORT).show();
                    playAt(current + 1);
                    return;
                }
                item.videoId = id;
                showYouTube(id);
            });
        });
    }

    /** YouTube Data API v3 search, embeddable videos only. Runs on the io thread. */
    private String searchYouTube(String query, String apiKey) {
        HttpUrl url = HttpUrl.parse("https://www.googleapis.com/youtube/v3/search").newBuilder()
                .addQueryParameter("part", "id")
                .addQueryParameter("type", "video")
                .addQueryParameter("videoEmbeddable", "true")
                .addQueryParameter("maxResults", "1")
                .addQueryParameter("q", query)
                .addQueryParameter("key", apiKey)
                .build();
        String body = get(url);
        if (body == null) return null;
        try {
            JsonArray results = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("items");
            if (results == null || results.size() == 0) return null;
            return results.get(0).getAsJsonObject().getAsJsonObject("id").get("videoId").getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    private void showYouTube(String videoId) {
        youtube.setVisibility(android.view.View.VISIBLE);
        String html = "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<style>html,body{margin:0;height:100%;background:#000}#p{width:100%;height:100%}</style></head><body>"
                + "<div id='p'></div>"
                + "<script src='https://www.youtube.com/iframe_api'></script>"
                + "<script>"
                + "function onYouTubeIframeAPIReady(){new YT.Player('p',{width:'100%',height:'100%',videoId:'" + videoId + "',"
                + "playerVars:{autoplay:1,playsinline:1,rel:0},"
                + "events:{onReady:function(e){e.target.playVideo();},"
                + "onStateChange:function(e){if(e.data===0){TempusBridge.ended();}},"
                + "onError:function(e){TempusBridge.error(e.data);}}});}"
                + "</script></body></html>";
        // An https origin is needed for YouTube to accept the embed.
        youtube.loadDataWithBaseURL("https://" + getPackageName(), html, "text/html", "utf-8", null);
    }

    private void stopYouTube() {
        youtube.loadUrl("about:blank");
        youtube.setVisibility(android.view.View.GONE);
    }

    private void openInYouTube() {
        if (current < 0 || current >= items.size()) return;
        MixItem item = items.get(current);
        Uri uri = item.videoId != null
                ? Uri.parse("https://music.youtube.com/watch?v=" + item.videoId)
                : Uri.parse("https://music.youtube.com/search?q=" + Uri.encode(item.title + " " + item.artist));
        startActivity(new Intent(Intent.ACTION_VIEW, uri));
    }

    private class YouTubeBridge {
        @JavascriptInterface
        public void ended() {
            main.post(() -> playAt(current + 1));
        }

        @JavascriptInterface
        public void error(int code) {
            Log.w(TAG, "YouTube player error " + code);
            main.post(() -> {
                Toast.makeText(MixedShuffleActivity.this, R.string.mixed_shuffle_not_found, Toast.LENGTH_SHORT).show();
                playAt(current + 1);
            });
        }
    }

    private void pauseLibraryPlayer() {
        if (browserFuture == null) return;
        browserFuture.addListener(() -> {
            try {
                browserFuture.get().pause();
            } catch (Exception ignored) {
            }
        }, ContextCompatExecutor.main(this));
    }

    /** Moves on when the library song finishes or the player jumps to a song outside the mix. */
    private void attachPlayerListener() {
        try {
            MediaBrowser browser = browserFuture.get();
            playerListener = new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_ENDED && expectedLocalId != null) {
                        expectedLocalId = null;
                        main.post(() -> playAt(current + 1));
                    }
                }

                @Override
                public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
                    if (expectedLocalId == null || mediaItem == null) return;
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && !expectedLocalId.equals(mediaItem.mediaId)) {
                        expectedLocalId = null;
                        main.post(() -> {
                            pauseLibraryPlayer();
                            playAt(current + 1);
                        });
                    }
                }
            };
            main.post(() -> browser.addListener(playerListener));
        } catch (Exception e) {
            Log.e(TAG, "Could not connect to the player", e);
        }
    }

    /** Small helper so listeners run on the main thread. */
    private static final class ContextCompatExecutor {
        static java.util.concurrent.Executor main(@NonNull android.content.Context context) {
            return androidx.core.content.ContextCompat.getMainExecutor(context);
        }
    }
}
