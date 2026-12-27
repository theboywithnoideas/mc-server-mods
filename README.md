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

## AI Chat (`claudechat/`)
Chat messages that start with "claude" or "gemini" are answered in chat by Google Gemini, on the free tier of the Gemini API. Settings are in `config/claudechat.json` on the server, which is created on the first start:
- `apiKey`: a [Google AI Studio](https://aistudio.google.com/apikey) key from a project **without billing**, so it can't cost anything. Without a key the mod does nothing. **Never commit it here, this repo is public.**
- `model`, `fallbackModel` (used when the first is out of free requests), `cooldownSeconds` (per player), `dailyQuestions`, `maxReplyChars`, `maxTokens`, `memoryMessages`, `memoryMinutes`, `extraInstructions`

After editing it, run `/claudechat reload` (ops and console). `/claudechat status` shows today's question count. Daily limits reset at midnight Pacific time.

On the free tier Google may use the questions and answers to improve its products, and people may read them. Only messages that start with "claude" or "gemini" are sent, with labels like "Player 1" instead of names, and players are told on their first question. Google's [terms](https://ai.google.dev/gemini-api/terms) don't allow use by under-18s, or the free tier for users in the EEA, UK or Switzerland.

## Supply Drop (`supplydrop/`)
While at least 2 people play in the survival world, a barrel of random loot falls every 15 minutes at a spot about equally far from everyone, within 1,000 blocks. It lands a minute after the announcement and disappears 10 minutes later with whatever is left in it. The timer pauses while fewer than 2 people are on.

- `/supplydrop` shows where the drop is or when the next one comes (everyone). `/supplydrop now`, `cancel` and `reload` are for ops.
- Settings and the loot table are in `config/supplydrop.json` on the server, created on the first start. `worlds` lists the worlds that get drops.
- About a third of the drops are the normal mix. The rest are themed, with their own announcement and that structure's real chest loot plus a few diamonds and golden apples: End ship, ancient city, trial chamber, mansion, desert temple, buried treasure, stronghold, jungle temple and pillager outpost. `/supplydrop now <theme>` picks one.
- About 1 in 20 is **ultra rare** (bastion treasure, Nether fortress or heavy core, always with netherite and an enchanted golden apple). It lands locked. The first player to reach it starts a 10 minute countdown that runs while anyone in survival mode is within 24 blocks, then it opens for whoever is there. It disappears if nobody is near for 10 minutes. `/supplydrop ultra` starts one, `/supplydrop unlock` skips the countdown (ops).
- `themes` in the config sets how often each comes up (`weight`) and what's in it. `neverDrop` keeps elytra, maces and heavy cores out of every drop, except the heavy core in its own ultra-rare drop.
- If everyone is too far apart to share a drop, it lands halfway between the two closest players.

The idea and the falling barrel come from lordzik's Supply Drop for 1.21.11 (CC0). The code is new.
