# GrandLandShopDiscovery (`v1.1.0`)

Earned-only survival progression gating for endgame items in `EconomyShopGUI-Premium` (`/vendor`, alias `/shop`) — pure Java 17 / Paper API, zero NMS.

## Features
- **Earned-Only Progression Gate:** Players must earn gated endgame/progression items themselves in survival (mine, craft, smelt, boss/mob kill, or loot from a natural structure chest) at least once before buying more in `/vendor`.
- **Anti-Bypass Protection (`v1.1.0`):** Picking up friend-dropped items, pulling items from player-placed containers, or buying items on `/flea` / `/ah` / `/pshop` does **not** bypass the `/vendor` discovery lock.
- **Retroactive Vanilla Stat Credit:** Honors Minecraft's built-in per-player statistics (`MINE_BLOCK`, `CRAFT_ITEM`, `KILL_ENTITY`) so existing veterans keep credit for items they already earned.
- **Player Trading Always Open:** Never blocks selling to `/sell` (`/vendor`) or player-to-player trading on `/flea`, `/ah`, `/order`, or `/pshop`.

## Commands & Permissions
| Command | Permission | Description |
| :--- | :--- | :--- |
| `/discovery [list]` *(aliases `/codex`, `/shopdiscovery`, `/unlocked`)* | `grandlandshopdiscovery.use` (`true`) | View your unlocked vs. locked progression items |
| `/discovery unlock <player> <material\|all>` | `grandlandshopdiscovery.admin` (`op`) | Unlock one or all gated items for a player |
| `/discovery reload` | `grandlandshopdiscovery.admin` (`op`) | Reload `config.yml` live |

- `grandlandshopdiscovery.bypass` (`false`) — Bypass discovery locks when buying in `/vendor`.

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandShopDiscovery-1.1.0.jar`.
