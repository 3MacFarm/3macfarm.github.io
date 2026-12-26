package com.threemac.farm;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import com.healthmarketscience.jackcess.Column;
import com.healthmarketscience.jackcess.CursorBuilder;
import com.healthmarketscience.jackcess.DataType;
import com.healthmarketscience.jackcess.Database;
import com.healthmarketscience.jackcess.DatabaseBuilder;
import com.healthmarketscience.jackcess.DateTimeType;
import com.healthmarketscience.jackcess.Row;
import com.healthmarketscience.jackcess.Table;
import com.healthmarketscience.jackcess.impl.CursorImpl;
import com.healthmarketscience.jackcess.impl.RowIdImpl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** File list + Access database engine (Jackcess) for .mdb and .accdb files. */
public class DbEngine {
    final Context ctx;
    final SharedPreferences prefs;
    Database db;
    JSONObject cur;      // current file entry
    File work;           // working copy of the current file

    DbEngine(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("farm", Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ file list
    synchronized JSONArray files() {
        try { return new JSONArray(prefs.getString("files", "[]")); } catch (Exception e) { return new JSONArray(); }
    }
    synchronized void saveFiles(JSONArray a) { prefs.edit().putString("files", a.toString()).apply(); }
    JSONObject find(String id) {
        JSONArray a = files();
        for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && id.equals(o.optString("id"))) return o; }
        return null;
    }
    void put(JSONObject f) {
        JSONArray a = files(), n = new JSONArray();
        n.put(f);
        for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && !f.optString("id").equals(o.optString("id"))) n.put(o); }
        saveFiles(n);
    }
    void update(JSONObject f) {
        JSONArray a = files();
        for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && f.optString("id").equals(o.optString("id"))) { try { a.put(i, f); } catch (Exception ignored) {} } }
        saveFiles(a);
    }
    String listFiles() { return files().toString(); }
    String lastFileId() { String id = prefs.getString("last", ""); return find(id) != null ? id : ""; }

    void renameFile(String id, String label) { JSONObject f = find(id); if (f == null) return; try { f.put("label", label); } catch (Exception ignored) {} update(f); }
    void setLock(String id, boolean v) { JSONObject f = find(id); if (f == null) return; try { f.put("lock", v); } catch (Exception ignored) {} update(f); }
    void removeFile(String id) {
        JSONObject f = find(id);
        if (f == null) return;
        if (cur != null && id.equals(cur.optString("id"))) closeDb();
        try {
            if ("drive".equals(f.optString("source"))) ctx.getContentResolver().releasePersistableUriPermission(Uri.parse(f.optString("uri")), Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {}
        new File(f.optString("local", "/nonexistent")).delete();
        workFile(f).delete();
        JSONArray a = files(), n = new JSONArray();
        for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && !id.equals(o.optString("id"))) n.put(o); }
        saveFiles(n);
    }

    static String ext(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mdb")) return ".mdb";
        return ".accdb";
    }
    static boolean isAccessName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mdb") || n.endsWith(".accdb");
    }
    static boolean isAccessHeader(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[20];
            if (in.read(b) < 20) return false;
            String s = new String(b, 4, 15, "ISO-8859-1");
            return s.startsWith("Standard Jet DB") || s.startsWith("Standard ACE DB");
        } catch (Exception e) { return false; }
    }

    /** Document info: name, size, lastModified, canWrite */
    JSONObject docInfo(Uri uri) {
        JSONObject o = new JSONObject();
        try (Cursor c = ctx.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i;
                if ((i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)) >= 0) o.put("name", c.getString(i));
                if ((i = c.getColumnIndex(OpenableColumns.SIZE)) >= 0 && !c.isNull(i)) o.put("size", c.getLong(i));
                if ((i = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)) >= 0 && !c.isNull(i)) o.put("mod", c.getLong(i));
                if ((i = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)) >= 0 && !c.isNull(i)) o.put("canWrite", (c.getInt(i) & DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0);
            }
        } catch (Exception ignored) {}
        return o;
    }

    String addPicked(Uri uri, int flags) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            boolean persistedWrite = false;
            try { cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); persistedWrite = true; }
            catch (Exception e) { try { cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {} }
            JSONObject info = docInfo(uri);
            String name = info.optString("name", "Cowshed.accdb");
            if (!isAccessName(name)) return err("الملف المختار ليس ملف Access (.accdb أو .mdb)");
            boolean canWrite = persistedWrite && info.optBoolean("canWrite", true);
            // already in the list?
            JSONArray a = files();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && uri.toString().equals(o.optString("uri"))) { o.put("canWrite", canWrite); update(o); return new JSONObject().put("id", o.optString("id")).toString(); }
            }
            JSONObject f = new JSONObject();
            String id = "f" + System.currentTimeMillis();
            f.put("id", id); f.put("uri", uri.toString()); f.put("name", name);
            f.put("label", name.replaceAll("(?i)\\.(accdb|mdb)$", ""));
            f.put("size", info.optLong("size", 0)); f.put("canWrite", canWrite); f.put("lock", false);
            f.put("source", "drive"); f.put("added", System.currentTimeMillis());
            put(f);
            return new JSONObject().put("id", id).toString();
        } catch (Exception e) { return err(e.getMessage()); }
    }

    String addLink(String url) {
        try {
            Matcher m = Pattern.compile("(?:/d/|id=)([A-Za-z0-9_-]{10,})").matcher(url == null ? "" : url);
            if (!m.find()) return err("رابط Google Drive غير صحيح");
            String fid = m.group(1);
            File dir = new File(ctx.getFilesDir(), "links"); dir.mkdirs();
            File tmp = new File(dir, fid + ".tmp");
            String name = download("https://drive.usercontent.google.com/download?id=" + fid + "&export=download&confirm=t", tmp);
            if (!isAccessHeader(tmp)) { tmp.delete(); return err("تعذّر تنزيل الملف. تأكد أن الرابط مشارك لأي شخص لديه الرابط، وأن الملف .accdb أو .mdb"); }
            if (name == null || !isAccessName(name)) name = "Cowshed" + ".accdb";
            File local = new File(dir, fid + ext(name));
            local.delete(); tmp.renameTo(local);
            JSONObject f = new JSONObject();
            String id = "l" + fid;
            f.put("id", id); f.put("local", local.getAbsolutePath()); f.put("name", name);
            f.put("label", name.replaceAll("(?i)\\.(accdb|mdb)$", "")); f.put("size", local.length());
            f.put("canWrite", false); f.put("lock", true); f.put("source", "link"); f.put("link", url); f.put("added", System.currentTimeMillis());
            put(f);
            return new JSONObject().put("id", id).toString();
        } catch (Exception e) { return err("تعذّر التنزيل: " + e.getMessage()); }
    }

    static String download(String u, File out) throws Exception {
        String name = null;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000); c.setReadTimeout(60000);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) { u = c.getHeaderField("Location"); c.disconnect(); continue; }
            String cd = c.getHeaderField("Content-Disposition");
            if (cd != null) {
                Matcher m = Pattern.compile("filename\\*?=(?:UTF-8'')?\"?([^\";]+)").matcher(cd);
                if (m.find()) name = java.net.URLDecoder.decode(m.group(1), "UTF-8");
            }
            try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(out)) { copy(in, o); }
            return name;
        }
        throw new Exception("too many redirects");
    }

    static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] b = new byte[65536]; int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        out.flush();
    }

    File workFile(JSONObject f) {
        File d = new File(ctx.getFilesDir(), "work"); d.mkdirs();
        return new File(d, f.optString("id") + ext(f.optString("name")));
    }

    // ------------------------------------------------------------ open
    synchronized void closeDb() {
        try { if (db != null) db.close(); } catch (Exception ignored) {}
        db = null;
    }

    synchronized String openFile(String id) {
        try {
            JSONObject f = find(id);
            if (f == null) return err("الملف غير موجود في القائمة");
            closeDb();
            File w = workFile(f);
            int pending = f.optInt("pending", 0);
            String notice = null;
            boolean link = "link".equals(f.optString("source"));
            if (link) {
                w = new File(f.optString("local"));
                if (!w.exists()) return err("الملف المحلي غير موجود؛ أضف الرابط مرة أخرى");
            } else if (pending > 0 && w.exists()) {
                notice = "تم فتح النسخة المحلية التي بها تعديلات لم تُحفظ بعد";
            } else {
                Uri uri = Uri.parse(f.optString("uri"));
                JSONObject info = docInfo(uri);
                try (InputStream in = ctx.getContentResolver().openInputStream(uri); OutputStream o = new FileOutputStream(w)) {
                    if (in == null) throw new Exception("null stream");
                    copy(in, o);
                } catch (Exception e) {
                    if (w.exists() && w.length() > 0) notice = "تعذّر الاتصال بـ Google Drive؛ تم فتح آخر نسخة محفوظة على الموبايل";
                    else return err("تعذّر فتح الملف من Google Drive. تأكد من الاتصال بالإنترنت ومن صلاحية الوصول.\n" + e.getMessage());
                }
                if (notice == null) {
                    f.put("baseMod", info.optLong("mod", 0));
                    f.put("baseSize", w.length());
                    f.put("size", w.length());
                    if (info.has("canWrite")) f.put("canWrite", f.optBoolean("canWrite") && info.optBoolean("canWrite"));
                    f.put("pending", 0);
                    pending = 0;
                }
            }
            if (!isAccessHeader(w)) return err("الملف ليس قاعدة بيانات Access صالحة");
            boolean ro = link || !f.optBoolean("canWrite") || f.optBoolean("lock");
            try {
                db = new DatabaseBuilder(w).setReadOnly(ro).setAutoSync(false).open();
            } catch (Exception e) {
                if (!ro) {   // e.g. old Access 97 file: read-only support only
                    db = new DatabaseBuilder(w).setReadOnly(true).open();
                    ro = true;
                    notice = "هذا الملف يُفتح للقراءة فقط (صيغة قديمة)";
                } else throw e;
            }
            db.setDateTimeType(DateTimeType.LOCAL_DATE_TIME);
            work = w;
            f.put("opened", System.currentTimeMillis());
            update(f);
            cur = new JSONObject(f.toString());
            cur.put("canWrite", !ro);
            prefs.edit().putString("last", id).apply();
            JSONArray tables = new JSONArray();
            for (String t : db.getTableNames()) tables.put(t);
            JSONObject r = new JSONObject();
            r.put("file", cur); r.put("tables", tables); r.put("pending", pending);
            r.put("format", String.valueOf(db.getFileFormat()));
            if (notice != null) r.put("notice", notice);
            return r.toString();
        } catch (Exception e) {
            return err("تعذّر فتح قاعدة البيانات: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ read
    static String jsType(DataType t) {
        switch (t) {
            case BOOLEAN: return "boolean";
            case BYTE: case INT: case LONG: case BIG_INT: return "long";
            case FLOAT: case DOUBLE: case MONEY: case NUMERIC: return "double";
            case SHORT_DATE_TIME: case EXT_DATE_TIME: return "datetime";
            case TEXT: return "text";
            case MEMO: return "memo";
            default: return "other";
        }
    }

    static Object toJson(Object v) {
        if (v == null) return JSONObject.NULL;
        if (v instanceof LocalDateTime) return v.toString();
        if (v instanceof Date) return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).format((Date) v);
        if (v instanceof Boolean || v instanceof String) return v;
        if (v instanceof BigDecimal) return ((BigDecimal) v).doubleValue();
        if (v instanceof Number) return v;
        if (v instanceof byte[]) return JSONObject.NULL;
        return String.valueOf(v);
    }

    static String rid(Row r) {
        RowIdImpl id = (RowIdImpl) r.getId();
        return id.getPageNumber() + ":" + id.getRowNumber();
    }

    JSONObject rowJson(Table t, Row r) throws Exception {
        JSONObject o = new JSONObject();
        for (Column c : t.getColumns()) {
            if (jsType(c.getType()).equals("other")) continue;
            o.put(c.getName(), toJson(r.get(c.getName())));
        }
        o.put("_rid", rid(r));
        return o;
    }

    synchronized String getTable(String name) {
        try {
            Table t = db.getTable(name);
            JSONArray cols = new JSONArray();
            for (Column c : t.getColumns()) {
                String jt = jsType(c.getType());
                if (jt.equals("other")) continue;
                cols.put(new JSONObject().put("name", c.getName()).put("type", jt).put("auto", c.isAutoNumber()));
            }
            JSONArray rows = new JSONArray();
            for (Row r : CursorBuilder.createCursor(t)) rows.put(rowJson(t, r));
            return new JSONObject().put("cols", cols).put("rows", rows).toString();
        } catch (Exception e) {
            return "{\"cols\":[],\"rows\":[]}";
        }
    }

    // ------------------------------------------------------------ edit
    static Object fromJson(Column c, Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        DataType t = c.getType();
        try {
            switch (t) {
                case BOOLEAN: return (v instanceof Boolean) ? v : Boolean.parseBoolean(String.valueOf(v));
                case BYTE: return (byte) Math.round(Double.parseDouble(String.valueOf(v)));
                case INT: return (short) Math.round(Double.parseDouble(String.valueOf(v)));
                case LONG: return (int) Math.round(Double.parseDouble(String.valueOf(v)));
                case BIG_INT: return Math.round(Double.parseDouble(String.valueOf(v)));
                case FLOAT: return Float.parseFloat(String.valueOf(v));
                case DOUBLE: return Double.parseDouble(String.valueOf(v));
                case MONEY: case NUMERIC: return new BigDecimal(String.valueOf(v));
                case SHORT_DATE_TIME: case EXT_DATE_TIME: {
                    String s = String.valueOf(v);
                    if (s.length() == 10) s += "T00:00:00";
                    if (s.length() == 16) s += ":00";
                    return LocalDateTime.parse(s.substring(0, 19));
                }
                default: return String.valueOf(v);
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("قيمة غير صحيحة في الحقل «" + c.getName() + "»: " + v);
        }
    }

    Map<String, Object> toMap(Table t, JSONObject o, Map<String, Object> base) {
        Map<String, Object> m = base != null ? base : new LinkedHashMap<>();
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k.startsWith("_")) continue;
            Column c;
            try { c = t.getColumn(k); } catch (Exception e) { continue; }
            if (c == null || c.isAutoNumber()) continue;
            m.put(k, fromJson(c, o.opt(k)));
        }
        return m;
    }

    boolean editable() { return db != null && cur != null && cur.optBoolean("canWrite") && !cur.optBoolean("lock"); }

    String afterEdit(JSONObject row) throws Exception {
        db.flush();
        JSONObject f = find(cur.optString("id"));
        int p = (f != null ? f.optInt("pending", 0) : 0) + 1;
        if (f != null) { f.put("pending", p); update(f); }
        JSONObject r = new JSONObject().put("ok", true).put("pending", p);
        if (row != null) r.put("row", row);
        return r.toString();
    }

    static String friendly(Exception e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("foreign key") || m.contains("ForeignKey") || m.contains("constraint")) return "لا يمكن الحفظ: يجب أن يكون الحيوان (الرقم والنوع) موجوداً في جدول الحيوانات، أو يوجد سجلات مرتبطة بهذا السجل.\n" + m;
        if (m.contains("unique") || m.contains("duplicate") || m.contains("Unique")) return "لا يمكن الحفظ: يوجد سجل آخر بنفس القيم (رقم مكرر).\n" + m;
        return m;
    }

    synchronized String insertRow(String table, String json) {
        if (!editable()) return err("الملف مفتوح للقراءة فقط");
        try {
            Table t = db.getTable(table);
            Map<String, Object> m = toMap(t, new JSONObject(json), null);
            t.addRowFromMap(m);
            // locate the new row: last row of the table scan matching the inserted values
            com.healthmarketscience.jackcess.Cursor c = CursorBuilder.createCursor(t);
            c.afterLast();
            Row found = null;
            for (int i = 0; i < 50; i++) {
                Row r = c.getPreviousRow();
                if (r == null) break;
                boolean same = true;
                for (Map.Entry<String, Object> e : m.entrySet()) {
                    Object a = e.getValue(), b = r.get(e.getKey());
                    if (a == null ? b != null : (b == null || !String.valueOf(a).equals(String.valueOf(b)))) { same = false; break; }
                }
                if (same) { found = r; break; }
            }
            return afterEdit(found != null ? rowJson(t, found) : null);
        } catch (Exception e) { return err(friendly(e)); }
    }

    CursorImpl seek(Table t, String rid) throws Exception {
        String[] p = rid.split(":");
        CursorImpl c = (CursorImpl) CursorBuilder.createCursor(t);
        if (!c.findRow(new RowIdImpl(Integer.parseInt(p[0]), Integer.parseInt(p[1])))) throw new Exception("السجل غير موجود (ربما تغيّر الملف). أعد فتح الملف.");
        return c;
    }

    synchronized String updateRow(String table, String rid, String json) {
        if (!editable()) return err("الملف مفتوح للقراءة فقط");
        try {
            Table t = db.getTable(table);
            CursorImpl c = seek(t, rid);
            Row r = c.getCurrentRow();
            Map<String, Object> m = new LinkedHashMap<>(r);
            toMap(t, new JSONObject(json), m);
            c.updateCurrentRowFromMap(m);
            return afterEdit(rowJson(t, c.getCurrentRow()));
        } catch (Exception e) { return err(friendly(e)); }
    }

    synchronized String deleteRow(String table, String rid) {
        if (!editable()) return err("الملف مفتوح للقراءة فقط");
        try {
            Table t = db.getTable(table);
            CursorImpl c = seek(t, rid);
            c.deleteCurrentRow();
            return afterEdit(null);
        } catch (Exception e) { return err(friendly(e)); }
    }

    // ------------------------------------------------------------ save
    void backupRemote(JSONObject f, Uri uri) {
        try {
            File d = new File(ctx.getFilesDir(), "backups"); d.mkdirs();
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
            File b = new File(d, f.optString("id") + "_" + stamp + ext(f.optString("name")));
            try (InputStream in = ctx.getContentResolver().openInputStream(uri); OutputStream o = new FileOutputStream(b)) { if (in != null) copy(in, o); }
            // keep the newest 5 backups of this file
            File[] all = d.listFiles((dir, n) -> n.startsWith(f.optString("id") + "_"));
            if (all != null && all.length > 5) {
                Arrays.sort(all, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
                for (int i = 0; i < all.length - 5; i++) all[i].delete();
            }
        } catch (Exception ignored) {}
    }

    synchronized String save() {
        try {
            if (cur == null || db == null) return err("لا يوجد ملف مفتوح");
            JSONObject f = find(cur.optString("id"));
            if (f == null) return err("الملف غير موجود في القائمة");
            if (!editable()) return err("الملف مفتوح للقراءة فقط");
            Uri uri = Uri.parse(f.optString("uri"));
            JSONObject info = docInfo(uri);
            long baseMod = f.optLong("baseMod", 0), nowMod = info.optLong("mod", 0);
            if (baseMod != 0 && nowMod != 0 && nowMod != baseMod) return new JSONObject().put("conflict", true).toString();
            db.flush();
            backupRemote(f, uri);
            OutputStream o;
            try { o = ctx.getContentResolver().openOutputStream(uri, "wt"); } catch (Exception e) { o = ctx.getContentResolver().openOutputStream(uri, "w"); }
            if (o == null) return err("لا توجد صلاحية كتابة على الملف");
            try (InputStream in = new FileInputStream(work); OutputStream out = o) { copy(in, out); }
            JSONObject after = docInfo(uri);
            f.put("baseMod", after.optLong("mod", System.currentTimeMillis()));
            f.put("baseSize", work.length());
            f.put("size", work.length());
            f.put("pending", 0);
            update(f);
            return new JSONObject().put("ok", true).toString();
        } catch (Exception e) { return err(e.getMessage()); }
    }

    String copyName() {
        String n = cur != null ? cur.optString("label", "Cowshed") : "Cowshed";
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.ROOT).format(new Date());
        return n + "_" + stamp + (cur != null ? ext(cur.optString("name")) : ".accdb");
    }

    synchronized String saveCopyTo(Uri uri, int flags) {
        try {
            if (db == null || work == null) return err("لا يوجد ملف مفتوح");
            db.flush();
            try (InputStream in = new FileInputStream(work); OutputStream out = ctx.getContentResolver().openOutputStream(uri, "w")) {
                if (out == null) throw new Exception("no stream");
                copy(in, out);
            }
            JSONObject old = find(cur.optString("id"));
            if (old != null) { old.put("pending", 0); update(old); }
            addPicked(uri, flags);
            return new JSONObject().put("ok", true).toString();
        } catch (Exception e) { return err(e.getMessage()); }
    }

    static String err(String m) {
        try { return new JSONObject().put("ok", false).put("error", m == null ? "خطأ" : m).toString(); } catch (Exception e) { return "{\"ok\":false}"; }
    }
}
