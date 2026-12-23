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

    synchronized Bitmap draw() {
        Bitmap bmp = Bitmap.createBitmap(240, 320, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        c.drawColor(Color.BLACK);
        Location l = here;
        int i = 0;
        if (l != null) {
            double lat = l.getLatitude(), lon = l.getLongitude();
            c.save();
            c.translate(120, 220);
            c.rotate(-heading);
            if (map != null) {
                float[] m = px(new double[]{mapLat, mapLon}, lat, lon);
                c.drawBitmap(map, m[0] - map.getWidth() / 2f, m[1] - map.getHeight() / 2f, p);
            }
            p.setColor(Color.BLUE); p.setStrokeWidth(7); p.setStrokeCap(Paint.Cap.ROUND);
            for (int k = 1; k < route.size(); k++) {
                float[] a = px(route.get(k - 1), lat, lon), z = px(route.get(k), lat, lon);
                c.drawLine(a[0], a[1], z[0], z[1], p);
            }
            c.restore();
            Path arrow = new Path();
            arrow.moveTo(120, 205); arrow.lineTo(108, 232); arrow.lineTo(132, 232); arrow.close();
            p.setColor(Color.RED); c.drawPath(arrow, p);
            if (!route.isEmpty()) i = nearest(lat, lon);
        }
        p.setColor(Color.rgb(0, 70, 160)); c.drawRect(0, 0, 240, 92, p);
        p.setColor(Color.WHITE); p.setTextSize(24);
        String top = status, bottom = "", trip = "";
        for (int k = 0; l != null && k < turns.size(); k++) {
            int t = (int) turns.get(k)[0];
            if (t <= i) continue;
            float m = dist(l.getLatitude(), l.getLongitude(), route.get(i)[0], route.get(i)[1]);
            for (int n = i; n < t; n++) m += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
            String[] w = words.get(k).split("\\|", -1);
            top = (m < 1000 ? (int) m + " m" : String.format(Locale.US, "%.1f km", m / 1000));
            bottom = w[0];
            p.setTextSize(16); c.drawText(w[1], 8, 108, p);
            p.setTextSize(24);
            break;
        }
        if (l != null && !route.isEmpty()) {
            float left = 0;
            for (int n = i; n < route.size() - 1; n++) left += dist(route.get(n)[0], route.get(n)[1], route.get(n + 1)[0], route.get(n + 1)[1]);
            String eta = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new Date(System.currentTimeMillis() + (long) (left * secPerMetre * 1000)));
            String km = String.format(Locale.US, "%.1f km left", left / 1000);
            String speed = Math.round(l.getSpeed() * 3.6f) + " km/h";
            info = km + ", arrive " + eta + ", " + speed;
            trip = String.format(Locale.US, "%.1f km  ETA %s", left / 1000, eta);
        }
        p.setColor(Color.WHITE); p.setTextSize(24);
        String head = (top + "  " + bottom).trim();
        p.setTextScaleX(Math.min(1f, 226f / Math.max(1, p.measureText(head))));
        c.drawText(head, 8, 32, p);
        p.setTextScaleX(1); p.setTextSize(18);
        c.drawText(trip, 8, 62, p);
        int battery = getSystemService(android.os.BatteryManager.class).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        p.setTextSize(14);
        c.drawText("Phone " + battery + "%", 8, 85, p);
        int bars = 0;
        if (Build.VERSION.SDK_INT >= 28) {
            android.telephony.SignalStrength signal = getSystemService(android.telephony.TelephonyManager.class).getSignalStrength();
            if (signal != null) bars = signal.getLevel();
        }
        for (int k = 0; k < 4; k++) {
            p.setColor(k < bars ? Color.WHITE : Color.GRAY);
            c.drawRect(200 + k * 8, 83 - k * 3, 205 + k * 8, 86, p);
        }
        if (System.currentTimeMillis() < Alerts.until) {
            p.setColor(Color.rgb(0, 130, 60)); c.drawRect(0, 230, 240, 280, p);
            p.setColor(Color.WHITE); p.setTextSize(20);
            c.drawText(Alerts.text, 8, 262, p);
        }
        if (map == null || !mapError.isEmpty()) {
            p.setColor(Color.YELLOW); p.setTextSize(16);
            c.drawText(mapError, 8, 128, p);
        }
        float v = getSharedPreferences("nav", 0).getInt("bright", 0);
        if (v == 0) return bmp;
        float k = 1 + v / 100f, add = v * 0.4f;
        Paint lift = new Paint();
        lift.setColorFilter(new ColorMatrixColorFilter(new float[]{
                k, 0, 0, 0, add,  0, k, 0, 0, add,  0, 0, k, 0, add,  0, 0, 0, 1, 0}));
        Bitmap bright = Bitmap.createBitmap(240, 320, Bitmap.Config.RGB_565);
        new Canvas(bright).drawBitmap(bmp, 0, 0, lift);
        return bright;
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
