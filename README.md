<div align="center">

# BoostX 

![GitHub License](https://img.shields.io/github/license/AumGupta/BoostX)
![GitHub Release](https://img.shields.io/github/v/release/AumGupta/BoostX)
![GitHub Downloads (all assets, all releases)](https://img.shields.io/github/downloads/AumGupta/BoostX/total)

   <img alt="BoostX Logo" src="docs/assets/logo.png">

BoostX is a minimal yet powerful sound enhancement tool that allows users to boost audio levels beyond system limits with sliders for fine adjustments, and real-time audio device insights.
</div>


## Features

- Loudness boost using audio processing.
- A boost slider, plus a volume slider that mirrors the system media volume — the app never
  changes the volume on its own.
- Boost slider has two modes, discrete (default) and continuous (gradual) control. 
- Real-time audio insights displaying output device details.
- Hardware-aware headroom: the boost ceiling is derived from the SoC tier, the output route
  (wired, USB, Bluetooth, LE Audio, speaker, earpiece) and the live thermal state. The boost
  is applied ahead of the limiter that ends the chain — a lookahead peak limiter in software,
  and on the platform path an RMS limiter with its threshold set a crest-factor margin below
  the ceiling.
- Voicing presets including Ultra, plus a manual balance control. Clarity and depth follow the
  boost level automatically instead of separate sliders.
- Per-device profiles for Bluetooth outputs, applied by the background service the moment the
  device connects.
- Stands down automatically when the system Spatial Audio is doing the widening.
- System-wide processing of every app's playback — YouTube, games, any player — without root.

### System-wide capture

Android hands an app a *copy* of another app's playback, never the stream itself, so a
processed version would normally play on top of the untouched original. BoostX closes that gap
the way [RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP) does: it reads each
playing app's audio session id from the audio service dump, attaches a `DynamicsProcessing`
effect to that session to silence it at source, and plays back the processed copy in its place.
The voicing — tone, multiband density, stereo depth, boost and limiter, computed by the same
code the platform path uses — moves into software for the duration and follows every change
live, including the output device and the thermal state. The platform effect chain stands down
so nothing is processed twice.

The processed copy plays on the low-latency output path with a buffer that starts small and
grows only when the device actually runs dry, and the delay shown in the app is measured from
capture and playback timestamps rather than added up from buffer sizes.

A session survives the ordinary events that used to end it: a stream the audio server rebuilds
is reopened, a dump that fails to read once is retried, and an app that cannot be processed is
let go on its own while the rest carry on. When a session does end without being asked to, the
app says why — on screen and in a notification.

The costs are real and the app states them in the UI rather than burying them:

- **A one-time shell grant per device**, over ADB or Shizuku. `android.permission.DUMP` is
  `signature|privileged|development`, and it is the `development` flag that makes `pm grant`
  able to hand it over without root. It survives reboots.
- **Added latency.** Audio lags video; least noticeable on music, most on film.
- **Apps that opt out of playback capture stay unprocessed.** They are deliberately *not*
  muted — muting an app whose audio cannot be captured would simply make it silent. The opt-out
  is read from each player's own attributes and from the audio policy log; when neither shows
  it, a watchdog notices a muted, audible app playing into a silent capture and lets that app
  go within two seconds. Players the platform itself has muted — a feed's silent autoplay, a
  media volume of zero — are not mistaken for it.
- **Games usually stay unprocessed too.** They play on the fast path, where the platform
  attaches no effects, so they cannot be muted; they are taken out of the capture instead of
  being heard twice. The app lists every unprocessed app by name.

## Screenshots

<div align="center">
   <img src="docs/assets/screenshots/1.png" width="25%" alt="BoostX UI 1">
   <img src="docs/assets/screenshots/3.png" width="25%" alt="BoostX UI 3">
   <img src="docs/assets/screenshots/4.png" width="25%" alt="BoostX UI 4">
</div>

## Download

BoostX will be available on F-Droid.

For now, the latest APK can be downloaded from [Releases](https://github.com/AumGupta/BoostX/releases).

## Development

### Tech Stack & Libraries Used

- Kotlin with Android Views (XML layouts).
- Android `DynamicsProcessing` (with `LoudnessEnhancer`, `Equalizer` and `BassBoost` as the
  fallback below API 28) for the platform path, and `AudioPlaybackCapture` with a software DSP
  chain for system-wide processing.
- Material 3 Components for consistent theming.

### How to Contribute

1. Fork the repository.
2. Clone your fork:
   ```sh
   git clone https://github.com/AumGupta/BoostX.git
   ```
3. Open the project in Android Studio, build, and test. 
4. Submit a Pull Request with your improvements.

## License
BoostX is licensed under the [GNU General Public License v3.0 (GPL-3.0)](https://github.com/AumGupta/BoostX?tab=GPL-3.0-1-ov-file).

## Support & Feedback
For suggestions, feature requests, or bug reports, open an issue on the [Issues](https://github.com/AumGupta/BoostX/issues) page.

If you find BoostX useful, consider starring the repository on GitHub.
