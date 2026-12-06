package com.anland.consumer.webrtc;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import com.anland.consumer.MainActivity;
import com.anland.consumer.R;

/**
 * Keeps the WebRTC stream alive while the window is not on screen.
 *
 * <p>A backgrounded app is a cached app: the system freezes its threads, and a
 * frozen app looks identical to a dead phone from the viewer's side -- the
 * signalling socket stops answering and ICE never completes. A foreground
 * service is the only thing Android lets an app use to say "keep this running",
 * so the exporter starts one for as long as it exists.</p>
 *
 * <p>The service is also what makes "leave the phone in your pocket" work: the
 * display pipeline is deliberately not torn down on the way to the background
 * (see {@code MainActivity.onStop}), and this notification explains why the app
 * is still running with its window gone.</p>
 */
public final class StreamingService extends Service {
    private static final String TAG = "AnlandRtcService";
    private static final String CHANNEL = "webrtc_stream";
    private static final String STOP = "com.anland.consumer.STOP_STREAMING";
    private static final int NOTIFICATION_ID = 3;

    private static volatile StreamingService running;
    private PendingIntent contentIntent;
    private PendingIntent stopAction;

    /** Start (or refresh) the foreground service. Safe to call repeatedly. */
    static void launch(Context context) {
        if (context == null)
            return;
        try {
            context.startForegroundService(new Intent(context, StreamingService.class));
        } catch (Exception e) {
            // Android 12+ may refuse a background start; the stream still works
            // while the app is visible, so this must never take the exporter down.
            Log.w(TAG, "could not start streaming service: " + e.getMessage());
        }
    }

    static void stop(Context context) {
        if (context == null)
            return;
        try {
            context.stopService(new Intent(context, StreamingService.class));
        } catch (Exception ignored) {
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    getString(R.string.webrtc_service_channel), NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            WebRtcStreamManager.get().stopFromNotification();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            Notification notification = notification();
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else
                startForeground(NOTIFICATION_ID, notification);
        } catch (IllegalStateException | SecurityException e) {
            // No notification permission, or the type was refused: the stream is
            // still valid while the app is visible, so keep it and lose only the
            // guarantee of surviving the background.
            Log.w(TAG, "could not enter foreground: " + e.getMessage());
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        cancelIntents();
        Intent open = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        contentIntent = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        stopAction = PendingIntent.getService(this, 0,
                new Intent(this, StreamingService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.webrtc_service_title))
                .setContentText(getString(R.string.webrtc_service_text))
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(contentIntent)
                .addAction(new Notification.Action.Builder(null,
                        getString(R.string.webrtc_service_stop), stopAction).build())
                .build();
    }

    private void cancelIntents() {
        if (contentIntent != null) {
            contentIntent.cancel();
            contentIntent = null;
        }
        if (stopAction != null) {
            stopAction.cancel();
            stopAction = null;
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        if (running == this)
            running = null;
        cancelIntents();
        super.onDestroy();
    }
}
