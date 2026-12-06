package ua.forma;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.webkit.ValueCallback;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;

public class MainActivity extends Activity {
    private static final String START = "https://appassets.androidplatform.net/assets/index.html";
    private WebView web;
    private PermissionRequest pending;
    private SharedPreferences prefs;
    private static final int REQ_FILE = 10, REQ_SAVE = 11, REQ_IMPORT = 12;
    private ValueCallback<Uri[]> fileCb;
    private String pendingText;

    private void saved(boolean ok) {
        runOnUiThread(() -> web.evaluateJavascript("window.onNativeSaved&&window.onNativeSaved(" + ok + ")", null));
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == 49374) {
            com.google.zxing.integration.android.IntentResult scan = com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(code, result, data);
            String value = scan == null ? null : scan.getContents();
            if (web != null) web.evaluateJavascript("window.onNativeBarcode&&window.onNativeBarcode(" + (value == null ? "null" : org.json.JSONObject.quote(value)) + ")", null);
            return;
        }
        if (code == REQ_IMPORT) {
            if (result != RESULT_OK || data == null || data.getData() == null) return;
            final Uri uri = data.getData();
            new Thread(() -> {
                boolean ok=false; String txt="";
                try (java.io.InputStream in=getContentResolver().openInputStream(uri); java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream()) {
                    if(in==null) throw new java.io.IOException("empty stream");
                    byte[] buf=new byte[8192]; int n;
                    while((n=in.read(buf))!=-1){out.write(buf,0,n);if(out.size()>20*1024*1024)throw new java.io.IOException("large");}
                    byte[] bytes=out.toByteArray();
                    if(bytes.length>=2 && ((bytes[0]==(byte)0xff && bytes[1]==(byte)0xfe)||(bytes[0]==(byte)0xfe && bytes[1]==(byte)0xff))) txt=new String(bytes,java.nio.charset.StandardCharsets.UTF_16);
                    else txt=new String(bytes,StandardCharsets.UTF_8);
                    ok=true;
                } catch(Exception e){txt="Не вдалося прочитати файл або він перевищує 20 МБ";}
                final boolean success=ok;final String payload=txt;
                runOnUiThread(()->{if(web!=null)web.evaluateJavascript("window.onNativeImport&&window.onNativeImport("+success+","+org.json.JSONObject.quote(payload)+")",null);});
            }).start();
            return;
        }
        if (code == REQ_FILE) {
            if (fileCb != null) fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            fileCb = null;
        } else if (code == REQ_SAVE) {
            String text = pendingText;
            pendingText = null;
            if (result != RESULT_OK || data == null || data.getData() == null || text == null) { saved(false); return; }
            try (OutputStream os = getContentResolver().openOutputStream(data.getData(), "wt")) {
                if (os == null) throw new Exception("no stream");
                os.write(text.getBytes(StandardCharsets.UTF_8));
                saved(true);
            } catch (Exception e) { saved(false); }
        }
    }

    // Переносить дані зі старої версії (file://) у нову (https://appassets...)
    class Mig {
        @JavascriptInterface public void done(String data, String key) {
            prefs.edit().putString("data", data).putString("key", key).putBoolean("migrated", true).apply();
            runOnUiThread(() -> web.loadUrl(START));
        }
        @JavascriptInterface public boolean has() { return prefs.contains("data") || prefs.contains("key"); }
        @JavascriptInterface public String data() { return prefs.getString("data", ""); }
        @JavascriptInterface public String key() { return prefs.getString("key", ""); }
        @JavascriptInterface public void clear() { prefs.edit().remove("data").remove("key").apply(); }
    }

    // Міст для сторінки: нагадування і дозвіл на сповіщення
    class Native {
        @JavascriptInterface public void openExternal(String url) {
            if (url == null || url.length()>2000) return;
            Uri uri=Uri.parse(url);
            if (!"https".equals(uri.getScheme()) || !"www.google.com".equals(uri.getHost()) || !"/search".equals(uri.getPath())) return;
            runOnUiThread(()->{try{startActivity(new Intent(Intent.ACTION_VIEW,uri));}catch(Exception ignored){}});
        }

        @JavascriptInterface public void offRequest(String id, String kind, String value) {
            if (id == null || !id.matches("[a-zA-Z0-9]{1,40}") || value == null || value.length()>200 || (!"product".equals(kind) && !"search".equals(kind) && !"market".equals(kind))) return;
            if ("product".equals(kind) && !value.matches("[0-9]{8,14}")) return;
            new Thread(() -> {
                int status=0; String body="";
                String fields="code,product_name,product_name_uk,product_name_en,brands,nutriments,serving_quantity,product_quantity_unit,quantity,categories_tags,last_modified_t";
                try {
                    String enc=java.net.URLEncoder.encode(value,"UTF-8");
                    String primary="market".equals(kind)?"https://world.openfoodfacts.org/api/v2/search?brands_tags="+enc+"&countries_tags=en:ukraine&page_size=100&fields="+fields:"product".equals(kind)?"https://world.openfoodfacts.org/api/v2/product/"+enc+"?fields="+fields:"https://search.openfoodfacts.org/search?q="+enc+"&page_size=25&langs=uk,en&fields="+fields;
                    String fallback="https://world.openfoodfacts.org/cgi/search.pl?search_simple=1&action=process&json=1&page_size=25&search_terms="+enc+"&fields="+fields;
                    String[] urls=("product".equals(kind)||"market".equals(kind))?new String[]{primary}:new String[]{primary,fallback};
                    for(String url:urls){
                        java.net.HttpURLConnection conn=null;
                        try{
                            conn=(java.net.HttpURLConnection)new java.net.URL(url).openConnection();conn.setInstanceFollowRedirects(false);conn.setConnectTimeout(5000);conn.setReadTimeout(6000);conn.setRequestProperty("User-Agent","Forma/2.25 (https://github.com/polikt173/polik)");conn.setRequestProperty("Accept","application/json");status=conn.getResponseCode();
                            if(status>=200&&status<300){try(java.io.InputStream in=conn.getInputStream();java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream()){byte[] buf=new byte[8192];int n;while((n=in.read(buf))!=-1){out.write(buf,0,n);if(out.size()>2000000)throw new java.io.IOException("Response too large");}body=out.toString("UTF-8");}new org.json.JSONObject(body);break;}
                        }catch(Exception e){status=0;body="";}finally{if(conn!=null)conn.disconnect();}
                    }
                }catch(Exception e){status=0;body="";}
                final int resultStatus=status;final String resultBody=body;
                runOnUiThread(()->{if(web!=null)web.evaluateJavascript("window.onOffResponse&&window.onOffResponse("+org.json.JSONObject.quote(id)+","+resultStatus+","+org.json.JSONObject.quote(resultBody)+")",null);});
            }).start();
        }

        @JavascriptInterface public void scanBarcode() { runOnUiThread(() -> {
            try {
                com.google.zxing.integration.android.IntentIntegrator scanner = new com.google.zxing.integration.android.IntentIntegrator(MainActivity.this);
                scanner.setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.ALL_CODE_TYPES);
                scanner.setPrompt("Наведи камеру на штрихкод продукту");
                scanner.setBeepEnabled(false);
                scanner.setOrientationLocked(false);
                scanner.initiateScan();
            } catch (Exception e) { if(web != null) web.evaluateJavascript("window.onNativeBarcode&&window.onNativeBarcode(null)", null); }
        }); }
        @JavascriptInterface public String healthData() { return HealthSync.cached(MainActivity.this).toString(); }
        @JavascriptInterface public void healthPermissions() { runOnUiThread(() -> HealthSync.permissions(MainActivity.this)); }
        @JavascriptInterface public void healthRefresh() { runOnUiThread(() -> refreshHealth()); }
        @JavascriptInterface public void setReminders(String json) { Reminders.save(MainActivity.this, json); }
        @JavascriptInterface public String notifState() {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return "granted";
                return prefs.getBoolean("notifAsked", false) ? "denied" : "default";
            }
            return ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).areNotificationsEnabled() ? "granted" : "denied";
        }
        @JavascriptInterface public void setWidget(String json) { FormaWidget.save(MainActivity.this, json); }
        // "2026-11-28|bl" — які прийоми їжі вже записані сьогодні (для розумних нагадувань)
        @JavascriptInterface public void setLogged(String v) {
            getSharedPreferences(Reminders.PREFS, MODE_PRIVATE).edit().putString("logged", v).apply();
        }
        // Колір панелей телефона під вибрану тему
        @JavascriptInterface public void setBars(String status, String navBar) {
            runOnUiThread(() -> {
                try {
                    getWindow().setStatusBarColor(Color.parseColor(status));
                    String n = navBar;
                    if (n != null && n.startsWith("rgb(")) {
                        String[] p = n.substring(4, n.length() - 1).split(",");
                        getWindow().setNavigationBarColor(Color.rgb(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim())));
                    } else if (n != null) getWindow().setNavigationBarColor(Color.parseColor(n));
                    web.setBackgroundColor(Color.parseColor(status));
                } catch (Exception ignored) { }
            });
        }
        @JavascriptInterface public boolean batteryOk() {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        @JavascriptInterface public void openBattery() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                    catch (Exception ignored) { }
                }
            });
        }
        // Резервна копія: користувач сам вибирає, куди зберегти файл
        @JavascriptInterface public void importFile() {
            runOnUiThread(()->{
                Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                try{startActivityForResult(i,REQ_IMPORT);}catch(Exception e){if(web!=null)web.evaluateJavascript("window.onNativeImport&&window.onNativeImport(false,'Не вдалося відкрити файли')",null);}
            });
        }
        @JavascriptInterface public void saveFile(String name, String text) {
            pendingText = text;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json")
                        .putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, REQ_SAVE); }
                catch (Exception e) { pendingText = null; saved(false); }
            });
        }
        @JavascriptInterface public void requestNotif() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("notifAsked", false)) {
                    prefs.edit().putBoolean("notifAsked", true).apply();
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
                } else {
                    startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
                }
            });
        }
    }

    private void refreshHealth() {
        HealthSync.refresh(this, () -> { if (web != null) web.evaluateJavascript("window.onHealthChanged&&window.onHealthChanged()", null); });
    }
    @Override
    protected void onResume() {
        super.onResume();
        refreshHealth();
        if (web != null) web.evaluateJavascript("window.dispatchEvent(new Event('notifchange'))", null);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("forma", MODE_PRIVATE);
        getWindow().setStatusBarColor(Color.parseColor("#0b0c0e"));
        getWindow().setNavigationBarColor(Color.parseColor("#111215"));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0b0c0e"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setMediaPlaybackRequiresUserGesture(false);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("https".equals(u.getScheme()) && "appassets.androidplatform.net".equals(u.getHost()) && u.getPort() == -1 && "/assets/index.html".equals(u.getPath())) return false;
                if (r.isForMainFrame() && ("https".equals(u.getScheme()) || "http".equals(u.getScheme()))) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                }
                return true;
            }
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public Bitmap getDefaultVideoPoster() {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }

            // <input type="file">: фото з галереї і файл резервної копії
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                String type = "*/*";
                String[] acc = p.getAcceptTypes();
                if (acc != null && acc.length > 0 && acc[0] != null && acc[0].startsWith("image/")) type = "image/*";
                Intent i = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type);
                try { startActivityForResult(Intent.createChooser(i, null), REQ_FILE); }
                catch (Exception e) { fileCb = null; cb.onReceiveValue(null); return false; }
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                runOnUiThread(() -> {
                    Uri origin = req.getOrigin();
                    if (!"https".equals(origin.getScheme()) || !"appassets.androidplatform.net".equals(origin.getHost()) || origin.getPort() != -1) { req.deny(); return; }
                    boolean cam = false;
                    for (String r : req.getResources())
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) cam = true;
                    if (!cam) { req.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        req.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        pending = req;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
                    }
                });
            }
        });
        web.addJavascriptInterface(new Mig(), "Mig");
        web.addJavascriptInterface(new Native(), "Native");
        Reminders.schedule(this);
        setContentView(web);

        if (state != null) web.restoreState(state);
        else if (!prefs.getBoolean("migrated", false)) web.loadUrl("file:///android_asset/migrate.html");
        else web.loadUrl(START);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 42) { refreshHealth(); return; }
        if (code == 2) { web.evaluateJavascript("window.dispatchEvent(new Event('notifchange'))", null); return; }
        if (code == 1 && pending != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED)
                pending.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pending.deny();
            pending = null;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.forBack?window.forBack():false", v -> {
            if (!"true".equals(v)) finish();
        });
    }
}
