package com.bikenav.tft;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.location.*;
import android.os.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;

public class NavService extends Service implements LocationListener {
    static final double MPP = 1.09;   // metres per map pixel, needs calibration
    static volatile boolean running, refresh, linked;
    static volatile String info = "";
    double secPerMetre;
    float tripMetres;
    Location tripFrom;
    volatile boolean run = true;
    volatile Location here;
    volatile DataOutputStream out;
    ServerSocket server;
    PowerManager.WakeLock lock;
    String key, dest, status = "Waiting for GPS";
    List<double[]> route = new ArrayList<>(), turns = new ArrayList<>();   // {lat,lon}, {index}
    List<String> words = new ArrayList<>();
    Bitmap map; double mapLat, mapLon; long mapTry, routeTry;
    float heading;
    volatile String mapError = "Map loading...";

    public IBinder onBind(Intent i) { return null; }

    public int onStartCommand(Intent i, int f, int id) {
        running = true;
        if (server != null) return START_NOT_STICKY;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("n", "Navigation", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "n").setContentTitle("BikeNav running")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation).build());
        lock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bikenav:run");
        lock.acquire();
        SharedPreferences p = getSharedPreferences("nav", 0);
        Net.start(this);
        key = p.getString("key", ""); dest = p.getString("dest", "");
        try {
            if (dest.equals(p.getString("savedDest", ""))) parse(p.getString("route", ""));
        } catch (Exception e) { route.clear(); }
        try {
            getSystemService(LocationManager.class).requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
            server = new ServerSocket(5000);
            try {
                getSystemService(LocationManager.class).requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000, 0, this, Looper.getMainLooper());
            } catch (Exception e) {}
        } catch (Exception e) { stopSelf(); return START_NOT_STICKY; }
        new Thread(() -> {
            while (run) try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            } catch (Exception e) { SystemClock.sleep(500); }
        }).start();
        new Thread(this::loop).start();
        new Thread(() -> { while (run) { fetch(); SystemClock.sleep(2000); } }).start();
        return START_NOT_STICKY;
    }

    public void onLocationChanged(Location l) {
        // prefer GPS: ignore network fixes while GPS is recent
        if (here != null && LocationManager.NETWORK_PROVIDER.equals(l.getProvider())
                && LocationManager.GPS_PROVIDER.equals(here.getProvider()) && l.getTime() - here.getTime() < 10000) return;
        // skip rough fixes while a recent accurate one exists
        if (here != null && l.getAccuracy() > 50 && here.getAccuracy() <= 50 && l.getTime() - here.getTime() < 10000) return;
        if (l.hasBearing() && l.getSpeed() > 1.5f) heading = l.getBearing();
        if (LocationManager.GPS_PROVIDER.equals(l.getProvider()) && l.getAccuracy() < 30) {
            if (tripFrom == null) tripFrom = l;
            else if (tripFrom.distanceTo(l) > 10) { tripMetres += tripFrom.distanceTo(l); tripFrom = l; }
        }
        here = l;
    }
    public void onProviderEnabled(String s) {}
    public void onProviderDisabled(String s) {}
    public void onStatusChanged(String s, int a, Bundle b) {}

    static float dist(double a, double b, double c, double d) {
        float[] r = new float[1];
        Location.distanceBetween(a, b, c, d, r);
        return r[0];
    }
    int nearest(double lat, double lon) {
        int best = 0; float m = Float.MAX_VALUE;
        for (int i = 0; i < route.size(); i++) {
            float d = dist(lat, lon, route.get(i)[0], route.get(i)[1]);
            if (d < m) { m = d; best = i; }
        }
        return best;
    }
    InputStream open(String u) throws Exception {
        HttpURLConnection c = Net.open(u);
        c.setConnectTimeout(8000); c.setReadTimeout(8000);
        if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
        return c.getInputStream();
    }

    // network work: route (first time or off route) and map picture
    void fetch() {
        Location l = here;
        if (l == null) return;
        if (refresh) { refresh = false; mapTry = 0; synchronized (this) { map = null; } }
        double lat = l.getLatitude(), lon = l.getLongitude();
        long now = SystemClock.elapsedRealtime();
        try {
            boolean off;
            synchronized (this) {
                off = route.isEmpty();
                if (!off) { double[] q = route.get(nearest(lat, lon)); off = dist(lat, lon, q[0], q[1]) > 80; }
            }
            if (off && now - routeTry > 30000) {
                routeTry = now;
                String[] d = dest.split(",");
                String url = "https://route.mappls.com/route/direction/route_adv/biking/" + lon + "," + lat + ";" + d[1] + "," + d[0]
                        + "?geometries=polyline&overview=full&steps=true&access_token=" + key;
                StringBuilder s = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(open(url)))) {
                    String line;
                    while ((line = r.readLine()) != null) s.append(line);
                }
                parse(s.toString());
                getSharedPreferences("nav", 0).edit().putString("route", s.toString()).putString("savedDest", dest).apply();
            }
            status = "";
        } catch (Exception e) { status = "Net: " + e.getMessage(); }
        // map picture is separate, so a route error cannot block it
        if ((map == null || dist(lat, lon, mapLat, mapLon) > 80) && now - mapTry > 10000) {
            mapTry = now;
            try {
                HttpURLConnection c = Net.open("https://tile.mappls.com/map/raster_tile/still_image?center=" + lat + "," + lon
                        + "&zoom=16&size=400x400&ssf=1&access_token=" + key);
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                int code = c.getResponseCode();
                Bitmap m = code == 200 ? BitmapFactory.decodeStream(c.getInputStream()) : null;
                if (m != null) synchronized (this) { map = m; mapLat = lat; mapLon = lon; }
                mapError = m != null ? "" : "Map: HTTP " + code;
            } catch (Exception e) { mapError = "Map: " + e.getClass().getSimpleName(); }
        }
    }

    synchronized void parse(String json) throws Exception {
        JSONObject r = new JSONObject(json).getJSONArray("routes").getJSONObject(0);
        String g = r.getString("geometry");
        route.clear(); turns.clear(); words.clear();
        secPerMetre = r.optDouble("duration", 0) / Math.max(1, r.optDouble("distance", 1));
        int i = 0, lat = 0, lon = 0;
        while (i < g.length()) {
            int[] v = new int[2];
            for (int k = 0; k < 2; k++) {
                int shift = 0, res = 0, b;
                do { b = g.charAt(i++) - 63; res |= (b & 31) << shift; shift += 5; } while (b >= 32);
                v[k] = (res & 1) != 0 ? ~(res >> 1) : res >> 1;
            }
            lat += v[0]; lon += v[1];
            route.add(new double[]{lat / 1e5, lon / 1e5});
        }
        JSONArray steps = r.getJSONArray("legs").getJSONObject(0).getJSONArray("steps");
        for (int k = 1; k < steps.length(); k++) {
            JSONObject s = steps.getJSONObject(k), m = s.getJSONObject("maneuver");
            JSONArray at = m.getJSONArray("location");
            turns.add(new double[]{nearest(at.getDouble(1), at.getDouble(0))});
            String w = m.optString("type").equals("arrive") ? "ARRIVE" : m.optString("modifier", "straight").toUpperCase();
            words.add(w + "|" + s.optString("name"));
        }
    }

    void loop() {
        while (run) {
            long start = SystemClock.elapsedRealtime();
            DataOutputStream o = out;
            if (o != null) try {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                draw().compress(Bitmap.CompressFormat.JPEG, 70, b);
                o.writeInt(b.size());
                b.writeTo(o);
                o.flush();
                linked = true;
            } catch (Exception e) { out = null; linked = false; }
            SystemClock.sleep(Math.max(50, 1000 - (SystemClock.elapsedRealtime() - start)));
        }
    }

    float[] px(double[] q, double lat, double lon) {   // screen offset from rider, north up
        return new float[]{(float) ((q[1] - lon) * 111320 * Math.cos(Math.toRadians(lat)) / MPP),
                (float) (-(q[0] - lat) * 110540 / MPP)};
    }

    // "dash" = speedometer face, "cruise" = map-first face
    Bitmap face(String face) {
        boolean dash = face.equals("dash");
        SharedPreferences prefs = getSharedPreferences("nav", 0);
        String theme = prefs.getString("theme", "light");
        int[] look = look(theme);
        if (look != null && map != null && (darkOf != map || !theme.equals(darkName))) { darkOf = map; darkName = theme; darkMap = recolor(map, look); }
        Bitmap bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        c.drawColor(look == null ? Color.rgb(221, 221, 221) : look[0]);
        Location l = here;
        float meX = dash ? 225 : 160, meY = dash ? 150 : 155;
        float[] shown = {meX, meY};   // where the rider ends up on screen
        int i = 0;
        if (l != null) {
            double lat = l.getLatitude(), lon = l.getLongitude();
            c.save();
            if (face.equals("cruise")) {   // tilt the map for a driving view
                Matrix tilt = new Matrix();
                tilt.setPolyToPoly(new float[]{0, 0, 320, 0, 320, 240, 0, 240}, 0,
                        new float[]{55, 30, 265, 30, 400, 240, -80, 240}, 0, 4);
                c.concat(tilt);
                tilt.mapPoints(shown);
            }
            c.translate(meX, meY);
            c.rotate(-heading);
            if (map != null) {
                float[] m = px(new double[]{mapLat, mapLon}, lat, lon);
                Bitmap picture = look == null ? map : darkMap;
                c.drawBitmap(picture, m[0] - picture.getWidth() / 2f, m[1] - picture.getHeight() / 2f, p);
            }
            p.setColor(Color.rgb(10, 90, 255)); p.setStrokeWidth(10); p.setStrokeCap(Paint.Cap.ROUND);
            for (int k = 1; k < route.size(); k++) {
                float[] a = px(route.get(k - 1), lat, lon), z = px(route.get(k), lat, lon);
                c.drawLine(a[0], a[1], z[0], z[1], p);
            }
            c.restore();
            if (!route.isEmpty()) i = nearest(lat, lon);
        }
        // position arrow (the tilt keeps the middle column in place)
        float ax = shown[0], ay = shown[1];
        Path me = new Path();
        me.moveTo(ax, ay - 15); me.lineTo(ax + 15, ay + 13); me.lineTo(ax, ay + 7); me.lineTo(ax - 15, ay + 13); me.close();
        p.setColor(dash ? Color.RED : Color.rgb(10, 90, 255)); c.drawPath(me, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(Color.WHITE); c.drawPath(me, p);
        p.setStyle(Paint.Style.FILL);

        String turnDist = "", turn = status, left = "--", eta = "--:--";
        for (int k = 0; l != null && k < turns.size(); k++) {
            int t = (int) turns.get(k)[0];
            if (t <= i) continue;
            float m = dist(l.getLatitude(), l.getLongitude(), route.get(i)[0], route.get(i)[1]);
            for (int n = i; n < t; n++) m += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
            turnDist = m < 1000 ? (int) m + " m" : String.format(Locale.US, "%.1f km", m / 1000);
            turn = words.get(k).split("\\|", -1)[0];
            break;
        }
        int speed = l == null ? 0 : Math.round(l.getSpeed() * 3.6f);
        java.text.SimpleDateFormat clock = new java.text.SimpleDateFormat("HH:mm", Locale.US);
        if (l != null && !route.isEmpty()) {
            float m = 0;
            for (int n = i; n < route.size() - 1; n++) m += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
            left = String.format(Locale.US, "%.1f km", m / 1000);
            eta = clock.format(new Date(System.currentTimeMillis() + (long) (m * secPerMetre * 1000)));
            info = left + " left, arrive " + eta + ", " + speed + " km/h";
        }
        int battery = getSystemService(android.os.BatteryManager.class).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        String[] song = playing();
        int navy = Color.rgb(12, 24, 60), white = Color.WHITE;
        int panel = dash ? Color.argb(240, 240, 244, 250) : Color.argb(185, 20, 28, 40);
        int ink = dash ? navy : white;

        // top: battery and time
        p.setColor(panel); c.drawRoundRect(new RectF(4, 4, 74, 28), 12, 12, p); c.drawRoundRect(new RectF(256, 4, 316, 28), 12, 12, p);
        p.setColor(ink); p.setTextSize(16); p.setFakeBoldText(true);
        c.drawText(battery + "%", 24, 22, p);
        c.drawRect(10, 11, 18, 23, p);
        c.drawText(clock.format(new Date()), 266, 22, p);

        // speed gauge
        float gx = 60, gy = dash ? 100 : 92, r = 50;
        p.setColor(panel); c.drawCircle(gx, gy, r + 6, p);
        RectF ring = new RectF(gx - r, gy - r, gx + r, gy + r);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(8);
        p.setColor(Color.rgb(160, 180, 220)); c.drawArc(ring, 135, 270, false, p);
        p.setColor(Color.rgb(10, 100, 255)); c.drawArc(ring, 135, 270 * Math.min(speed, 100) / 100f, false, p);
        p.setStyle(Paint.Style.FILL);
        p.setTextAlign(Paint.Align.CENTER);
        p.setColor(ink); p.setTextSize(42); c.drawText("" + speed, gx, gy + 12, p);
        p.setTextSize(13); c.drawText("km/h", gx, gy + 30, p);
        p.setTextAlign(Paint.Align.LEFT);

        if (dash) {
            p.setColor(navy); c.drawRoundRect(new RectF(100, 4, 244, 58), 16, 16, p);
            c.save(); c.translate(84, -8); turnArrow(c, p, turn); c.restore();
            p.setColor(white); p.setTextSize(22); fit(c, p, turnDist, 148, 30, 92);
            p.setTextSize(13); fit(c, p, turn, 148, 49, 92);
            p.setColor(navy); c.drawRoundRect(new RectF(8, 162, 116, 190), 14, 14, p);
            p.setColor(white); p.setTextSize(14); c.drawText(String.format(Locale.US, "Trip %.1f km", tripMetres / 1000), 18, 181, p);
        }

        // bottom bar
        p.setColor(panel); c.drawRoundRect(new RectF(4, 196, 316, 236), 18, 18, p);
        p.setColor(ink); p.setFakeBoldText(false); p.setTextSize(12);
        c.drawText("ETA", 18, 211, p); c.drawText("Distance", 92, 211, p);
        p.setFakeBoldText(true); p.setTextSize(16);
        c.drawText(eta, 18, 229, p); c.drawText(left, 92, 229, p);
        if (song != null) {   // music takes the right side while playing
            p.setTextSize(13); fit(c, p, "\u266A " + song[0], 180, 212, 126);
            p.setFakeBoldText(false); p.setTextSize(11); fit(c, p, song[1], 180, 229, 126);
        } else {
            p.setFakeBoldText(false); p.setTextSize(12); c.drawText("Phone battery", 180, 211, p);
            p.setFakeBoldText(true); p.setTextSize(16); c.drawText(battery + "%", 180, 229, p);
        }
        if (System.currentTimeMillis() < Alerts.until) {
            p.setColor(Color.rgb(0, 130, 60)); c.drawRoundRect(new RectF(4, 160, 316, 192), 10, 10, p);
            p.setColor(white); p.setTextSize(16); fit(c, p, Alerts.text, 12, 182, 296);
        }
        if (map == null || !mapError.isEmpty()) {
            p.setColor(Color.RED); p.setTextSize(12); c.drawText(mapError, 124, 74, p);
        }
        return bmp;
    }

    // title and artist of the music that is playing, or null
    String[] playing() {
        try {
            for (android.media.session.MediaController m : getSystemService(android.media.session.MediaSessionManager.class)
                    .getActiveSessions(new ComponentName(this, Alerts.class))) {
                android.media.session.PlaybackState state = m.getPlaybackState();
                android.media.MediaMetadata d = m.getMetadata();
                if (d == null || state == null || state.getState() != android.media.session.PlaybackState.STATE_PLAYING) continue;
                String title = d.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                String artist = d.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                if (title != null) return new String[]{title, artist == null ? "" : artist};
            }
        } catch (SecurityException e) { /* access not allowed yet */ }
        return null;
    }

    Bitmap brighten(Bitmap bmp) {
        float add = (getSharedPreferences("nav", 0).getInt("level", 50) - 50) * 1.6f;
        if (add == 0) return bmp;
        Paint lift = new Paint();
        lift.setColorFilter(new ColorMatrixColorFilter(new float[]{
                1, 0, 0, 0, add,  0, 1, 0, 0, add,  0, 0, 1, 0, add,  0, 0, 0, 1, 0}));
        Bitmap lit = Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565);
        new Canvas(lit).drawBitmap(bmp, 0, 0, lift);
        return lit;
    }

    // faces m1..m5: map, then the artwork from assets, then live values (positions in faces.json)
    final Map<String, Bitmap> art = new HashMap<>();
    JSONObject faces;

    Bitmap asset(String name) throws Exception {
        Bitmap b = art.get(name);
        if (b == null) try (InputStream in = getAssets().open(name + ".png")) { b = BitmapFactory.decodeStream(in); art.put(name, b); }
        return b;
    }

    Bitmap mock(String name) {
        Bitmap bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        c.drawColor(Color.rgb(221, 221, 221));
        try {
            if (faces == null) try (BufferedReader r = new BufferedReader(new InputStreamReader(getAssets().open("faces.json")))) { faces = new JSONObject(r.readLine()); }
            JSONObject f = faces.getJSONObject(name);
            boolean turns_on = getSharedPreferences("nav", 0).getBoolean("turns", true);
            float ax = f.getJSONArray("rider").getInt(0), ay = f.getJSONArray("rider").getInt(1);
            Location l = here;
            int i = 0;
            if (l != null) {
                double lat = l.getLatitude(), lon = l.getLongitude();
                c.save();
                c.translate(ax, ay);
                c.rotate(-heading);
                if (map != null) {
                    float[] m = px(new double[]{mapLat, mapLon}, lat, lon);
                    c.drawBitmap(map, m[0] - map.getWidth() / 2f, m[1] - map.getHeight() / 2f, p);
                }
                p.setColor(Color.rgb(10, 100, 255)); p.setStrokeWidth(11); p.setStrokeCap(Paint.Cap.ROUND);
                for (int k = 1; k < route.size(); k++) {
                    float[] a = px(route.get(k - 1), lat, lon), z = px(route.get(k), lat, lon);
                    c.drawLine(a[0], a[1], z[0], z[1], p);
                }
                c.restore();
                if (!route.isEmpty()) i = nearest(lat, lon);
            }
            Path me = new Path();
            me.moveTo(ax, ay - 17); me.lineTo(ax + 17, ay + 13); me.lineTo(ax, ay + 7); me.lineTo(ax - 17, ay + 13); me.close();
            p.setColor(Color.rgb(230, 25, 40)); c.drawPath(me, p);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3); p.setColor(Color.WHITE); c.drawPath(me, p);
            p.setStyle(Paint.Style.FILL);
            c.drawBitmap(asset(name), 0, 0, p);
            if (turns_on) c.drawBitmap(asset(name + "t"), 0, 0, p);

            java.text.SimpleDateFormat clock = new java.text.SimpleDateFormat("HH:mm", Locale.US);
            Map<String, String> v = new HashMap<>();
            String left = "--", eta = "--:--", tdist = "", turn = "";
            if (l != null && !route.isEmpty()) {
                float m = 0;
                for (int n = i; n < route.size() - 1; n++) m += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
                left = String.format(Locale.US, "%.1f km", m / 1000);
                eta = clock.format(new Date(System.currentTimeMillis() + (long) (m * secPerMetre * 1000)));
                for (int k = 0; k < turns.size(); k++) {
                    int t = (int) turns.get(k)[0];
                    if (t <= i) continue;
                    float d = dist(l.getLatitude(), l.getLongitude(), route.get(i)[0], route.get(i)[1]);
                    for (int n = i; n < t; n++) d += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
                    tdist = d < 1000 ? (int) d + " m" : String.format(Locale.US, "%.1f km", d / 1000);
                    turn = words.get(k).split("\\|", -1)[0];
                    break;
                }
            }
            int speed = l == null ? 0 : Math.round(l.getSpeed() * 3.6f);
            info = left + " left, arrive " + eta + ", " + speed + " km/h";
            v.put("speed", "" + speed); v.put("kmh", "km/h"); v.put("left", left); v.put("eta", eta); v.put("etaL", "ETA " + eta); v.put("eta2", "ETA " + eta);
            v.put("batt", getSystemService(android.os.BatteryManager.class).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) + "%");
            v.put("time", clock.format(new Date())); v.put("trip", String.format(Locale.US, "%.1f km", tripMetres / 1000));
            v.put("tdist", tdist); v.put("turn", turn); v.put("tline", tdist + " \u2022 " + turn); v.put("cont", "Continue"); v.put("for", "for " + left);

            JSONArray ring = f.optJSONArray("ring");
            if (ring != null) {
                float x = ring.getInt(0), y = ring.getInt(1), r = ring.getInt(2);
                RectF oval = new RectF(x - r, y - r, x + r, y + r);
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(ring.getInt(3));
                p.setColor(Color.rgb(170, 190, 230)); c.drawArc(oval, 140, 260, false, p);
                p.setColor(Color.rgb(12, 104, 255)); c.drawArc(oval, 140, 260 * Math.min(speed, 100) / 100f, false, p);
                p.setStyle(Paint.Style.FILL);
            }
            p.setFakeBoldText(true);
            // the circle face shows the turn where the speed would be
            if (name.equals("m1") && turns_on && !turn.isEmpty()) { v.put("speed", ""); v.put("kmh", ""); }
            words(c, p, f.getJSONArray("texts"), v);
            if (turns_on && !turn.isEmpty()) {
                words(c, p, f.getJSONArray("ttexts"), v);
                JSONArray at = f.getJSONArray("turn");
                c.save();
                c.translate(at.getInt(0), at.getInt(1));
                c.scale((float) at.getDouble(2), (float) at.getDouble(2));
                c.translate(-34, -38);
                turnArrow(c, p, turn);
                c.restore();
            }
            JSONArray north = f.optJSONArray("compass");
            if (turns_on && north != null) {
                c.save();
                c.translate(north.getInt(0), north.getInt(1) + (name.equals("m3") ? 5 : 0));
                c.rotate(-heading);
                Path n = new Path();
                n.moveTo(0, -12); n.lineTo(7, 9); n.lineTo(0, 4); n.lineTo(-7, 9); n.close();
                p.setColor(name.equals("m4") ? Color.rgb(8, 22, 55) : Color.WHITE); c.drawPath(n, p);
                c.restore();
            }
            String[] song = playing();
            if (song != null) {
                JSONArray box = f.getJSONArray("music");
                p.setColor(Color.argb(235, 8, 22, 55));
                c.drawRoundRect(new RectF(box.getInt(0), box.getInt(1), box.getInt(2), box.getInt(3)), 13, 13, p);
                p.setColor(Color.WHITE); p.setTextSize(12);
                fit(c, p, "\u266A " + song[0] + "  " + song[1], box.getInt(0) + 9, box.getInt(1) + 17, box.getInt(2) - box.getInt(0) - 16);
            }
            if (System.currentTimeMillis() < Alerts.until) {
                p.setColor(Color.rgb(0, 130, 60)); c.drawRoundRect(new RectF(8, 150, 312, 184), 14, 14, p);
                p.setColor(Color.WHITE); p.setTextSize(16); fit(c, p, Alerts.text, 18, 173, 284);
            }
            if (map == null || !mapError.isEmpty()) { p.setColor(Color.RED); p.setTextSize(11); c.drawText(mapError, 180, 70, p); }
        } catch (Exception e) {
            p.setColor(Color.RED); p.setTextSize(14); c.drawText("Face error: " + e.getClass().getSimpleName(), 10, 120, p);
        }
        return bmp;
    }

    void words(Canvas c, Paint p, JSONArray list, Map<String, String> v) throws JSONException {
        for (int k = 0; k < list.length(); k++) {
            JSONArray t = list.getJSONArray(k);
            String key = t.getString(0), s = key.startsWith("=") ? key.substring(1) : v.get(key);
            p.setTextSize(t.getInt(3)); p.setColor(Color.parseColor(t.getString(4)));
            String align = t.getString(5);
            float width = p.measureText(s);
            c.drawText(s, t.getInt(1) - (align.equals("c") ? width / 2 : align.equals("r") ? width : 0), t.getInt(2), p);
        }
    }

    synchronized Bitmap draw() {
        String face = getSharedPreferences("nav", 0).getString("face", "classic");
        return brighten(face.equals("classic") ? classic() : face.startsWith("m") ? mock(face) : face.equals("cruise") ? face(face) : face("dash"));
    }

    Bitmap classic() {
        Bitmap bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        SharedPreferences prefs = getSharedPreferences("nav", 0);
        String theme = prefs.getString("theme", "light");
        int[] look = look(theme);   // null = the normal Mappls look
        boolean night = look != null;
        boxColor = night ? look[6] : Color.rgb(0, 70, 160);
        try { layout = new JSONObject(prefs.getString("layout", "{}")); } catch (JSONException e) { layout = new JSONObject(); }
        if (night && map != null && (darkOf != map || !theme.equals(darkName))) { darkOf = map; darkName = theme; darkMap = recolor(map, look); }
        c.drawColor(night ? look[0] : Color.rgb(221, 221, 221));
        Location l = here;
        int i = 0;
        if (l != null) {
            double lat = l.getLatitude(), lon = l.getLongitude();
            c.save();
            c.translate(160, 170);
            c.rotate(-heading);
            if (map != null) {
                float[] m = px(new double[]{mapLat, mapLon}, lat, lon);
                c.drawBitmap(night ? darkMap : map, m[0] - map.getWidth() / 2f, m[1] - map.getHeight() / 2f, p);
            }
            p.setColor(night ? look[7] : Color.BLUE); p.setStrokeWidth(10); p.setStrokeCap(Paint.Cap.ROUND);
            for (int k = 1; k < route.size(); k++) {
                float[] a = px(route.get(k - 1), lat, lon), z = px(route.get(k), lat, lon);
                c.drawLine(a[0], a[1], z[0], z[1], p);
            }
            c.restore();
            Path me = new Path();
            me.moveTo(160, 154); me.lineTo(177, 184); me.lineTo(160, 177); me.lineTo(143, 184); me.close();
            p.setColor(Color.RED); c.drawPath(me, p);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(Color.WHITE); c.drawPath(me, p);
            p.setStyle(Paint.Style.FILL);
            if (!route.isEmpty()) i = nearest(lat, lon);
        }

        // navigation card
        String dist = "", turn = status, trip = "";
        for (int k = 0; l != null && k < turns.size(); k++) {
            int t = (int) turns.get(k)[0];
            if (t <= i) continue;
            float m = dist(l.getLatitude(), l.getLongitude(), route.get(i)[0], route.get(i)[1]);
            for (int n = i; n < t; n++) m += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
            dist = m < 1000 ? (int) m + " m" : String.format(Locale.US, "%.1f km", m / 1000);
            turn = words.get(k).split("\\|", -1)[0];
            break;
        }
        if (l != null && !route.isEmpty()) {
            float left = 0;
            for (int n = i; n < route.size() - 1; n++) left += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
            String eta = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new Date(System.currentTimeMillis() + (long) (left * secPerMetre * 1000)));
            trip = String.format(Locale.US, "%.1f km   ETA %s", left / 1000, eta);
            info = String.format(Locale.US, "%.1f km left, arrive %s, %d km/h", left / 1000, eta, Math.round(l.getSpeed() * 3.6f));
        }
        if (begin(c, "card", 4, 4)) {
        c.scale(0.8f, 0.8f, 4, 4);
        p.setColor(Color.argb(175, Color.red(boxColor), Color.green(boxColor), Color.blue(boxColor))); c.drawRoundRect(new RectF(4, 4, 172, 98), 12, 12, p);
        p.setColor(Color.WHITE);
        turnArrow(c, p, turn);
        p.setFakeBoldText(true); p.setTextSize(28); fit(c, p, dist, 62, 36, 106);
        p.setFakeBoldText(false); p.setTextSize(17); fit(c, p, turn, 62, 60, 106);
        p.setColor(Color.GRAY); c.drawRect(12, 69, 164, 70, p);
        p.setColor(Color.WHITE); p.setTextSize(15); fit(c, p, trip, 12, 90, 154);
        c.restore();
        }

        // signal, top right
        if (begin(c, "signal", 278, 4)) {
        box(c, p, 278, 4, 316, 30);
        int bars = 0;
        if (Build.VERSION.SDK_INT >= 28) {
            android.telephony.SignalStrength signal = getSystemService(android.telephony.TelephonyManager.class).getSignalStrength();
            if (signal != null) bars = signal.getLevel();
        }
        for (int k = 0; k < 4; k++) {
            p.setColor(k < bars ? Color.WHITE : Color.GRAY);
            c.drawRect(284 + k * 8, 22 - k * 5, 290 + k * 8, 26, p);
        }
        c.restore();
        }

        // phone battery, bottom left
        int battery = getSystemService(android.os.BatteryManager.class).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (begin(c, "battery", 4, 204)) {
        p.setColor(night && !theme.equals("contrast") ? Color.WHITE : Color.rgb(0, 40, 100)); p.setFakeBoldText(true);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2);
        c.drawRoundRect(new RectF(14, 210, 26, 230), 3, 3, p);
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(17); c.drawText(battery + "%", 36, 227, p);
        p.setFakeBoldText(false);
        c.restore();
        }

        if (begin(c, "music", 172, 188)) { drawMusic(c, p); c.restore(); }
        if (System.currentTimeMillis() < Alerts.until && begin(c, "alert", 4, 104)) {
            p.setColor(Color.rgb(0, 130, 60)); c.drawRoundRect(new RectF(4, 104, 260, 136), 10, 10, p);
            p.setColor(Color.WHITE); p.setTextSize(17); fit(c, p, Alerts.text, 12, 126, 240);
            c.restore();
        }
        if (map == null || !mapError.isEmpty()) {
            p.setColor(Color.RED); p.setTextSize(13); c.drawText(mapError, 8, 196, p);
        }
        return bmp;
    }

    JSONObject layout = new JSONObject();
    int boxColor;
    Bitmap darkOf, darkMap;
    String darkName = "";

    // applies the size, place and opacity chosen in settings; false if the item is off
    boolean begin(Canvas c, String name, int x, int y) {
        JSONObject o = layout.optJSONObject(name);
        if (o == null) { c.save(); return true; }
        if (!o.optBoolean("on", true)) return false;
        c.saveLayerAlpha(0, 0, 320, 240, o.optInt("a", 100) * 255 / 100);
        float size = o.optInt("s", 100) / 100f;
        c.translate(o.optInt("x", x) - x, o.optInt("y", y) - y);
        c.scale(size, size, x, y);
        return true;
    }

    // background, small road, main road, green, water, names, boxes, route
    static int[] look(String name) {
        switch (name) {
            case "dark":     return new int[]{0xFF0C1C3A, 0xFF3E5A8C, 0xFF5A78B4, 0xFF17483F, 0xFF0A3A70, 0xFFB4C3DC, 0xFF081022, 0xFF1496FF};
            case "black":    return new int[]{0xFF000000, 0xFF555555, 0xFF8A8A8A, 0xFF10240F, 0xFF0B1830, 0xFFCCCCCC, 0xFF1C1C1E, 0xFFFFFFFF};
            case "neon":     return new int[]{0xFF0A0014, 0xFF5B2A86, 0xFFFF2BD6, 0xFF06332E, 0xFF081E4A, 0xFFB8F8FF, 0xFF2A0A4A, 0xFF00F6FF};
            case "amber":    return new int[]{0xFF120B00, 0xFF6B4A10, 0xFFB57B12, 0xFF26220A, 0xFF1C1405, 0xFFFFD27A, 0xFF3A2600, 0xFFFFB000};
            case "forest":   return new int[]{0xFF0B1F17, 0xFF3C6650, 0xFF6B9C79, 0xFF123523, 0xFF0C3550, 0xFFD6EBDD, 0xFF143A2A, 0xFFFFD60A};
            case "contrast": return new int[]{0xFFFFFFFF, 0xFF555555, 0xFF000000, 0xFFB9E6B0, 0xFF9CC8FF, 0xFF000000, 0xFF000000, 0xFFE0001B};
            default:         return null;
        }
    }

    static Bitmap recolor(Bitmap m, int[] look) {
        int w = m.getWidth(), h = m.getHeight();
        int[] px = new int[w * h];
        m.getPixels(px, 0, w, 0, 0, w, h);
        for (int k = 0; k < px.length; k++) {
            int r = Color.red(px[k]), g = Color.green(px[k]), b = Color.blue(px[k]);
            if (r > 200 && g > 180 && b < 200) px[k] = look[2];
            else if (r > 243 && g > 243 && b > 243) px[k] = look[1];
            else if (g > r + 10 && g > b + 5) px[k] = look[3];
            else if (b > r + 30) px[k] = look[4];
            else if (r + g + b < 420) px[k] = look[5];
            else px[k] = look[0];
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    void box(Canvas c, Paint p, int l, int t, int r, int b) {
        p.setColor(boxColor); c.drawRoundRect(new RectF(l, t, r, b), 12, 12, p);
        p.setColor(Color.WHITE);
    }

    // draws text, cut short if wider than the space
    void fit(Canvas c, Paint p, String s, float x, float y, float width) {
        c.drawText(s.substring(0, p.breakText(s, true, width, null)), x, y, p);
    }

    void turnArrow(Canvas c, Paint p, String turn) {
        float angle = turn.contains("UTURN") ? 180 : turn.contains("SLIGHT") ? 45 : turn.contains("SHARP") ? 135 : 90;
        if (turn.contains("LEFT") || turn.contains("UTURN")) angle = -Math.abs(angle);
        else if (!turn.contains("RIGHT")) angle = 0;
        p.setColor(Color.WHITE); p.setStrokeWidth(7); p.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(34, 58, 34, 38, p);
        c.save();
        c.rotate(angle, 34, 38);
        c.drawLine(34, 38, 34, 27, p);
        Path head = new Path();
        head.moveTo(34, 14); head.lineTo(45, 29); head.lineTo(23, 29); head.close();
        c.drawPath(head, p);
        c.restore();
    }

    // needs the same notification access as the alerts
    String song = "";
    long songStart;
    void drawMusic(Canvas c, Paint p) {
        try {
            for (android.media.session.MediaController m : getSystemService(android.media.session.MediaSessionManager.class)
                    .getActiveSessions(new ComponentName(this, Alerts.class))) {
                android.media.session.PlaybackState state = m.getPlaybackState();
                android.media.MediaMetadata d = m.getMetadata();
                if (d == null || state == null || state.getState() != android.media.session.PlaybackState.STATE_PLAYING) continue;
                String title = d.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                if (title == null) continue;
                String artist = d.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                Bitmap art = d.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (art == null) art = d.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART);
                long now = SystemClock.elapsedRealtime();
                if (!title.equals(song)) { song = title; songStart = now; }
                if ((now - songStart) % 30000 >= 10000) return;
                box(c, p, 172, 188, 316, 236);
                int x = 180;
                if (art != null) { c.drawBitmap(art, null, new Rect(178, 193, 216, 231), p); x = 222; }
                p.setTextSize(15); p.setFakeBoldText(true); fit(c, p, title, x, 209, 310 - x);
                p.setFakeBoldText(false); p.setColor(Color.LTGRAY); p.setTextSize(13);
                if (artist != null) fit(c, p, artist, x, 228, 310 - x);
                return;
            }
        } catch (SecurityException e) { /* access not allowed yet */ }
    }

    public void onDestroy() {
        run = false;
        running = false;
        info = "";
        linked = false;
        getSystemService(LocationManager.class).removeUpdates(this);
        try { if (server != null) server.close(); } catch (Exception e) {}
        try { if (out != null) out.close(); } catch (Exception e) {}
        if (lock != null && lock.isHeld()) lock.release();
    }
}
