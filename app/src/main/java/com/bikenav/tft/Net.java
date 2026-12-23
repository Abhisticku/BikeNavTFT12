package com.bikenav.tft;
import android.content.Context;
import android.net.*;
import java.net.*;

// sends internet requests over mobile data, even while joined to the BikeNav Wi-Fi
class Net {
    static volatile Network cell;
    static boolean started;

    static synchronized void start(Context c) {
        if (started) return;
        started = true;
        NetworkRequest r = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
        c.getApplicationContext().getSystemService(ConnectivityManager.class)
                .requestNetwork(r, new ConnectivityManager.NetworkCallback() {
                    public void onAvailable(Network n) { cell = n; }
                    public void onLost(Network n) { cell = null; }
                });
    }

    static HttpURLConnection open(String u) throws Exception {
        for (int i = 0; i < 30 && cell == null; i++) Thread.sleep(100);
        Network n = cell;
        URL url = new URL(u);
        return (HttpURLConnection) (n != null ? n.openConnection(url) : url.openConnection());
    }
}
