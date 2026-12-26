package com.threemac.farm;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

public class MainActivity extends Activity {
    static final int REQ_PICK = 101;
    static final int REQ_SAVE_COPY = 102;

    WebView web;
    DbEngine engine;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        engine = new DbEngine(this);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "CowBridge");
        web.loadUrl("file:///android_asset/index.html");
    }

    /** Runs a JS callback window.__cow.<fn>(json) on the UI thread. */
    void callback(String fn, String json) {
        runOnUiThread(() -> web.evaluateJavascript("window.__cow && window.__cow." + fn + "(" + JSONObject.quote(json) + ")", null));
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__cow ? window.__cow.back() : false", v -> {
            if (!"true".equals(v)) MainActivity.super.onBackPressed();
        });
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK) {
            if (res != RESULT_OK || data == null || data.getData() == null) { callback("picked", "{}"); return; }
            final Uri uri = data.getData();
            final int flags = data.getFlags();
            new Thread(() -> callback("picked", engine.addPicked(uri, flags))).start();
        } else if (req == REQ_SAVE_COPY) {
            if (res != RESULT_OK || data == null || data.getData() == null) { callback("saved", "{\"error\":\"تم الإلغاء\"}"); return; }
            final Uri uri = data.getData();
            final int flags = data.getFlags();
            new Thread(() -> callback("saved", engine.saveCopyTo(uri, flags))).start();
        }
    }

    @Override
    protected void onDestroy() {
        engine.closeDb();
        super.onDestroy();
    }

    class Bridge {
        @JavascriptInterface public String listFiles() { return engine.listFiles(); }
        @JavascriptInterface public String lastFileId() { return engine.lastFileId(); }
        @JavascriptInterface public String appVersion() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return ""; }
        }
        @JavascriptInterface public void pickFile() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                startActivityForResult(i, REQ_PICK);
            });
        }
        @JavascriptInterface public void addLink(final String url) { new Thread(() -> callback("picked", engine.addLink(url))).start(); }
        @JavascriptInterface public void renameFile(String id, String label) { engine.renameFile(id, label); }
        @JavascriptInterface public void removeFile(String id) { engine.removeFile(id); }
        @JavascriptInterface public void setLock(String id, boolean v) { engine.setLock(id, v); }
        @JavascriptInterface public void openFile(final String id) { new Thread(() -> callback("opened", engine.openFile(id))).start(); }
        @JavascriptInterface public String getTable(String name) { return engine.getTable(name); }
        @JavascriptInterface public String insertRow(String t, String json) { return engine.insertRow(t, json); }
        @JavascriptInterface public String updateRow(String t, String rid, String json) { return engine.updateRow(t, rid, json); }
        @JavascriptInterface public String deleteRow(String t, String rid) { return engine.deleteRow(t, rid); }
        @JavascriptInterface public void save() { new Thread(() -> callback("saved", engine.save())).start(); }
        @JavascriptInterface public void saveAsCopy() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/octet-stream");
                i.putExtra(Intent.EXTRA_TITLE, engine.copyName());
                startActivityForResult(i, REQ_SAVE_COPY);
            });
        }
        @JavascriptInterface public void printPage(final String title) {
            runOnUiThread(() -> {
                PrintManager pm = (PrintManager) getSystemService(PRINT_SERVICE);
                PrintDocumentAdapter ad = web.createPrintDocumentAdapter(title);
                pm.print(title, ad, new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
            });
        }
    }
}
