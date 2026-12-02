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

    @Test
    void ordinaryTextIsNotMangled() {
        assertEquals("[Трактирщик] >> Цена <100 монет, а >50 вдвое.", plain("Цена <100 монет, а >50 вдвое.", "Трактирщик"));
        assertEquals("[Трактирщик] >> Tom &zo", plain("Tom &zo", "Трактирщик"));
        assertEquals("[Трактирщик] >> [Важно] Сегодня закрыто.", plain("[Важно] Сегодня закрыто.", "Трактирщик"));
        assertEquals("[Важно] >> Сегодня закрыто.", plain("[Важно]: Сегодня закрыто.", "Трактирщик"));
    }

    @Test
    void hexColoursAndColouredNamesAreCleaned() {
        assertEquals("[Егор] >> Здравствуй.", plain("&#ff8800[Егор] &fЗдравствуй.", null));
        assertEquals("[Егор] >> Здравствуй.", plain("Здравствуй.", "&6Егор"));
        assertEquals("[Егор] >> Здравствуй.", plain("Здравствуй.", "<gold>Егор</gold>"));
    }
}
