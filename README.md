# Tarx

Voice assistant for Android (package `com.tarx.app`).

## Build the APK (no setup on your computer)

1. Create a new **empty GitHub repository**.
2. Upload everything from this folder to it (drag and drop on github.com works), on the `main` branch.
3. Open the **Actions** tab. "Build APK" starts by itself on every push to `main` (or press *Run workflow*).
4. When it is green (about 10 to 15 minutes the first time), take `Tarx.apk` from the **Releases** page (`latest`) or from the run's **Artifacts** (`Tarx-apk`).

The first build downloads the on-device speech library (about 50 MB) by itself.

## Good to know

- **New app name = new app.** The package changed from `com.vani.app` to `com.tarx.app`, so Android installs it next to the old one. Settings and chat history from the old app do not carry over.
- **Name and pronunciation.** It is written "Tarx" and said "tars". Speech recognition usually writes it as Tars, Tarz or Taars, and all of those wake it. Text-to-speech says "tars" too. The openWakeWord model must be trained for "tars" (see `app/src/main/assets/oww/README.txt`); a model for another name will not react to it. Other wake engines work without one.
- **Humour setting (like TARS in Interstellar).** Settings > Humour is a 0 to 100% slider with chips: Off (0), Mild (25, default), Funny (50), Very funny (75), Extreme (100). Say "humour 75 percent", "humour extreme", "more humour" (+10%), "less humour", "be serious", "no jokes" or ask "what's your humour setting?" in every mode (Gemini Live, local and instant). It changes only how Tarx talks: replies stay short, tasks never get slower, messages Tarx sends for you keep your own tone, and it drops the jokes for emergencies, health scares, payments and PINs.
- **Signing.** The APK is signed with the key in `app/dev-signing.b64`. To keep the key out of the repo, add these repository secrets (Settings > Secrets and variables > Actions): `TARX_KEYSTORE_B64` (the keystore as base64), `TARX_KS_PASS`, `TARX_KEY_ALIAS`, `TARX_KEY_PASS`. When they are set they win over the committed key. Changing the signing key means the new APK cannot be installed over one signed with the old key.
