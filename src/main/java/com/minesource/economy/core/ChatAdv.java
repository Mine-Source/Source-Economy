package com.minesource.economy.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Display;
import org.bukkit.entity.TextDisplay;

/**
 * Adventure back end (Paper). Only loaded when {@link Chat#available()} is true, so Spigot servers never touch it.
 * Supports: legacy &codes, &#RRGGBB, MiniMessage tags, raw JSON components and [[label|/command|hover]] buttons.
 * Arguments are inserted as ready-made components, so a player-controlled value can never create a click or hover event.
 */
final class ChatAdv {
    private ChatAdv() {}

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEG = LegacyComponentSerializer.builder().character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build();
    private static final Pattern BTN = Pattern.compile("\\[\\[([^|\\]]+)\\|(/[^|\\]]+)(?:\\|([^\\]]*))?\\]\\]");
    private static final Pattern ARG = Pattern.compile("\\{(\\d+)\\}");
    private static final String[] NAMED = {"black", "dark_blue", "dark_green", "dark_aqua", "dark_red", "dark_purple", "gold", "gray",
            "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow", "white"};
    private static final String NO_DECO = "<!bold><!italic><!underlined><!strikethrough><!obfuscated>";

    static boolean isJson(String t) {
        String s = t.stripLeading();
        return s.startsWith("{\"") || s.startsWith("[{") || s.startsWith("[\"");
    }

    private static TagResolver args(Object[] args) {
        TagResolver.Builder b = TagResolver.builder();
        for (int i = 0; i < args.length; i++) b.resolver(Placeholder.component("arg" + i, LEG.deserialize(String.valueOf(args[i]))));
        return b.build();
    }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("'", "\\'"); }

    private static String sanitizeCmd(String s, Object[] args) {
        Matcher m = ARG.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int i = Integer.parseInt(m.group(1));
            String v = i < args.length ? String.valueOf(args[i]).replaceAll("[^A-Za-z0-9_.\\-]", "") : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** [[label|/cmd|hover]] -> MiniMessage. Unknown commands keep the label but lose the click. */
    private static String buttons(String t, Object[] args) {
        Matcher m = BTN.matcher(t);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String cmd = sanitizeCmd(m.group(2), args).trim();
            String root = cmd.length() > 1 ? cmd.substring(1).split(" ")[0].toLowerCase() : "";
            String label = "&8[" + m.group(1) + "&8]";
            String rep;
            if (Clickable.allowed(root)) {
                String hover = m.group(3) == null ? "" : "<hover:show_text:'" + esc(legacyToMini(m.group(3))) + "'>";
                rep = "<click:run_command:'" + esc(cmd) + "'>" + hover + legacyToMini(label) + (hover.isEmpty() ? "" : "</hover>") + "</click>";
            } else {
                rep = legacyToMini(label);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** &-codes (through the plugin palette) -> MiniMessage tags. Decorations are cleared on every colour like in legacy chat. */
    static String legacyToMini(String s) {
        String p = com.minesource.economy.gui.Theme.paint(s);
        StringBuilder out = new StringBuilder(p.length() + 32);
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c != '§' || i + 1 >= p.length()) { out.append(c); continue; }
            char n = Character.toLowerCase(p.charAt(i + 1));
            if (n == 'x' && isHexRun(p, i + 2)) {
                StringBuilder hex = new StringBuilder("#");
                for (int k = 0; k < 6; k++) hex.append(p.charAt(i + 3 + k * 2));
                out.append(NO_DECO).append('<').append(hex).append('>');
                i += 13;
                continue;
            }
            int idx = Character.digit(n, 16);
            if (idx >= 0) { out.append(NO_DECO).append('<').append(NAMED[idx]).append('>'); i++; continue; }
            switch (n) {
                case 'l' -> out.append("<bold>");
                case 'o' -> out.append("<italic>");
                case 'n' -> out.append("<underlined>");
                case 'm' -> out.append("<strikethrough>");
                case 'k' -> out.append("<obfuscated>");
                case 'r' -> out.append(NO_DECO).append("<white>");
                default -> { out.append(c); continue; }
            }
            i++;
        }
        return out.toString();
    }

    private static boolean isHexRun(String p, int from) {
        // after "§x" come six pairs "§h"
        if (from + 12 > p.length()) return false;
        for (int k = 0; k < 6; k++) {
            if (p.charAt(from + k * 2) != '§' || Character.digit(p.charAt(from + k * 2 + 1), 16) < 0) return false;
        }
        return true;
    }

    private static String json(String t, Object[] args) {
        Matcher m = ARG.matcher(t);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int i = Integer.parseInt(m.group(1));
            String v = i < args.length ? org.bukkit.ChatColor.stripColor(String.valueOf(args[i])) : "";
            if (v == null) v = "";
            v = v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static Component parse(String tpl, Object[] args) {
        try {
            if (isJson(tpl)) return GsonComponentSerializer.gson().deserialize(json(tpl, args));
            String mini = buttons(tpl, args);
            mini = ARG.matcher(mini).replaceAll("<arg$1>");
            return MM.deserialize(legacyToMiniOutsideTags(mini), args(args));
        } catch (Throwable t) {
            return Component.text(org.bukkit.ChatColor.stripColor(Msg.color(tpl)));
        }
    }

    /** Converts &-codes only in text segments, never inside <...> tags (so click/hover arguments stay intact). */
    private static String legacyToMiniOutsideTags(String s) {
        if (s.indexOf('&') < 0 && s.indexOf('§') < 0) return s;
        StringBuilder out = new StringBuilder(s.length() + 32);
        StringBuilder text = new StringBuilder();
        int depth = 0;
        boolean quote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (depth == 0) {
                if (c == '<') { out.append(legacyToMini(text.toString())); text.setLength(0); depth = 1; out.append(c); quote = false; }
                else text.append(c);
            } else {
                out.append(c);
                if (c == '\\' && i + 1 < s.length()) { out.append(s.charAt(++i)); continue; }
                if (c == '\'') quote = !quote;
                else if (c == '<' && !quote) depth++;
                else if (c == '>' && !quote) depth--;
            }
        }
        out.append(legacyToMini(text.toString()));
        return out.toString();
    }

    static void send(CommandSender to, String prefix, String tpl, Object[] args) {
        boolean noPrefix = tpl.startsWith("<noprefix>");
        if (noPrefix) tpl = tpl.substring("<noprefix>".length());
        Component body = parse(tpl, args);
        Component full = noPrefix || prefix == null || prefix.isEmpty() ? body : parse(prefix, new Object[0]).append(body);
        try { to.getClass().getMethod("sendMessage", Component.class).invoke(to, full); }
        catch (ReflectiveOperationException error) { throw new IllegalStateException("Adventure messaging is unavailable", error); }
    }

    /** Same template pipeline but returning a legacy string (for item names and lore). Clicks and hovers are dropped. */
    static String legacy(String tpl, Object[] args) {
        return LEG.serialize(parse(tpl, args));
    }

    static void setText(TextDisplay td, String legacyOrMini) {
        try { td.getClass().getMethod("text", Component.class).invoke(td, parse(legacyOrMini, new Object[0])); }
        catch (ReflectiveOperationException error) { throw new IllegalStateException("Adventure TextDisplay is unavailable", error); }
        td.setBillboard(Display.Billboard.CENTER);
    }

}
