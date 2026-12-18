package com.phoneconnect.smsbridge;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Loopback-only JSON API. Binds 127.0.0.1 (never 0.0.0.0); reached from the Pi through
 * "adb forward". Never logs SMS bodies or numbers.
 */
public class SmsHttpServer extends NanoHTTPD {

    private static final String TAG = "SmsHttpServer";
    public static final String VERSION = "1.0.0";
    private static final String MIME_JSON = "application/json; charset=utf-8";

    private final Context context;
    private final SmsRepository repo;
    private final int port;

    private static class BadRequestException extends Exception {
        BadRequestException(String message) {
            super(message);
        }
    }

    public SmsHttpServer(Context context, SmsRepository repo, int port) {
        super("127.0.0.1", port);
        this.context = context;
        this.repo = repo;
        this.port = port;
    }

    @Override
    public Response serve(IHTTPSession session) {
        try {
            return route(session);
        } catch (Exception e) {
            Log.e(TAG, "unhandled: " + e.getClass().getSimpleName());
            return error(Response.Status.INTERNAL_ERROR, "internal error", "INTERNAL");
        }
    }

    // ---------- routing ----------

    private Response route(IHTTPSession session) throws Exception {
        Method method = session.getMethod();
        if (method != Method.GET && method != Method.POST) {
            return methodNotAllowed();
        }
        String path = normalizePath(session.getUri());
        if (method == Method.POST) {
            drainBody(session);
        }
        Map<String, String> params = session.getParms();

        if ("/health".equals(path)) {
            return method == Method.GET ? healthResponse() : methodNotAllowed();
        }

        boolean isMessage = path.startsWith("/message/");
        boolean known = "/summary".equals(path) || "/messages".equals(path)
                || "/refresh".equals(path) || isMessage;
        if (!known) {
            return error(Response.Status.NOT_FOUND, "not found", "NOT_FOUND");
        }
        boolean wantsPost = "/refresh".equals(path);
        if (wantsPost ? method != Method.POST : method != Method.GET) {
            return methodNotAllowed();
        }
        if (!hasPermission()) {
            return error(Response.Status.FORBIDDEN, "READ_SMS permission not granted",
                    "PERMISSION_DENIED");
        }

        try {
            if ("/summary".equals(path)) {
                return json(Response.Status.OK, summaryJson(repo.getSummary()));
            }
            if ("/refresh".equals(path)) {
                return json(Response.Status.OK, summaryJson(repo.refresh()));
            }
            if ("/messages".equals(path)) {
                int page = parsePage(params.get("page"));
                int pageSize = parsePageSize(params.get("page_size"));
                boolean unreadOnly = parseBool(params.get("unread_only"));
                return json(Response.Status.OK,
                        pageJson(repo.getPage(page, pageSize, unreadOnly)));
            }
            // /message/{id}
            long id = parseId(path.substring("/message/".length()));
            SmsRepository.MessageDetail d = repo.getMessage(id);
            if (d == null) {
                return error(Response.Status.NOT_FOUND, "message not found", "NOT_FOUND");
            }
            return json(Response.Status.OK, detailJson(d));
        } catch (BadRequestException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage(), "BAD_REQUEST");
        } catch (SmsRepository.RepoException e) {
            if (e.permissionDenied) {
                return error(Response.Status.FORBIDDEN, "READ_SMS permission not granted",
                        "PERMISSION_DENIED");
            }
            return error(Response.Status.INTERNAL_ERROR, "internal error", "INTERNAL");
        }
    }

    private Response healthResponse() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("service", "smsbridge");
        o.put("version", VERSION);
        o.put("permission_granted", hasPermission());
        o.put("port", port);
        o.put("last_refresh_ms", repo.getLastRefreshMs());
        return json(Response.Status.OK, o);
    }

    // ---------- JSON builders ----------

    private static JSONObject summaryJson(SmsRepository.Summary s) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("total", s.total);
        o.put("unread", s.unread);
        o.put("last_refresh_ms", s.lastRefreshMs);
        o.put("generated_at_ms", System.currentTimeMillis());
        JSONArray arr = new JSONArray();
        for (SmsRepository.SimInfo si : s.sims) {
            JSONObject so = new JSONObject();
            so.put("_id", si.id);
            so.put("sim_id", si.simId);
            so.put("display_name", nz(si.displayName));
            so.put("number", nz(si.number));
            arr.put(so);
        }
        o.put("sims", arr);
        return o;
    }

    private static JSONObject pageJson(SmsRepository.Page p) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("page", p.page);
        o.put("page_size", p.pageSize);
        o.put("total", p.totalMatching);
        o.put("total_pages", p.totalPages);
        o.put("unread_only", p.unreadOnly);
        JSONArray items = new JSONArray();
        for (SmsRepository.SmsItem it : p.items) {
            JSONObject io = new JSONObject();
            io.put("id", it.meta.id);
            io.put("address", it.meta.address);
            io.put("date_ms", it.meta.dateMs);
            io.put("read", it.meta.read);
            io.put("sub_id", it.meta.subId);
            io.put("sim_display_name", nz(it.sim == null ? null : it.sim.displayName));
            io.put("sim_number", nz(it.sim == null ? null : it.sim.number));
            io.put("body_snippet", it.bodySnippet);
            io.put("body_truncated", it.bodyTruncated);
            items.put(io);
        }
        o.put("items", items);
        return o;
    }

    private static JSONObject detailJson(SmsRepository.MessageDetail d) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", d.meta.id);
        o.put("address", d.meta.address);
        o.put("date_ms", d.meta.dateMs);
        o.put("read", d.meta.read);
        o.put("sub_id", d.meta.subId);
        o.put("type", d.type);
        o.put("sim_display_name", nz(d.sim == null ? null : d.sim.displayName));
        o.put("sim_number", nz(d.sim == null ? null : d.sim.number));
        o.put("body", d.body);
        return o;
    }

    /** JSONObject.put(key, null) would drop the key; JSONObject.NULL keeps it as null. */
    private static Object nz(String s) {
        return s == null ? JSONObject.NULL : s;
    }

    // ---------- parameter parsing ----------

    private static int parsePage(String raw) throws BadRequestException {
        if (raw == null) {
            return 1;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            if (v < 1) {
                throw new BadRequestException("invalid page");
            }
            return v;
        } catch (NumberFormatException e) {
            throw new BadRequestException("invalid page");
        }
    }

    private static int parsePageSize(String raw) throws BadRequestException {
        if (raw == null) {
            return SmsRepository.DEFAULT_PAGE_SIZE;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(1, Math.min(SmsRepository.MAX_PAGE_SIZE, v));
        } catch (NumberFormatException e) {
            throw new BadRequestException("invalid page_size");
        }
    }

    private static boolean parseBool(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static long parseId(String raw) throws BadRequestException {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new BadRequestException("invalid id");
        }
    }

    // ---------- helpers ----------

    private boolean hasPermission() {
        return context.checkSelfPermission(Manifest.permission.READ_SMS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static String normalizePath(String uri) {
        String p = (uri == null || uri.isEmpty()) ? "/" : uri;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    /** Consume any request body so keep-alive connections stay clean. */
    private static void drainBody(IHTTPSession session) {
        try {
            session.parseBody(new HashMap<String, String>());
        } catch (IOException | ResponseException ignored) {
            // body is irrelevant for POST /refresh
        }
    }

    private static Response json(Response.IStatus status, JSONObject body) {
        return newFixedLengthResponse(status, MIME_JSON, body.toString());
    }

    private static Response error(Response.IStatus status, String message, String code) {
        String body = "{\"error\":" + JSONObject.quote(message)
                + ",\"code\":" + JSONObject.quote(code) + "}";
        return newFixedLengthResponse(status, MIME_JSON, body);
    }

    private static Response methodNotAllowed() {
        Response r = error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed",
                "METHOD_NOT_ALLOWED");
        r.addHeader("Allow", "GET, POST");
        return r;
    }
}
