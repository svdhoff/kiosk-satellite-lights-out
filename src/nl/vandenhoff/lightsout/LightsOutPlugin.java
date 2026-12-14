// SPDX-License-Identifier: Apache-2.0
package nl.vandenhoff.lightsout;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.CameraFrame;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Turns the screen off while the room is dark and on again when there is light. It acts when the room changes,
 * not on every reading, so it does not fight someone who switches the screen by hand in a lit room.
 * No lambdas: the sources also build with older DEX compilers.
 */
public class LightsOutPlugin implements KioskPlugin {
    enum Mode { AWAKE, ASLEEP }

    private static final long RETRY_MS = 30_000;
    /** openCamera closes by itself after at most 600 seconds, so the claim is renewed before that. */
    private static final long CAMERA_RENEW_MS = 480_000;
    /** Frames pause during a voice interaction, so this is generous. */
    private static final long CAMERA_STALL_MS = 60_000;

    private PluginHost host;
    private ScheduledExecutorService timer;

    private double offLux = 3;
    private double onLux = 10;
    private long offDelayMs = 60_000;
    private long onDelayMs = 2_000;
    private long resleepMs = 120_000;
    private String lampEntity = "";
    private String sunEntity = "";

    /** An external sensor may drop out briefly, such as while Home Assistant restarts. */
    private static final long EXTERNAL_LOST_MS = 300_000;

    private boolean useExternal;
    private String externalEntity = "";
    private Double externalLux;
    private long externalGoneSince = -1;
    private final Set<String> followed = new HashSet<>();
    private boolean useCamera;
    private double camOff = 10;
    private double camOn = 18;
    private Double brightness;
    private PluginHost.CameraListener camera;
    private long cameraRenewAt;
    private long cameraRetryAt;
    private long lastFrameAt;
    /** The camera stopped with the screen off, so it cannot be trusted to wake the screen again. */
    private boolean cameraBlind;
    private Double lux;
    private Boolean lamp;
    private Boolean sun;
    private boolean alarmBusy;
    private Mode applied;
    private Mode pending;
    private long pendingSince;
    private long retryAt;
    private long resleepAt = -1;
    private String shownState = "";

    /** Replaced by the tests. */
    long now() { return System.nanoTime() / 1_000_000; }

    /** The tests drive tick() themselves. */
    boolean useTimer() { return true; }

    @Override public synchronized void start(PluginHost host, Map<String, Object> settings) {
        this.host = host;
        configure(settings);
        host.subscribe("device.light");
        host.subscribe("screen.state");
        host.subscribe("alarm.state");
        read("getLightLevel", "light");
        read("getAlarmState", "alarm");
        if (useTimer()) {
            timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task, "lights-out");
                    thread.setDaemon(true);
                    return thread;
                }
            });
            timer.scheduleWithFixedDelay(new Runnable() {
                @Override public void run() {
                    try {
                        tick();
                    } catch (RuntimeException error) {
                        // Host access is revoked while the plugin stops.
                    }
                }
            }, 1, 1, TimeUnit.SECONDS);
        }
    }

    @Override public synchronized void configure(Map<String, Object> settings) {
        offLux = number(settings, "offLux", 3);
        onLux = Math.max(number(settings, "onLux", 10), offLux + 0.5);
        offDelayMs = (long) (number(settings, "offDelay", 60) * 1000);
        onDelayMs = (long) (number(settings, "onDelay", 2) * 1000);
        resleepMs = (long) (number(settings, "resleep", 120) * 1000);
        boolean nextExternal = "External sensor".equals(settings.get("source"));
        String nextSensor = nextExternal ? text(settings, "luxEntity") : "";
        String nextLamp = text(settings, "lampEntity");
        String nextSun = text(settings, "sunEntity");
        boolean sensorChanged = !nextSensor.equals(externalEntity);
        boolean lampChanged = !nextLamp.equals(lampEntity);
        boolean sunChanged = !nextSun.equals(sunEntity);
        if (nextExternal != useExternal) shownState = "";
        useExternal = nextExternal;
        externalEntity = nextSensor;
        lampEntity = nextLamp;
        sunEntity = nextSun;
        if (sensorChanged) {
            externalLux = null;
            externalGoneSince = -1;
        }
        if (lampChanged) lamp = null;
        if (sunChanged) sun = null;
        subscribeEntities();
        if (sensorChanged) readEntity(externalEntity);
        if (lampChanged) readEntity(lampEntity);
        if (sunChanged) readEntity(sunEntity);
        camOff = number(settings, "camOff", 10);
        camOn = Math.max(number(settings, "camOn", 18), camOff + 1);
        boolean nextCamera = "Camera".equals(settings.get("source"));
        if (nextCamera != useCamera) {
            closeCamera();
            useCamera = nextCamera;
            cameraRetryAt = 0;
            shownState = "";
            if (!useCamera) host.removeSensor("camera");
            else host.removeSensor("lux");
        }
        cameraBlind = false;
        pending = null;
    }

    @Override public void execute(String command, Map<String, Object> arguments) {
        throw new IllegalArgumentException("Unknown command " + command);
    }

    @Override public synchronized void onEvent(String event, Map<String, Object> payload) {
        if (host == null) return;
        if ("ks.device.light".equals(event)) {
            light(payload.get("lux"));
        } else if ("ks.alarm.state".equals(event)) {
            alarm(payload.get("phase"));
        } else if ("ks.screen.state".equals(event)) {
            screen(Boolean.TRUE.equals(payload.get("on")));
        } else if (event.startsWith("ks.ha.entity.")) {
            entity(event.substring("ks.ha.entity.".length()), payload);
        }
        tick();
    }

    /** Decide what the room asks for and act once it has asked long enough. */
    synchronized void tick() {
        if (host == null) return;
        long time = now();
        if (useCamera) watchCamera(time);
        // A sensor that stays away must not leave the screen dark for good.
        if (useExternal && externalGoneSince >= 0 && time - externalGoneSince >= EXTERNAL_LOST_MS
                && applied == Mode.ASLEEP && sunEntity.isEmpty()) {
            apply(Mode.AWAKE);
            host.status("External sensor unavailable, screen turned on", true);
        }
        Mode want = wanted();
        publish(want);
        if (want == null || want == applied) {
            pending = null;
        } else {
            if (want != pending) {
                pending = want;
                pendingSince = time;
            }
            long delay = want == Mode.ASLEEP ? offDelayMs : onDelayMs;
            if (time - pendingSince >= delay && time >= retryAt && !(want == Mode.ASLEEP && alarmBusy)) apply(want);
        }
        if (resleepAt >= 0 && time >= resleepAt && !alarmBusy) {
            resleepAt = -1;
            if (applied == Mode.ASLEEP && want != Mode.AWAKE) command("screenOff");
        }
    }

    /** Null between the two thresholds, or while a reading is missing: then the screen stays as it is. */
    private Mode wanted() {
        if (Boolean.TRUE.equals(lamp) || Boolean.TRUE.equals(sun)) return Mode.AWAKE;
        Double level = level();
        if (level == null) return null;
        if (level >= (useCamera ? camOn : onLux)) return Mode.AWAKE;
        if (level > (useCamera ? camOff : offLux)) return null;
        if (!lampEntity.isEmpty() && lamp == null) return null;
        if (!sunEntity.isEmpty() && sun == null) return null;
        if (useCamera && cameraBlind) return null;
        return Mode.ASLEEP;
    }

    private Double level() {
        return useCamera ? brightness : useExternal ? externalLux : lux;
    }

    private void watchCamera(long time) {
        if (camera == null) {
            if (time >= cameraRetryAt) openCamera(time);
        } else if (time - lastFrameAt >= CAMERA_STALL_MS) {
            closeCamera();
            cameraLost("camera_failed");
        } else if (time >= cameraRenewAt) {
            cameraRenewAt = time + CAMERA_RENEW_MS;
            host.openCamera(cameraOptions(), camera);
        }
    }

    private void openCamera(long time) {
        PluginHost.CameraListener listener = new PluginHost.CameraListener() {
            @Override public void onFrame(CameraFrame frame) {
                double percent = meanBrightness(frame);
                synchronized (LightsOutPlugin.this) {
                    if (host == null || camera != this || percent < 0) return;
                    brightness = percent;
                    lastFrameAt = now();
                }
            }
            @Override public void onClosed(String reason) {
                synchronized (LightsOutPlugin.this) {
                    if (host == null || camera != this) return;
                    camera = null;
                    if ("timeout".equals(reason)) cameraRetryAt = 0;
                    else cameraLost(reason);
                }
            }
        };
        camera = listener;
        lastFrameAt = time;
        cameraRenewAt = time + CAMERA_RENEW_MS;
        host.openCamera(cameraOptions(), listener);
    }

    private static Map<String, Object> cameraOptions() {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("size", "320x240");
        options.put("fps", 1);
        options.put("facing", "default");
        options.put("format", "luminance");
        options.put("timeoutSeconds", 600);
        return options;
    }

    /** Average of the luminance plane as a percentage, or -1 for an empty frame. */
    static double meanBrightness(CameraFrame frame) {
        byte[] data = frame.data();
        int pixels = Math.min(data.length, frame.width() * frame.height());
        if (pixels <= 0) return -1;
        long sum = 0;
        for (int i = 0; i < pixels; i++) sum += data[i] & 0xff;
        return Math.round(sum * 100.0 / pixels / 255);
    }

    private void closeCamera() {
        brightness = null;
        if (camera == null) return;
        camera = null;
        host.closeCamera();
    }

    /** Never leave the screen dark with nothing left that can wake it. */
    private void cameraLost(String reason) {
        camera = null;
        brightness = null;
        cameraRetryAt = now() + RETRY_MS;
        boolean blind = applied == Mode.ASLEEP && sunEntity.isEmpty();
        if (blind) {
            if ("camera_failed".equals(reason)) cameraBlind = true;
            apply(Mode.AWAKE);
        }
        host.status("Camera stopped (" + reason + ")"
            + (cameraBlind ? ". The camera does not work with the screen off: turn on background listening,"
                + " choose a sun entity or use the light sensor." : ""), true);
    }

    private void apply(Mode mode) {
        applied = mode;
        pending = null;
        resleepAt = -1;
        command(mode == Mode.ASLEEP ? "screenOff" : "screenOn");
    }

    private void command(final String name) {
        final PluginHost current = host;
        current.executeCommand(name, Collections.<String, Object>emptyMap(), new PluginHost.CommandCallback() {
            @Override public void onResult(boolean ok, Object data, String error) {
                synchronized (LightsOutPlugin.this) {
                    if (host != current) return;
                    if (ok) {
                        current.status("screenOff".equals(name) ? "Screen turned off" : "Screen turned on", false);
                        return;
                    }
                    applied = null;
                    retryAt = now() + RETRY_MS;
                    current.status(name + " failed: " + error
                        + ". Check that Kiosk Satellite has the Device admin permission.", true);
                }
            }
        });
    }

    private void screen(boolean on) {
        if (!on) {
            resleepAt = -1;
        } else if (applied == Mode.ASLEEP && resleepMs > 0 && wanted() != Mode.AWAKE) {
            resleepAt = now() + resleepMs;
        }
    }

    private void light(Object value) {
        if (value instanceof Number) lux = ((Number) value).doubleValue();
    }

    private void alarm(Object phase) {
        alarmBusy = "ringing".equals(phase) || "sunrise".equals(phase);
    }

    private void entity(String id, Map<?, ?> payload) {
        Boolean active = null;
        Object state = payload.get("state");
        if ("available".equals(payload.get("status")) && state != null) {
            if ("on".equals(state) || "above_horizon".equals(state)) active = Boolean.TRUE;
            else if ("off".equals(state) || "below_horizon".equals(state)) active = Boolean.FALSE;
        }
        if (useExternal && id.equals(externalEntity)) {
            externalLux = "available".equals(payload.get("status")) ? decimal(state) : null;
            if (externalLux != null) externalGoneSince = -1;
            else if (externalGoneSince < 0) externalGoneSince = now();
        }
        if (id.equals(lampEntity)) lamp = active;
        if (id.equals(sunEntity)) sun = active;
    }

    /** Two settings may name the same entity, so subscriptions follow the set of names. */
    private void subscribeEntities() {
        Set<String> wanted = new HashSet<>();
        for (String id : new String[] {externalEntity, lampEntity, sunEntity}) {
            if (!id.isEmpty()) wanted.add(id);
        }
        for (String id : followed) if (!wanted.contains(id)) host.unsubscribe("ha.entity." + id);
        for (String id : wanted) if (!followed.contains(id)) host.subscribe("ha.entity." + id);
        followed.clear();
        followed.addAll(wanted);
    }

    private static Double decimal(Object state) {
        try {
            double value = Double.parseDouble(String.valueOf(state));
            return Double.isNaN(value) || Double.isInfinite(value) ? null : value;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private void readEntity(final String id) {
        if (id.isEmpty()) return;
        final PluginHost current = host;
        current.executeCommand("getHaEntityState", Collections.<String, Object>singletonMap("entityId", id),
            new PluginHost.CommandCallback() {
                @Override public void onResult(boolean ok, Object data, String error) {
                    synchronized (LightsOutPlugin.this) {
                        if (host == current && ok && data instanceof Map) entity(id, (Map<?, ?>) data);
                    }
                }
            });
    }

    private void read(String command, final String kind) {
        final PluginHost current = host;
        current.executeCommand(command, Collections.<String, Object>emptyMap(), new PluginHost.CommandCallback() {
            @Override public void onResult(boolean ok, Object data, String error) {
                synchronized (LightsOutPlugin.this) {
                    if (host != current || !ok || !(data instanceof Map)) return;
                    Map<?, ?> map = (Map<?, ?>) data;
                    if ("alarm".equals(kind)) {
                        alarm(map.get("phase"));
                    } else if (Boolean.FALSE.equals(map.get("present"))) {
                        current.status("No light sensor found", true);
                    } else if (lux == null) {
                        light(map.get("lux"));
                    }
                }
            }
        });
    }

    private void publish(Mode want) {
        String state = want == Mode.AWAKE ? "Light" : want == Mode.ASLEEP ? "Dark" : "In between or unknown";
        Double level = level();
        String key = state + "|" + level;
        if (key.equals(shownState)) return;
        shownState = key;
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("unit", useCamera ? "%" : "lx");
        if (!useCamera) metadata.put("deviceClass", "illuminance");
        metadata.put("stateClass", "measurement");
        metadata.put("accuracyDecimals", useCamera ? 0 : 1);
        host.publishSensor(useCamera ? "camera" : "lux", useCamera ? "Camera brightness" : "Measured light", metadata, level);
        host.publishTextSensor("room", "Room", state);
    }

    @Override public synchronized void stop() {
        if (timer != null) timer.shutdownNow();
        timer = null;
        if (host != null) {
            try {
                closeCamera();
            } catch (RuntimeException revoked) {
                host.log("Could not close the camera while stopping");
            }
        }
        // Do not leave a dark tablet behind when the plugin is switched off.
        if (host != null && applied == Mode.ASLEEP) {
            try {
                host.executeCommand("screenOn", Collections.<String, Object>emptyMap(), new PluginHost.CommandCallback() {
                    @Override public void onResult(boolean ok, Object data, String error) { }
                });
            } catch (RuntimeException revoked) {
                host.log("Could not wake the screen while stopping");
            }
        }
        host = null;
    }

    private static double number(Map<String, Object> settings, String key, double fallback) {
        Object value = settings.get(key);
        return value instanceof Number ? ((Number) value).doubleValue() : fallback;
    }

    private static String text(Map<String, Object> settings, String key) {
        Object value = settings.get(key);
        return value instanceof String ? (String) value : "";
    }
}
