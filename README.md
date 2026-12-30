# Auto Auto

Control two offline baccarat lobbies from a local dashboard. **Atlas Demo** exposes resource IDs. **Reef Demo** exposes individual B/P/T results and text-only buttons in a different order. Both use simulated credits. The controller checks the foreground package and its signing certificate before acting.

[Dashboard preview](docs/dashboard.png) · [Android setup](docs/controller.png) · [Atlas](docs/atlas.png) · [Reef](docs/reef.png) · [API and verification](docs/engineering.md)

## Run the demo

Use Node.js 22.13 or later, Android SDK Platform-Tools and one authorized Android 8.0+ device or emulator. Keep the USB connection active. The ZIP includes the three matching debug APKs.

~~~sh
npm ci
npm run android:install
npm run keys
npm start
~~~

1. Open [127.0.0.1:3000](http://127.0.0.1:3000/) and enter the **admin key**. The controller starts stopped.
2. On the phone, open **Auto Auto → Accessibility settings → Auto Auto demo** and enable the service. Return to Auto Auto, leave the URL at `http://127.0.0.1:3000`, enter a device name and the **device key**, then tap **Save & connect**.
3. Scroll to **Demo lobbies**. Open Atlas or Reef and keep the device unlocked. Check that the dashboard reports the phone online and synced.
4. In the dashboard, select **Global start**. A confirmed bet appears on the table and in **Recent activity**. Change a sequence, pick or stake and select **Save & broadcast** to update connected devices immediately.
5. Select **Global stop** to stop the fleet. **Disconnect** on the phone removes its saved key. Signing out of the dashboard leaves the current fleet command in effect.

The two keys are different. Keep the admin key on the controller. Run `npm run keys` again to view the same local keys. If PowerShell blocks `npm.ps1`, use `npm.cmd` in the commands above.

## Default rules

| Latest results | Simulated bet | Atlas in round 1 | Reef in round 1 |
| --- | --- | --- | --- |
| BBBP | Player | Table 05 | Table 04 |
| PPPB | Banker | Table 07 | Table 06 |
| BPTP | Tie | Table 09 | Table 08 |

The default stake is **10 credits**. B means Banker, P means Player and T means Tie. Results are ordered oldest to newest. The longest matching suffix wins. A table accepts one bet per round. Use **Next round** to advance manually, or let the active lobby advance after 45 seconds.

## Rebuild and install

Use JDK 17, Android SDK Platform 34 and Build-Tools 34.0.0. Set `JAVA_HOME` and `ANDROID_HOME` if the tools are outside the usual locations. From the project root, run the following commands.

~~~sh
npm run android:build
npm run android:install
~~~

The build runs the Gradle wrapper, Kotlin unit tests and lint, then writes all three APKs and `SHA256SUMS` to `apks/`. It keeps intermediate files in the system temporary directory to avoid cloud sync locks. Set `AUTO_BUILD_DIR` to override that location. All three APKs must be signed with the same certificate. Install a complete matching set if you rebuild with a different signing key.

For multiple phones, set `ANDROID_SERIAL` to one device serial from `adb devices` before each install. The installer sets up `adb reverse tcp:3000 tcp:3000`. If USB reconnects, restore the mapping or rerun the installer. With the default port, an Android Studio emulator can also use `http://10.0.2.2:3000`.

## Background operation

Android manages the [accessibility service](https://developer.android.com/guide/topics/ui/accessibility/service) while the controller activity is in the background. The demo lobby keeps the display on while visible. Switching apps pauses interaction. The **Battery settings** button opens Android’s [battery optimization settings](https://developer.android.com/training/monitoring-device-state/doze-standby). Select an exemption manually if the test device needs one. Device power policies can still interrupt network access.

The demo requires no overlay. The server listens on loopback and retains settings in a single local SQLite database. The included builds are for controlled testing. They have no casino account integration, payment flow or real-money wagering.
