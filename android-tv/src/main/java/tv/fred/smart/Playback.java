package tv.fred.smart;

import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.*;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import java.util.*;
import static tv.fred.smart.Library.*;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class Playback {
    private final MainActivity host;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final List<Channel> streams;
    private final PlayerView view;
    private final ExoPlayer player;
    private int index;
    private boolean closed, recorded;

    Playback(MainActivity host, List<Channel> streams) {
        this.host = host;
        this.streams = new ArrayList<>(streams);
        view = new PlayerView(host);
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        view.setKeepScreenOn(true);
        view.setBackgroundColor(0xff000000);
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
            .setUserAgent("Fred TV").setConnectTimeoutMs(8000).setReadTimeoutMs(12000);
        player = new ExoPlayer.Builder(host)
            .setMediaSourceFactory(new DefaultMediaSourceFactory(http))
            .setLoadControl(new DefaultLoadControl.Builder().setBufferDurationsMs(5000,20000,1200,2200).build())
            .build();
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException error) { retry(); }
            @Override public void onPlaybackStateChanged(int state) {
                if (closed) return;
                timer.removeCallbacksAndMessages(null);
                if (state == Player.STATE_BUFFERING) timer.postDelayed(Playback.this::retry,20000);
                if (state == Player.STATE_READY && !recorded) {
                    recorded = true;
                    host.watched(Playback.this.streams.get(index));
                }
                if (state == Player.STATE_ENDED) host.stopPlayback();
            }
        });
        view.setPlayer(player);
        host.addContentView(view,new ViewGroup.LayoutParams(-1,-1));
        view.requestFocus();
        start();
    }

    private void start() {
        recorded = false;
        Channel c = streams.get(index);
        host.message((index > 0 ? "Trying " : "") + c.name());
        player.setMediaItem(MediaItem.fromUri(c.url()));
        player.prepare();
        player.play();
    }

    private void retry() {
        if (closed) return;
        timer.removeCallbacksAndMessages(null);
        if (++index < streams.size()) start();
        else {
            host.stopPlayback();
            host.message("No stream could play. Check your source or try another channel.");
        }
    }

    void close() {
        closed = true;
        timer.removeCallbacksAndMessages(null);
        view.setPlayer(null);
        player.release();
        ((ViewGroup)view.getParent()).removeView(view);
    }
}
