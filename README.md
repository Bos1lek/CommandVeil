# CommandVeil

Block any command, from any plugin or from vanilla Minecraft, for your players. It takes effect immediately, with no reloads or restarts.

**[⬇ Download the latest release](https://github.com/Bos1lek/CommandVeil/releases/latest)**

Blocked commands act as if they don't exist. Players get the normal red "Unknown or incomplete command" message, and the commands disappear from their tab-complete.

- Block one command, including all its aliases: `/block essentials fly`
- Block every command of a plugin: `/block skinsrestorer *`
- Block vanilla commands: `/block minecraft gamemode`
- Works with plugins that register commands through Paper's Brigadier API (e.g. FlectonePulse) and with plugins that register commands only under a bare name (e.g. SkinsRestorer's `/skin`)
- Staff with a bypass permission can still use blocked commands

## Requirements

- Paper **26.3** (or a fork of it). Folia is not supported.
- Java **25**

Tested on Paper 26.3 with EssentialsX, FlectonePulse, SkinsRestorer, LuckPerms, Vault, WorldGuard, FastAsyncWorldEdit, Multiverse, Geyser/Floodgate, ViaVersion/ViaBackwards and Skript.

## Installation

1. Download `CommandVeil-<version>.jar` from the [Releases page](https://github.com/Bos1lek/CommandVeil/releases/latest) (or build it yourself, see below).
2. Put it in your server's `plugins/` folder.
3. Restart the server. Don't use `/reload`.
4. Run `/block <plugin> <command>` in-game or from the console.

## Commands

| Command | What it does |
| --- | --- |
| `/block <plugin> <command>` | Blocks a command and all its aliases. |
| `/block <plugin> *` | Blocks every command of that plugin. |
| `/unblock <plugin> <command>` | Unblocks a command (and its aliases). |
| `/unblock <plugin> *` | Removes a whole-plugin block. Single-command blocks for that plugin stay. |
| `/blocklist` | Lists everything that is blocked. |
| `/blocklist <plugin>` | Lists a plugin's commands, with blocked ones in red and allowed ones in green. |

All three commands tab-complete. `/block` suggests plugin names and then that plugin's commands, and `/unblock` suggests only what is currently blocked.

Use the plugin's own name (as `/plugins` shows it, case doesn't matter) and `minecraft` for vanilla commands.

Some plugins register their commands through another plugin. For example, Multiverse-Inventories' `/mvinv` is registered by Multiverse-Core. Block those under the plugin that actually owns them (`/block multiverse-core mvinv`). If you use the wrong name, `/block` warns you and tells you which plugin owns the command.

## Permissions

| Permission | Default | Meaning |
| --- | --- | --- |
| `commandveil.admin` | op | Use `/block`, `/unblock` and `/blocklist`. |
| `commandveil.bypass` | false | Blocked commands still work for this player and stay in their tab-complete. |

Ops do **not** bypass blocks automatically. If your permissions plugin gives someone `*`, that includes the bypass. Grant `commandveil.bypass` (e.g. with LuckPerms) to the staff who should keep using blocked commands:

```
/lp group admin permission set commandveil.bypass true
```

The console is never blocked.

## Examples

```
/block essentials fly          # blocks /fly, /essentials:fly and Essentials' aliases for it
/block skinsrestorer *         # blocks every SkinsRestorer command, including /skin
/block minecraft gamemode      # blocks vanilla /gamemode and /minecraft:gamemode
/block flectonepulse emit      # blocks /emit and /flectonepulse:emit
/block worldguard region       # blocks /region, /regions and /rg
/block multiverse-core mvinv   # Multiverse-Inventories' /mvinv is owned by Multiverse-Core
/blocklist                     # see what's blocked
/blocklist essentials          # see which Essentials commands are blocked
/unblock essentials fly        # allow /fly again
```

## Configuration

`plugins/CommandVeil/config.yml`:

```yaml
blocked:
  - essentials:fly
  - skinsrestorer:*
  - minecraft:gamemode
bare-owners: []
```

- `blocked` is managed by `/block` and `/unblock`. If you edit it by hand, restart the server afterwards.
- `bare-owners` is filled in automatically. It records which plugin owns a command that is registered only under a bare name, so it can be blocked by plugin name. You don't need to edit it.

## How it works

- When a player runs a command, CommandVeil checks the label against an in-memory index of which plugin owns which command name. A namespaced command like `/essentials:fly` is matched directly. A bare label like `/fly` is looked up in the index. Unknown bare commands are treated as vanilla (`minecraft:`).
- The index is built from each plugin's `plugin.yml` and from the server's registered command names. It is rebuilt when plugins enable or disable, and on every admin command. It is never rebuilt while a player is running a command, so blocking adds no lag to normal play.
- After each change, every online player's command list is refreshed, so tab-complete updates immediately.

## Building

```bash
mvn package
```

The jar is written to `target/CommandVeil-<version>.jar`.

## License

MIT. See [LICENSE](LICENSE).
