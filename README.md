# Lights Out

A [Kiosk Satellite](https://kiosksatellite.com) plugin that turns the screen off when the room is dark and back on when there is light.

## Installation

### Community Plugins (Recommended)

Once Lights Out is listed in [Community Plugins](https://kiosksatellite.com/plugins/), use the button below to open it in your Kiosk Satellite and install it.

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=svdhoff/kiosk-satellite-lights-out)

Or search for `Lights Out` in **Settings > Plugin Manager > Browse plugins** in Kiosk Satellite.

### Manual

1. Open **Settings > Plugin Manager** in Kiosk Satellite and turn on **Enable Plugins**.
2. Choose **Add plugin**, paste `https://github.com/svdhoff/kiosk-satellite-lights-out` and choose **Preview**.
3. Review the plugin and choose **Trust and install**.

## Requirements

- Kiosk Satellite 2026.12.10 or newer
- The **Device admin** permission (**Settings > Device > Permissions Manager**), without it the screen cannot be turned off
- **Keep the CPU awake while the screen is off** turned on (the default)

A screen that is powered off does not react to touch. Use the power button to wake it.

## Do you need this plugin?

The built-in Clock screensaver has **Night mode** with **Turn screen off at night after**. If that does what you want, use it. Lights Out also works without the Clock screensaver, has separate off and on thresholds, can take a lamp and the sun from Home Assistant into account and can measure with the camera or an external sensor.

## How it behaves

- **Off:** the light stays at or below the off value for the off delay, and the lamp and sun (if chosen) are not active.
- **On:** the light is at or above the on value, or the lamp is on, or the sun is up.
- In between nothing changes.
- If something else wakes the screen in the dark, it turns off again after the set time. Touches do not extend that time.
- The screen is not turned off while an alarm rings or a sunrise alarm runs.
- Disabling the plugin turns a dark screen back on.

## Light sources

| Source | Notes |
| --- | --- |
| Light sensor | The device's own sensor. Some devices stop reporting while the screen is off, then the screen cannot wake on light. Test this first. |
| Camera | Turn the camera on in **Settings > Camera**. Turn on background listening, because many Android versions stop the camera while the screen is off. If it stops in the dark and no sun is chosen, the screen turns back on. Uses more power. |
| External sensor | A Home Assistant sensor that reports lux. If it is unavailable for five minutes while the screen is off and no sun is chosen, the screen turns back on. |

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| Measure with | Light sensor | Light sensor, Camera or External sensor |
| External light sensor | none | The sensor to use with External sensor |
| Screen off / on at (lux) | 3 / 10 lx | Thresholds for the light sensor and the external sensor |
| Screen off / on at (camera) | 10 / 18 % | Thresholds for the average picture brightness |
| Wait before turning off / on | 60 / 2 s | How long the light must stay past a threshold |
| Turn off again after a wake | 120 s | 0 keeps the screen on |
| Lamp | none | Keeps the screen on while it is on |
| Sun | none | `sun.sun` keeps the screen on while the sun is up |

## Privacy

The plugin sends nothing to any server of its own. It reads the chosen Home Assistant entities through Kiosk Satellite. With the camera source it only computes the average brightness of each frame; no picture is stored or sent. The measured light and the room state show under **Readings**, and reach Home Assistant if you expose plugin entities there.

## Development

```sh
python3 tools/test.py
python3 tools/build.py
```

Both need JDK 17 or newer and an Android SDK (`ANDROID_HOME`). Publishing a GitHub release builds and attaches the package.

## License

Apache-2.0. The SDK and build tools come from [kiosk-satellite-plugins](https://github.com/jxlarrea/kiosk-satellite-plugins).
