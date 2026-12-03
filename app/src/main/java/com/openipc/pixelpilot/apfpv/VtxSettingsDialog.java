package com.openipc.pixelpilot.apfpv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "VTX settings" for APFPV mode: AP channel/width and camera mode (air_man_ap), aalink throughput,
 * power scale and MCS hysteresis, and the GOP (aalinkFPV web API). Modelled on upstream
 * PixelPilot's CameraControlDialog (#129). Each control applies as soon as it is released.
 */
public final class VtxSettingsDialog {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private final Activity activity;
    private final VtxControl vtx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private boolean programmatic = false;   // true while we set controls from the VTX values

    public VtxSettingsDialog(Activity activity, VtxControl vtx) {
        this.activity = activity;
        this.vtx = vtx;
    }

    // ---- shared actions (also used by the quick menu items) -----------------------------------

    /** Switch the VTX's AP channel/width; the ground follows the CSA. Persists it for reconnects. */
    public static void applyChannel(Activity a, VtxControl vtx, String label, Runnable after) {
        toast(a, "VTX → channel " + label + "…");
        IO.execute(() -> {
            String r0 = vtx.setChannel(label);
            boolean ok0 = r0 != null && !r0.toLowerCase(Locale.US).contains("invalid")
                    && !r0.toLowerCase(Locale.US).contains("error") && !r0.toLowerCase(Locale.US).contains("fail");
            if (!ok0) {
                // The switch itself drops our link (CSA -> the ground re-follows the AP), so air_man's
                // reply is often lost even though the VTX DID move (seen: VTX on 48/20 MHz, the app
                // still saying 36 · 80). Wait for the link to come back and ask the VTX what it's on.
                for (int i = 0; i < 6 && !ok0; i++) {
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) { break; }
                    String cur = vtx.currentChannel();
                    if (cur != null && cur.trim().equals(label)) { ok0 = true; r0 = "confirmed on VTX"; }
                }
            }
            final String r = r0;
            final boolean ok = ok0;
            if (ok) saveChannel(a, label);
            new Handler(Looper.getMainLooper()).post(() -> {
                toast(a, ok ? "VTX channel " + label + ": " + r : "VTX channel change failed: " + (r == null ? "no answer" : r));
                if (after != null) after.run();
            });
        });
    }

    /** Switch the camera mode (persisted on the VTX; majestic reloads, ~2 s without video). */
    public static void applyCameraMode(Activity a, VtxControl vtx, int index, Runnable after) {
        VtxControl.CameraMode m = VtxControl.CAMERA_MODES[index];
        toast(a, "VTX → " + m.label + "…");
        IO.execute(() -> {
            String r = vtx.setCameraMode(m);
            boolean ok = r != null && r.contains("applied");
            if (ok) a.getSharedPreferences("pixelpilot", Context.MODE_PRIVATE).edit()
                    .putInt("apfpv_camera_mode", index).apply();
            new Handler(Looper.getMainLooper()).post(() -> {
                toast(a, ok ? "Camera: " + m.label : "Camera mode failed: " + (r == null ? "no answer" : r));
                if (after != null) after.run();
            });
        });
    }

    private static void toast(Activity a, String s) { Toast.makeText(a, s, Toast.LENGTH_SHORT).show(); }

    // ---- the dialog ---------------------------------------------------------------------------

    public void show() {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(8), pad, dp(8));

        status = new TextView(activity);
        status.setText("Reading the VTX…");
        root.addView(status);

        // Link: channel / width
        header(root, "Channel / width (VTX, the ground follows)");
        SharedPreferences pp = activity.getSharedPreferences("pixelpilot", Context.MODE_PRIVATE);
        String curLabel = currentLabel(pp.getInt("apfpv_channel", 36), pp.getInt("apfpv_bandwidth", 20));
        RadioGroup chGroup = new RadioGroup(activity);
        for (String[] c : VtxControl.CHANNELS) {
            RadioButton b = new RadioButton(activity);
            b.setText(c[0]);
            b.setTag(c[1]);
            chGroup.addView(b);
            if (c[1].equals(curLabel)) b.setChecked(true);
        }
        chGroup.setOnCheckedChangeListener((g, id) -> {
            View v = g.findViewById(id);
            if (v != null && !programmatic) applyChannel(activity, vtx, (String) v.getTag(), null);
        });
        root.addView(chGroup);

        // Camera mode
        header(root, "Camera mode");
        RadioGroup modeGroup = new RadioGroup(activity);
        int curMode = pp.getInt("apfpv_camera_mode", 0);
        for (int i = 0; i < VtxControl.CAMERA_MODES.length; i++) {
            RadioButton b = new RadioButton(activity);
            b.setText(VtxControl.CAMERA_MODES[i].label);
            b.setTag(i);
            modeGroup.addView(b);
            if (i == curMode) b.setChecked(true);
        }
        modeGroup.setOnCheckedChangeListener((g, id) -> {
            View v = g.findViewById(id);
            if (v != null && !programmatic) applyCameraMode(activity, vtx, (int) v.getTag(), null);
        });
        root.addView(modeGroup);

        // aalink
        header(root, "aalink");
        Slider throughput = new Slider(root, "Max throughput", 10, 100, 1, "%.0f %%",
                v -> run("Throughput", () -> vtx.setThroughput((int) Math.round(v))));
        Slider power = new Slider(root, "VTX power scale", 0.2, 1.2, 0.05, "%.2f",
                v -> run("Power", () -> vtx.setTxPower(v)));
        power.note("Scales the measured power table down. aalink ignores values above 1.00 "
                + "(the table is already the 100 mW PA's clean limit).");
        Slider hyst = new Slider(root, "MCS hysteresis (H)", 0, 50, 1, "%.0f",
                v -> run("Hysteresis", () -> vtx.setHysteresis((int) Math.round(v))));
        hyst.note("Higher = fewer MCS changes. Each change makes majestic send a keyframe.");

        // GOP
        header(root, "Keyframe interval (GOP)");
        RadioGroup gopGroup = new RadioGroup(activity);
        gopGroup.setOrientation(RadioGroup.HORIZONTAL);
        int[] gops = {1, 2, 3, 5, 10};
        for (int g : gops) {
            RadioButton b = new RadioButton(activity);
            b.setText(g + " s");
            b.setTag(g);
            gopGroup.addView(b);
        }
        gopGroup.setOnCheckedChangeListener((g, id) -> {
            View v = g.findViewById(id);
            if (v != null && !programmatic) run("GOP", () -> vtx.setGop((int) v.getTag()));
        });
        root.addView(gopGroup);
        note(root, "The ground requests a keyframe on every lost video packet and after every "
                + "dropout, so a longer GOP mostly removes the periodic keyframe spikes.");

        ScrollView sv = new ScrollView(activity);
        sv.addView(root);
        new AlertDialog.Builder(activity)
                .setTitle("VTX settings")
                .setView(sv)
                .setPositiveButton("Close", null)
                .show();

        // Load the VTX's current values.
        IO.execute(() -> {
            JSONObject t = vtx.getThroughput(), p = vtx.getTxPower(), h = vtx.getHysteresis(), g = vtx.getGop();
            String ch = vtx.currentChannel();
            ui.post(() -> {
                boolean any = t != null || p != null || h != null || g != null || ch != null;
                status.setText(any ? "VTX connected" + (ch != null ? " · channel " + ch : "")
                                   : "VTX not answering (link down, or VTX web UI scripts missing)");
                programmatic = true;
                if (t != null) throughput.set(t.optDouble("throughput", 50));
                if (p != null) power.set(p.optDouble("txPower", 1.0));
                if (h != null) hyst.set(h.optDouble("hyst", 10));
                if (g != null && !g.isNull("gop")) {
                    int gv = (int) Math.round(g.optDouble("gop", 1));
                    for (int i = 0; i < gopGroup.getChildCount(); i++) {
                        RadioButton b = (RadioButton) gopGroup.getChildAt(i);
                        if ((int) b.getTag() == gv) b.setChecked(true);
                    }
                }
                if (ch != null && ch.trim().matches("\\d+(_\\d+)?")) {
                    saveChannel(activity, ch.trim());   // the VTX is the truth for the menu label
                    for (int i = 0; i < chGroup.getChildCount(); i++) {
                        RadioButton b = (RadioButton) chGroup.getChildAt(i);
                        if (ch.trim().equals(b.getTag())) b.setChecked(true);
                    }
                }
                programmatic = false;
            });
        });
    }

    private void run(String what, java.util.function.Supplier<JSONObject> call) {
        status.setText(what + "…");
        IO.execute(() -> {
            JSONObject r = call.get();
            boolean ok = r != null && !r.has("error");
            ui.post(() -> status.setText(what + (ok ? ": applied" : ": failed (" + (r == null ? "no answer" : r.optString("error")) + ")")));
        });
    }

    /** Persist an air_man channel label ("48", "44_48", "36_48") as apfpv_channel + apfpv_bandwidth. */
    static void saveChannel(Context c, String label) {
        int primary = Integer.parseInt(label.split("_")[0]);
        int bw = !label.contains("_") ? 20
                : (Integer.parseInt(label.split("_")[1]) - primary <= 4 ? 40 : 80);
        c.getSharedPreferences("pixelpilot", Context.MODE_PRIVATE).edit()
                .putInt("apfpv_channel", primary).putInt("apfpv_bandwidth", bw).apply();
    }

    public static String currentLabel(int primary, int bw) {
        if (bw >= 80) return primary + "_" + (primary + 12);
        if (bw >= 40) return primary + "_" + (primary + 4);
        return String.valueOf(primary);
    }

    private void header(LinearLayout root, String text) {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(12), 0, dp(4));
        root.addView(t);
    }

    private void note(LinearLayout root, String text) {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextSize(12);
        t.setAlpha(0.7f);
        root.addView(t);
    }

    private int dp(int v) { return Math.round(v * activity.getResources().getDisplayMetrics().density); }

    /** Labelled SeekBar over [min,max] in `step`s, applied on release. */
    private final class Slider {
        private final double min, step;
        private final SeekBar bar;
        private final TextView label;
        private final String name, fmt;
        private final LinearLayout parent;

        Slider(LinearLayout root, String name, double min, double max, double step, String fmt,
               java.util.function.DoubleConsumer onRelease) {
            this.min = min; this.step = step; this.name = name; this.fmt = fmt; this.parent = root;
            label = new TextView(activity);
            bar = new SeekBar(activity);
            bar.setMax((int) Math.round((max - min) / step));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean user) { show(value()); }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) { onRelease.accept(value()); }
            });
            root.addView(label);
            root.addView(bar);
            show(min);
        }
        double value() { return min + bar.getProgress() * step; }
        void set(double v) { bar.setProgress((int) Math.round((v - min) / step)); show(value()); }
        private void show(double v) { label.setText(name + ": " + String.format(Locale.US, fmt, v)); }
        void note(String text) { VtxSettingsDialog.this.note(parent, text); }
    }
}
