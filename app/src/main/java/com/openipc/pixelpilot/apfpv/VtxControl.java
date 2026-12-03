package com.openipc.pixelpilot.apfpv;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Base64;
import android.util.Log;

import com.openipc.wfbngrtl8812.ApfpvStaLink;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Controls the APFPV VTX (greg APFPV 10.2 + our apfpv-vtx scripts) from the ground, the way
 * upstream PixelPilot's CameraControlDialog (#129) does:
 * <ul>
 *   <li>air_man_ap, TCP 12355, one text command per connection, no login - AP channel/width
 *       (hostapd chan_switch: a CSA the ground follows) and the camera mode
 *       (set_video_mode = cli -s + majestic reload + aalink/msposd HUP, persisted);</li>
 *   <li>the aalinkFPV web API, HTTP GET with the VTX login - aalink throughput / power scale /
 *       MCS hysteresis (aalinkFPV-conf.cgi) and the GOP (aalinkFPV-cli-maj.cgi).</li>
 * </ul>
 * Over the dongle it uses the station's own minimal TCP stack (no VPN TUN); in phone-Wi-Fi mode
 * a socket bound to the Wi-Fi network (Android otherwise prefers mobile data when the VTX's AP
 * has no internet). Every call blocks: use it off the UI thread.
 */
public final class VtxControl {
    private static final String TAG = "VtxControl";
    public static final String VTX_IP = "192.168.0.1";
    private static final int AIRMAN_PORT = 12355;
    private static final int HTTP_PORT = 80;

    /** Camera modes: ONLY the combinations validated on this IMX415 (sensor modes 2 and 3). */
    public static final class CameraMode {
        public final String label, size; public final int fps, exposureMs;
        CameraMode(String label, String size, int fps, int exposureMs) {
            this.label = label; this.size = size; this.fps = fps; this.exposureMs = exposureMs;
        }
        String command() { return "set_video_mode " + size + " " + fps + " " + exposureMs + " 'nocrop'"; }
    }
    public static final CameraMode[] CAMERA_MODES = {
        // sensor mode 3 (1472x816@120) native: lowest latency. Exposure 8 ms: a 120 fps frame is
        // 8.33 ms, and 11 ms capped it at ~90 fps.
        new CameraMode("816p 120 fps",  "1472x816",  120, 8),
        // sensor mode 3 scaled down: lightest encoder load (65 %).
        new CameraMode("720p 120 fps",  "1280x720",  120, 8),
        // sensor mode 2 (1920x1080@90) native: encoder at ~110 %, the heaviest.
        new CameraMode("1080p 90 fps",  "1920x1080",  90, 11),
        // sensor mode 2 run at 61 fps: asking for 60 makes majestic pick the 3000x1688 mode
        // (hotter, and 30 fps with longer exposures); 61 keeps the native 1080p mode.
        new CameraMode("1080p 60 fps",  "1920x1080",  61, 8),
    };

    /** AP channel / width labels understood by air_man_ap set_ap_channel (UNII-1, DE legal band). */
    public static final String[][] CHANNELS = {
        {"36 · 20 MHz", "36"}, {"40 · 20 MHz", "40"}, {"44 · 20 MHz", "44"}, {"48 · 20 MHz", "48"},
        {"36+40 · 40 MHz", "36_40"}, {"44+48 · 40 MHz", "44_48"},
        {"36–48 · 80 MHz", "36_48"},
    };

    public interface Transport { String request(String ip, int port, String data, int timeoutMs); }

    /** Through the dongle's own IP stack (APFPV dongle mode). */
    public static Transport overDongle() {
        return (ip, port, data, timeoutMs) -> {
            byte[] r = ApfpvStaLink.tcpRequest(ip, port, data.getBytes(StandardCharsets.UTF_8), timeoutMs);
            return r != null ? new String(r, StandardCharsets.UTF_8) : null;
        };
    }

    /** Through the phone's Wi-Fi (APFPV phone-Wi-Fi mode), bound to the Wi-Fi network. */
    public static Transport overWifi(Context context) {
        return (ip, port, data, timeoutMs) -> {
            javax.net.SocketFactory factory = javax.net.SocketFactory.getDefault();
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        factory = n.getSocketFactory();
                        break;
                    }
                }
            }
            try (Socket s = factory.createSocket()) {
                s.connect(new InetSocketAddress(ip, port), Math.min(timeoutMs, 3000));
                s.setSoTimeout(timeoutMs);
                OutputStream o = s.getOutputStream();
                o.write(data.getBytes(StandardCharsets.UTF_8));
                o.flush();
                InputStream in = s.getInputStream();
                ByteArrayOutputStream reply = new ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                int n;
                try {
                    while ((n = in.read(buf)) > 0) reply.write(buf, 0, n);
                } catch (java.net.SocketTimeoutException ignored) { /* keep what arrived */ }
                return reply.size() > 0 ? new String(reply.toByteArray(), StandardCharsets.UTF_8) : null;
            } catch (Exception e) {
                Log.w(TAG, "VTX " + ip + ":" + port + " over Wi-Fi: " + e.getMessage());
                return null;
            }
        };
    }

    private final Transport transport;
    private final String auth;

    public VtxControl(Transport transport, String user, String pass) {
        this.transport = transport;
        this.auth = Base64.encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    /** One air_man_ap command; its one-line answer, or null. */
    public String airman(String command) {
        String r = transport.request(VTX_IP, AIRMAN_PORT, command + "\n", 6000);
        if (r == null) {   // the minimal TCP stack drops a lost segment instead of retrying: one retry
            r = transport.request(VTX_IP, AIRMAN_PORT, command + "\n", 6000);
        }
        Log.i(TAG, "air_man_ap '" + command + "' -> " + (r == null ? "no answer" : r.trim()));
        return r == null ? null : r.trim();
    }

    /** GET on the aalinkFPV web API with the VTX login; the JSON body, or null. */
    public JSONObject cgi(String pathAndQuery) {
        String req = "GET " + pathAndQuery + " HTTP/1.0\r\nHost: " + VTX_IP + "\r\nAuthorization: Basic " + auth
                + "\r\nConnection: close\r\n\r\n";
        for (int attempt = 0; attempt < 2; attempt++) {
            String r = transport.request(VTX_IP, HTTP_PORT, req, 6000);
            if (r == null) continue;
            int body = r.indexOf("\r\n\r\n");
            String json = body >= 0 ? r.substring(body + 4).trim() : r.trim();
            try {
                JSONObject o = new JSONObject(json);
                Log.i(TAG, "GET " + pathAndQuery + " -> " + o);
                return o;
            } catch (Exception e) {
                Log.w(TAG, "GET " + pathAndQuery + ": not JSON: " + (r.length() > 120 ? r.substring(0, 120) : r));
                return null;
            }
        }
        Log.w(TAG, "GET " + pathAndQuery + ": no answer");
        return null;
    }

    // ---- the settings ------------------------------------------------------------------------

    public String setChannel(String label)        { return airman("set_ap_channel " + label); }
    public String currentChannel()                { return airman("get_current_ap_channel"); }
    public String setCameraMode(CameraMode m)     { return airman(m.command()); }

    private static final String CONF = "/cgi-bin/aalinkFPV-conf.cgi";
    private static final String MAJ  = "/cgi-bin/aalinkFPV-cli-maj.cgi";

    public JSONObject getThroughput()             { return cgi(CONF + "?module=throughput&action=get"); }
    public JSONObject setThroughput(int pct)      { return cgi(CONF + "?module=throughput&action=set&value=" + pct); }
    public JSONObject getTxPower()                { return cgi(CONF + "?module=txPower&action=get"); }
    public JSONObject setTxPower(double scale)    {
        return cgi(CONF + "?module=txPower&action=set&value=" + String.format(java.util.Locale.US, "%.2f", scale));
    }
    public JSONObject getHysteresis()             { return cgi(CONF + "?module=hyst&action=get"); }
    public JSONObject setHysteresis(int h)        { return cgi(CONF + "?module=hyst&action=set&value=" + h); }
    public JSONObject getGop()                    { return cgi(MAJ + "?action=get_gop"); }
    public JSONObject setGop(int seconds)         { return cgi(MAJ + "?action=set_gop&value=" + seconds); }
}
