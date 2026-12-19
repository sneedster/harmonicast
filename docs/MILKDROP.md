# MilkDrop on Shield and the room display

Harmonicast v1.1.33 includes 87 classic MilkDrop 1 presets. The renderer shuffles the set, plays each preset once per cycle and changes scenes about every 32 seconds of active animation. Changes blend over 2.5 seconds. Some patterns flash or move quickly. The visualizer starts off.

![Paired room display with a MilkDrop preset and controls, using a fixture track](validation/smart-playback-2026-12-18/milkdrop-display.png)

## Shield and Android TV

1. Install Harmonicast v1.1.33 or later on the TV. Open **Settings → Appearance → TV visualizer → MilkDrop**.
2. Start a song and open **Now Playing**. The controls stay over the animation.
3. Choose **Full screen MilkDrop**. Press **Select** to change the preset or **Back** to return to the player. Track changes leave the visualizer running.
4. To turn it off, select **Off** in Appearance. The original Plasma, Starfield and Wireframe choices are still there.

Android's disabled animation scale suppresses MilkDrop. A compatible Android System WebView with hardware-accelerated WebGL 2 is required. If the renderer fails to start, the app falls back to Starfield. Pausing playback or leaving the foreground stops the animation. Full screen here fills the player area.

## PC or other browser

1. Use Harmonicast v1.1.33 or later on the device hosting the room. In **Rooms → Open room display**, use the displayed address and private display code on the same network.
2. On the **Now playing** page choose **MilkDrop** next to Next. Use the existing **Full screen** button first to hide the browser chrome.
3. Use **Next preset** or the right arrow to change visuals without skipping a song. Move the pointer or press a key to reveal the controls. **Close** or **Escape** returns to the room.
4. A browser set to reduced motion shows a still frame. It can still select another preset. WebGL 2 is required. If it is unavailable, close the visualizer to keep using the rest of the display.

The display page runs on the existing room host. The guest invitation opens a different page. Neither a desktop installation nor a microphone is required. A PC playing music in another app cannot drive this screen directly. For live response, play music on the Harmonicast host. A separate receiver can render its own local audio, while the host may have no audio levels to share after a transfer.

## How the music reaches the renderer

- On TV, the existing audio processor copies a small window of decoded samples into local memory. The renderer reads 1,024 downmixed samples at a time, with one pending update at most. Its local WebView disables file, content and network access and has no JavaScript bridge to the app.
- Only a paired display can read the eight normalized frequency levels at `GET /v1/display/levels`. The browser reconstructs a visualization signal from those levels. No recorded samples, track URLs or microphone input are sent to it. This gives the PC a coarser signal than local TV playback.
- Polling pauses when the display is hidden or playback is paused, and stops when the dialog closes. The host stops computing display levels within two seconds of the last poll unless a local scene needs them. The renderer caps its internal resolution at 960 × 640 and targets about 30 frames per second.
- The preset code ships in the APK. The browser fetches it from the room host only when opening MilkDrop. It makes no CDN, tracking or preset-download requests.

## Sources and checks

The app uses [Butterchurn 2.6.7](https://github.com/jberg/butterchurn) and the MilkDrop 1 collection from [butterchurn-presets 2.4.7](https://github.com/jberg/butterchurn-presets). Both packages include MIT notices, retained for the [renderer](../android/app/src/main/assets/milkdrop/LICENSE-engine.txt) and [preset pack](../android/app/src/main/assets/milkdrop/LICENSE-presets.txt). Preset names retain the creators' credits.

For a reproducible refresh, extract the published npm archives at those exact versions. Copy `butterchurn/lib/butterchurn.min.js` to `android/app/src/main/assets/milkdrop/engine.js` and retain both licenses. Use the following command from the repository root to rebuild the preset file from the extracted pack.

```bash
node scripts/pack-milkdrop.cjs /path/to/butterchurn-presets/lib/butterchurnPresetsMD1.min.js
```

The conversion checks the input digest and writes ordinary JavaScript functions so the room's content security policy can keep dynamic code evaluation disabled. The APK build uses the checked-in files directly.

Run `node scripts/milkdrop-browser-test.cjs` with Playwright and Chromium available, setting `CHROMIUM_PATH` if needed. It runs a local room fixture with the normal browser security policy. See [Android validation](ANDROID_VALIDATION.md) for test results. A physical Shield still needs checks for WebView support, remote navigation, brightness, frame pacing, screen-off behavior and a long listening session.
