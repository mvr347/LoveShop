package dev.lovelace.loveshops.utils;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One look for every NPC line in the chat: {@code [Name] >> text} (2026-11-30). Lines in configs and lang files were
 * written with all kinds of prefixes ({@code &6[%name%] &f...}, {@code <gold>[Name]</gold> »}, or none at all), so the
 * prefix a line already carries is read as the speaker, colours are dropped, and the line is rebuilt in the one style.
 */
public final class NpcChat {
    private static final Pattern COLOUR = Pattern.compile("<[^<>]*>|[&§][0-9a-fk-orA-FK-OR]");
    private static final Pattern SPEAKER = Pattern.compile("^\\s*\\[([^\\]]{1,48})\\]\\s*(?:»|>>|:)?\\s*(.*)$", Pattern.DOTALL);

    private NpcChat() {
    }

    /** The chat component for a raw config line; {@code fallbackName} is the speaker when the line names none. */
    public static Component line(String raw, String fallbackName) {
        String plain = COLOUR.matcher(raw == null ? "" : raw).replaceAll("").trim();
        String name = fallbackName == null || fallbackName.isBlank() ? "NPC" : fallbackName.trim();
        Matcher m = SPEAKER.matcher(plain);
        if (m.matches()) {
            name = m.group(1).trim();
            plain = m.group(2).trim();
        }
        return Component.text("[" + name + "]", NamedTextColor.GOLD)
                .append(Component.text(" >> ", NamedTextColor.DARK_GRAY))
                .append(Component.text(plain, NamedTextColor.GRAY));
    }
}
