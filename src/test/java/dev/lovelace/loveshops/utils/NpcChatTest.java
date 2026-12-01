package dev.lovelace.loveshops.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

class NpcChatTest {
    private static String plain(String raw, String fallback) {
        return PlainTextComponentSerializer.plainText().serialize(NpcChat.line(raw, fallback));
    }

    @Test
    void legacyAndMiniMessagePrefixesBecomeTheOneFormat() {
        assertEquals("[Егор] >> Привет!", plain("&6[Егор] &fПривет!", null));
        assertEquals("[Банкир] >> Добро пожаловать.", plain("<gold>[Банкир]</gold> <white>»</white> <gray>Добро пожаловать.</gray>", null));
        assertEquals("[Винодел] >> Заходи.", plain("[Винодел]: Заходи.", null));
    }

    @Test
    void aLineWithoutPrefixGetsTheNpcName() {
        assertEquals("[Трактирщик] >> Проваливай.", plain("&cПроваливай.", "Трактирщик"));
    }
}
