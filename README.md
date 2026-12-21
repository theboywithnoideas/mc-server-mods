# mc-server-mods

The jars in `mods/` are what the Fabric 26.3 server runs (for the mods we manage).

The server runs **ModSync** (its source is in `modsync/`). When the server starts and when it stops, ModSync reads `mods/manifest.json` from this repo and downloads anything that differs. Downloads are installed when the server stops (jars can't be swapped while they are loaded), so one restart applies an update. New jars are added, and older jars of the same mod (same Fabric mod id) are removed. Mods that aren't listed here (fabric-api, Geyser, etc.) are left alone.

## Updating a mod
1. Replace the jar in `mods/`, then run `python3 tools/manifest.py mods <version label>` and commit.
2. Wait about 5 minutes (GitHub caches raw files), then restart the server. The stop downloads the update and the start loads it.

## Config (`config/modsync.json` on the server)
- `repo`: `owner/name` of this repo
- `branch`: branch, tag or commit to follow (pin a tag or commit to roll back)
- `path`: folder in the repo holding the jars and manifest
- `token`: only needed if the repo is private
- `enabled`: `false` turns ModSync off
