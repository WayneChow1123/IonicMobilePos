package io.ionic.starter;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Native Android WorkManager worker that uploads pending offline tasks
 * even when the app / WebView is closed or removed from Recents.
 */
public class BackgroundSyncWorker extends Worker {
    public static final String TAG = "BackgroundSyncWorker";
    public static final String PREFS_NAME = "mobilepos_bg_sync";
    public static final String KEY_BASE_URL = "base_url";
    public static final String KEY_DEVICE_ID = "device_id";
    public static final String KEY_PENDING_TASKS = "pending_tasks";
    public static final String KEY_ID_MAP = "id_map";
    public static final String KEY_NEW_ID_MAP = "new_id_map";
    public static final String KEY_COMPLETED_IDS = "completed_ids";
    public static final String KEY_SYNCED_INVOICES = "synced_invoices";
    public static final String KEY_FAILED_TASKS = "failed_tasks";
    public static final String KEY_LAST_SYNC_AT = "last_sync_at";
    public static final String KEY_LAST_ERROR = "last_error";
    public static final String KEY_PENDING_NOTIFY_TOTAL = "pending_notify_total";
    public static final String KEY_PENDING_NOTIFY_INVOICES = "pending_notify_invoices";

    private static final int MAX_RETRY_LIMIT = 5;
    public static final String NOTIFICATION_CHANNEL_ID = "mobilepos_sync_alerts_v2";
    private static final int SYNC_NOTIFICATION_ID = 2001;
    private static final int FOREGROUND_NOTIFICATION_ID = 2002;
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    static final Object SYNC_LOCK = new Object();

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build();

    public BackgroundSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public ForegroundInfo getForegroundInfo() {
        Context context = getApplicationContext();
        ensureNotificationChannel(context);
        int icon = context.getApplicationInfo().icon;
        if (icon == 0) icon = android.R.drawable.stat_notify_sync;
        android.app.Notification notification = new NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(icon)
                .setContentTitle("MobilePOS")
                .setContentText("Syncing offline invoices...")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build();
        return new ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification);
    }

    @NonNull
    @Override
    public Result doWork() {
        synchronized (SYNC_LOCK) {
            Context context = getApplicationContext();
            if (!isNetworkConnected(context)) {
                Log.i(TAG, "No network connection, scheduling retry.");
                return Result.retry();
            }

            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String baseUrl = prefs.getString(KEY_BASE_URL, "");
            String deviceId = prefs.getString(KEY_DEVICE_ID, "");
            String tasksJson = prefs.getString(KEY_PENDING_TASKS, "[]");

            if (baseUrl == null || baseUrl.trim().isEmpty()) {
                Log.i(TAG, "Base URL not configured yet, nothing to do.");
                return Result.success();
            }
            while (baseUrl.endsWith("/")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }

            JSONArray pendingArray;
            try {
                pendingArray = new JSONArray(tasksJson);
            } catch (Exception e) {
                Log.e(TAG, "Failed to parse pending_tasks JSON", e);
                return Result.success();
            }

            if (pendingArray.length() == 0) {
                Log.i(TAG, "No pending offline tasks.");
                return Result.success();
            }

            // Verify API supports offline sync protocol
            if (!verifyOfflineSyncSupport(baseUrl)) {
                Log.w(TAG, "API offline sync capability check failed, will retry later.");
                prefs.edit().putString(KEY_LAST_ERROR, "API offline sync check failed").apply();
                return Result.retry();
            }

            JSONObject idMap = readJsonObject(prefs, KEY_ID_MAP);
            JSONObject newIdMap = readJsonObject(prefs, KEY_NEW_ID_MAP);
            JSONArray completedIds = readJsonArray(prefs, KEY_COMPLETED_IDS);
            JSONObject syncedInvoices = readJsonObject(prefs, KEY_SYNCED_INVOICES);
            JSONObject failedTasks = readJsonObject(prefs, KEY_FAILED_TASKS);
            int pendingNotifyTotal = prefs.getInt(KEY_PENDING_NOTIFY_TOTAL, 0);
            int pendingNotifyInvoices = prefs.getInt(KEY_PENDING_NOTIFY_INVOICES, 0);

            List<JSONObject> tasks = new ArrayList<>();
            for (int i = 0; i < pendingArray.length(); i++) {
                JSONObject obj = pendingArray.optJSONObject(i);
                if (obj == null) continue;
                String tid = obj.optString("id", "");
                // Never re-upload a task that was already synced in a previous run
                if (!tid.isEmpty() && arrayContains(completedIds, tid)) {
                    continue;
                }
                tasks.add(obj);
            }

            if (tasks.isEmpty()) {
                prefs.edit().putString(KEY_PENDING_TASKS, "[]").apply();
                Log.i(TAG, "All queued tasks were already completed.");
                return Result.success();
            }

            Collections.sort(tasks, Comparator.comparingInt(t -> getTaskPriority(t.optString("type", ""))));

            boolean shouldRetry = false;
            List<JSONObject> remaining = new ArrayList<>();
            int successCount = 0;
            int invoiceSyncedCount = 0;
            String lastError = null;

            for (int i = 0; i < tasks.size(); i++) {
                if (isStopped()) {
                    Log.i(TAG, "Worker stopped by system at index " + i + "/" + tasks.size() + ", saving progress and scheduling retry.");
                    shouldRetry = true;
                    for (int j = i; j < tasks.size(); j++) {
                        remaining.add(tasks.get(j));
                    }
                    break;
                }

                JSONObject task = tasks.get(i);
                String taskId = task.optString("id", "");
                String type = task.optString("type", "");
                String status = task.optString("status", "pending");
                int retryCount = task.optInt("retryCount", 0);

                if ("failed".equals(status) || retryCount >= MAX_RETRY_LIMIT) {
                    remaining.add(task);
                    continue;
                }

                String operationId = task.optString("operationId", "");
                if (operationId == null || operationId.trim().isEmpty()) {
                    operationId = UUID.randomUUID().toString();
                    try {
                        task.put("operationId", operationId);
                    } catch (Exception ignored) { }
                }

                try {
                    try {
                        processTask(baseUrl, deviceId, task, operationId, idMap, newIdMap, syncedInvoices);
                    } catch (NetworkSyncException firstNetErr) {
                        // Brief one-time retry for transient timeouts before stopping the batch
                        Log.w(TAG, "Transient network error on task " + taskId + ", retrying once: " + firstNetErr.getMessage());
                        try {
                            Thread.sleep(1500);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw firstNetErr;
                        }
                        if (isStopped()) {
                            throw firstNetErr;
                        }
                        processTask(baseUrl, deviceId, task, operationId, idMap, newIdMap, syncedInvoices);
                    }

                    if (!arrayContains(completedIds, taskId)) {
                        completedIds.put(taskId);
                    }
                    failedTasks.remove(taskId);
                    successCount++;
                    pendingNotifyTotal++;
                    if ("CREATE_INVOICE".equals(type)) {
                        invoiceSyncedCount++;
                        pendingNotifyInvoices++;
                    }
                    // Persist progress immediately after EVERY task so interruptions never lose progress
                    persistProgress(prefs, remaining, tasks, i + 1, idMap, newIdMap, completedIds, syncedInvoices, failedTasks, pendingNotifyTotal, pendingNotifyInvoices, successCount > 0, lastError);
                    Log.i(TAG, "Synced task: " + type + " (" + taskId + ")");
                } catch (NetworkSyncException ne) {
                    Log.w(TAG, "Network error on task " + taskId + ": " + ne.getMessage());
                    lastError = ne.getMessage();
                    shouldRetry = true;
                    // Keep this task and all subsequent tasks for next retry
                    for (int j = i; j < tasks.size(); j++) {
                        remaining.add(tasks.get(j));
                    }
                    break;
                } catch (AuthSyncException ae) {
                    Log.w(TAG, "Auth error on task " + taskId + ": " + ae.getMessage());
                    lastError = ae.getMessage();
                    for (int j = i; j < tasks.size(); j++) {
                        remaining.add(tasks.get(j));
                    }
                    break;
                } catch (Exception e) {
                    String msg = e.getMessage() != null ? e.getMessage() : "Sync failed";
                    Log.w(TAG, "Data error on task " + taskId + " (" + type + "): " + msg);
                    lastError = msg;
                    retryCount++;
                    try {
                        task.put("retryCount", retryCount);
                        task.put("lastError", msg);
                        if (retryCount >= MAX_RETRY_LIMIT) {
                            task.put("status", "failed");
                        }
                        JSONObject failMeta = new JSONObject();
                        failMeta.put("retryCount", retryCount);
                        failMeta.put("lastError", msg);
                        failMeta.put("status", retryCount >= MAX_RETRY_LIMIT ? "failed" : "pending");
                        failedTasks.put(taskId, failMeta);
                    } catch (Exception ignored) { }
                    remaining.add(task);
                    persistProgress(prefs, remaining, tasks, i + 1, idMap, newIdMap, completedIds, syncedInvoices, failedTasks, pendingNotifyTotal, pendingNotifyInvoices, successCount > 0, lastError);
                }
            }

            int retryableRemaining = 0;
            for (JSONObject r : remaining) {
                if (!"failed".equals(r.optString("status", "pending")) && r.optInt("retryCount", 0) < MAX_RETRY_LIMIT) {
                    retryableRemaining++;
                }
            }

            // Only post ONE notification when all retryable tasks have finished (accumulating across retries)
            if (!shouldRetry && retryableRemaining == 0 && pendingNotifyTotal > 0) {
                sendSyncNotification(context, pendingNotifyInvoices, pendingNotifyTotal, remaining.size());
                pendingNotifyTotal = 0;
                pendingNotifyInvoices = 0;
            }

            persistProgress(prefs, remaining, tasks, tasks.size(), idMap, newIdMap, completedIds, syncedInvoices, failedTasks, pendingNotifyTotal, pendingNotifyInvoices, successCount > 0, lastError);

            Log.i(TAG, "Background sync finished. success=" + successCount + ", invoices=" + invoiceSyncedCount + ", remaining=" + remaining.size() + ", retry=" + shouldRetry);
            return shouldRetry ? Result.retry() : Result.success();
        }
    }

    private void processTask(
            String baseUrl,
            String deviceId,
            JSONObject task,
            String operationId,
            JSONObject idMap,
            JSONObject newIdMap,
            JSONObject syncedInvoices
    ) throws Exception {
        String taskId = task.optString("id", "");
        String type = task.optString("type", "");
        JSONObject payload = task.optJSONObject("payload");
        if (payload == null) payload = new JSONObject();

        switch (type) {
            case "CREATE_CATEGORY": {
                JSONObject data = payload.has("data") && payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject(payload.toString());
                JSONObject res = executeJson("POST", baseUrl + "/Category/CreateCategory/createcategory", data.toString(), deviceId, operationId, false);
                long sid = extractServerId(res, "categoryId");
                recordIdMapping(idMap, newIdMap, "category", taskId, sid);
                break;
            }
            case "CREATE_PRODUCT": {
                JSONObject data = payload.has("data") && payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject(payload.toString());
                if (data.has("categoryId") && !data.isNull("categoryId")) {
                    data.put("categoryId", resolveId(idMap, "category", data.get("categoryId")));
                }
                JSONObject res = executeJson("POST", baseUrl + "/Product/CreateProducts/createproducts", data.toString(), deviceId, operationId, false);
                long sid = extractServerId(res, "productId");
                recordIdMapping(idMap, newIdMap, "product", taskId, sid);
                break;
            }
            case "CREATE_CUSTOMER": {
                JSONObject data = payload.has("data") && payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject(payload.toString());
                JSONObject res = executeJson("POST", baseUrl + "/Customer/CreateCustomers/createcustomers", data.toString(), deviceId, operationId, false);
                long sid = extractServerId(res, "customerId");
                recordIdMapping(idMap, newIdMap, "customer", taskId, sid);
                break;
            }
            case "UPDATE_CATEGORY": {
                long id = resolveId(idMap, "category", payload.opt("id"));
                JSONObject data = payload.optJSONObject("data");
                executeJson("PUT", baseUrl + "/Category/EditCategory/editcategory/" + id, (data != null ? data : payload).toString(), deviceId, operationId, false);
                break;
            }
            case "DELETE_CATEGORY": {
                long id = resolveId(idMap, "category", payload.opt("id"));
                executeJson("DELETE", baseUrl + "/Category/DeleteCategory/deletecategory/" + id, null, deviceId, operationId, true);
                break;
            }
            case "UPDATE_PRODUCT": {
                String pid = payload.has("id") ? String.valueOf(payload.opt("id")) : taskId.replace("upd_prod_", "");
                JSONObject data = payload.optJSONObject("data");
                executeJson("PUT", baseUrl + "/Product/EditProduct/editproduct/" + pid, (data != null ? data : payload).toString(), deviceId, operationId, false);
                break;
            }
            case "DELETE_PRODUCT": {
                String pid = payload.has("id") ? String.valueOf(payload.opt("id")) : taskId.replace("del_prod_", "");
                executeJson("DELETE", baseUrl + "/Product/DeleteProduct/deleteproduct/" + pid, null, deviceId, operationId, true);
                break;
            }
            case "ACTIVATE_PRODUCT": {
                String pid = payload.has("id") ? String.valueOf(payload.opt("id")) : taskId.replace("act_prod_", "");
                executeJson("PATCH", baseUrl + "/Product/ActivateProduct/activateproduct/" + pid, "{}", deviceId, operationId, false);
                break;
            }
            case "DEACTIVATE_PRODUCT": {
                String pid = payload.has("id") ? String.valueOf(payload.opt("id")) : taskId.replace("deact_prod_", "");
                executeJson("PATCH", baseUrl + "/Product/DeactivateProduct/deactivateproduct/" + pid, "{}", deviceId, operationId, false);
                break;
            }
            case "ADD_STOCK": {
                String pid = payload.has("id") ? String.valueOf(payload.opt("id")) : taskId.replace("stock_prod_", "").split("_")[0];
                JSONObject body = new JSONObject();
                body.put("quantity", payload.optDouble("quantity", 0));
                executeJson("PATCH", baseUrl + "/Product/AddStock/addstock/" + pid, body.toString(), deviceId, operationId, false);
                break;
            }
            case "CREATE_CUSTOMER_PRICE": {
                Object cid = payload.opt("customerId");
                JSONObject data = payload.optJSONObject("data");
                executeJson("POST", baseUrl + "/Customer/CreateCustomerProductPrice/customers/" + cid + "/product-prices", (data != null ? data : payload).toString(), deviceId, operationId, false);
                break;
            }
            case "UPDATE_CUSTOMER_PRICE": {
                Object cid = payload.opt("customerId");
                Object pid = payload.opt("productId");
                JSONObject data = payload.optJSONObject("data");
                executeJson("PATCH", baseUrl + "/Customer/UpdateCustomerProductPrice/customers/" + cid + "/product-prices/" + pid, (data != null ? data : payload).toString(), deviceId, operationId, false);
                break;
            }
            case "DELETE_CUSTOMER_PRICE": {
                Object cid = payload.opt("customerId");
                Object pid = payload.opt("productId");
                executeJson("DELETE", baseUrl + "/Customer/DeleteCustomerProductPrice/customers/" + cid + "/product-prices/" + pid, null, deviceId, operationId, true);
                break;
            }
            case "UPDATE_CUSTOMER": {
                Object cid = payload.opt("id");
                JSONObject data = payload.optJSONObject("data");
                executeJson("PUT", baseUrl + "/Customer/EditCustomer/editcustomers/" + cid, (data != null ? data : payload).toString(), deviceId, operationId, false);
                break;
            }
            case "DELETE_CUSTOMER": {
                Object cid = payload.opt("id");
                executeJson("DELETE", baseUrl + "/Customer/DeleteCustomer/deletecustomer/" + cid, null, deviceId, operationId, true);
                break;
            }
            case "CREATE_INVOICE": {
                JSONObject data = new JSONObject(payload.toString());
                if (data.has("customerId") && !data.isNull("customerId")) {
                    data.put("customerId", resolveId(idMap, "customer", data.get("customerId")));
                }
                JSONArray items = data.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && it.has("productId") && !it.isNull("productId")) {
                            it.put("productId", resolveId(idMap, "product", it.get("productId")));
                        }
                    }
                }
                if (data.has("selectedCreditNoteId") && !data.isNull("selectedCreditNoteId") && !String.valueOf(data.opt("selectedCreditNoteId")).isEmpty()) {
                    data.put("selectedCreditNoteId", resolveId(idMap, "cn", data.get("selectedCreditNoteId")));
                }
                JSONArray cnIds = data.optJSONArray("selectedCreditNoteIds");
                if (cnIds != null) {
                    JSONArray resolved = new JSONArray();
                    for (int i = 0; i < cnIds.length(); i++) {
                        resolved.put(resolveId(idMap, "cn", cnIds.get(i)));
                    }
                    data.put("selectedCreditNoteIds", resolved);
                }

                JSONObject res = executeJson("POST", baseUrl + "/Invoice/CreateInvoice/invoices", data.toString(), deviceId, operationId, false);
                long serverId = extractServerId(res, "invoiceId");
                recordIdMapping(idMap, newIdMap, "invoice", taskId, serverId);
                syncedInvoices.put(taskId, serverId);

                String changeCnId = data.optString("offlineChangeCreditNoteId", "");
                if (!changeCnId.isEmpty() && res.has("changeCreditNoteId") && !res.isNull("changeCreditNoteId")) {
                    long serverCnId = res.optLong("changeCreditNoteId", 0);
                    if (serverCnId > 0) {
                        recordIdMapping(idMap, newIdMap, "cn", changeCnId, serverCnId);
                    }
                }
                break;
            }
            case "UPDATE_INVOICE": {
                JSONObject rawData = payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject(payload.toString());
                Object invId = payload.has("invoiceId") ? payload.opt("invoiceId")
                        : (payload.has("id") ? payload.opt("id") : taskId.replace("upd_inv_", ""));
                long realInvId = resolveId(idMap, "invoice", invId);
                if (rawData.has("customerId") && !rawData.isNull("customerId")) {
                    rawData.put("customerId", resolveId(idMap, "customer", rawData.get("customerId")));
                }
                JSONArray items = rawData.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && it.has("productId") && !it.isNull("productId")) {
                            it.put("productId", resolveId(idMap, "product", it.get("productId")));
                        }
                    }
                }
                executeJson("PATCH", baseUrl + "/Invoice/UpdateInvoice/invoices/" + realInvId, rawData.toString(), deviceId, operationId, false);
                break;
            }
            case "DELETE_INVOICE": {
                Object targetId = payload.opt("invoiceId");
                long realDeleteId = resolveId(idMap, "invoice", targetId);
                executeJson("DELETE", baseUrl + "/Invoice/DeleteInvoice/invoices/" + realDeleteId, null, deviceId, operationId, true);
                break;
            }
            case "CREATE_CN": {
                JSONObject data = payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject();
                JSONArray items = data.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && it.has("productId") && !it.isNull("productId")) {
                            it.put("productId", resolveId(idMap, "product", it.get("productId")));
                        }
                    }
                }
                long invoiceId = resolveId(idMap, "invoice", payload.opt("invoiceId"));
                JSONObject res = executeJson("POST", baseUrl + "/Credit/CreateCreditNote/invoices/" + invoiceId + "/credit-notes", data.toString(), deviceId, operationId, false);
                long serverCnId = extractServerId(res, "cnId");
                recordIdMapping(idMap, newIdMap, "cn", taskId, serverCnId);
                break;
            }
            case "CREATE_GLOBAL_CN": {
                JSONObject data = payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject();
                JSONArray items = data.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && it.has("productId") && !it.isNull("productId")) {
                            it.put("productId", resolveId(idMap, "product", it.get("productId")));
                        }
                    }
                }
                long customerId = resolveId(idMap, "customer", payload.opt("customerId"));
                Object preferred = data.has("preferredInvoiceId") && !data.isNull("preferredInvoiceId")
                        ? data.opt("preferredInvoiceId") : payload.opt("invoiceId");
                if (preferred != null && !String.valueOf(preferred).isEmpty() && !"null".equals(String.valueOf(preferred))) {
                    data.put("preferredInvoiceId", resolveId(idMap, "invoice", preferred));
                }
                JSONObject res = executeJson("POST", baseUrl + "/Credit/CreateGlobalCreditNote/customers/" + customerId + "/credit-notes-global", data.toString(), deviceId, operationId, false);
                long serverCnId = extractServerId(res, "cnId");
                recordIdMapping(idMap, newIdMap, "cn", taskId, serverCnId);
                break;
            }
            case "UPDATE_CN": {
                Object cnId = payload.opt("cnId");
                JSONObject data = payload.optJSONObject("data");
                executeJson("PUT", baseUrl + "/Credit/UpdateCreditNote/credit-notes/" + cnId, (data != null ? data : payload).toString(), deviceId, operationId, false);
                break;
            }
            case "DELETE_CN": {
                Object invoiceId = payload.opt("invoiceId");
                Object cnId = payload.opt("cnId");
                executeJson("DELETE", baseUrl + "/Credit/DeleteCreditNote/invoices/" + invoiceId + "/credit-notes/" + cnId, null, deviceId, operationId, true);
                break;
            }
            case "USE_CN": {
                Object reqInv = payload.has("requestedInvoiceId") && !payload.isNull("requestedInvoiceId")
                        ? payload.opt("requestedInvoiceId") : payload.opt("invoiceId");
                long invoiceId = resolveId(idMap, "invoice", reqInv);
                long cnId = resolveId(idMap, "cn", payload.opt("cnId"));
                JSONObject body = payload.optJSONObject("requestBody");
                if (body == null) {
                    body = new JSONObject();
                    body.put("expectedInvoiceId", invoiceId);
                    body.put("expectedAmount", payload.opt("amount"));
                }
                executeJson("PATCH", baseUrl + "/Credit/UseCreditNote/invoices/" + invoiceId + "/credit-notes/" + cnId + "/use", body.toString(), deviceId, operationId, false);
                break;
            }
            case "CREATE_BULK_PAYMENT": {
                JSONObject data = payload.optJSONObject("data") != null
                        ? new JSONObject(payload.getJSONObject("data").toString())
                        : new JSONObject(payload.toString());
                if (data.has("customerId") && !data.isNull("customerId")) {
                    data.put("customerId", resolveId(idMap, "customer", data.get("customerId")));
                }
                JSONArray payments = data.optJSONArray("payments");
                if (payments != null) {
                    for (int i = 0; i < payments.length(); i++) {
                        JSONObject p = payments.optJSONObject(i);
                        if (p != null && p.has("invoiceId") && !p.isNull("invoiceId")) {
                            p.put("invoiceId", resolveId(idMap, "invoice", p.get("invoiceId")));
                        }
                    }
                }
                JSONObject res = executeJson("POST", baseUrl + "/Payment/CreateBulkPayment/bulk-payments", data.toString(), deviceId, operationId, false);
                JSONArray localCreated = payload.optJSONArray("createdPayments");
                JSONArray serverPayments = res.optJSONArray("payments");
                if (localCreated != null && serverPayments != null) {
                    for (int i = 0; i < localCreated.length(); i++) {
                        JSONObject local = localCreated.optJSONObject(i);
                        if (local == null) continue;
                        String localInvId = String.valueOf(local.opt("invoiceId"));
                        for (int j = 0; j < serverPayments.length(); j++) {
                            JSONObject sp = serverPayments.optJSONObject(j);
                            if (sp != null && localInvId.equals(String.valueOf(sp.opt("invoiceId")))) {
                                long paymentId = sp.optLong("paymentId", 0);
                                if (paymentId > 0) {
                                    recordIdMapping(idMap, newIdMap, "payment", String.valueOf(local.opt("paymentId")), paymentId);
                                }
                                break;
                            }
                        }
                    }
                }
                String changeCnId = payload.optString("changeCreditNoteId", "");
                if (!changeCnId.isEmpty() && res.has("changeCreditNoteId") && !res.isNull("changeCreditNoteId")) {
                    long serverCnId = res.optLong("changeCreditNoteId", 0);
                    if (serverCnId > 0) {
                        recordIdMapping(idMap, newIdMap, "cn", changeCnId, serverCnId);
                    }
                }
                break;
            }
            case "DELETE_PAYMENT": {
                Object paymentId = payload.opt("paymentId");
                executeJson("DELETE", baseUrl + "/Payment/DeletePayment/payments/" + paymentId, null, deviceId, operationId, true);
                break;
            }
            default:
                throw new IllegalArgumentException("Unsupported sync task: " + type);
        }
    }

    private boolean verifyOfflineSyncSupport(String baseUrl) {
        Request req = new Request.Builder()
                .url(baseUrl + "/System/GetOfflineSyncCapabilities")
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) return false;
            String body = resp.body() != null ? resp.body().string() : "{}";
            JSONObject json = new JSONObject(body);
            return json.optInt("protocolVersion", 0) == 1 && json.optBoolean("explicitCreditSelection", false);
        } catch (Exception e) {
            return false;
        }
    }

    private JSONObject executeJson(
            String method,
            String url,
            String jsonBody,
            String deviceId,
            String operationId,
            boolean ignore404
    ) throws Exception {
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("X-Client-Operation-Source", "offline-sync");
        if (deviceId != null && !deviceId.isEmpty()) {
            builder.header("X-Client-Device-Id", deviceId);
        }
        if (operationId != null && !operationId.isEmpty()) {
            builder.header("X-Offline-Operation-Id", operationId);
        }

        RequestBody body = jsonBody != null ? RequestBody.create(jsonBody, JSON_MEDIA) : null;
        if ("POST".equals(method)) {
            builder.post(body != null ? body : RequestBody.create("{}", JSON_MEDIA));
        } else if ("PUT".equals(method)) {
            builder.put(body != null ? body : RequestBody.create("{}", JSON_MEDIA));
        } else if ("PATCH".equals(method)) {
            builder.patch(body != null ? body : RequestBody.create("{}", JSON_MEDIA));
        } else if ("DELETE".equals(method)) {
            builder.delete();
        } else {
            builder.get();
        }

        try (Response resp = client.newCall(builder.build()).execute()) {
            int code = resp.code();
            String respText = resp.body() != null ? resp.body().string() : "";
            if (ignore404 && code == 404) {
                return new JSONObject();
            }
            if (code == 401 || code == 403) {
                throw new AuthSyncException("HTTP " + code + ": Unauthorized");
            }
            if (code >= 500) {
                throw new NetworkSyncException("HTTP " + code + ": Server error");
            }
            if (!resp.isSuccessful()) {
                String msg = respText;
                try {
                    JSONObject errJson = new JSONObject(respText);
                    if (errJson.has("message")) msg = errJson.optString("message", respText);
                } catch (Exception ignored) { }
                throw new IllegalStateException(msg != null && !msg.isEmpty() ? msg : ("HTTP " + code));
            }
            if (respText == null || respText.trim().isEmpty()) {
                return new JSONObject();
            }
            try {
                return new JSONObject(respText);
            } catch (Exception e) {
                return new JSONObject();
            }
        } catch (IOException ioe) {
            throw new NetworkSyncException(ioe.getMessage() != null ? ioe.getMessage() : "Network unreachable");
        }
    }

    private long extractServerId(JSONObject res, String preferredKey) {
        if (res == null) return 0;
        long v = res.optLong(preferredKey, 0);
        if (v > 0) return v;
        v = res.optLong("id", 0);
        if (v > 0) return v;
        JSONObject data = res.optJSONObject("data");
        if (data != null) {
            v = data.optLong("id", 0);
            if (v > 0) return v;
        }
        return 0;
    }

    private void recordIdMapping(JSONObject idMap, JSONObject newIdMap, String type, String oldId, long serverId) {
        if (serverId <= 0 || oldId == null || oldId.isEmpty()) return;
        try {
            String key = type + ":" + oldId;
            idMap.put(key, serverId);
            newIdMap.put(key, serverId);
        } catch (Exception ignored) { }
    }

    private long resolveId(JSONObject idMap, String type, Object rawId) throws Exception {
        if (rawId == null) throw new IllegalStateException("Missing " + type + " ID");
        String str = String.valueOf(rawId).trim();
        String key = type + ":" + str;
        if (idMap.has(key)) {
            long mapped = idMap.optLong(key, 0);
            if (mapped > 0) return mapped;
        }
        try {
            long parsed = Long.parseLong(str);
            if (parsed > 0) return parsed;
        } catch (NumberFormatException ignored) { }
        throw new IllegalStateException("Waiting for " + type + " " + str + " to sync");
    }

    private int getTaskPriority(String type) {
        if ("CREATE_CATEGORY".equals(type)) return -2;
        if ("CREATE_PRODUCT".equals(type) || "CREATE_CUSTOMER".equals(type)) return -1;
        if ("UPDATE_CATEGORY".equals(type)) return 0;
        if ("CREATE_INVOICE".equals(type)) return 1;
        if ("UPDATE_INVOICE".equals(type)) return 2;
        if (type.startsWith("UPDATE_PROD") || type.startsWith("ACTIVATE") || type.startsWith("DEACTIVATE") || type.startsWith("ADD_STOCK")) return 3;
        if ("CREATE_CN".equals(type) || "CREATE_GLOBAL_CN".equals(type)) return 4;
        if ("UPDATE_CN".equals(type)) return 5;
        if ("CREATE_BULK_PAYMENT".equals(type)) return 6;
        if ("USE_CN".equals(type)) return 7;
        return 10;
    }

    private static boolean isNetworkConnected(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network network = cm.getActiveNetwork();
            if (network == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    private static JSONObject readJsonObject(SharedPreferences prefs, String key) {
        try {
            return new JSONObject(prefs.getString(key, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONArray readJsonArray(SharedPreferences prefs, String key) {
        try {
            return new JSONArray(prefs.getString(key, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static void ensureNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            NotificationChannel channel = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Offline Sync Alerts",
                    NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("Alerts when offline invoices and tasks finish syncing in the background.");
            channel.enableVibration(true);
            channel.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(channel);
        }
    }

    private void sendSyncNotification(Context context, int invoiceCount, int totalSynced, int remainingCount) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    Log.i(TAG, "POST_NOTIFICATIONS not granted, skipping sync notification.");
                    return;
                }
            }

            ensureNotificationChannel(context);

            String title = "MobilePOS Sync Complete";
            String message;
            if (invoiceCount > 0 && invoiceCount == totalSynced) {
                message = invoiceCount + (invoiceCount == 1 ? " invoice synced." : " invoices synced.");
            } else if (invoiceCount > 0) {
                message = invoiceCount + (invoiceCount == 1 ? " invoice synced (" : " invoices synced (") + totalSynced + " total items).";
            } else {
                message = totalSynced + (totalSynced == 1 ? " offline item synced." : " offline items synced.");
            }
            if (remainingCount > 0) {
                message += " " + remainingCount + " pending.";
            }

            Intent openIntent = new Intent(context, MainActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getActivity(context, 0, openIntent, flags);

            int icon = context.getApplicationInfo().icon;
            if (icon == 0) icon = android.R.drawable.stat_notify_sync;

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                    .setSmallIcon(icon)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent);

            NotificationManagerCompat.from(context).notify(SYNC_NOTIFICATION_ID, builder.build());
        } catch (Exception e) {
            Log.w(TAG, "Failed to post sync notification: " + e.getMessage());
        }
    }

    private void persistProgress(
            SharedPreferences prefs,
            List<JSONObject> alreadyRemaining,
            List<JSONObject> allTasks,
            int nextIndex,
            JSONObject idMap,
            JSONObject newIdMap,
            JSONArray completedIds,
            JSONObject syncedInvoices,
            JSONObject failedTasks,
            int pendingNotifyTotal,
            int pendingNotifyInvoices,
            boolean updateLastSyncAt,
            String lastError
    ) {
        JSONArray remainingArr = new JSONArray();
        for (JSONObject r : alreadyRemaining) {
            remainingArr.put(r);
        }
        for (int j = nextIndex; j < allTasks.size(); j++) {
            remainingArr.put(allTasks.get(j));
        }
        SharedPreferences.Editor editor = prefs.edit();
        editor.putString(KEY_PENDING_TASKS, remainingArr.toString());
        editor.putString(KEY_ID_MAP, idMap.toString());
        editor.putString(KEY_NEW_ID_MAP, newIdMap.toString());
        editor.putString(KEY_COMPLETED_IDS, completedIds.toString());
        editor.putString(KEY_SYNCED_INVOICES, syncedInvoices.toString());
        editor.putString(KEY_FAILED_TASKS, failedTasks.toString());
        editor.putInt(KEY_PENDING_NOTIFY_TOTAL, pendingNotifyTotal);
        editor.putInt(KEY_PENDING_NOTIFY_INVOICES, pendingNotifyInvoices);
        if (updateLastSyncAt) {
            editor.putLong(KEY_LAST_SYNC_AT, System.currentTimeMillis());
        }
        if (lastError != null) {
            editor.putString(KEY_LAST_ERROR, lastError);
        } else {
            editor.remove(KEY_LAST_ERROR);
        }
        editor.apply();
    }

    static boolean arrayContains(JSONArray arr, String value) {
        for (int i = 0; i < arr.length(); i++) {
            if (value.equals(arr.optString(i, ""))) return true;
        }
        return false;
    }

    private static class NetworkSyncException extends Exception {
        NetworkSyncException(String message) { super(message); }
    }

    private static class AuthSyncException extends Exception {
        AuthSyncException(String message) { super(message); }
    }
}
