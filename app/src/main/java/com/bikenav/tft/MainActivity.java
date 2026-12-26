package com.bikenav.tft;
import android.app.Activity;
import android.content.*;
import android.location.*;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.*;
import android.widget.Toast;
import java.io.*;
import java.net.*;
import java.util.regex.*;
import org.json.*;

public class MainActivity extends Activity {
    WebView web;
    SharedPreferences p;

    public void onCreate(Bundle b) {
        super.onCreate(b);
        p = getSharedPreferences("nav", 0);
        Net.start(this);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setUseWideViewPort(true);
        web.getSettings().setLoadWithOverviewMode(true);
        web.addJavascriptInterface(this, "App");
        web.setWebViewClient(new WebViewClient() {
            public void onPageFinished(WebView v, String u) { show(); weather(); }
        });
        web.loadUrl("file:///android_asset/home.html");
        setContentView(web);
        requestPermissions(new String[]{"android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION", "android.permission.POST_NOTIFICATIONS"}, 1);
        shared(getIntent());
    }
    protected void onNewIntent(Intent i) { super.onNewIntent(i); shared(i); }

    void show() {
        web.evaluateJavascript("state(" + JSONObject.quote(p.getString("dest", "")) + ","
                + JSONObject.quote(p.getString("key", "")) + "," + NavService.running + ")", null);
    }
    void toast(String t) { runOnUiThread(() -> Toast.makeText(this, t, Toast.LENGTH_LONG).show()); }

    @JavascriptInterface public void save(String dest, String key) {
        p.edit().putString("dest", dest.replace(" ", "")).putString("key", key.trim()).apply();
    }
    @JavascriptInterface public void pick() {
        toast("Long-press a place, tap Share, choose BikeNav TFT");
        runOnUiThread(() -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?z=15"))); }
            catch (Exception e) { toast("No map app found"); }
        });
    }
    @JavascriptInterface public void ride(String dest, String key) {
        save(dest, key);
        runOnUiThread(() -> {
            Intent s = new Intent(this, NavService.class);
            if (NavService.running) { stopService(s); NavService.running = false; }
            else if (!p.getString("dest", "").matches("-?[0-9.]+,-?[0-9.]+")) toast("Enter destination as lat,long");
            else if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) toast("Allow precise location");
            else { startForegroundService(s); NavService.running = true; }
            show();
        });
    }

    @JavascriptInterface public int getBright() { return p.getInt("level", 50); }
    @JavascriptInterface public void setBright(int v) { p.edit().putInt("level", v).apply(); }
    @JavascriptInterface public String getPlaces() { return p.getString("places", "[]"); }
    @JavascriptInterface public void setPlaces(String json) { p.edit().putString("places", json).apply(); }
    @JavascriptInterface public void go(String dest, String key) {
        runOnUiThread(() -> {
            if (NavService.running) { stopService(new Intent(this, NavService.class)); NavService.running = false; }
            ride(dest, key);
        });
    }
    @JavascriptInterface public boolean linked() {
        if (NavService.linked) return true;
        // the BikeNav Wi-Fi hands the phone an address starting 192.168.4.
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        for (android.net.Network n : cm.getAllNetworks()) {
            android.net.LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) continue;
            for (android.net.LinkAddress a : lp.getLinkAddresses())
                if (a.getAddress().getHostAddress().startsWith("192.168.4.")) return true;
        }
        return false;
    }
    @JavascriptInterface public void connect() {
        toast("Join Wi-Fi BikeNav, come back, then tap Start ride");
        runOnUiThread(() -> startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)));
    }
    @JavascriptInterface public void allowAlerts() {
        toast("Turn on BikeNav TFT in this list");
        runOnUiThread(() -> startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")));
    }
    @JavascriptInterface public String alertStatus() {
        String on = android.provider.Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        if (on == null || !on.contains(getPackageName())) return "Alert access: OFF";
        Alerts.requestRebind(new ComponentName(this, Alerts.class));
        return "Alert access: ON. Last: " + (Alerts.text.isEmpty() ? "nothing yet" : Alerts.text);
    }
    @JavascriptInterface public void refreshWeather() { weather(); }
    @JavascriptInterface public String getLayout() { return p.getString("layout", "{}"); }
    @JavascriptInterface public void setLayout(String json) { p.edit().putString("layout", json).apply(); }
    @JavascriptInterface public String getTheme2() { return p.getString("theme", "light"); }
    @JavascriptInterface public void setTheme2(String t) { p.edit().putString("theme", t).apply(); }
    @JavascriptInterface public String getFace() { return p.getString("face", "classic"); }
    @JavascriptInterface public void setFace(String f) { p.edit().putString("face", f).apply(); }
    @JavascriptInterface public boolean getTurns() { return p.getBoolean("turns", true); }
    @JavascriptInterface public void setTurns(boolean on) { p.edit().putBoolean("turns", on).apply(); }
    @JavascriptInterface public String info() { return NavService.info; }
    @JavascriptInterface public void locate() {
        runOnUiThread(() -> {
            if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) { toast("Allow precise location"); return; }
            NavService.refresh = true;
            toast("Getting a fresh GPS fix...");
            LocationListener once = new LocationListener() {
                public void onLocationChanged(Location l) {
                    String at = String.format(java.util.Locale.US, "%.5f, %.5f (within %d m)", l.getLatitude(), l.getLongitude(), Math.round(l.getAccuracy()));
                    web.evaluateJavascript("located('" + at + "')", null);
                    weather();
                }
                public void onProviderEnabled(String s) {}
                public void onProviderDisabled(String s) {}
                public void onStatusChanged(String s, int a, Bundle b) {}
            };
            try { getSystemService(LocationManager.class).requestSingleUpdate(LocationManager.GPS_PROVIDER, once, null); }
            catch (Exception e) { toast("Turn on Location"); }
        });
    }

    // a place shared from Google Maps: follow the link and find its coordinates
    static String find(String s) {
        String n = "(-?\\d{1,3}\\.\\d{3,})";
        for (String re : new String[]{"!3d" + n + "!4d" + n, "[?&](?:q|ll|query|destination)=" + n + "(?:,|%2C)" + n,
                "/(?:search|place|dir)/" + n + ",\\+?" + n, "@" + n + "," + n, "^\\s*" + n + ",\\s*" + n}) {
            Matcher m = Pattern.compile(re).matcher(s);
            if (m.find()) return m.group(1) + "," + m.group(2);
        }
        return null;
    }
    void shared(Intent i) {
        String text = i.getStringExtra(Intent.EXTRA_TEXT);
        if (!Intent.ACTION_SEND.equals(i.getAction()) || text == null) return;
        i.setAction(null);
        toast("Reading the place...");
        new Thread(() -> {
            String found = find(text);
            try {
                Matcher m = Pattern.compile("https?://\\S+").matcher(text);
                String url = m.find() ? m.group() : null;
                for (int k = 0; found == null && url != null && k < 5; k++) {
                    HttpURLConnection c = Net.open(url);
                    c.setInstanceFollowRedirects(false);
                    String next = c.getHeaderField("Location");
                    if (next == null) break;
                    url = new URL(new URL(url), next).toString();
                    found = find(url);
                }
            } catch (Exception e) {}
            if (found == null) { toast("No coordinates in that share. Long-press to drop a pin, or paste lat,long."); return; }
            p.edit().putString("dest", found).apply();
            toast("Destination set. Tap Start ride.");
            runOnUiThread(this::show);
        }).start();
    }

    JSONObject json(String u) throws Exception {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(Net.open(u).getInputStream()))) {
            return new JSONObject(r.readLine()).getJSONObject("current");
        }
    }
    void weather() {
        new Thread(() -> {
            try {
                LocationManager lm = getSystemService(LocationManager.class);
                Location l = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (l == null) l = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (l == null) return;
                String at = "latitude=" + l.getLatitude() + "&longitude=" + l.getLongitude();
                JSONObject w = json("https://api.open-meteo.com/v1/forecast?" + at + "&current=temperature_2m,wind_speed_10m,weather_code");
                JSONObject a = json("https://air-quality-api.open-meteo.com/v1/air-quality?" + at + "&current=us_aqi");
                int code = w.getInt("weather_code");
                String sky = code == 0 ? "Clear" : code < 4 ? "Cloudy" : code < 50 ? "Fog" : code < 95 ? "Rain" : "Storm";
                String js = "weather('" + Math.round(w.getDouble("temperature_2m")) + "°','" + sky + ", wind "
                        + Math.round(w.getDouble("wind_speed_10m")) + " km/h','" + a.optInt("us_aqi") + "')";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            } catch (Exception e) {}
        }).start();
    }
}
