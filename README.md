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
- Adjustable volume and boost sliders.
- Boost slider has two modes, discrete (default) and continuous (gradual) control. 
- Real-time audio insights displaying output device details.
- Hardware-aware headroom: the boost ceiling is derived from the SoC tier, the output route
  (wired, USB, Bluetooth, LE Audio, speaker, earpiece) and the live thermal state, and every
  dB of it is held by a true-peak limiter.
- Voicing presets including Ultra, plus clarity, depth, balance and auto-loudness.
- Stands down automatically when the system Spatial Audio is doing the widening.
- Neural speech enhancement (GTCRN, 23.7 K parameters) for live microphone monitoring and for
  cleaning up audio and video files already on the device. The execution provider is chosen by
  benchmarking XNNPACK, NNAPI and CPU on the phone itself rather than by assumption.
- System-wide processing of every app's playback — YouTube, games, any player — without root.

### System-wide capture

Android hands an app a *copy* of another app's playback, never the stream itself, so a
processed version would normally play on top of the untouched original. BoostX closes that gap
the way [RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP) does: it reads each
playing app's audio session id from the audio service dump, attaches a `DynamicsProcessing`
effect to that session to silence it at source, and plays back the processed copy in its place.
The voicing, boost and limiter move into software for the duration, and the platform effect
chain stands down so nothing is processed twice.

The costs are real and the app states them in the UI rather than burying them:

- **A one-time shell grant per device**, over ADB or Shizuku. `android.permission.DUMP` is
  `signature|privileged|development`, and it is the `development` flag that makes `pm grant`
  able to hand it over without root. It survives reboots.
- **Added latency.** Audio lags video; least noticeable on music, most on film.
- **Apps that opt out of playback capture stay unprocessed** (Spotify, Chrome). They are
  deliberately *not* muted — muting an app whose audio cannot be captured would simply make it
  silent.

The neural stage does not run on this path. GTCRN is a 16 kHz monaural speech model; on music
or film it would collapse the stereo image and suppress anything it did not read as speech.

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

- Kotlin and Jetpack Compose.
- Android AudioManager and LoudnessEnhancer API for audio processing.
- Material 3 Components for consistent theming.
- ONNX Runtime for on-device inference, with [GTCRN](https://github.com/Xiaobin-Rong/gtcrn)
  (MIT) as the speech-enhancement model. Attribution ships in the APK at
  `assets/MODEL_LICENSE.txt`.

The runtime's native library is arm64-v8a only and accounts for essentially all of the ~36 MB
install size; the model itself is 535 KB.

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
