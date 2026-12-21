package io.ionic.starter;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.concurrent.TimeUnit;

@CapacitorPlugin(name = "BackgroundSync")
public class BackgroundSyncPlugin extends Plugin {
    private static final String UNIQUE_ONETIME_WORK = "mobilepos_bg_sync_now";
    private static final String UNIQUE_PERIODIC_WORK = "mobilepos_bg_sync_periodic";

    @PluginMethod
    public void updateQueueSnapshot(PluginCall call) {
        try {
            Context ctx = getContext();
            SharedPreferences prefs = ctx.getSharedPreferences(BackgroundSyncWorker.PREFS_NAME, Context.MODE_PRIVATE);
            String baseUrl = call.getString("baseUrl", "");
            String deviceId = call.getString("deviceId", "");
            JSArray tasks = call.getArray("tasks", new JSArray());
            JSObject idMap = call.getObject("idMap", new JSObject());

            SharedPreferences.Editor editor = prefs.edit();
            if (baseUrl != null && !baseUrl.isEmpty()) {
                editor.putString(BackgroundSyncWorker.KEY_BASE_URL, baseUrl);
            }
            if (deviceId != null && !deviceId.isEmpty()) {
                editor.putString(BackgroundSyncWorker.KEY_DEVICE_ID, deviceId);
            }
            editor.putString(BackgroundSyncWorker.KEY_PENDING_TASKS, tasks.toString());
            editor.putString(BackgroundSyncWorker.KEY_ID_MAP, idMap.toString());
            editor.apply();

            if (tasks.length() > 0) {
                enqueueWork(ctx);
            } else {
                WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE_ONETIME_WORK);
            }

            JSObject ret = new JSObject();
            ret.put("scheduled", tasks.length() > 0);
            ret.put("count", tasks.length());
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Failed to update background sync snapshot: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void schedule(PluginCall call) {
        try {
            enqueueWork(getContext());
            JSObject ret = new JSObject();
            ret.put("scheduled", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Failed to schedule background sync: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void consumeResults(PluginCall call) {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(BackgroundSyncWorker.PREFS_NAME, Context.MODE_PRIVATE);
            String completedStr = prefs.getString(BackgroundSyncWorker.KEY_COMPLETED_IDS, "[]");
            String newIdMapStr = prefs.getString(BackgroundSyncWorker.KEY_NEW_ID_MAP, "{}");
            String syncedInvsStr = prefs.getString(BackgroundSyncWorker.KEY_SYNCED_INVOICES, "{}");
            String failedStr = prefs.getString(BackgroundSyncWorker.KEY_FAILED_TASKS, "{}");
            long lastSyncAt = prefs.getLong(BackgroundSyncWorker.KEY_LAST_SYNC_AT, 0);
            String lastError = prefs.getString(BackgroundSyncWorker.KEY_LAST_ERROR, null);

            // Clear consumed deltas so JS only processes them once
            prefs.edit()
                    .putString(BackgroundSyncWorker.KEY_COMPLETED_IDS, "[]")
                    .putString(BackgroundSyncWorker.KEY_NEW_ID_MAP, "{}")
                    .putString(BackgroundSyncWorker.KEY_SYNCED_INVOICES, "{}")
                    .putString(BackgroundSyncWorker.KEY_FAILED_TASKS, "{}")
                    .remove(BackgroundSyncWorker.KEY_LAST_ERROR)
                    .apply();

            JSObject ret = new JSObject();
            ret.put("completedIds", new JSArray(completedStr));
            ret.put("newIdMap", new JSObject(newIdMapStr));
            ret.put("syncedInvoices", new JSObject(syncedInvsStr));
            ret.put("failedTasks", new JSObject(failedStr));
            ret.put("lastSyncAt", lastSyncAt);
            if (lastError != null) ret.put("lastError", lastError);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Failed to consume background sync results: " + e.getMessage(), e);
        }
    }

    public static void enqueueWorkIfNeeded(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(BackgroundSyncWorker.PREFS_NAME, Context.MODE_PRIVATE);
        String tasksJson = prefs.getString(BackgroundSyncWorker.KEY_PENDING_TASKS, "[]");
        if (tasksJson != null && !tasksJson.trim().equals("[]") && !tasksJson.trim().isEmpty()) {
            enqueueWork(context, ExistingWorkPolicy.KEEP);
        }
    }

    public static void enqueueWork(Context context) {
        enqueueWork(context, ExistingWorkPolicy.REPLACE);
    }

    public static void enqueueWork(Context context, ExistingWorkPolicy policy) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        OneTimeWorkRequest oneTime = new OneTimeWorkRequest.Builder(BackgroundSyncWorker.class)
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build();

        WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_ONETIME_WORK, policy, oneTime);

        PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(BackgroundSyncWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .build();

        WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, periodic);
    }
}
