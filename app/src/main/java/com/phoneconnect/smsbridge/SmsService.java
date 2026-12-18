package com.phoneconnect.smsbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;

import fi.iki.elonen.NanoHTTPD;

/** Foreground service hosting the loopback HTTP server. */
public class SmsService extends Service {

    private static final String TAG = "SmsService";
    public static final int HTTP_PORT = 8088;
    private static final String CHANNEL_ID = "sms_bridge";
    private static final int NOTIFICATION_ID = 1;
    private static final String NOTIFICATION_TEXT = "Phone Connect SMS service running";

    private static volatile boolean running = false;
    private static volatile String lastError = null;
    private static volatile SmsRepository repositoryRef = null;

    private SmsHttpServer server;

    public static boolean isRunning() {
        return running;
    }

    public static String getLastError() {
        return lastError;
    }

    /** 0 if the service has not refreshed yet. */
    public static long getLastRefreshMs() {
        SmsRepository r = repositoryRef;
        return r == null ? 0L : r.getLastRefreshMs();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Must be called promptly after startForegroundService() (5 s limit on API 28).
        startForeground(NOTIFICATION_ID, buildNotification());

        SmsRepository repository = new SmsRepository(getContentResolver());
        repositoryRef = repository;
        server = new SmsHttpServer(getApplicationContext(), repository, HTTP_PORT);
        try {
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            running = true;
            lastError = null;
        } catch (IOException e) {
            running = false;
            lastError = "HTTP start failed: " + e.getClass().getSimpleName();
            Log.e(TAG, lastError);
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (server != null) {
            server.stop();
            server = null;
        }
        running = false;
        repositoryRef = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "SMS Bridge", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(channel);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(NOTIFICATION_TEXT)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .build();
    }
}
