package com.pixelnest.pixelplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground media service: keeps Pixel Player playing with the screen off /
 * app in background. Holds a partial wake lock so WebView audio + sync polling
 * are not frozen, and shows a media notification + media session (lock screen
 * play/pause). Play/pause from notification is broadcast to MainActivity,
 * which forwards it to the room so every phone plays/pauses together.
 */
public class PlaybackService extends Service {
    public static final String ACTION_CONTROL = "com.pixelnest.pixelplayer.CONTROL";
    private static final String CH = "pixel_player_playback";
    private PowerManager.WakeLock wakeLock;
    private MediaSession session;
    private String title = "Pixel Player";

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PixelPlayer:playback");
        wakeLock.setReferenceCounted(false);
        session = new MediaSession(this, "PixelPlayer");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { sendControl("play"); }
            @Override public void onPause() { sendControl("pause"); }
            @Override public void onStop() { sendControl("pause"); }
        });
        session.setActive(true);
    }

    private void sendControl(String action) {
        Intent i = new Intent(ACTION_CONTROL);
        i.setPackage(getPackageName());
        i.putExtra("action", action);
        sendBroadcast(i);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "control".equals(intent.getAction())) {
            sendControl(intent.getStringExtra("action"));
            return START_STICKY;
        }
        if (intent != null && intent.hasExtra("title")) {
            String t = intent.getStringExtra("title");
            if (t != null && !t.isEmpty()) title = t;
        }
        if (!wakeLock.isHeld()) wakeLock.acquire();
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(7, n);
        }
        updateSession(true);
        return START_STICKY;
    }

    private void updateSession(boolean playing) {
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Pixel Player")
                .build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, playing ? 1f : 0f)
                .build());
    }

    private PendingIntent controlIntent(String action, int code) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction("control");
        i.putExtra("action", action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH, "Pixel Player",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setContentTitle(title)
                .setContentText("Pixel Player · playing together")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "Pause", controlIntent("pause", 1)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_play, "Play", controlIntent("play", 2)).build())
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1))
                .build();
    }

    @Override public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
