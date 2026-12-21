# mc-server-mods

Mod jars for the Fabric 26.3 server live in this repo's **latest release**.

The server runs **ModSync** (`modsync/`). Each time the server starts or stops, ModSync reads the latest release here and makes `mods/` match it: new jars are added, and older jars of the same mod (same Fabric mod id) are removed. Mods not in the release (fabric-api, Geyser, etc.) are left alone.

## Updating a mod
1. Publish a new release with the new jar(s) attached (attach every managed jar, not just the changed one).
2. Restart the server. The stop step downloads the update and the start loads it.

## Config (`config/modsync.json` on the server)
- `repo`: `owner/name` of this repo
- `tag`: `latest` or a specific release tag (pin to roll back)
- `token`: only needed if the repo is private
- `enabled`: `false` turns ModSync off
