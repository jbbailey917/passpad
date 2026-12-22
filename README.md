# Passpad

One live text box and one file list, shared by all your devices. Type on your
phone and it appears on your PC as you type. One Python file, no dependencies.

There is no password. Set up as below, it listens only on the machine's Tailscale
address, so anyone on your tailnet can use it and nobody else can. Don't set
`PASSPAD_HOST=0.0.0.0` on a network you don't trust.

## Run with Docker (Linux)

```bash
git clone https://github.com/jbbailey917/passpad && cd passpad
printf 'PASSPAD_HOST=%s\nPUID=%s\nPGID=%s\n' "$(tailscale ip -4)" "$(id -u)" "$(id -g)" > .env
docker compose up -d --build
docker compose logs     # prints the address to open
```

Open `http://<machine-name>:8765` on each device. On an iPhone or iPad, use Safari's
share button and **Add to Home Screen**. On Android, use the app below.

The text is in `data/text.txt` and the files are in `data/files/`. Anything you
put in that folder shows up in the list. Other settings are in `.env.example`.

Update: `git pull && docker compose up -d --build`

## Android app

A native app in `android/`, for Android 10 and later. It does what the website
does, plus: share text or files to Passpad from any app, keep transfers running
in the background, and save downloads to `Downloads/Passpad`. What you type
offline is kept and merged when you reconnect.

```bash
cd android
./gradlew testDebugUnitTest   # runs the app's code against passpad.py
./gradlew assembleRelease     # app/build/outputs/apk/release/
```

You need JDK 17 or later and the Android SDK. To sign releases, create
`android/keystore.properties` with `storeFile`, `storePassword`, `keyAlias` and
`keyPassword`. It and the key are ignored by git. Raise `versionCode` for every
release, and always sign with the same key or phones will refuse the update.

## Run without Docker

```bash
python3 passpad.py              # run it once
python3 passpad.py --install    # run now and at every boot (systemd user service)
```

This needs Python 3.9 or later and keeps its data in `~/Passpad`.
