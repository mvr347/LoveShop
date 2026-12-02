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
    /** One colour or style mark: a MiniMessage tag with a plain name, a legacy &x / §x code, or &#rrggbb. */
    private static final String MARK = "(?:</?[a-zA-Z_#0-9:]{1,24}>|&#[0-9a-fA-F]{6}|[&§][0-9a-fk-orA-FK-OR])";
    private static final Pattern COLOUR = Pattern.compile(MARK);
    /** marks, [Name], marks, an optional separator, the text. */
    private static final Pattern LEAD = Pattern.compile(
            "^\\s*((?:" + MARK + "\\s*)*)\\[([^\\]]{1,48})\\]((?:\\s*" + MARK + ")*)\\s*(»|>>|:)?\\s*(.*)$", Pattern.DOTALL);

    private NpcChat() {
    }

    private static String strip(String text) {
        return COLOUR.matcher(text == null ? "" : text).replaceAll("").trim();
    }

    /**
     * The chat component for a raw config line. A leading {@code [Name]} is the speaker when it is coloured or followed
     * by a separator ("[Важно] ..." plain text stays text); otherwise {@code fallbackName} speaks.
     */
    public static Component line(String raw, String fallbackName) {
        String name = strip(fallbackName);
        if (name.isEmpty()) name = "NPC";
        String body = raw == null ? "" : raw;
        Matcher m = LEAD.matcher(body);
        if (m.matches() && (!m.group(1).isEmpty() || !m.group(3).isEmpty() || m.group(4) != null)) {
            String speaker = strip(m.group(2));
            if (!speaker.isEmpty()) name = speaker;
            body = m.group(5);
        }
        return Component.text("[" + name + "]", NamedTextColor.GOLD)
                .append(Component.text(" >> ", NamedTextColor.DARK_GRAY))
                .append(Component.text(strip(body), NamedTextColor.GRAY));
    }
}
