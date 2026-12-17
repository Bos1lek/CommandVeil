package dev.commandveil;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Blocks commands for players without reloads. Managed with /block, /unblock and /blocklist.
 *
 * Matching uses a cached command index (built from plugin.yml data and the command map's
 * key names) and NEVER walks Paper's live command map on a player's command path.
 * Iterating the live map's values forces per-command permission checks, and some plugins
 * do blocking disk I/O there, which would freeze the main thread on every command-list send.
 */
public final class CommandVeil extends JavaPlugin implements Listener {

    public static final String PERM_ADMIN = "commandveil.admin";
    public static final String PERM_BYPASS = "commandveil.bypass";

    /** Time budget for looking up owners of bare-name commands, per refresh. */
    private static final long LEARN_BUDGET_NANOS = 100_000_000L; // 100 ms
    /** Tab-complete refreshes the index at most this often. */
    private static final long TAB_REFRESH_INTERVAL_NANOS = 2_000_000_000L; // 2 s
    /** Delay after server load before the first bare-owner lookup (late command registration). */
    private static final long STARTUP_LEARN_DELAY_TICKS = 100L; // 5 s

    /** Entries like "essentials:fly" or "essentials:*", all lowercase. */
    private final Set<String> blocked = ConcurrentHashMap.newKeySet();

    /** Cached, cheap command index. Replaced (never cleared) when plugins load/unload. */
    private volatile Index index;

    /**
     * Owners learned for commands registered only under a bare name (no "plugin:" key),
     * like SkinsRestorer's /skin. label -> plugin namespace. Saved in config.
     */
    private final Map<String, String> bareOwners = new ConcurrentHashMap<>();

    /**
     * Bare labels whose lookup didn't find an owning plugin -> when to try again. Plugins
     * can register commands late (after our startup lookup), so a miss is retried later
     * instead of being remembered forever. Successful lookups go into bareOwners.
     */
    private final Map<String, Long> lookupRetryAt = new ConcurrentHashMap<>();
    private static final long LOOKUP_RETRY_NANOS = 60_000_000_000L; // 60 s

    private long lastTabRefresh;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        for (String entry : getConfig().getStringList("blocked")) {
            String e = entry.toLowerCase(Locale.ROOT).trim();
            if (e.indexOf(':') > 0) {
                blocked.add(e);
            } else {
                getLogger().warning("Ignoring blocked entry '" + entry + "': use plugin:command or plugin:*");
            }
        }
        for (String entry : getConfig().getStringList("bare-owners")) {
            int eq = entry.indexOf('=');
            if (eq > 0) {
                bareOwners.put(entry.substring(0, eq).toLowerCase(Locale.ROOT).trim(),
                        entry.substring(eq + 1).toLowerCase(Locale.ROOT).trim());
            }
        }
        getServer().getPluginManager().registerEvents(this, this);
        // Build the index once the server has finished enabling plugins.
        getServer().getScheduler().runTask(this, this::rebuildIndex);
    }

    // ---------------------------------------------------------------- blocking (player path)

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (blocked.isEmpty()) {
            return;
        }
        String msg = event.getMessage();
        int space = msg.indexOf(' ');
        String label = (space == -1 ? msg.substring(1) : msg.substring(1, space));
        if (!isBlocked(label)) {
            return;
        }
        Player player = event.getPlayer();
        if (player.hasPermission(PERM_BYPASS)) {
            return;
        }
        event.setCancelled(true);
        player.sendMessage(Component.translatable("command.unknown.command", NamedTextColor.RED));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCommandListSend(PlayerCommandSendEvent event) {
        if (blocked.isEmpty() || event.getPlayer().hasPermission(PERM_BYPASS)) {
            return;
        }
        event.getCommands().removeIf(this::isBlocked);
    }

    /**
     * True if a typed/listed label matches a blocked entry. Pure in-memory lookups.
     * A label may be bare ("fly") or namespaced ("essentials:fly", "flectonepulse:emit").
     */
    private boolean isBlocked(String label) {
        if (blocked.isEmpty() || label == null || label.isEmpty()) {
            return false;
        }
        String l = label.toLowerCase(Locale.ROOT);
        int colon = l.indexOf(':');
        if (colon > 0) {
            String ns = l.substring(0, colon);
            return blocked.contains(l) || blocked.contains(ns + ":*");
        }
        Set<String> namespaces = index().byName.get(l);
        if (namespaces != null) {
            for (String ns : namespaces) {
                if (blocked.contains(ns + ":" + l) || blocked.contains(ns + ":*")) {
                    return true;
                }
            }
        }
        // A plugin's main command usually carries the plugin's own name (/skinsrestorer).
        if (blocked.contains(l + ":*") || blocked.contains(l + ":" + l)) {
            return true;
        }
        // Unknown bare command: treat as vanilla.
        return blocked.contains("minecraft:" + l) || blocked.contains("minecraft:*");
    }

    // ---------------------------------------------------------------- index lifecycle

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        scheduleRebuild();
        // Some plugins (e.g. SkinsRestorer) register commands late; learn their owners
        // once, a few seconds after startup, off any player's command path.
        getServer().getScheduler().runTaskLater(this, this::refresh, STARTUP_LEARN_DELAY_TICKS);
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        scheduleRebuild();
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent event) {
        scheduleRebuild();
    }

    /** Rebuild a tick later, off the command path. The old index stays in use until then. */
    private void scheduleRebuild() {
        if (isEnabled()) {
            getServer().getScheduler().runTask(this, this::rebuildIndex);
        }
    }

    private void rebuildIndex() {
        index = buildIndex();
    }

    /** Fresh index plus bare-owner learning. Only for admin actions and scheduled tasks. */
    private void refresh() {
        rebuildIndex();
        learnBareOwners();
    }

    // ---------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        refresh(); // picks up plugins that registered commands late
        switch (name) {
            case "block", "unblock" -> {
                if (args.length != 2) {
                    error(sender, "Usage: /" + name + " <plugin> <command|*>");
                    return true;
                }
                boolean block = name.equals("block");
                Set<String> keys = expandKeys(args[0], args[1]);
                boolean changed = block ? blocked.addAll(keys) : blocked.removeAll(keys);
                String shown = String.join(", ", keys);
                if (changed) {
                    saveBlocked();
                    Bukkit.getOnlinePlayers().forEach(Player::updateCommands);
                    info(sender, (block ? "Blocked " : "Unblocked ") + shown);
                } else {
                    info(sender, shown + (block ? " was already blocked." : " was not blocked."));
                }
                if (block) {
                    for (String line : unknownNamespaceWarning(args[0], args[1])) {
                        warn(sender, line);
                    }
                }
            }
            case "blocklist" -> {
                if (args.length == 0) {
                    listBlocked(sender);
                } else {
                    listPlugin(sender, args[0].toLowerCase(Locale.ROOT));
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            return List.of();
        }
        String name = command.getName().toLowerCase(Locale.ROOT);
        maybeRefreshForTab();
        Index idx = index();
        List<String> options = new ArrayList<>();
        if (name.equals("unblock")) {
            if (args.length == 1) {
                Set<String> ns = new TreeSet<>();
                for (String b : blocked) {
                    ns.add(b.substring(0, b.indexOf(':')));
                }
                options.addAll(ns);
            } else if (args.length == 2) {
                String prefix = args[0].toLowerCase(Locale.ROOT) + ":";
                Set<String> cmds = new TreeSet<>();
                for (String b : blocked) {
                    if (b.startsWith(prefix)) {
                        cmds.add(b.substring(prefix.length()));
                    }
                }
                options.addAll(cmds);
            }
        } else if (name.equals("block")) {
            if (args.length == 1) {
                options.addAll(namespaces(idx));
            } else if (args.length == 2) {
                String ns = args[0].toLowerCase(Locale.ROOT);
                options.add("*");
                Set<String> cmds = idx.byNamespace.get(ns);
                if (cmds != null) {
                    for (String c : cmds) {
                        if (!blocked.contains(ns + ":" + c)) {
                            options.add(c);
                        }
                    }
                }
            }
        } else if (name.equals("blocklist") && args.length == 1) {
            options.addAll(namespaces(idx));
        }
        String typed = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(o -> !o.startsWith(typed));
        options.sort(null);
        return options;
    }

    /** Tab-complete fires on every keystroke, so refresh at most every couple of seconds. */
    private void maybeRefreshForTab() {
        if (!Bukkit.isPrimaryThread()) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastTabRefresh >= TAB_REFRESH_INTERVAL_NANOS) {
            lastTabRefresh = now;
            refresh();
        }
    }

    private static Set<String> namespaces(Index idx) {
        Set<String> out = new TreeSet<>(idx.byNamespace.keySet());
        out.add("minecraft");
        return out;
    }

    private void listBlocked(CommandSender sender) {
        if (blocked.isEmpty()) {
            info(sender, "Nothing is blocked.");
            return;
        }
        Map<String, Set<String>> grouped = new TreeMap<>();
        for (String b : blocked) {
            int colon = b.indexOf(':');
            grouped.computeIfAbsent(b.substring(0, colon), k -> new TreeSet<>()).add(b.substring(colon + 1));
        }
        info(sender, "Blocked commands (" + blocked.size() + "):");
        grouped.forEach((ns, cmds) ->
                sender.sendMessage(Component.text(" " + ns + ": ", NamedTextColor.GOLD)
                        .append(Component.text(String.join(", ", cmds), NamedTextColor.WHITE))));
    }

    private void listPlugin(CommandSender sender, String ns) {
        Set<String> cmds = index().byNamespace.get(ns);
        if (cmds == null || cmds.isEmpty()) {
            warn(sender, "No commands known under '" + ns + "'.");
            return;
        }
        boolean all = blocked.contains(ns + ":*");
        info(sender, "Commands of " + ns + (all ? " (all blocked via " + ns + ":*)" : "") + ":");
        Component line = Component.text(" ");
        boolean first = true;
        for (String c : new TreeSet<>(cmds)) {
            if (!first) {
                line = line.append(Component.text(", ", NamedTextColor.GRAY));
            }
            first = false;
            boolean isBlocked = all || blocked.contains(ns + ":" + c);
            line = line.append(Component.text(c, isBlocked ? NamedTextColor.RED : NamedTextColor.GREEN));
        }
        sender.sendMessage(line);
        sender.sendMessage(Component.text(" red = blocked, green = allowed", NamedTextColor.GRAY));
    }

    /**
     * Turns ("Essentials", "fly") into the set of keys to block: the command and all its
     * aliases, each as "plugin:name". "*" blocks all. Aliases come from plugin.yml and,
     * for plugins that register commands in code (e.g. WorldGuard's /region -> /rg), from
     * one direct lookup of that command. Admin-only, so the single lookup is fine.
     */
    private Set<String> expandKeys(String plugin, String command) {
        String ns = plugin.toLowerCase(Locale.ROOT).trim();
        String cmd = command.toLowerCase(Locale.ROOT).trim();
        if (cmd.startsWith("/")) {
            cmd = cmd.substring(1);
        }
        Set<String> keys = new LinkedHashSet<>();
        if (cmd.equals("*")) {
            keys.add(ns + ":*");
            return keys;
        }
        keys.add(ns + ":" + cmd);
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            if (!p.getName().toLowerCase(Locale.ROOT).equals(ns)) {
                continue;
            }
            Map<String, Map<String, Object>> cmds = p.getDescription().getCommands();
            if (cmds == null) {
                continue;
            }
            for (Map.Entry<String, Map<String, Object>> e : cmds.entrySet()) {
                Set<String> names = new LinkedHashSet<>();
                names.add(e.getKey().toLowerCase(Locale.ROOT));
                names.addAll(aliasesOf(e.getValue()));
                if (names.contains(cmd)) {
                    for (String n : names) {
                        keys.add(ns + ":" + n);
                    }
                }
            }
        }
        for (String n : runtimeNames(ns, cmd)) {
            keys.add(ns + ":" + n);
        }
        return keys;
    }

    /**
     * Name and aliases of the live command "ns:cmd" (or bare "cmd" if owned by ns).
     * Aliases not yet in the index are remembered as owned by ns, so bare /rg matches.
     */
    private Set<String> runtimeNames(String ns, String cmd) {
        Set<String> names = new LinkedHashSet<>();
        try {
            Command c = Bukkit.getCommandMap().getCommand(ns + ":" + cmd);
            if (c == null) {
                Command bare = Bukkit.getCommandMap().getCommand(cmd);
                if (bare instanceof PluginIdentifiableCommand pic
                        && pic.getPlugin().getName().toLowerCase(Locale.ROOT).equals(ns)) {
                    c = bare;
                }
            }
            if (c == null) {
                return names;
            }
            names.add(c.getName().toLowerCase(Locale.ROOT));
            for (String a : c.getAliases()) {
                names.add(a.toLowerCase(Locale.ROOT));
            }
        } catch (Throwable ignored) {
            return names;
        }
        names.removeIf(n -> n.isEmpty() || n.indexOf(':') >= 0);
        Index idx = index();
        boolean learned = false;
        for (String n : names) {
            Set<String> owners = idx.byName.get(n);
            if (owners == null || !owners.contains(ns)) {
                add(idx, ns, n);
                if (owners == null || owners.size() == 1) { // only ns now
                    bareOwners.putIfAbsent(n, ns);
                    learned = true;
                }
            }
        }
        if (learned) {
            saveBareOwners();
        }
        return names;
    }

    /**
     * When no commands are known under a plugin name, explains what CommandVeil can see,
     * so a typo or wrong plugin name shows up right away. Admin-only and rare, so one
     * direct lookup of the named command is fine here.
     */
    private List<String> unknownNamespaceWarning(String plugin, String command) {
        String ns = plugin.toLowerCase(Locale.ROOT).trim();
        String cmd = command.toLowerCase(Locale.ROOT).trim();
        Index idx = index();
        List<String> out = new ArrayList<>();
        if (idx.byNamespace.containsKey(ns) || ns.equals("minecraft")) {
            return out;
        }
        List<String> close = new ArrayList<>();
        for (String k : idx.byNamespace.keySet()) {
            if (k.contains(ns) || ns.contains(k)) {
                close.add(k);
            }
        }
        boolean installed = Bukkit.getPluginManager().getPlugin(plugin.trim()) != null;
        if (!installed) {
            for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
                installed |= p.getName().toLowerCase(Locale.ROOT).equals(ns);
            }
        }
        if (installed) {
            out.add("'" + ns + "' is installed, but no commands are registered under its name. Its commands"
                    + " may be registered by another plugin (e.g. Multiverse-Inventories' /mvinv belongs to"
                    + " multiverse-core). Block them under that plugin's name instead.");
        } else {
            out.add("No plugin or commands named '" + ns + "'. The block is saved, but may not match anything."
                    + (close.isEmpty() ? "" : " Did you mean: " + String.join(", ", close) + "?"));
        }
        if (!cmd.equals("*")) {
            Set<String> nsForCmd = idx.byName.get(cmd);
            if (nsForCmd != null && !nsForCmd.isEmpty()) {
                out.add("/" + cmd + " belongs to: " + String.join(", ", nsForCmd));
            } else {
                try {
                    Command c = Bukkit.getCommandMap().getCommand(cmd);
                    if (c instanceof PluginIdentifiableCommand pic) {
                        out.add("/" + cmd + " belongs to: " + pic.getPlugin().getName().toLowerCase(Locale.ROOT));
                    } else if (c == null) {
                        out.add("/" + cmd + " does not exist as a command right now.");
                    }
                } catch (Throwable ignored) {
                    // nothing more to report
                }
            }
        }
        return out;
    }

    private void saveBlocked() {
        getConfig().set("blocked", new ArrayList<>(new TreeSet<>(blocked)));
        saveConfig();
    }

    private static void info(CommandSender s, String text) {
        s.sendMessage(Component.text(text, NamedTextColor.GREEN));
    }

    private static void warn(CommandSender s, String text) {
        s.sendMessage(Component.text(text, NamedTextColor.YELLOW));
    }

    private static void error(CommandSender s, String text) {
        s.sendMessage(Component.text(text, NamedTextColor.RED));
    }

    // ---------------------------------------------------------------- index

    private Index index() {
        Index snapshot = index;
        if (snapshot == null) {
            // Only before the first scheduled build. Reads key names only (see buildIndex).
            snapshot = buildIndex();
            index = snapshot;
        }
        return snapshot;
    }

    /** byName: bare command/alias -> namespaces. byNamespace: namespace -> command names (for suggestions). */
    private static final class Index {
        final Map<String, Set<String>> byName = new ConcurrentHashMap<>();
        final Map<String, Set<String>> byNamespace = new ConcurrentHashMap<>();
        final Set<String> bareKeys = new HashSet<>();
    }

    private Index buildIndex() {
        Index idx = new Index();
        // From plugin.yml: reliable, includes aliases, no side effects.
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            String ns = p.getName().toLowerCase(Locale.ROOT);
            Map<String, Map<String, Object>> cmds = p.getDescription().getCommands();
            if (cmds == null) {
                continue;
            }
            for (Map.Entry<String, Map<String, Object>> e : cmds.entrySet()) {
                add(idx, ns, e.getKey().toLowerCase(Locale.ROOT));
                for (String alias : aliasesOf(e.getValue())) {
                    add(idx, ns, alias);
                }
            }
        }
        // Also read the command map's KEY NAMES only. Keys are plain strings; reading them
        // does NOT materialize Command values and so does NOT trigger the per-command
        // permission checks (and possible main-thread disk I/O) that iterating values does.
        // This is what maps bare "/emit" to the "flectonepulse" namespace for commands
        // registered through Paper's brigadier API and not declared in any plugin.yml.
        try {
            for (String key : Bukkit.getCommandMap().getKnownCommands().keySet()) {
                String k = key.toLowerCase(Locale.ROOT);
                int colon = k.indexOf(':');
                if (colon > 0) {
                    add(idx, k.substring(0, colon), k.substring(colon + 1));
                } else {
                    idx.bareKeys.add(k);
                }
            }
        } catch (Throwable t) {
            getLogger().warning("Could not read command names: " + t);
        }
        bareOwners.forEach((label, ns) -> add(idx, ns, label));
        return idx;
    }

    /**
     * Finds the owning plugin of commands that only exist under a bare name.
     * Runs only on admin actions (/block, /unblock, /blocklist, tab-complete) and once
     * after startup, looks each label up at most once per session, and stops after a
     * small time budget, so it can never stall the server.
     */
    private void learnBareOwners() {
        Index idx = index();
        long deadline = System.nanoTime() + LEARN_BUDGET_NANOS;
        boolean learned = false;
        for (String label : idx.bareKeys) {
            if (System.nanoTime() > deadline) {
                break;
            }
            if (idx.byName.containsKey(label)) {
                continue;
            }
            long now = System.nanoTime();
            Long retryAt = lookupRetryAt.get(label);
            if (retryAt != null && now - retryAt < 0) {
                continue;
            }
            String ns = null;
            try {
                Command c = Bukkit.getCommandMap().getCommand(label);
                if (c instanceof PluginIdentifiableCommand pic) {
                    ns = pic.getPlugin().getName().toLowerCase(Locale.ROOT);
                }
            } catch (Throwable ignored) {
                // treat as not found; retried later
            }
            if (ns != null) {
                lookupRetryAt.remove(label);
                bareOwners.put(label, ns);
                add(idx, ns, label);
                learned = true;
            } else {
                lookupRetryAt.put(label, now + LOOKUP_RETRY_NANOS);
            }
        }
        if (learned) {
            saveBareOwners();
        }
    }

    private void saveBareOwners() {
        List<String> out = new ArrayList<>();
        new TreeMap<>(bareOwners).forEach((label, ns) -> out.add(label + "=" + ns));
        getConfig().set("bare-owners", out);
        saveConfig();
    }

    private static void add(Index idx, String ns, String name) {
        if (ns.isEmpty() || name.isEmpty()) {
            return;
        }
        idx.byName.computeIfAbsent(name, k -> ConcurrentHashMap.newKeySet()).add(ns);
        idx.byNamespace.computeIfAbsent(ns, k -> ConcurrentHashMap.newKeySet()).add(name);
    }

    @SuppressWarnings("unchecked")
    private static Collection<String> aliasesOf(Map<String, Object> info) {
        if (info == null) {
            return List.of();
        }
        Object raw = info.get("aliases");
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                out.add(String.valueOf(o).toLowerCase(Locale.ROOT));
            }
        } else if (raw instanceof String s && !s.isEmpty()) {
            out.add(s.toLowerCase(Locale.ROOT));
        }
        return out;
    }
}
