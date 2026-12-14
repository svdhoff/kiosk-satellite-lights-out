// SPDX-License-Identifier: Apache-2.0
package nl.vandenhoff.lightsout;

import java.util.*;
import me.jxl.kiosk.plugins.CameraFrame;
import me.jxl.kiosk.plugins.PluginHost;

public final class LightsOutTest {
    static final class Host implements PluginHost {
        final List<String> ran = new ArrayList<>();
        final Set<String> subs = new HashSet<>();
        boolean refuse;
        CameraListener camera;
        public void openCamera(Map<String, Object> o, CameraListener l) { camera = l; }
        public void closeCamera() { camera = null; }
        public void removeSensor(String k) {}
        public void executeCommand(String c, Map<String, Object> a, CommandCallback cb) {
            if (c.startsWith("screen")) { ran.add(c); cb.onResult(!refuse, null, refuse ? "no permission" : null); }
        }
        public void subscribe(String e) { subs.add(e); }
        public void unsubscribe(String e) { subs.remove(e); }
        public void publishSensor(String k, String n, Map<String, Object> m, Double v) {}
        public void publishTextSensor(String k, String n, String v) {}
        public void status(String m, boolean e) {}
        public void showWindow(String t, String m, String b) {}
        public void hideWindow() {}
        public void log(String m) {}
    }
    static final class Plugin extends LightsOutPlugin {
        long time;
        @Override long now() { return time; }
        @Override boolean useTimer() { return false; }
        void wait(int seconds) { for (int i = 0; i < seconds; i++) { time += 1000; tick(); } }
        void see(Host h, int value, int seconds) {
            byte[] data = new byte[4];
            Arrays.fill(data, (byte) value);
            for (int i = 0; i < seconds; i++) {
                if (h.camera != null) h.camera.onFrame(new CameraFrame(2, 2, 0, true, 0, "luminance", data));
                wait(1);
            }
        }
        void lux(double v) { onEvent("ks.device.light", map("lux", v)); }
        void screen(boolean on) { onEvent("ks.screen.state", map("on", on)); }
        void ha(String id, String state) { onEvent("ks.ha.entity." + id, map("status", "available", "state", state)); }
    }
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
    static void check(Host h, String... expected) {
        if (!h.ran.equals(Arrays.asList(expected))) throw new AssertionError(h.ran + " != " + Arrays.toString(expected));
        h.ran.clear();
    }

    public static void main(String[] args) {
        Host h = new Host(); Plugin p = new Plugin();
        p.start(h, map());
        p.lux(100); p.wait(5); check(h, "screenOn");
        p.lux(0); p.wait(59); check(h);
        p.wait(2); check(h, "screenOff");
        p.lux(6); p.wait(30); check(h);                 // between the thresholds: unchanged
        p.screen(true); p.wait(119); check(h);
        p.wait(2); check(h, "screenOff");               // woken in the dark: off again
        p.lux(40); p.wait(3); check(h, "screenOn");
        p.lux(0); p.wait(30); p.lux(50); p.wait(90); check(h);   // short shadow
        p.onEvent("ks.alarm.state", map("phase", "ringing"));
        p.lux(0); p.wait(120); check(h);                // never during a ringing alarm
        p.onEvent("ks.alarm.state", map("phase", "idle")); p.wait(1); check(h, "screenOff");
        p.stop(); check(h, "screenOn");

        h = new Host(); p = new Plugin();
        p.start(h, map("lampEntity", "light.living_room", "sunEntity", "sun.sun"));
        p.lux(0); p.wait(120); check(h);                // entities unknown: do nothing
        p.ha("light.living_room", "off"); p.ha("sun.sun", "below_horizon"); p.wait(61); check(h, "screenOff");
        p.ha("light.living_room", "on"); p.wait(3); check(h, "screenOn");
        p.ha("light.living_room", "off"); p.wait(61); check(h, "screenOff");
        p.ha("sun.sun", "above_horizon"); p.wait(3); check(h, "screenOn");
        p.wait(300); check(h);
        p.configure(map()); if (h.subs.contains("ha.entity.sun.sun")) throw new AssertionError(h.subs);

        h = new Host(); h.refuse = true; p = new Plugin();
        p.start(h, map("offDelay", 0));
        p.lux(0); p.wait(10); check(h, "screenOff");    // missing permission: no retry storm
        p.wait(25); check(h, "screenOff");
        h = new Host(); p = new Plugin();
        p.start(h, map("source", "Camera"));
        p.see(h, 128, 5); check(h, "screenOn");
        p.lux(0); p.see(h, 128, 90); check(h);          // the light sensor is ignored
        p.see(h, 5, 65); check(h, "screenOff");
        p.see(h, 128, 5); check(h, "screenOn");
        p.see(h, 5, 65); check(h, "screenOff");
        h.camera.onClosed("camera_failed"); check(h, "screenOn");   // Android stopped it: wake
        p.see(h, 5, 300); check(h);                     // and do not darken it again
        p.configure(map("source", "Camera")); p.see(h, 5, 65); check(h, "screenOff");
        p.wait(61); check(h, "screenOn");               // frames stall silently

        h = new Host(); p = new Plugin();
        p.start(h, map("source", "Camera", "sunEntity", "sun.sun"));
        p.ha("sun.sun", "below_horizon");
        p.see(h, 5, 65); check(h, "screenOff");
        h.camera.onClosed("camera_failed"); check(h);   // the sun can still wake it
        p.ha("sun.sun", "above_horizon"); p.wait(3); check(h, "screenOn");
        h = new Host(); p = new Plugin();
        p.start(h, map("source", "External sensor", "luxEntity", "sensor.lux"));
        p.lux(0); p.wait(120); check(h);                // no reading yet, tablet sensor ignored
        p.ha("sensor.lux", "55.5"); p.wait(3); check(h, "screenOn");
        p.ha("sensor.lux", "1"); p.wait(61); check(h, "screenOff");
        p.ha("sensor.lux", "unavailable"); p.wait(200); check(h);
        p.ha("sensor.lux", "1"); p.wait(200); check(h); // back in time
        p.ha("sensor.lux", "unavailable"); p.wait(301); check(h, "screenOn");
        p.configure(map()); if (h.subs.contains("ha.entity.sensor.lux")) throw new AssertionError(h.subs);
        System.out.println("All tests passed");
    }
}
