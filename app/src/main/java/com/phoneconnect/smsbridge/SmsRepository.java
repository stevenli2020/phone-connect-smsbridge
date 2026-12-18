package com.phoneconnect.smsbridge;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only access to the SMS inbox. Metadata is cached in memory (never persisted);
 * bodies are fetched on demand for the current page only. SMS content and numbers are
 * never logged: only exception class names are.
 */
public class SmsRepository {

    private static final String TAG = "SmsRepository";

    public static final long CACHE_TTL_MS = 5000L;
    public static final int SNIPPET_LENGTH = 120;
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private static final Uri INBOX_URI = Uri.parse("content://sms/inbox");
    private static final Uri SIMINFO_URI = Uri.parse("content://telephony/siminfo");

    // ---------- model ----------

    public static class RepoException extends Exception {
        public final boolean permissionDenied;

        public RepoException(boolean permissionDenied, String exceptionClassName) {
            super(exceptionClassName);
            this.permissionDenied = permissionDenied;
        }
    }

    public static class SmsMeta {
        public final long id;
        public final String address;
        public final long dateMs;
        public final boolean read;
        public final int subId;

        SmsMeta(long id, String address, long dateMs, boolean read, int subId) {
            this.id = id;
            this.address = address;
            this.dateMs = dateMs;
            this.read = read;
            this.subId = subId;
        }
    }

    public static class SimInfo {
        public final int id;
        public final int simId;
        public final String displayName; // nullable
        public final String number;      // nullable

        SimInfo(int id, int simId, String displayName, String number) {
            this.id = id;
            this.simId = simId;
            this.displayName = displayName;
            this.number = number;
        }
    }

    public static class SmsItem {
        public final SmsMeta meta;
        public final SimInfo sim; // nullable
        public final String bodySnippet;
        public final boolean bodyTruncated;

        SmsItem(SmsMeta meta, SimInfo sim, String bodySnippet, boolean bodyTruncated) {
            this.meta = meta;
            this.sim = sim;
            this.bodySnippet = bodySnippet;
            this.bodyTruncated = bodyTruncated;
        }
    }

    public static class Page {
        public final int page;
        public final int pageSize;
        public final int totalMatching;
        public final int totalPages;
        public final boolean unreadOnly;
        public final List<SmsItem> items;

        Page(int page, int pageSize, int totalMatching, int totalPages, boolean unreadOnly,
             List<SmsItem> items) {
            this.page = page;
            this.pageSize = pageSize;
            this.totalMatching = totalMatching;
            this.totalPages = totalPages;
            this.unreadOnly = unreadOnly;
            this.items = items;
        }
    }

    public static class Summary {
        public final int total;
        public final int unread;
        public final long lastRefreshMs;
        public final List<SimInfo> sims;

        Summary(int total, int unread, long lastRefreshMs, List<SimInfo> sims) {
            this.total = total;
            this.unread = unread;
            this.lastRefreshMs = lastRefreshMs;
            this.sims = sims;
        }
    }

    public static class MessageDetail {
        public final SmsMeta meta;
        public final int type;
        public final String body;
        public final SimInfo sim; // nullable

        MessageDetail(SmsMeta meta, int type, String body, SimInfo sim) {
            this.meta = meta;
            this.type = type;
            this.body = body;
            this.sim = sim;
        }
    }

    // ---------- state ----------

    private final ContentResolver resolver;
    private List<SmsMeta> cache = new ArrayList<>();
    private Map<Integer, SimInfo> sims = new LinkedHashMap<>();
    private int unreadCount = 0;
    private long lastRefreshMs = 0L;

    public SmsRepository(ContentResolver resolver) {
        this.resolver = resolver;
    }

    // ---------- public API (all synchronized) ----------

    public synchronized long getLastRefreshMs() {
        return lastRefreshMs;
    }

    public synchronized Summary getSummary() throws RepoException {
        ensureFresh();
        return buildSummary();
    }

    public synchronized Summary refresh() throws RepoException {
        refreshLocked();
        return buildSummary();
    }

    public synchronized Page getPage(int page, int pageSize, boolean unreadOnly)
            throws RepoException {
        ensureFresh();
        int size = Math.max(1, Math.min(MAX_PAGE_SIZE, pageSize));
        int pg = Math.max(1, page);
        int totalMatching = unreadOnly ? unreadCount : cache.size();
        int totalPages = (int) Math.ceil(totalMatching / (double) size);

        List<SmsMeta> slice = new ArrayList<>();
        long startL = (long) (pg - 1) * size;
        if (startL < totalMatching) {
            int start = (int) startL;
            int seen = 0;
            for (SmsMeta m : cache) {
                if (unreadOnly && m.read) {
                    continue;
                }
                if (seen >= start) {
                    slice.add(m);
                    if (slice.size() >= size) {
                        break;
                    }
                }
                seen++;
            }
        }

        Map<Long, String> bodies;
        try {
            bodies = slice.isEmpty() ? new HashMap<Long, String>() : queryBodies(slice);
        } catch (SecurityException e) {
            throw denied(e);
        } catch (RuntimeException e) {
            throw failed(e);
        }

        List<SmsItem> items = new ArrayList<>(slice.size());
        for (SmsMeta m : slice) {
            String body = bodies.get(m.id);
            String snip = "";
            boolean truncated = false;
            if (body != null) {
                truncated = body.length() > SNIPPET_LENGTH;
                snip = snippet(body);
            }
            items.add(new SmsItem(m, resolveSim(m.subId), snip, truncated));
        }
        return new Page(pg, size, totalMatching, totalPages, unreadOnly, items);
    }

    /** Returns null if the message does not exist in the inbox. */
    public synchronized MessageDetail getMessage(long id) throws RepoException {
        ensureFresh();
        try {
            try (Cursor c = queryInbox(
                    new String[]{"_id", "address", "date", "read", "type", "body"},
                    "_id=?", new String[]{String.valueOf(id)}, null)) {
                if (c == null) {
                    throw new IllegalStateException("null cursor");
                }
                if (!c.moveToFirst()) {
                    return null;
                }
                SmsMeta meta = readMeta(c);
                int typeIdx = c.getColumnIndex("type");
                int type = typeIdx >= 0 ? c.getInt(typeIdx) : 1;
                int bodyIdx = c.getColumnIndex("body");
                String body = bodyIdx >= 0 ? c.getString(bodyIdx) : null;
                return new MessageDetail(meta, type, body == null ? "" : body,
                        resolveSim(meta.subId));
            }
        } catch (SecurityException e) {
            throw denied(e);
        } catch (RuntimeException e) {
            throw failed(e);
        }
    }

    // ---------- internals ----------

    private Summary buildSummary() {
        return new Summary(cache.size(), unreadCount, lastRefreshMs,
                new ArrayList<>(sims.values()));
    }

    private void ensureFresh() throws RepoException {
        long now = System.currentTimeMillis();
        if (lastRefreshMs == 0L || now - lastRefreshMs > CACHE_TTL_MS) {
            refreshLocked();
        }
    }

    private void refreshLocked() throws RepoException {
        try {
            List<SmsMeta> list = queryInboxMeta();
            Map<Integer, SimInfo> simMap = querySims();
            int unread = 0;
            for (SmsMeta m : list) {
                if (!m.read) {
                    unread++;
                }
            }
            cache = list;
            sims = simMap;
            unreadCount = unread;
            lastRefreshMs = System.currentTimeMillis();
        } catch (SecurityException e) {
            throw denied(e);
        } catch (RuntimeException e) {
            throw failed(e);
        }
    }

    private List<SmsMeta> queryInboxMeta() {
        List<SmsMeta> out = new ArrayList<>();
        try (Cursor c = queryInbox(new String[]{"_id", "address", "date", "read"},
                null, null, "date DESC")) {
            if (c == null) {
                throw new IllegalStateException("null cursor");
            }
            while (c.moveToNext()) {
                out.add(readMeta(c));
            }
        }
        return out;
    }

    /** Queries the inbox with sub_id appended; retries without it if the column is missing. */
    private Cursor queryInbox(String[] baseCols, String selection, String[] args, String sort) {
        String[] withSub = Arrays.copyOf(baseCols, baseCols.length + 1);
        withSub[baseCols.length] = "sub_id";
        try {
            return resolver.query(INBOX_URI, withSub, selection, args, sort);
        } catch (SecurityException e) {
            throw e;
        } catch (RuntimeException e) {
            return resolver.query(INBOX_URI, baseCols, selection, args, sort);
        }
    }

    private static SmsMeta readMeta(Cursor c) {
        long id = c.getLong(c.getColumnIndexOrThrow("_id"));
        String address = c.getString(c.getColumnIndexOrThrow("address"));
        long date = c.getLong(c.getColumnIndexOrThrow("date"));
        boolean read = c.getInt(c.getColumnIndexOrThrow("read")) != 0;
        int subIdx = c.getColumnIndex("sub_id");
        int subId = (subIdx >= 0 && !c.isNull(subIdx)) ? c.getInt(subIdx) : -1;
        return new SmsMeta(id, address == null ? "" : address, date, read, subId);
    }

    private Map<Long, String> queryBodies(List<SmsMeta> metas) {
        StringBuilder sel = new StringBuilder("_id IN (");
        String[] args = new String[metas.size()];
        for (int i = 0; i < metas.size(); i++) {
            if (i > 0) {
                sel.append(',');
            }
            sel.append('?');
            args[i] = String.valueOf(metas.get(i).id);
        }
        sel.append(')');

        Map<Long, String> out = new HashMap<>();
        try (Cursor c = resolver.query(INBOX_URI, new String[]{"_id", "body"},
                sel.toString(), args, null)) {
            if (c == null) {
                throw new IllegalStateException("null cursor");
            }
            int idIdx = c.getColumnIndexOrThrow("_id");
            int bodyIdx = c.getColumnIndexOrThrow("body");
            while (c.moveToNext()) {
                String b = c.getString(bodyIdx);
                out.put(c.getLong(idIdx), b == null ? "" : b);
            }
        }
        return out;
    }

    /** siminfo is often restricted for normal apps; any failure yields an empty map. */
    private Map<Integer, SimInfo> querySims() {
        Map<Integer, SimInfo> out = new LinkedHashMap<>();
        Cursor c = null;
        try {
            c = resolver.query(SIMINFO_URI,
                    new String[]{"_id", "number", "display_name", "sim_id"}, null, null, null);
            if (c == null) {
                return out;
            }
            int idIdx = c.getColumnIndexOrThrow("_id");
            int numIdx = c.getColumnIndexOrThrow("number");
            int nameIdx = c.getColumnIndexOrThrow("display_name");
            int slotIdx = c.getColumnIndexOrThrow("sim_id");
            while (c.moveToNext()) {
                int id = c.getInt(idIdx);
                out.put(id, new SimInfo(id, c.getInt(slotIdx),
                        emptyToNull(c.getString(nameIdx)), emptyToNull(c.getString(numIdx))));
            }
        } catch (Exception e) {
            Log.w(TAG, "siminfo unavailable: " + e.getClass().getSimpleName());
            out.clear();
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return out;
    }

    /**
     * Match siminfo._id == sub_id. If there is no match, fall back to the rows with
     * sim_id >= 0 (an active slot), but only when exactly one such row exists, so a
     * message is never attributed to the wrong card.
     */
    private SimInfo resolveSim(int subId) {
        SimInfo direct = sims.get(subId);
        if (direct != null) {
            return direct;
        }
        SimInfo only = null;
        int count = 0;
        for (SimInfo s : sims.values()) {
            if (s.simId >= 0) {
                only = s;
                count++;
            }
        }
        return count == 1 ? only : null;
    }

    private static String snippet(String body) {
        if (body.length() <= SNIPPET_LENGTH) {
            return body;
        }
        int end = SNIPPET_LENGTH;
        if (Character.isHighSurrogate(body.charAt(end - 1))) {
            end--; // don't split a surrogate pair
        }
        return body.substring(0, end);
    }

    private static String emptyToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s;
    }

    private static RepoException denied(Exception e) {
        Log.w(TAG, "access denied: " + e.getClass().getSimpleName());
        return new RepoException(true, e.getClass().getSimpleName());
    }

    private static RepoException failed(Exception e) {
        Log.w(TAG, "query failed: " + e.getClass().getSimpleName());
        return new RepoException(false, e.getClass().getSimpleName());
    }
}
