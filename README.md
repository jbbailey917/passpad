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

Open `http://<machine-name>:8765` on each device. On Android, use Chrome's menu
and **Add to Home screen**.

The text is in `data/text.txt` and the files are in `data/files/`. Anything you
put in that folder shows up in the list. Other settings are in `.env.example`.

Update: `git pull && docker compose up -d --build`

## Run without Docker

```bash
python3 passpad.py              # run it once
python3 passpad.py --install    # run now and at every boot (systemd user service)
```

This needs Python 3.9 or later and keeps its data in `~/Passpad`.
