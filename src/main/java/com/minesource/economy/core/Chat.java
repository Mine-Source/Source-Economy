package com.minesource.economy.core;

import java.util.regex.Pattern;
import org.bukkit.command.CommandSender;

/** Entry point for rich chat. Falls back to the legacy path on servers without Adventure (plain Spigot). */
public final class Chat {
    private Chat() {}

    private static final boolean ADV = detect();

    /** Tags that mark a template as MiniMessage (an unknown <word> stays literal text, so "<jugador>" is safe). */
    private static final Pattern MINI = Pattern.compile("<(?:/|!)?(?:#[0-9a-fA-F]{6}|(?:black|dark_blue|dark_green|dark_aqua|dark_red|dark_purple|gold|gray|grey|dark_gray|dark_grey|blue|green|aqua|red|light_purple|yellow|white|color|colour|bold|italic|underlined|strikethrough|obfuscated|reset|click|hover|gradient|rainbow|transition|newline|br|key|lang|translate|font|insertion|shadow|noprefix))(?::[^>]*)?>");

    private static boolean detect() {
        try {
            Class<?> comp = Class.forName("net.kyori.adventure.text.Component");
            Class.forName("net.kyori.adventure.text.minimessage.MiniMessage");
            Class.forName("net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer");
            Class.forName("net.kyori.adventure.text.serializer.gson.GsonComponentSerializer");
            org.bukkit.command.CommandSender.class.getMethod("sendMessage", comp);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean available() { return ADV; }

    public static boolean hasButtons(String t) { return t.contains("[[") && t.contains("|/"); }

    /** True when the template needs the rich pipeline (MiniMessage tags, JSON, or [[buttons]]). */
    public static boolean isRich(String t) {
        if (t == null || t.isEmpty()) return false;
        if (hasButtons(t)) return true;
        if (!ADV) return false;
        return ChatAdv.isJson(t) || MINI.matcher(t).find();
    }

    /** Sends a rich message. Returns false when the rich pipeline cannot be used (caller falls back). */
    public static boolean send(CommandSender to, String prefix, String tpl, Object[] args) {
        if (!ADV) return false;
        try {
            ChatAdv.send(to, prefix, tpl, args);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Legacy (section-sign) text for a template that may contain MiniMessage or JSON. Plain templates are returned unchanged. */
    public static String legacy(String tpl, Object[] args) {
        if (!ADV || !isRich(tpl)) return null;
        try { return ChatAdv.legacy(tpl, args); } catch (Throwable t) { return null; }
    }

    /** Sets the text of a TextDisplay (rich when possible, legacy otherwise). */
    public static void setText(org.bukkit.entity.TextDisplay td, String text) {
        if (ADV) {
            try { ChatAdv.setText(td, text); return; } catch (Throwable ignored) { /* fall through */ }
        }
        td.setText(Msg.color(text));
    }
}
